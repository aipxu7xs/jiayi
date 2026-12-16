// Package tailnet 用 tsnet（userspace WireGuard + gvisor netstack，无需 root / VpnService）
// 把 Android 设备接入 tailnet，并在 127.0.0.1 上提供一个裸 TCP 转发端口：
//
//	WebView -> 127.0.0.1:<localPort> -> tsnet 拨号 -> <remoteHost>:<remotePort>
//
// 不做 TLS、不解析 HTTP、不改 Host 头，纯字节双向 io.Copy。
// 本包经 gomobile bind 编译为 AAR，Java 侧通过 com.deepseek.harness.tailnet.Tailnet 调用。
// 接口契约见 docs/contract-tsnet.md（1.1 导出函数 / 1.2 Status JSON / 1.3 实现要求）。
package tailnet

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"tailscale.com/ipn"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/tsnet"
)

// 状态机的取值（见契约 1.2）。
const (
	StateIdle       = "idle"
	StateStarting   = "starting"
	StateNeedsLogin = "needs_login"
	StateRunning    = "running"
	StateError      = "error"
)

const (
	// upTimeout 是首次 Up 的等待上限（契约 1.3.2：90s）。
	upTimeout = 90 * time.Second
	// loginWaitTimeout 是拿到登录链接之后继续等待用户完成登录的上限。
	// 用户可能要在浏览器里输账号密码，90s 不够，所以这段单独放宽。
	loginWaitTimeout = 15 * time.Minute
	dialTimeout      = 30 * time.Second
	stopGrace        = 5 * time.Second
)

// statusDoc 是 Status() 输出的 JSON 结构（契约 1.2，字段名与顺序固定）。
type statusDoc struct {
	State     string `json:"state"`
	LocalPort int    `json:"localPort"`
	LoginURL  string `json:"loginUrl"`
	IP4       string `json:"ip4"`
	Hostname  string `json:"hostname"`
	Remote    string `json:"remote"`
	LastError string `json:"lastError"`
	BytesUp   int64  `json:"bytesUp"`
	BytesDown int64  `json:"bytesDown"`
}

// config 是一次 Start 的不可变参数快照。
type config struct {
	stateDir   string
	hostname   string
	authKey    string
	remoteHost string
	remotePort int
	localPort  int
}

// runtime 持有一次 Start 的全部可变资源；每次 Start 新建一个，Stop 后废弃。
type runtime struct {
	cfg config

	ln     net.Listener
	cancel context.CancelFunc
	wg     sync.WaitGroup // acceptLoop + run

	mu     sync.Mutex
	srv    *tsnet.Server
	conns  map[net.Conn]struct{}
	closed bool
}

var (
	opMu sync.Mutex // 串行化 Start / Stop

	mu  sync.Mutex // 保护 cur 和 st
	cur *runtime
	st  = statusDoc{State: StateIdle}

	upBytes   atomic.Int64
	downBytes atomic.Int64

	logMu    sync.RWMutex
	loggerFn func(string)
)

// ---------------------------------------------------------------------------
// 导出 API（契约 1.1）
// ---------------------------------------------------------------------------

