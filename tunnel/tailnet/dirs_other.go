//go:build !android

package tailnet

// prepareAppDirs 在非 Android 平台上是空操作（selfcheck 在 Windows/Linux 跑）。
func prepareAppDirs(stateDir string) {}
