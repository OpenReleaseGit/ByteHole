package main

import (
	"embed"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"unsafe"

	web "github.com/jchv/go-webview2"
	"golang.org/x/sys/windows"
)

// The installer's window, which is also the uninstaller's: setup/setup.html, drawn like the app itself. Go does the
// work in install_windows.go and tells the page how far along it is.

//go:embed setup/setup.html
var setupPage string

// The app's own fonts, copied here by build.sh.
//
//go:embed setup/*.ttf
var setupFonts embed.FS

const setupWidth, setupHeight = 900, 560 // at 100% display scale

// setupState is what the page needs to know to draw its first screen.
type setupState struct {
	Mode    string `json:"mode"` // install, update, repair or remove
	Version string `json:"version"`
	Dir     string `json:"dir"`
}

// setup runs the installer or uninstaller when this start is for one of them, and reports whether it was.
func setup(args []string) bool {
	options := map[string]string{}
	for i, arg := range args {
		if name, found := strings.CutPrefix(arg, "--"); found {
			options[name] = ""
			if i+1 < len(args) && !strings.HasPrefix(args[i+1], "--") {
				options[name] = args[i+1]
			}
		}
	}
	has := func(name string) bool { _, found := options[name]; return found }
	if has("elevated") {
		elevated(options["elevated"], options)
		return true
	}
	removing := has("uninstall") || has("uninstall-from")
	if len(payload) == 0 && !removing {
		return false
	}
	if err := runSetup(options["dir"], options["uninstall-from"], removing, has("quiet"), has("reopen")); err != nil {
		if !has("quiet") || has("reopen") {
			alert(sentence(err), 0x30)
		}
		os.Exit(1)
	}
	return true
}

func runSetup(dir, from string, removing, quiet, reopen bool) error {
	p, err := findPlaces()
	if err != nil {
		return err
	}
	if removing && from == "" {
		return uninstallFromCopy(quiet)
	}
	name, _ := syscall.UTF16PtrFromString("ByteHole.Setup")
	if _, err := windows.CreateMutex(nil, false, name); err != nil {
		return errors.New("ByteHole Setup is already open.")
	}
	state := setupState{Mode: "install", Version: version, Dir: p.defaultDir()}
	if removing {
		state.Mode, state.Dir = "remove", from
	} else {
		if at := installedAt(); at != "" {
			state.Mode, state.Dir = "update", at
			if getValue(uninstallKey, "DisplayVersion") == version {
				state.Mode = "repair"
			}
			if strings.EqualFold(at, p.oldDir()) {
				state.Dir = p.defaultDir()
			}
		}
		if dir != "" {
			state.Dir = dir
		}
	}
	if quiet {
		if err := p.setupQuietly(state); err != nil {
			return err
		}
		if reopen && state.Mode != "remove" {
			return openInstalled()
		}
		return nil
	}
	if !p.setupWindow(state) {
		return p.setupPlainly(state)
	}
	return nil
}

// uninstallFromCopy hands over to a copy of this program in the temporary folder, because a running program can't
// delete itself.
func uninstallFromCopy(quiet bool) error {
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	temp, err := os.MkdirTemp("", "ByteHole-remove-")
	if err != nil {
		return err
	}
	copied := filepath.Join(temp, "ByteHole-Uninstall.exe")
	if err := copyFile(exe, copied); err != nil {
		return err
	}
	args := []string{"--uninstall-from", filepath.Dir(exe)}
	if quiet {
		args = append(args, "--quiet")
	}
	command := exec.Command(copied, args...)
	command.Dir = temp // a program's working folder can't be deleted either
	return command.Start()
}

func (p places) setupQuietly(state setupState) error {
	silent := func(string, float64) {}
	if state.Mode == "remove" {
		return p.uninstall(state.Dir, removeOptions{}, silent)
	}
	return p.install(installOptions{Dir: state.Dir, Desktop: state.Mode == "install" || isFile(p.shortcuts()[1]), portables: p.findPortables}, silent)
}

// setupPlainly asks with ordinary message boxes, for Windows 10 PCs without the WebView2 runtime.
func (p places) setupPlainly(state setupState) error {
	if state.Mode == "remove" {
		if !ask("Remove ByteHole from this PC?\n\nYour downloaded files stay where they are.") {
			return nil
		}
		err := p.setupQuietly(state)
		if left := (leftInPlace)(nil); errors.As(err, &left) {
			if !ask(err.Error() + "\n\nRemove ByteHole anyway and leave that as it is?") {
				return nil
			}
			err = p.uninstall(state.Dir, removeOptions{Leave: true}, func(string, float64) {})
		}
		if err == nil {
			alert("ByteHole has been removed.", 0x40)
		}
		return err
	}
	if !ask("Install ByteHole " + state.Version + " in this folder?\n\n" + state.Dir) {
		return nil
	}
	if err := p.setupQuietly(state); err != nil {
		return err
	}
	if ask("ByteHole is installed. Open it now?") {
		return openInstalled()
	}
	return nil
}

func ask(question string) bool {
	title, _ := syscall.UTF16PtrFromString(appName + " Setup")
	answer, _, _ := messageBox.Call(0, uintptr(utf16(question)), uintptr(unsafe.Pointer(title)), 0x04|0x20)
	return answer == 6 // IDYES
}