// Start 异步启动 tsnet 节点 + 本地 TCP 监听，立即返回（只做参数校验和本地 bind）。
// 返回值为初始 Status() 的 JSON；后续状态变化通过 Status() 观察。
//
//	stateDir   设备私有目录，用于持久化节点密钥
//	hostname   本机在 tailnet 里的主机名（空则自动生成 dsh-phone-xxxx）
//	authKey    tailnet auth key；空字符串表示走浏览器交互登录
//	remoteHost 桌面节点名或 tailnet IP
//	remotePort 桌面 tailscaled 上转发出来的端口
//	localPort  本地监听端口；0 表示由系统分配（实际端口见 Status().localPort）
func Start(stateDir, hostname, authKey, remoteHost string, remotePort, localPort int) (string, error) {
	if strings.TrimSpace(stateDir) == "" {
		return failStart("stateDir 不能为空")
	}
	remoteHost = strings.TrimSpace(remoteHost)
	if remoteHost == "" {
		return failStart("remoteHost 不能为空")
	}
	if remotePort <= 0 || remotePort > 65535 {
		return failStart("remotePort 必须在 1..65535 之间")
	}
	if localPort < 0 || localPort > 65535 {
		return failStart("localPort 必须在 0..65535 之间")
	}

	host := sanitizeHostname(hostname)
	if host == "" {
		host = sanitizeHostname("dsh-phone-" + randomSuffix())
	}

	// Android 上 HOME/TMPDIR 是空的，tailscale 的 logpolicy 找不到可写状态目录会 panic。
	prepareAppDirs(stateDir)

	opMu.Lock()
	defer opMu.Unlock()

	// 允许在已运行/已失败的实例上再次 Start：先干净地停掉旧的。
	stopLocked()

	// 同步 bind：这样才能在返回的初始 JSON 里给出真实端口（仍是非阻塞的）。
	ln, err := net.Listen("tcp", net.JoinHostPort("127.0.0.1", strconv.Itoa(localPort)))
	if err != nil {
		return failStart("监听 127.0.0.1:" + strconv.Itoa(localPort) + " 失败: " + err.Error())
	}

	remote := net.JoinHostPort(remoteHost, strconv.Itoa(remotePort))
	ctx, cancel := context.WithCancel(context.Background())
	r := &runtime{
		cfg: config{
			stateDir:   stateDir,
			hostname:   host,
			authKey:    authKey,
			remoteHost: remoteHost,
			remotePort: remotePort,
			localPort:  localPort,
		},
		ln:     ln,
		cancel: cancel,
		conns:  make(map[net.Conn]struct{}),
	}
	r.wg.Add(2)

	realPort := 0
	if ta, ok := ln.Addr().(*net.TCPAddr); ok {
		realPort = ta.Port
	}

	upBytes.Store(0)
	downBytes.Store(0)

	mu.Lock()
	cur = r
	st = statusDoc{
		State:     StateStarting,
		LocalPort: realPort,
		Hostname:  host,
		Remote:    remote,
	}
	mu.Unlock()

	go r.acceptLoop(ctx)
	go r.run(ctx)

	logf("Start: host=%s remote=%s local=127.0.0.1:%d dir=%s", host, remote, realPort, stateDir)
	return Status(), nil
}

// Stop 关闭监听、断开 tsnet 节点。可重复调用，任意线程安全。
func Stop() {
	opMu.Lock()
	defer opMu.Unlock()
	stopLocked()
}

// Status 返回当前状态 JSON（契约 1.2）。任意线程可随时调用。
func Status() string {
	mu.Lock()
	d := st
	mu.Unlock()

	d.BytesUp = upBytes.Load()
	d.BytesDown = downBytes.Load()

	b, err := json.Marshal(d)
	if err != nil {
		return `{"state":"error","localPort":0,"loginUrl":"","ip4":"","hostname":"","remote":"","lastError":"状态序列化失败","bytesUp":0,"bytesDown":0}`
	}
	return string(b)
}

// LocalPort 返回实际监听端口，未启动时为 0。
func LocalPort() int {
	mu.Lock()
	defer mu.Unlock()
	return st.LocalPort
}

// SetLogger 注入日志函数（可选；Java 侧不调用时默认走 log.Printf，Android 上落 logcat）。
// 传 nil 恢复默认。
func SetLogger(f func(string)) {
	logMu.Lock()
	loggerFn = f
	logMu.Unlock()
}

// ---------------------------------------------------------------------------
// 生命周期
// ---------------------------------------------------------------------------

// stopLocked 要求调用者已持有 opMu。
func stopLocked() {
	mu.Lock()
	r := cur
	cur = nil
	mu.Unlock()

	if r != nil {
		logf("Stop: 关闭本地监听与 tsnet 节点")
		r.shutdown()
	}

	mu.Lock()
	st = statusDoc{State: StateIdle}
	mu.Unlock()
}

// shutdown 释放一次 runtime 的全部资源；幂等。
func (r *runtime) shutdown() {
	r.mu.Lock()
	if r.closed {
		r.mu.Unlock()
		return
	}
	r.closed = true
	ln := r.ln
	conns := make([]net.Conn, 0, len(r.conns))
	for c := range r.conns {
		conns = append(conns, c)
	}
	r.conns = make(map[net.Conn]struct{})
	r.mu.Unlock()

	r.cancel()
	if ln != nil {
		_ = ln.Close()
	}
	for _, c := range conns {
		_ = c.Close()
	}

	// tsnet.Server 的 Close 由 run() 独占负责（见 run 的 defer / closeServer）。
	//
	// 原因：tailscale v1.104.5 的 Server.Close() 会关闭 s.sys 上的 eventbus，
	// 而 Server.Start()/Up() 在 doInit 里设置 s.sys 之后，还要用同一个 bus 建
	// logtail 客户端（logtail.newLogger -> bus.Client -> clients.Add）。
	// 两者并发时 bus.clients 已被 Close 置 nil，Client() 直接
	// "assignment to entry in nil map" panic（util/set.Set.Add）。
	// 所以这里只 cancel + 关监听；等 run() 从 Up() 返回后自己 Close，
	// 从根上消除 "Close 撞 Start" 的竞态。

	// 等后台 goroutine 收敛，保证 Stop 返回时端口真的已被释放。
	done := make(chan struct{})
	go func() {
		r.wg.Wait()
		close(done)
	}()
	select {
	case <-done:
	case <-time.After(stopGrace):
		logf("Stop: 等待后台 goroutine 退出超时（%s），继续返回", stopGrace)
	}
}

