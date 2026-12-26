package main

import (
	"math"
	"syscall"
	"time"
	"unsafe"
)

// The window's other shapes: a small square that floats in a corner, a bar docked to the top of the screen, and that
// bar tucked away to a tab. All are the one window without its frame; the page draws itself to fit.

const (
	shapeFull, shapeMini, shapeDock, shapeTuck = "full", "mini", "dock", "tuck"

	swpNoSize, swpNoMove, swpNoActivate, swpFrameChanged, swpShowWindow uintptr = 0x1, 0x2, 0x10, 0x20, 0x40

	topMost, notTopMost = ^uintptr(0), ^uintptr(1) // HWND_TOPMOST -1, HWND_NOTOPMOST -2
	gwlStyle            = ^uintptr(15)             // -16
	// WS_POPUP, WS_VISIBLE, WS_CLIPCHILDREN, and WS_SYSMENU with WS_MINIMIZEBOX so the taskbar button still answers
	bareStyle = 0x80000000 | 0x10000000 | 0x02000000 | 0x00080000 | 0x00020000

	scMinimize, scMaximize, scRestore = 0xF020, 0xF030, 0xF120

	closeIn, flyUp, frame = 420 * time.Millisecond, 260 * time.Millisecond, 12 * time.Millisecond
	holeSize              = 190 // radius of what is left when the window has closed in, at 100% display scale
	arrivalSize           = 34  // and when it reaches the top
)

// Width, height and corner radius at 100% display scale.
var shapeSizes = map[string][3]int32{shapeMini: {230, 230, 16}, shapeDock: {600, 72, 22}, shapeTuck: {84, 44, 18}}

var (
	gdi32               = syscall.NewLazyDLL("gdi32.dll")
	createRoundRectRgn  = gdi32.NewProc("CreateRoundRectRgn")
	createEllipticRgn   = gdi32.NewProc("CreateEllipticRgn")
	setWindowRgn        = user32.NewProc("SetWindowRgn")
	getWindowRect       = user32.NewProc("GetWindowRect")
	clientToScreen      = user32.NewProc("ClientToScreen")
	monitorFromWindow   = user32.NewProc("MonitorFromWindow")
	getMonitorInfo      = user32.NewProc("GetMonitorInfoW")
	getForegroundWindow = user32.NewProc("GetForegroundWindow")
	getWindow           = user32.NewProc("GetWindow")
	isWindowVisible     = user32.NewProc("IsWindowVisible")
	getWindowTextLength = user32.NewProc("GetWindowTextLengthW")
	getClassName        = user32.NewProc("GetClassNameW")
	dwmGetWindowAttr    = dwmapi.NewProc("DwmGetWindowAttribute")
)

type rect struct{ left, top, right, bottom int32 }

// screenOf returns the whole of the screen a window is on, and the part the taskbar leaves free.
func screenOf(window uintptr) (all, work rect) {
	info := struct {
		size      uint32
		all, work rect
		flags     uint32
	}{}
	info.size = uint32(unsafe.Sizeof(info))
	monitor, _, _ := monitorFromWindow.Call(window, 2) // MONITOR_DEFAULTTONEAREST
	getMonitorInfo.Call(monitor, uintptr(unsafe.Pointer(&info)))
	return info.all, info.work
}

func (s *shell) scaled(size int32) int32 {
	dpi, _, _ := getDpiForWindow.Call(s.window)
	return size * int32(max(dpi, 96)) / 96
}

// sysCommand handles minimising and restoring. It reports whether there is nothing left for Windows to do.
func (s *shell) sysCommand(command uintptr) bool {
	switch {
	case s.flying:
		return true
	case s.shape == shapeDock || s.shape == shapeTuck: // a click on the taskbar button
		if command == scMinimize || command == scRestore || command == scMaximize {
			s.take(shapeFull)
			return true
		}
	case command == scMinimize && s.shape == shapeFull && s.autoDock.Load():
		s.view.Eval("bytehole.dock()") // the page answers with where its black hole is
		return true
	}
	return false
}

// take gives the window another shape and tells the page to draw itself for it.
func (s *shell) take(shape string) {
	size, small := shapeSizes[shape]
	if shape == s.shape || !small && shape != shapeFull {
		return
	}
	if s.shape == shapeFull {
		s.fullPlace.length = uint32(unsafe.Sizeof(s.fullPlace))
		getWindowPlacement.Call(s.window, uintptr(unsafe.Pointer(&s.fullPlace)))
		s.fullStyle, _, _ = setWindowLongPtr.Call(s.window, gwlStyle, bareStyle)
	}
	s.shape, s.covered = shape, false
	if !small {
		setWindowLongPtr.Call(s.window, gwlStyle, s.fullStyle&^0x01000000) // without WS_MAXIMIZE, so the placement below maximises it properly
		setWindowRgn.Call(s.window, 0, 1)
		setWindowPos.Call(s.window, notTopMost, 0, 0, 0, 0, swpNoSize|swpNoMove|swpFrameChanged)
		setWindowPlacement.Call(s.window, uintptr(unsafe.Pointer(&s.fullPlace)))
		if s.fullPlace.show == swMaximise {
			showWindowProc.Call(s.window, swMaximise)
		}
	} else {
		_, work := screenOf(s.window)
		width, height, corner := s.scaled(size[0]), s.scaled(size[1]), s.scaled(size[2])
		x, y, above := work.left+(work.right-work.left-width)/2, work.top, corner // flush with the top, so only the lower corners are round
		if shape == shapeMini {
			x, y, above = work.right-width-s.scaled(16), work.bottom-height-s.scaled(16), 0
		}
		region, _, _ := createRoundRectRgn.Call(0, uintptr(-above), uintptr(width+1), uintptr(height+1), uintptr(corner*2), uintptr(corner*2))
		setWindowRgn.Call(s.window, region, 1) // the window owns the region from here
		setWindowPos.Call(s.window, topMost, uintptr(x), uintptr(y), uintptr(width), uintptr(height), swpFrameChanged|swpShowWindow|swpNoActivate)
	}
	s.view.Eval("bytehole.shape('" + shape + "')")
	if shape == shapeDock && !s.watching {
		s.watching = true
		go s.watchFullScreen()
	}
}

