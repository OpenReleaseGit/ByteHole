package main

import (
	"encoding/json"
	"strings"
	"sync/atomic"
	"syscall"
	"unsafe"

	web "github.com/jchv/go-webview2"
	"golang.org/x/sys/windows"
	"golang.org/x/sys/windows/registry"
)

// The window's life in Windows: the tray icon, closing to the tray, and the registry entries that make ByteHole the
// torrent app and start it at sign-in. Everything is per user, so nothing here needs administrator rights.

const (
	classesKey  = `Software\Classes\`
	torrentType = "ByteHole.Torrent"
	magnetType  = "ByteHole.Magnet"
	runKey      = `Software\Microsoft\Windows\CurrentVersion\Run`
	userChoice  = `Software\Microsoft\Windows\CurrentVersion\Explorer\FileExts\.torrent\UserChoice`

	wmClose, wmCommand, wmLButtonUp, wmLButtonDblClk, wmRButtonUp = 0x0010, 0x0111, 0x0202, 0x0203, 0x0205
	wmTray                                                        = 0x8000 + 7 // WM_APP + 7
	swHide, swShow, swRestore                                     = 0, 5, 9
	menuOpen, menuQuit                                            = 1, 2
	wmNCLButtonDown, wmGetMinMaxInfo, htCaption                   = 0x00A1, 0x0024, 2
	miniSize                                                      = 230 // at 100% display scale
)

var (
	shell32            = windows.NewLazySystemDLL("shell32.dll")
	dwmapi             = windows.NewLazySystemDLL("dwmapi.dll")
	setWindowLongPtr   = user32.NewProc("SetWindowLongPtrW")
	callWindowProc     = user32.NewProc("CallWindowProcW")
	showWindowProc     = user32.NewProc("ShowWindow")
	isIconic           = user32.NewProc("IsIconic")
	setForeground      = user32.NewProc("SetForegroundWindow")
	allowSetForeground = user32.NewProc("AllowSetForegroundWindow")
	findWindow         = user32.NewProc("FindWindowW")
	postMessage        = user32.NewProc("PostMessageW")
	registerMessage    = user32.NewProc("RegisterWindowMessageW")
	loadImage          = user32.NewProc("LoadImageW")
	getSystemMetrics   = user32.NewProc("GetSystemMetrics")
	createPopupMenu    = user32.NewProc("CreatePopupMenu")
	appendMenu         = user32.NewProc("AppendMenuW")
	trackPopupMenu     = user32.NewProc("TrackPopupMenu")
	destroyMenu        = user32.NewProc("DestroyMenu")
	setWindowPos       = user32.NewProc("SetWindowPos")
	getWindowPlacement = user32.NewProc("GetWindowPlacement")
	setWindowPlacement = user32.NewProc("SetWindowPlacement")
	systemParameters   = user32.NewProc("SystemParametersInfoW")
	getDpiForWindow    = user32.NewProc("GetDpiForWindow")
	releaseCapture     = user32.NewProc("ReleaseCapture")
	getCursorPos       = user32.NewProc("GetCursorPos")
	shellNotifyIcon    = shell32.NewProc("Shell_NotifyIconW")
	shChangeNotify     = shell32.NewProc("SHChangeNotify")
	shellExecute       = shell32.NewProc("ShellExecuteW")
	dwmSetWindowAttr   = dwmapi.NewProc("DwmSetWindowAttribute")
	getModuleHandle    = windows.NewLazySystemDLL("kernel32.dll").NewProc("GetModuleHandleW")
	showMessage        = registered("ByteHole.Show")
	taskbarCreated     = registered("TaskbarCreated")
	activeShell        *shell // the window procedure is a plain function, so it finds the shell here
)

func registered(name string) uint32 {
	text, _ := syscall.UTF16PtrFromString(name)
	id, _, _ := registerMessage.Call(uintptr(unsafe.Pointer(text)))
	return uint32(id)
}

// utf16 must be converted to uintptr inside the call that uses it, so the text stays alive until the call returns.
func utf16(text string) unsafe.Pointer {
	p, _ := syscall.UTF16PtrFromString(text)
	return unsafe.Pointer(p)
}

// NOTIFYICONDATAW
type notifyIconData struct {
	size            uint32
	window          uintptr
	id, flags       uint32
	callbackMessage uint32
	icon            uintptr
	tip             [128]uint16
	state, mask     uint32
	info            [256]uint16
	version         uint32
	infoTitle       [64]uint16
	infoFlags       uint32
	guid            windows.GUID
	balloonIcon     uintptr
}

type shell struct {
	view        web.WebView
	window      uintptr
	exe         string
	oldProc     uintptr
	closeToTray atomic.Bool
	hidden      atomic.Bool
	quitting    bool
	tray        notifyIconData
	mini        bool
	fullStyle   uintptr
	fullPlace   windowPlacement
}

// WINDOWPLACEMENT
type windowPlacement struct {
	length, flags, show  uint32
	minimised, maximised struct{ x, y int32 }
	normal               struct{ left, top, right, bottom int32 }
}

func newShell(view web.WebView, exe string) *shell {
	s := &shell{view: view, window: uintptr(view.Window()), exe: exe}
	s.closeToTray.Store(true)
	return s
}

// install adds the tray icon and takes over the window's close button.
func (s *shell) install(startHidden bool) {
	activeShell = s
	dark, caption := uint32(1), uint32(0x00060403) // BGR
	dwmSetWindowAttr.Call(s.window, 20, uintptr(unsafe.Pointer(&dark)), 4)
	dwmSetWindowAttr.Call(s.window, 35, uintptr(unsafe.Pointer(&caption)), 4)

	instance, _, _ := getModuleHandle.Call(0)
	small, _, _ := getSystemMetrics.Call(49) // SM_CXSMICON
	icon, _, _ := loadImage.Call(instance, appIcon, 1, small, small, 0)
	s.tray = notifyIconData{window: s.window, id: 1, flags: 0x1 | 0x2 | 0x4, callbackMessage: wmTray, icon: icon}
	s.tray.size = uint32(unsafe.Sizeof(s.tray))
	copy(s.tray.tip[:], syscall.StringToUTF16(appName))
	shellNotifyIcon.Call(0, uintptr(unsafe.Pointer(&s.tray))) // NIM_ADD

	const windowProc = ^uintptr(3) // GWLP_WNDPROC, -4
	s.oldProc, _, _ = setWindowLongPtr.Call(s.window, windowProc, windows.NewCallback(shellProc))
	if startHidden {
		s.hide()
	}
}

func (s *shell) remove() {
	shellNotifyIcon.Call(2, uintptr(unsafe.Pointer(&s.tray))) // NIM_DELETE
}

func shellProc(window, message, wparam, lparam uintptr) uintptr {
	s := activeShell
	switch uint32(message) {
	case wmClose:
		if s.closeToTray.Load() && !s.quitting {
			s.hide()
			return 0
		}
		s.remove()
	case wmTray:
		switch uint32(lparam) {
		case wmLButtonUp, wmLButtonDblClk:
			s.show()
		case wmRButtonUp:
			s.menu()
		}
		return 0
	case showMessage:
		s.show()
		return 0
	case wmGetMinMaxInfo:
		if s.mini { // the usual smallest size does not apply to the small window
			return 0
		}
	case taskbarCreated: // Explorer restarted and forgot every tray icon
		shellNotifyIcon.Call(0, uintptr(unsafe.Pointer(&s.tray)))
	}
	result, _, _ := callWindowProc.Call(s.oldProc, window, message, wparam, lparam)
	return result
}

// hide leaves the downloads running and stops the drawing, which nobody can see.
func (s *shell) hide() {
	s.hidden.Store(true)
	showWindowProc.Call(s.window, swHide)
	s.view.Eval("window.bytehole && bytehole.scene.pause(true)")
}

func (s *shell) show() {
	s.hidden.Store(false)
	s.view.Eval("window.bytehole && bytehole.scene.pause(false)")
	if minimised, _, _ := isIconic.Call(s.window); minimised != 0 {
		showWindowProc.Call(s.window, swRestore)
	} else {
		showWindowProc.Call(s.window, swShow)
	}
	setForeground.Call(s.window)
}

// setMini swaps between the normal window and a small one without a frame that floats in the corner above other windows.
func (s *shell) setMini(on bool) {
	const style = ^uintptr(15)                                              // GWL_STYLE, -16
	const frameChanged, showWindow uintptr = 0x0020, 0x0040                 // SWP_
	const topMost, notTopMost = ^uintptr(0), ^uintptr(1)                    // HWND_TOPMOST -1, HWND_NOTOPMOST -2
	const popup, visible, clipChildren = 0x80000000, 0x10000000, 0x02000000 // WS_
	if on == s.mini {
		return
	}
	s.mini = on
	if !on {
		setWindowLongPtr.Call(s.window, style, s.fullStyle)
		setWindowPos.Call(s.window, notTopMost, 0, 0, 0, 0, 0x0001|0x0002|frameChanged) // SWP_NOSIZE | SWP_NOMOVE
		setWindowPlacement.Call(s.window, uintptr(unsafe.Pointer(&s.fullPlace)))
		return
	}
	s.fullPlace.length = uint32(unsafe.Sizeof(s.fullPlace))
	getWindowPlacement.Call(s.window, uintptr(unsafe.Pointer(&s.fullPlace)))
	s.fullStyle, _, _ = setWindowLongPtr.Call(s.window, style, popup|visible|clipChildren)
	var work struct{ left, top, right, bottom int32 }
	systemParameters.Call(0x0030, 0, uintptr(unsafe.Pointer(&work)), 0) // SPI_GETWORKAREA
	dpi, _, _ := getDpiForWindow.Call(s.window)
	size := int32(miniSize * max(dpi, 96) / 96)
	setWindowPos.Call(s.window, topMost, uintptr(work.right-size-16), uintptr(work.bottom-size-16), uintptr(size), uintptr(size), frameChanged|showWindow)
	round := uint32(2) // DWMWCP_ROUND, on Windows 11
	dwmSetWindowAttr.Call(s.window, 33, uintptr(unsafe.Pointer(&round)), 4)
}

// notify shows a Windows notification from the tray icon.
func (s *shell) notify(message string) {
	note := s.tray
	note.flags |= 0x10   // NIF_INFO
	note.infoFlags = 0x4 // NIIF_USER: the app's own icon
	note.info, note.infoTitle = [256]uint16{}, [64]uint16{}
	copy(note.info[:255], syscall.StringToUTF16(message))
	copy(note.infoTitle[:], syscall.StringToUTF16(appName))
	shellNotifyIcon.Call(1, uintptr(unsafe.Pointer(&note))) // NIM_MODIFY
}

func (s *shell) menu() {
	menu, _, _ := createPopupMenu.Call()
	appendMenu.Call(menu, 0, menuOpen, uintptr(utf16("Open ByteHole")))
	appendMenu.Call(menu, 0x800, 0, 0) // separator
	appendMenu.Call(menu, 0, menuQuit, uintptr(utf16("Quit ByteHole and stop downloads")))
	var at struct{ x, y int32 }
	getCursorPos.Call(uintptr(unsafe.Pointer(&at)))
	setForeground.Call(s.window)                                                                           // without this the menu stays open when the user clicks elsewhere
	picked, _, _ := trackPopupMenu.Call(menu, 0x0100|0x0020, uintptr(at.x), uintptr(at.y), 0, s.window, 0) // TPM_RETURNCMD | TPM_BOTTOMALIGN
	destroyMenu.Call(menu)
	switch picked {
	case menuOpen:
		s.show()
	case menuQuit:
		s.quit()
	}
}

func (s *shell) quit() {
	s.quitting = true
	postMessage.Call(s.window, wmClose, 0, 0)
}

// command answers the page's bhShell(...) calls with the state of the Windows settings, as JSON.
func (s *shell) command(what string) string {
	switch {
	case what == "default":
		register(s.exe)
		if !isDefault() {
			// Windows only lets the user change an existing choice, so open the page where they do it.
			shellExecute.Call(0, uintptr(utf16("open")), uintptr(utf16("ms-settings:defaultapps?registeredAppUser="+appName)), 0, 0, 1)
		}
	case what == "startup-on":
		setValue(runKey, appName, `"`+s.exe+`" --tray`)
	case what == "startup-off":
		if key, err := registry.OpenKey(registry.CURRENT_USER, runKey, registry.SET_VALUE); err == nil {
			key.DeleteValue(appName)
			key.Close()
		}
	case what == "tray-on" || what == "tray-off":
		s.closeToTray.Store(what == "tray-on")
	case what == "mini-on" || what == "mini-off":
		s.view.Dispatch(func() { s.setMini(what == "mini-on") })
	case what == "drag": // the small window has no title bar, so the page asks for it to be moved
		s.view.Dispatch(func() {
			releaseCapture.Call()
			postMessage.Call(s.window, wmNCLButtonDown, htCaption, 0)
		})
	case strings.HasPrefix(what, "notify:"):
		s.view.Dispatch(func() { s.notify(strings.TrimPrefix(what, "notify:")) })
	case what == "quit":
		s.view.Dispatch(s.quit)
	case strings.HasPrefix(what, "tip:"):
		s.view.Dispatch(func() {
			s.tray.tip = [128]uint16{}
			copy(s.tray.tip[:127], syscall.StringToUTF16(strings.TrimPrefix(what, "tip:")))
			shellNotifyIcon.Call(1, uintptr(unsafe.Pointer(&s.tray))) // NIM_MODIFY
		})
	}
	status, _ := json.Marshal(map[string]bool{"default": isDefault(), "startup": getValue(runKey, appName) != "", "hidden": s.hidden.Load()})
	return string(status)
}

// showRunningWindow asks the copy of ByteHole that is already running to come forward.
func showRunningWindow() {
	if window, _, _ := findWindow.Call(uintptr(utf16(windowClass)), uintptr(utf16(appName))); window != 0 {
		allowSetForeground.Call(^uintptr(0)) // ASFW_ANY: this launch has the user's attention and may pass it on
		postMessage.Call(window, uintptr(showMessage), 0, 0)
	}
}

func openURL(url string) {
	shellExecute.Call(0, uintptr(utf16("open")), uintptr(utf16(url)), 0, 0, 1)
}

// ---- Registry ----

func setValue(path, name, value string) {
	key, _, err := registry.CreateKey(registry.CURRENT_USER, path, registry.SET_VALUE)
	if err != nil {
		return
	}
	defer key.Close()
	key.SetStringValue(name, value)
}

func getValue(path, name string) string {
	key, err := registry.OpenKey(registry.CURRENT_USER, path, registry.QUERY_VALUE)
	if err != nil {
		return ""
	}
	defer key.Close()
	value, _, _ := key.GetStringValue(name)
	return value
}

// register tells Windows that ByteHole opens .torrent files and magnet links, and gives torrent files their icon.
func register(exe string) {
	open := `"` + exe + `" "%1"`
	icon := `"` + exe + `",-2` // the file icon, by resource number
	for _, kind := range []struct{ id, label string }{{torrentType, "Torrent file"}, {magnetType, "URL:Magnet link"}} {
		setValue(classesKey+kind.id, "", kind.label)
		setValue(classesKey+kind.id+`\DefaultIcon`, "", icon)
		setValue(classesKey+kind.id+`\shell\open\command`, "", open)
	}
	setValue(classesKey+magnetType, "URL Protocol", "")
	setValue(classesKey+`.torrent`, "", torrentType)
	setValue(classesKey+`.torrent\OpenWithProgids`, torrentType, "")
	setValue(classesKey+`magnet`, "", "URL:Magnet link")
	setValue(classesKey+`magnet`, "URL Protocol", "")
	setValue(classesKey+`magnet\shell\open\command`, "", open)

	capabilities := `Software\` + appName + `\Capabilities`
	setValue(capabilities, "ApplicationName", appName)
	setValue(capabilities, "ApplicationDescription", "Torrent downloader built for speed")
	setValue(capabilities+`\FileAssociations`, ".torrent", torrentType)
	setValue(capabilities+`\URLAssociations`, "magnet", magnetType)
	setValue(`Software\RegisteredApplications`, appName, capabilities)
	shChangeNotify.Call(0x08000000, 0, 0, 0) // SHCNE_ASSOCCHANGED: refresh icons now
}

// isDefault reports whether double-clicking a torrent file opens ByteHole.
func isDefault() bool {
	if chosen := getValue(userChoice, "ProgId"); chosen != "" {
		return chosen == torrentType
	}
	return getValue(classesKey+`.torrent`, "") == torrentType
}

// refreshRegistration repairs the entries after the portable exe has been moved to another folder.
func refreshRegistration(exe string) {
	if command := getValue(classesKey+torrentType+`\shell\open\command`, ""); command != "" && !strings.Contains(command, `"`+exe+`"`) {
		register(exe)
	}
	if command := getValue(runKey, appName); command != "" && !strings.Contains(command, `"`+exe+`"`) {
		setValue(runKey, appName, `"`+exe+`" --tray`)
	}
}