// run 建 tsnet 节点并等待 Up；是状态机 starting -> needs_login -> running 的驱动者。
//
// srv 的整个生命周期都由本函数拥有：Up() 进行中绝不 Close（理由见 shutdown 的注释），
// 成功进入 running 后阻塞到 Stop() 取消 ctx，最后由 defer 关闭 srv。
func (r *runtime) run(ctx context.Context) {
	defer r.wg.Done()

	// 已经被 Stop（或 Start 后立刻被打断）就不要再初始化 tsnet 了。
	select {
	case <-ctx.Done():
		return
	default:
	}

	s := &tsnet.Server{
		Dir:      r.cfg.stateDir,
		Hostname: r.cfg.hostname,
		AuthKey:  r.cfg.authKey,
		Logf: func(format string, args ...any) {
			logf("tsnet: "+format, args...)
		},
	}
	r.setServer(s)

	watchCtx, watchCancel := context.WithCancel(ctx)
	watchDone := make(chan struct{})
	go func() {
		defer close(watchDone)
		defer func() {
			// tsnet 内部 panic 绝不能把宿主进程带走（契约 1.3.6）。
			if p := recover(); p != nil {
				logf("IPN 通知流 panic（已隔离）: %v", p)
			}
		}()
		r.watchIPN(watchCtx, s)
	}()

	// 收尾：先让通知流退出（它可能还在 s.LocalClient() 的初始化里），
	// 再关 tsnet 节点，最后才允许下一次 Start 建新节点。
	defer func() {
		if p := recover(); p != nil {
			logf("tsnet panic（已隔离，未崩溃）: %v", p)
			r.fail("tsnet 内部错误（已隔离）: " + fmt.Sprint(p))
		}
		watchCancel()
		select {
		case <-watchDone:
		case <-time.After(stopGrace):
			logf("停止 IPN 通知流超时（%s）", stopGrace)
		}
		r.setServer(nil)
		closeServer(s)
	}()

	// tsnet v1.104 起 Up 返回 (*ipnstate.Status, error)，status 里带分配到的 IP。
	var ts *ipnstate.Status

	deadline := time.Now().Add(upTimeout)
	for {
		upCtx, cancel := context.WithDeadline(ctx, deadline)
		cur, uerr := s.Up(upCtx)
		cancel()
		err := uerr

		if err == nil {
			ts = cur
			break
		}
		if ctx.Err() != nil {
			return // Stop() 打断了等待，状态由 stopLocked 置 idle
		}
		if errors.Is(err, context.DeadlineExceeded) {
			// 契约 1.3.2：90s 内既没登录链接也没 up 才算失败；
			// 已经拿到链接说明用户正在浏览器里登录，继续等。
			if r.loginURL() != "" {
				logf("90s 内未完成登录，已有登录链接，继续等待用户完成登录（最多 %s）", loginWaitTimeout)
				deadline = time.Now().Add(loginWaitTimeout)
				continue
			}
			r.fail("90 秒内未连上 tailnet，且没有拿到登录链接（节点可能未授权）")
			return
		}
		r.fail("tsnet 启动失败: " + err.Error())
		return
	}

	if ctx.Err() != nil {
		return
	}
	ip, host := ipFromStatus(ts), hostFromStatus(ts)
	r.succeed(ip, host)
	logf("tsnet 已连接: ip4=%s hostname=%s", ip, host)

	// running 之后节点必须一直活着（转发的每次 Dial 都靠它），直到 Stop()。
	<-ctx.Done()
}

// closeServer 关闭 tsnet 节点；即使 tailscale 内部 panic 也不会波及宿主。
func closeServer(s *tsnet.Server) {
	if s == nil {
		return
	}
	defer func() {
		if p := recover(); p != nil {
			logf("关闭 tsnet 节点 panic（已隔离）: %v", p)
		}
	}()
	_ = s.Close()
}

