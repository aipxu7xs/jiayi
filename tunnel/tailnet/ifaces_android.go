//go:build android

// Android 上 Go 标准库的 net.Interfaces() 走 netlink RTM_GETLINK，
// 而 Android 10（API 29）起 SELinux 直接拒绝 app UID 的该请求：
//
//	route ip+net: netlinkrib: permission denied
//
// 这会让 tsnet.Up() 在初始化网络监视器时直接失败。tailscale 为此留了官方后门：
// netmon.RegisterInterfaceGetter（见 tailscale.com/net/netmon/state.go，注释里
// 就写着 "Android SDK 30 no longer permits Go's net.Interfaces to work"）。
//
// 这里给一个纯用户态的网卡枚举实现：
//  1. 优先调 /system/bin/ip（结果最准）
//  2. 不行再读 /proc/net/dev + /proc/net/if_inet6，IPv4 用 ioctl SIOCGIFADDR
//
// 采集到的地址通过 Interface.AltAddrs 返回，避免再走一遍 net.Interface.Addrs()。
package tailnet

import (
	"bufio"
	"encoding/json"
	"log"
	"net"
	"net/netip"
	"os"
	"os/exec"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"unsafe"

	"golang.org/x/sys/unix"
	"tailscale.com/net/netmon"
)

const ifreqSize = 40

var (
	procFallbackLogged sync.Once
	javaIfaces         atomic.Value // []netmon.Interface
)

func init() {
	netmon.RegisterInterfaceGetter(androidInterfaces)
}

// IfaceDesc 是 Java 侧推送过来的网卡描述（Java 用 NetworkInterface 枚举，
// 这是 Android 上唯一稳定可用的来源）。
type IfaceDesc struct {
	Name         string   `json:"name"`
	Index        int      `json:"index"`
	MTU          int      `json:"mtu"`
	Up           bool     `json:"up"`
	Running      bool     `json:"running"`
	Loopback     bool     `json:"loopback"`
	Broadcast    bool     `json:"broadcast"`
	Multicast    bool     `json:"multicast"`
	PointToPoint bool     `json:"pointToPoint"`
	MAC          string   `json:"mac"`
	Addrs        []string `json:"addrs"` // CIDR，例如 192.168.1.7/24、fe80::1/64
}

// SetInterfaceInfo 由 Android 壳在启动隧道前调用：
// android 10+ 既禁止 app 用 netlink（net.Interfaces 失败），
// 也禁止读 /proc/net/dev，所以网卡清单只能从 Java 侧灌进来。
// 之后每次网络切换（Wi-Fi <-> 蜂窝）再调一次即可。
func SetInterfaceInfo(jsonStr string) {
	var descs []IfaceDesc
	if err := json.Unmarshal([]byte(jsonStr), &descs); err != nil {
		log.Printf("[tailnet] SetInterfaceInfo 解析失败: %v", err)
		return
	}
	out := make([]netmon.Interface, 0, len(descs))
	for _, d := range descs {
		if d.Name == "" {
			continue
		}
		ifc := &net.Interface{Name: d.Name, Index: d.Index, MTU: d.MTU}
		if d.Up {
			ifc.Flags |= net.FlagUp
		}
		if d.Running {
			ifc.Flags |= net.FlagRunning
		}
		if d.Loopback {
			ifc.Flags |= net.FlagLoopback
		}
		if d.Broadcast {
			ifc.Flags |= net.FlagBroadcast
		}
		if d.Multicast {
			ifc.Flags |= net.FlagMulticast
		}
		if d.PointToPoint {
			ifc.Flags |= net.FlagPointToPoint
		}
		if d.MAC != "" {
			ifc.HardwareAddr, _ = net.ParseMAC(d.MAC)
		}
		var addrs []net.Addr
		for _, a := range d.Addrs {
			p, err := netip.ParsePrefix(a)
			if err != nil {
				continue
			}
			addrs = append(addrs, prefixToAddr(p))
		}
		out = append(out, netmon.Interface{Interface: ifc, AltAddrs: addrs})
	}
	if len(out) == 0 {
		log.Printf("[tailnet] SetInterfaceInfo: Java 侧没给出任何网卡")
		return
	}
	javaIfaces.Store(out)
	log.Printf("[tailnet] 网卡清单已由 Java 侧注入: %d 个", len(out))
}

func androidInterfaces() ([]netmon.Interface, error) {
	if v := javaIfaces.Load(); v != nil {
		if list, ok := v.([]netmon.Interface); ok && len(list) > 0 {
			return list, nil
		}
	}
	ifaces, err := interfacesFromIPCommand()
	if err == nil && len(ifaces) > 0 {
		return ifaces, nil
	}
	procFallbackLogged.Do(func() {
		log.Printf("[tailnet] 没有 Java 注入的网卡清单，ip 命令也失败(%v)，回退 /proc", err)
	})
	return interfacesFromProc()
}

