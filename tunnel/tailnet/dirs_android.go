//go:build android

package tailnet

import (
	"log"
	"os"
	"path/filepath"
)

// prepareAppDirs 把 tailscale 需要的环境变量指向 app 私有可写目录。
//
// tailscale 的 logpolicy 在找不到可写状态目录时会 panic
// （tailscale.com/logpolicy/logpolicy.go:282 "no safe place found to store log state"）：
// Android 上 HOME 为空 → os.UserCacheDir() 失败；cwd 是 "/" 被排除；
// TMPDIR 不设时 MkdirTemp("") 落 /tmp，而 Android 没有 /tmp。
func prepareAppDirs(stateDir string) {
	home := filepath.Dir(stateDir)
	dirs := map[string]string{
		"HOME":            home,
		"TMPDIR":          filepath.Join(home, "tmp"),
		"XDG_CACHE_HOME":  filepath.Join(home, "cache"),
		"XDG_CONFIG_HOME": filepath.Join(home, "config"),
		"XDG_DATA_HOME":   filepath.Join(home, "data"),
	}
	for k, v := range dirs {
		if err := os.MkdirAll(v, 0o700); err != nil {
			log.Printf("[tailnet] 创建目录 %s=%s 失败: %v", k, v, err)
			continue
		}
		if err := os.Setenv(k, v); err != nil {
			log.Printf("[tailnet] 设置 %s 失败: %v", k, err)
		}
	}
	log.Printf("[tailnet] 环境目录已就绪: HOME=%s TMPDIR=%s", home, dirs["TMPDIR"])
}