func openInstalled() error {
	dir := installedAt()
	if dir == "" {
		return errors.New("ByteHole could not be found.")
	}
	command := exec.Command(filepath.Join(dir, exeName))
	command.Dir = dir
	return command.Start()
}

var (
	setupBusy    atomic.Bool
	setupOldProc uintptr
)

// setupWindow shows the installer and returns when it is closed. It reports false when this PC has no WebView2.
func (p places) setupWindow(state setupState) bool {
	profile, err := os.MkdirTemp("", "ByteHole-setup-")
	if err != nil {
		return false
	}
	defer retry(func() error { return os.RemoveAll(profile) }) // once the browser has let go of it
	os.Setenv("WEBVIEW2_DEFAULT_BACKGROUND_COLOR", "FF08070F")
	w := web.NewWithOptions(web.WebViewOptions{AutoFocus: true, DataPath: profile,
		WindowOptions: web.WindowOptions{Title: appName + " Setup", Width: setupWidth, Height: setupHeight, Center: true, IconId: appIcon}})
	if w == nil {
		return false
	}
	window := uintptr(w.Window())
	darken(window)
	dpi, _, _ := getDpiForWindow.Call(window)
	scale := max(int(dpi), 96)
	w.SetSize(setupWidth*scale/96, setupHeight*scale/96, web.HintFixed)
	centre(window)
	// Closing the window halfway would leave half a program behind.
	setupOldProc, _, _ = setWindowLongPtr.Call(window, ^uintptr(3), windows.NewCallback(func(window, message, wparam, lparam uintptr) uintptr {
		if message == wmClose && setupBusy.Load() {
			return 0
		}
		result, _, _ := callWindowProc.Call(setupOldProc, window, message, wparam, lparam)
		return result
	}))

	tell := func(function string, values ...any) {
		var args []string
		for _, value := range values {
			text, _ := json.Marshal(value)
			args = append(args, string(text))
		}
		w.Dispatch(func() { w.Eval("setup." + function + "(" + strings.Join(args, ",") + ")") })
	}
	// work runs a job beside the window and tells the page how it ended.
	work := func(job func(report) error) {
		if !setupBusy.CompareAndSwap(false, true) {
			return
		}
		go func() {
			err := job(func(what string, progress float64) { tell("progress", what, progress) })
			setupBusy.Store(false)
			if err != nil {
				var left leftInPlace
				tell("failed", sentence(err), errors.As(err, &left))
			} else {
				tell("done")
			}
		}()
	}
	// Looking for older copies takes a few seconds, so it starts now and is usually done when the user presses Install.
	portables := sync.OnceValue(p.findPortables)
	if state.Mode != "remove" {
		go portables()
	}
	w.Bind("bhSetup", func(what, detail string) string {
		switch what {
		case "state":
			text, _ := json.Marshal(state)
			return string(text)
		case "browse": // off the window's thread, because a sleeping drive takes seconds to answer
			go func() { tell("listing", browse(detail)) }()
		case "choose":
			go func() {
				if dir, err := checkDir(detail); err != nil {
					tell("folder", "", sentence(err))
				} else {
					tell("folder", dir, "")
				}
			}()
		case "install":
			var options installOptions
			if json.Unmarshal([]byte(detail), &options) == nil {
				options.portables = portables
				work(func(say report) error { return p.install(options, say) })
			}
		case "remove":
			var options removeOptions
			if json.Unmarshal([]byte(detail), &options) == nil {
				work(func(say report) error { return p.uninstall(state.Dir, options, say) })
			}
		case "open":
			if err := openInstalled(); err != nil {
				tell("failed", sentence(err), false)
				return ""
			}
			postMessage.Call(window, wmClose, 0, 0)
		case "close":
			postMessage.Call(window, wmClose, 0, 0)
		}
		return ""
	})
	w.SetHtml(setupHTML())
	w.Run()
	return true
}

// setupHTML is the page with its fonts inside it, since it has no server to fetch them from.
func setupHTML() string {
	return regexp.MustCompile(`url\(([\w-]+\.ttf)\)`).ReplaceAllStringFunc(setupPage, func(use string) string {
		data, _ := setupFonts.ReadFile("setup/" + use[4:len(use)-1])
		return "url(data:font/ttf;base64," + base64.StdEncoding.EncodeToString(data) + ")"
	})
}

func centre(window uintptr) {
	var at rect
	getWindowRect.Call(window, uintptr(unsafe.Pointer(&at)))
	_, work := screenOf(window)
	x, y := work.left+(work.right-work.left-at.right+at.left)/2, work.top+(work.bottom-work.top-at.bottom+at.top)/2
	setWindowPos.Call(window, 0, uintptr(x), uintptr(max(y, work.top)), 0, 0, swpNoSize|0x4) // SWP_NOZORDER
}

// sentence makes an error presentable: a capital at the start and a full stop at the end.
func sentence(err error) string {
	text := strings.TrimSpace(strings.ReplaceAll(err.Error(), "\n", " "))
	if text == "" {
		return fmt.Sprintf("Something went wrong (%T).", err)
	}
	text = strings.ToUpper(text[:1]) + text[1:]
	if !strings.HasSuffix(text, ".") {
		text += "."
	}
	return text
}