// ---------------------------------------------------------------- ip 命令

func ipBinary() (string, bool) {
	// 绝对路径优先：Android 的 PATH 对 app 来说未必包含 /system/bin
	for _, c := range []string{"/system/bin/ip", "/system/xbin/ip", "/sbin/ip"} {
		if st, err := os.Stat(c); err == nil && !st.IsDir() {
			return c, true
		}
	}
	if p, err := exec.LookPath("ip"); err == nil {
		return p, true
	}
	return "", false
}

func interfacesFromIPCommand() ([]netmon.Interface, error) {
	bin, ok := ipBinary()
	if !ok {
		return nil, os.ErrNotExist
	}

	linkOut, err := exec.Command(bin, "-o", "link", "show").Output()
	if err != nil {
		return nil, err
	}
	addrOut, addrErr := exec.Command(bin, "-o", "addr", "show").Output()

	type entry struct {
		iface *net.Interface
		addrs []net.Addr
	}
	byName := map[string]*entry{}
	order := []string{}

	for _, line := range strings.Split(string(linkOut), "\n") {
		line = strings.TrimSpace(line)
		if line == "" {
			continue
		}
		// 2: wlan0: <BROADCAST,MULTICAST,UP,LOWER_UP> mtu 1500 qdisc ...
		idx, rest, ok := splitIndex(line)
		if !ok {
			continue
		}
		nameEnd := strings.Index(rest, ":")
		if nameEnd <= 0 {
			continue
		}
		name := strings.TrimSpace(rest[:nameEnd])
		rest = rest[nameEnd+1:]

		ifc := &net.Interface{Index: idx, Name: name}
		if lt := strings.Index(rest, "<"); lt >= 0 {
			if gt := strings.Index(rest[lt:], ">"); gt > 0 {
				ifc.Flags = parseFlags(rest[lt+1 : lt+gt])
			}
		}
		if mi := strings.Index(rest, "mtu "); mi >= 0 {
			f := strings.Fields(rest[mi+4:])
			if len(f) > 0 {
				ifc.MTU, _ = strconv.Atoi(f[0])
			}
		}
		if hi := strings.Index(rest, "link/ether "); hi >= 0 {
			f := strings.Fields(rest[hi+len("link/ether "):])
			if len(f) > 0 {
				ifc.HardwareAddr, _ = net.ParseMAC(f[0])
			}
		}
		byName[name] = &entry{iface: ifc}
		order = append(order, name)
	}

	if addrErr == nil {
		for _, line := range strings.Split(string(addrOut), "\n") {
			line = strings.TrimSpace(line)
			if line == "" {
				continue
			}
			_, rest, ok := splitIndex(line)
			if !ok {
				continue
			}
			nameEnd := strings.Index(rest, ":")
			if nameEnd <= 0 {
				continue
			}
			name := strings.TrimSpace(rest[:nameEnd])
			fields := strings.Fields(rest[nameEnd+1:])
			for i := 0; i+1 < len(fields); i++ {
				if fields[i] != "inet" && fields[i] != "inet6" {
					continue
				}
				prefix, perr := netip.ParsePrefix(fields[i+1])
				if perr != nil {
					continue
				}
				e := byName[name]
				if e == nil {
					e = &entry{iface: &net.Interface{Index: ifindex(name), Name: name}}
					byName[name] = e
					order = append(order, name)
				}
				e.addrs = append(e.addrs, prefixToAddr(prefix))
			}
		}
	}

	res := make([]netmon.Interface, 0, len(order))
	for _, name := range order {
		e := byName[name]
		if e == nil || e.iface == nil {
			continue
		}
		res = append(res, netmon.Interface{Interface: e.iface, AltAddrs: e.addrs})
	}
	if len(res) == 0 {
		return nil, os.ErrNotExist
	}
	return res, nil
}

func splitIndex(line string) (int, string, bool) {
	colon := strings.Index(line, ":")
	if colon <= 0 {
		return 0, "", false
	}
	idx, err := strconv.Atoi(strings.TrimSpace(line[:colon]))
	if err != nil {
		return 0, "", false
	}
	return idx, line[colon+1:], true
}

func parseFlags(s string) net.Flags {
	var f net.Flags
	for _, p := range strings.Split(s, ",") {
		switch strings.TrimSpace(p) {
		case "UP":
			f |= net.FlagUp
		case "LOOPBACK":
			f |= net.FlagLoopback
		case "BROADCAST":
			f |= net.FlagBroadcast
		case "MULTICAST":
			f |= net.FlagMulticast
		case "POINTOPOINT":
			f |= net.FlagPointToPoint
		case "LOWER_UP":
			f |= net.FlagRunning
		}
	}
	return f
}