// watchIPN 把 control 下发的浏览器登录链接写进 status（契约 1.3.2）。
//
// tsnet v1.104 移除了 Server.WatchIPNBus 和 ipn.NotifyBrowseToURL 选项，
// 现在走 LocalClient().WatchIPNBus(ctx, ipn.NotifyInitialState)：
//   - 初始通知里若已是 NeedsLogin，会带 BrowseToURL；
//   - 后续 authURL 到达时 backend 会主动推 BrowseToURL。
//
// 另外每 2s 用 StatusWithoutPeers().AuthURL 兜底轮询一次，
// 避免通知丢失导致 UI 永远停在 starting。
func (r *runtime) watchIPN(ctx context.Context, s *tsnet.Server) {
	lc, err := s.LocalClient()
	if err != nil {
		logf("LocalClient 失败: %v", err)
		return
	}
	wc, err := lc.WatchIPNBus(ctx, ipn.NotifyInitialState)
	if err != nil {
		logf("WatchIPNBus 失败: %v", err)
		return
	}
	defer wc.Close()

	type event struct {
		n   ipn.Notify
		err error
	}
	ch := make(chan event, 8)
	go func() {
		for {
			n, err := wc.Next()
			select {
			case ch <- event{n, err}:
			case <-ctx.Done():
				return
			}
			if err != nil {
				return
			}
		}
	}()

	// 兜底轮询：只关心 AuthURL，代价很低（LocalAPI 走本机回环）。
	poll := func() {
		pctx, cancel := context.WithTimeout(ctx, 5*time.Second)
		defer cancel()
		st, err := lc.StatusWithoutPeers(pctx)
		if err != nil {
			return
		}
		if st != nil && st.AuthURL != "" {
			r.markNeedsLogin(st.AuthURL)
		}
	}

	tick := time.NewTicker(2 * time.Second)
	defer tick.Stop()
	poll()

	for {
		select {
		case <-ctx.Done():
			return
		case e := <-ch:
			if e.err != nil {
				if ctx.Err() == nil {
					logf("IPN 通知流结束: %v", e.err)
				}
				return
			}
			n := e.n
			if n.BrowseToURL != nil && *n.BrowseToURL != "" {
				r.markNeedsLogin(*n.BrowseToURL)
			} else if n.State != nil && *n.State == ipn.NeedsLogin {
				poll()
			}
		case <-tick.C:
			poll()
		}
	}
}

func (r *runtime) markNeedsLogin(url string) {
	mu.Lock()
	defer mu.Unlock()
	if cur != r {
		return
	}
	if st.LoginURL == "" {
		logf("需要浏览器登录: %s", url)
	}
	st.LoginURL = url
	// running / error 是更靠后的状态，不要被迟到的 BrowseToURL 拉回去。
	if st.State == StateStarting || st.State == StateIdle {
		st.State = StateNeedsLogin
	}
}

func (r *runtime) loginURL() string {
	mu.Lock()
	defer mu.Unlock()
	if cur != r {
		return ""
	}
	return st.LoginURL
}

func (r *runtime) succeed(ip, hostname string) {
	mu.Lock()
	defer mu.Unlock()
	if cur != r {
		return
	}
	st.State = StateRunning
	st.IP4 = ip
	if hostname != "" {
		st.Hostname = hostname
	}
	st.LoginURL = ""
	st.LastError = ""
}

func (r *runtime) fail(msg string) {
	logf("失败: %s", msg)
	mu.Lock()
	defer mu.Unlock()
	if cur != r {
		return
	}
	st.State = StateError
	st.LastError = msg
}

// ---------------------------------------------------------------------------
// 本地监听 + 裸 TCP 转发
// ---------------------------------------------------------------------------

func (r *runtime) acceptLoop(ctx context.Context) {
	defer r.wg.Done()
	for {
		c, err := r.ln.Accept()
		if err != nil {
			if ctx.Err() != nil {
				return
			}
			logf("accept 出错: %v", err)
			select {
			case <-ctx.Done():
				return
			case <-time.After(200 * time.Millisecond):
			}
			continue
		}
		if !r.track(c) {
			_ = c.Close()
			return
		}
		go r.handle(ctx, c)
	}
}

