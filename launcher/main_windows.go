// ByteHole launcher: starts the download service from the folders next to it and shows its interface in a native
// WebView2 window with a tray icon. The same program installs, updates and removes ByteHole; see setup_windows.go.
package main

import (
	"bufio"
	"encoding/base64"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"time"
	"unsafe"

	web "github.com/jchv/go-webview2"
	"golang.org/x/sys/windows"
)

const (
	appName     = "ByteHole"
	windowClass = "webview" // the class go-webview2 registers for its window
	appIcon     = 1         // icon resources in the exe
	fileIcon    = 2
)

var (
	user32     = windows.NewLazySystemDLL("user32.dll")
	messageBox = user32.NewProc("MessageBoxW")
)

func main() {
	if lockCommand(os.Args[1:]) || setup(os.Args[1:]) {
		return
	}
	if err := run(); err != nil {
		alert(appName+" could not start.\n\n"+err.Error(), 0x10)
		os.Exit(1)
	}
}

func alert(text string, flags uintptr) {
	title, _ := syscall.UTF16PtrFromString(appName)
	body, _ := syscall.UTF16PtrFromString(text)
	messageBox.Call(0, uintptr(unsafe.Pointer(body)), uintptr(unsafe.Pointer(title)), flags)
}

func run() error {
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	cache, err := os.UserCacheDir() // %LOCALAPPDATA%
	if err != nil {
		return err
	}
	base := filepath.Join(cache, appName)
	if !isDir(filepath.Join(filepath.Dir(exe), "runtime")) || !isDir(filepath.Join(filepath.Dir(exe), "app")) {
		return errors.New("Some of its files are missing. Run ByteHole-Setup.exe again to repair it.")
	}
	refreshRegistration(exe)

	startHidden := false
	var items []string
	for _, arg := range os.Args[1:] {
		if arg == "--tray" {
			startHidden = true
		} else {
			items = append(items, arg)
		}
	}

	bridge, _ := startSiteBridge(newWebViewBridge(filepath.Join(base, "SiteBrowser")))
	defer bridge.Close()

	output, quit, err := startService(filepath.Dir(exe), items, bridge)
	if err != nil {
		return err
	}
	defer quit()

	first := make(chan string, 1)
	go func() {
		lines := bufio.NewScanner(output)
		for lines.Scan() {
			// The service is more trusted than what it would open, so programs and web pages are opened from here.
			if place, found := strings.CutPrefix(lines.Text(), "BYTEHOLE_OPEN "); found {
				openURL(place)
			} else if encoded, found := strings.CutPrefix(lines.Text(), "BYTEHOLE_UPDATE "); found {
				launchInstaller(encoded, cache)
			} else if lines.Text() == "BYTEHOLE_QUIT" {
				quitWindow()
			} else if strings.HasPrefix(lines.Text(), "BYTEHOLE_") {
				select {
				case first <- lines.Text():
				default:
				}
			}
		}
		close(first)
	}()
	var line string
	select {
	case line = <-first:
	case <-time.After(90 * time.Second):
	}
	switch {
	case line == "BYTEHOLE_HANDED":
		// ByteHole is already running and has taken the torrents; bring its window forward.
		showRunningWindow()
		return nil
	case strings.HasPrefix(line, "BYTEHOLE_URL "):
		return showWindow(strings.TrimPrefix(line, "BYTEHOLE_URL "), filepath.Join(base, "WebView"), exe, startHidden)
	case strings.HasPrefix(line, "BYTEHOLE_GUARD "):
		return fmt.Errorf("its helper service said: %s", strings.TrimPrefix(line, "BYTEHOLE_GUARD "))
	case strings.HasPrefix(line, "BYTEHOLE_ERROR "):
		return errors.New(strings.TrimPrefix(line, "BYTEHOLE_ERROR "))
	default:
		return fmt.Errorf("the download service did not start. Details are in %s", filepath.Join(cache, dataName, "bytehole.log"))
	}
}

func showWindow(url, profile, exe string, startHidden bool) error {
	// Paint black from the first frame instead of a white flash (AARRGGBB).
	os.Setenv("WEBVIEW2_DEFAULT_BACKGROUND_COLOR", "FF000000")
	w := web.NewWithOptions(web.WebViewOptions{AutoFocus: true, DataPath: profile,
		WindowOptions: web.WindowOptions{Title: appName, Width: 1360, Height: 860, Center: true, IconId: appIcon}})
	if w == nil {
		// Windows 10 PCs that never got the WebView2 runtime can still use the interface in their browser.
		openURL(url)
		alert(appName+" is running in your web browser, because this PC lacks the Microsoft Edge WebView2 Runtime "+
			"(free from microsoft.com/edge/webview2).\n\nPress OK to quit ByteHole.", 0x40)
		return nil
	}
	defer w.Destroy()
	w.SetSize(940, 620, web.HintMin)
	shell := newShell(w, exe)
	shell.install(startHidden)
	defer shell.remove()
	w.Bind("bhShell", shell.command)
	w.Navigate(url)
	w.Run()
	return nil
}

// launchInstaller starts a downloaded ByteHole-Setup executable verified to live inside %LOCALAPPDATA%\ByteHoleData\update\.
func launchInstaller(encoded, cache string) {
	raw, err := base64.StdEncoding.DecodeString(strings.TrimSpace(encoded))
	if err != nil {
		return
	}
	path := filepath.Clean(string(raw))
	updateDir := filepath.Join(cache, dataName, "update")
	if !within(path, updateDir) || !strings.EqualFold(filepath.Ext(path), ".exe") || !isFile(path) {
		return
	}
	var args []string
	if installedAt() != "" {
		args = []string{"--quiet", "--reopen"}
	}
	cmd := exec.Command(path, args...)
	cmd.Dir = updateDir
	_ = cmd.Start()
}
