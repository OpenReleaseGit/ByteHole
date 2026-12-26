// ByteHole launcher: one exe that carries the Java runtime and the app. It unpacks both to %LOCALAPPDATA%\ByteHole on
// first use, starts the download service, and shows its interface in a native WebView2 window with a tray icon.
package main

import (
	"bufio"
	_ "embed"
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

// The runtime is kept apart from the app so an update leaves javaw.exe, and the firewall rule that names it, in place.
//
//go:embed runtime.zip
var runtimeZip []byte

//go:embed app.zip
var appZip []byte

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
	runtime, err := unpack(base, "runtime", runtimeZip)
	if err != nil {
		return err
	}
	app, err := unpack(base, "app", appZip)
	if err != nil {
		return err
	}
	go os.RemoveAll(filepath.Join(cache, "GreedyTorrent")) // the unpacked files of the app's first name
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

	args := []string{
		"-Xms64m", "-Xmx512m", "-XX:+UseSerialGC",
		"--enable-native-access=ALL-UNNAMED",
		"--sun-misc-unsafe-memory-access=allow",
		"-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8",
		"-Dbytehole.home=" + filepath.Dir(exe),
		"-Dlibtorrent4j.jni.path=" + filepath.Join(app, "native", "libtorrent4j.dll"),
		"-cp", filepath.Join(app, "lib", "*"),
		"app.bytehole.Main",
	}
	service := exec.Command(filepath.Join(runtime, "bin", "javaw.exe"), append(args, items...)...)
	service.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
	// Options meant for other Java programs on this PC must not reach ours.
	for _, entry := range os.Environ() {
		name, _, _ := strings.Cut(entry, "=")
		switch strings.ToUpper(name) {
		case "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS", "CLASSPATH":
		default:
			service.Env = append(service.Env, entry)
		}
	}
	stdin, err := service.StdinPipe()
	if err != nil {
		return err
	}
	stdout, err := service.StdoutPipe()
	if err != nil {
		return err
	}
	if err := service.Start(); err != nil {
		return err
	}
	// Closing its input tells the service to save everything and leave.
	defer func() {
		stdin.Close()
		done := make(chan struct{})
		go func() { service.Wait(); close(done) }()
		select {
		case <-done:
		case <-time.After(15 * time.Second):
			service.Process.Kill()
		}
	}()

	first := make(chan string, 1)
	go func() {
		lines := bufio.NewScanner(stdout)
		for lines.Scan() {
			if strings.HasPrefix(lines.Text(), "BYTEHOLE_") {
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
	case strings.HasPrefix(line, "BYTEHOLE_ERROR "):
		return errors.New(strings.TrimPrefix(line, "BYTEHOLE_ERROR "))
	default:
		return fmt.Errorf("the download service did not start. Details are in ByteHoleData\\bytehole.log")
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