// handle 把一个本地连接桥接到远端（契约 1.3.3）。任何错误只记录，绝不 panic。
func (r *runtime) handle(ctx context.Context, c net.Conn) {
	defer func() {
		if p := recover(); p != nil {
			logf("连接处理 panic（已恢复）: %v", p)
		}
		r.untrack(c)
		_ = c.Close()
	}()

	s := r.server()
	if s == nil {
		logf("tsnet 尚未就绪，丢弃连接 %s", c.RemoteAddr())
		return
	}

	target := net.JoinHostPort(r.cfg.remoteHost, strconv.Itoa(r.cfg.remotePort))
	dctx, dcancel := context.WithTimeout(ctx, dialTimeout)
	rc, err := s.Dial(dctx, "tcp", target)
	dcancel()
	if err != nil {
		logf("拨号 %s 失败: %v", target, err)
		return
	}
	defer rc.Close()

	done := make(chan struct{}, 2)

	go func() {
		n, cerr := copyBytes(rc, c)
		upBytes.Add(n)
		if cerr != nil && !isClosedErr(cerr) {
			logf("上行复制结束: %v", cerr)
		}
		closeWrite(rc)
		done <- struct{}{}
	}()

	go func() {
		n, cerr := copyBytes(c, rc)
		downBytes.Add(n)
		if cerr != nil && !isClosedErr(cerr) {
			logf("下行复制结束: %v", cerr)
		}
		closeWrite(c)
		done <- struct{}{}
	}()

	<-done
	// 一个方向 EOF 后给对方留 5s 把尾巴收完，再整体关闭（契约 1.3.3）。
	select {
	case <-done:
	case <-time.After(5 * time.Second):
	}
}

func copyBytes(dst, src net.Conn) (int64, error) {
	return io.Copy(dst, src)
}

// closeWrite 只发送半关闭；*net.TCPConn 与 tsnet.Conn 都实现了 CloseWrite。
// 无法半关闭时不动它，交给上层 5s 定时器整体关闭，避免截断响应。
func closeWrite(c net.Conn) {
	if cw, ok := c.(interface{ CloseWrite() error }); ok {
		_ = cw.CloseWrite()
	}
}

func (r *runtime) setServer(s *tsnet.Server) {
	r.mu.Lock()
	if r.closed {
		r.mu.Unlock()
		// runtime 已被 Stop：新节点不该再挂上去。
		if s != nil {
			closeServer(s)
		}
		return
	}
	r.srv = s
	r.mu.Unlock()
}

func (r *runtime) server() *tsnet.Server {
	r.mu.Lock()
	defer r.mu.Unlock()
	return r.srv
}

func (r *runtime) track(c net.Conn) bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	if r.closed {
		return false
	}
	r.conns[c] = struct{}{}
	return true
}

func (r *runtime) untrack(c net.Conn) {
	r.mu.Lock()
	delete(r.conns, c)
	r.mu.Unlock()
}

// ---------------------------------------------------------------------------
// 小工具
// ---------------------------------------------------------------------------

func ipFromStatus(st *ipnstate.Status) string {
	if st == nil {
		return ""
	}
	for _, a := range st.TailscaleIPs {
		if a.Is4() {
			return a.String()
		}
	}
	return ""
}

func hostFromStatus(st *ipnstate.Status) string {
	if st == nil || st.Self == nil {
		return ""
	}
	return st.Self.HostName
}

func sanitizeHostname(h string) string {
	h = strings.ToLower(strings.TrimSpace(h))
	var b strings.Builder
	lastDash := false
	for _, r := range h {
		switch {
		case r >= 'a' && r <= 'z', r >= '0' && r <= '9':
			b.WriteRune(r)
			lastDash = false
		case r == '-' || r == '_' || r == '.' || r == ' ':
			if !lastDash && b.Len() > 0 {
				b.WriteByte('-')
				lastDash = true
			}
		}
	}
	out := strings.Trim(b.String(), "-")
	if len(out) > 63 {
		out = strings.Trim(out[:63], "-")
	}
	return out
}

func randomSuffix() string {
	var b [2]byte
	if _, err := rand.Read(b[:]); err != nil {
		return "0000"
	}
	return hex.EncodeToString(b[:])
}

func failStart(msg string) (string, error) {
	logf("Start 失败: %s", msg)
	mu.Lock()
	st = statusDoc{State: StateError, LastError: msg}
	mu.Unlock()
	return Status(), errors.New(msg)
}

func logf(format string, args ...any) {
	msg := fmt.Sprintf(format, args...)
	logMu.RLock()
	f := loggerFn
	logMu.RUnlock()
	if f != nil {
		f(msg)
		return
	}
	log.Printf("[tailnet] %s", msg)
}

func isClosedErr(err error) bool {
	if err == nil {
		return false
	}
	if errors.Is(err, net.ErrClosed) {
		return true
	}
	s := err.Error()
	return strings.Contains(s, "use of closed network connection") ||
		strings.Contains(s, "connection reset by peer") ||
		strings.Contains(s, "EOF")
}