// fly closes the window in around the black hole at this point of the page, then sends what is left to the top of the
// screen, where it opens into the dock.
func (s *shell) fly(x, y int32) {
	if s.flying || s.shape != shapeFull {
		return
	}
	s.flying = true
	s.fullPlace.length = uint32(unsafe.Sizeof(s.fullPlace))
	getWindowPlacement.Call(s.window, uintptr(unsafe.Pointer(&s.fullPlace)))
	before := s.fullPlace
	var window rect
	getWindowRect.Call(s.window, uintptr(unsafe.Pointer(&window)))
	corner := struct{ x, y int32 }{}
	clientToScreen.Call(s.window, uintptr(unsafe.Pointer(&corner)))
	x, y = x+corner.x-window.left, y+corner.y-window.top
	_, work := screenOf(s.window)
	width, height := float64(window.right-window.left), float64(window.bottom-window.top)
	start := math.Hypot(math.Max(float64(x), width-float64(x)), math.Max(float64(y), height-float64(y)))
	hole, arrival := float64(s.scaled(holeSize)), float64(s.scaled(arrivalSize))
	toX, toY := float64((work.left+work.right)/2-x-window.left), float64(work.top-y-window.top)+arrival

	draw := func(radius, moved float64) {
		r := int32(radius)
		region, _, _ := createEllipticRgn.Call(uintptr(x-r), uintptr(y-r), uintptr(x+r), uintptr(y+r))
		setWindowRgn.Call(s.window, region, 1)
		if moved > 0 {
			setWindowPos.Call(s.window, topMost, uintptr(window.left+int32(toX*moved)), uintptr(window.top+int32(toY*moved)), 0, 0, swpNoSize|swpNoActivate)
		}
	}
	go func() {
		ease := func(t float64) float64 { return t * t * (3 - 2*t) }
		for began := time.Now(); ; time.Sleep(frame) {
			done := make(chan struct{})
			now := time.Since(began)
			if now >= closeIn+flyUp {
				break
			}
			s.view.Dispatch(func() {
				defer close(done)
				if now < closeIn {
					draw(start+(hole-start)*ease(float64(now)/float64(closeIn)), 0)
				} else {
					t := ease(float64(now-closeIn) / float64(flyUp))
					draw(hole+(arrival-hole)*t, t)
				}
			})
			select { // never get ahead of the window
			case <-done:
			case <-time.After(time.Second):
			}
		}
		s.view.Dispatch(func() {
			s.flying = false
			s.take(shapeDock)
			s.fullPlace = before // where it was before the flight, not where the flight ended
			s.focusNext()
		})
	}()
}

// focusNext hands the keyboard to the window behind, as minimising would.
func (s *shell) focusNext() {
	for window := s.window; ; {
		window, _, _ = getWindow.Call(window, 2) // GW_HWNDNEXT
		if window == 0 {
			return
		}
		visible, _, _ := isWindowVisible.Call(window)
		minimised, _, _ := isIconic.Call(window)
		title, _, _ := getWindowTextLength.Call(window)
		var cloaked uint32 // store apps that are running but not shown
		dwmGetWindowAttr.Call(window, 14, uintptr(unsafe.Pointer(&cloaked)), 4)
		if visible != 0 && minimised == 0 && title != 0 && cloaked == 0 {
			setForeground.Call(window)
			return
		}
	}
}

// watchFullScreen keeps the dock behind games and videos that fill its screen.
func (s *shell) watchFullScreen() {
	for docked := true; docked; {
		time.Sleep(1200 * time.Millisecond)
		answer := make(chan bool, 1)
		s.view.Dispatch(func() {
			if s.shape != shapeDock && s.shape != shapeTuck {
				s.watching = false
				answer <- false
				return
			}
			if covered := s.fullScreenAbove(); covered != s.covered {
				s.covered = covered
				order := topMost
				if covered {
					order = 1 // HWND_BOTTOM
				}
				setWindowPos.Call(s.window, order, 0, 0, 0, 0, swpNoSize|swpNoMove|swpNoActivate)
			}
			answer <- true
		})
		select {
		case docked = <-answer:
		case <-time.After(time.Minute): // the window is gone
			return
		}
	}
}

func (s *shell) fullScreenAbove() bool {
	front, _, _ := getForegroundWindow.Call()
	if front == 0 || front == s.window {
		return false
	}
	var name [64]uint16
	getClassName.Call(front, uintptr(unsafe.Pointer(&name)), 64)
	if class := syscall.UTF16ToString(name[:]); class == "Progman" || class == "WorkerW" { // the desktop itself
		return false
	}
	var at rect
	getWindowRect.Call(front, uintptr(unsafe.Pointer(&at)))
	screen, _ := screenOf(s.window)
	return at.left <= screen.left && at.top <= screen.top && at.right >= screen.right && at.bottom >= screen.bottom
}