func prefixToAddr(p netip.Prefix) net.Addr {
	return &net.IPNet{
		IP:   net.IP(p.Addr().AsSlice()),
		Mask: net.CIDRMask(p.Bits(), p.Addr().BitLen()),
	}
}

// ---------------------------------------------------------------- /proc 回退

func interfacesFromProc() ([]netmon.Interface, error) {
	names, err := devNames()
	if err != nil {
		return nil, err
	}
	v6 := addrsV6()
	res := make([]netmon.Interface, 0, len(names))
	for _, name := range names {
		idx := ifindex(name)
		ifc := &net.Interface{Index: idx, Name: name, MTU: 1500}
		if name == "lo" {
			ifc.Flags = net.FlagUp | net.FlagLoopback
		} else {
			ifc.Flags = net.FlagUp | net.FlagBroadcast | net.FlagMulticast | net.FlagRunning
		}
		addrs := append([]net.Addr{}, v6[name]...)
		if ip4 := ifaceIPv4(name); ip4 != nil {
			addrs = append(addrs, &net.IPNet{IP: ip4, Mask: net.CIDRMask(24, 32)})
		}
		res = append(res, netmon.Interface{Interface: ifc, AltAddrs: addrs})
	}
	if len(res) == 0 {
		return nil, os.ErrNotExist
	}
	return res, nil
}

func devNames() ([]string, error) {
	f, err := os.Open("/proc/net/dev")
	if err != nil {
		return nil, err
	}
	defer f.Close()
	var names []string
	sc := bufio.NewScanner(f)
	lineNo := 0
	for sc.Scan() {
		lineNo++
		if lineNo <= 2 { // 两个表头
			continue
		}
		t := sc.Text()
		if c := strings.Index(t, ":"); c > 0 {
			if n := strings.TrimSpace(t[:c]); n != "" {
				names = append(names, n)
			}
		}
	}
	return names, nil
}

// addrsV6 解析 /proc/net/if_inet6：<32位hex> <索引> <前缀长度hex> <scope> <flags> <网卡名>
func addrsV6() map[string][]net.Addr {
	out := map[string][]net.Addr{}
	f, err := os.Open("/proc/net/if_inet6")
	if err != nil {
		return out
	}
	defer f.Close()
	sc := bufio.NewScanner(f)
	for sc.Scan() {
		fields := strings.Fields(sc.Text())
		if len(fields) < 6 || len(fields[0]) != 32 {
			continue
		}
		buf := make([]byte, 16)
		ok := true
		for i := 0; i < 16; i++ {
			v, err := strconv.ParseUint(fields[0][i*2:i*2+2], 16, 8)
			if err != nil {
				ok = false
				break
			}
			buf[i] = byte(v)
		}
		if !ok {
			continue
		}
		bits, _ := strconv.ParseUint(fields[2], 16, 8)
		name := fields[len(fields)-1]
		out[name] = append(out[name], &net.IPNet{IP: net.IP(buf), Mask: net.CIDRMask(int(bits), 128)})
	}
	return out
}

// ifindex 通过 ioctl SIOCGIFINDEX 取网卡索引（不依赖 netlink）。
func ifindex(name string) int {
	fd, err := unix.Socket(unix.AF_INET, unix.SOCK_DGRAM, 0)
	if err != nil {
		return 0
	}
	defer unix.Close(fd)
	var ifr [ifreqSize]byte
	copy(ifr[:unix.IFNAMSIZ-1], name)
	_, _, errno := unix.Syscall(unix.SYS_IOCTL, uintptr(fd), uintptr(unix.SIOCGIFINDEX), uintptr(unsafe.Pointer(&ifr[0])))
	if errno != 0 {
		return 0
	}
	return int(*(*int32)(unsafe.Pointer(&ifr[unix.IFNAMSIZ])))
}

// ifaceIPv4 通过 ioctl SIOCGIFADDR 取网卡 IPv4 地址。
func ifaceIPv4(name string) net.IP {
	fd, err := unix.Socket(unix.AF_INET, unix.SOCK_DGRAM, 0)
	if err != nil {
		return nil
	}
	defer unix.Close(fd)
	var ifr [ifreqSize]byte
	copy(ifr[:unix.IFNAMSIZ-1], name)
	_, _, errno := unix.Syscall(unix.SYS_IOCTL, uintptr(fd), uintptr(unix.SIOCGIFADDR), uintptr(unsafe.Pointer(&ifr[0])))
	if errno != 0 {
		return nil
	}
	// struct sockaddr_in 在 IFNAMSIZ 偏移处，sin_addr 在 sockaddr 偏移 4 字节
	off := unix.IFNAMSIZ + 4
	if off+4 > len(ifr) {
		return nil
	}
	return net.IPv4(ifr[off], ifr[off+1], ifr[off+2], ifr[off+3]).To4()
}
