package main

import (
	"runtime"
	"strings"
	"testing"
	"time"
	"unsafe"

	web "github.com/jchv/go-webview2"
	"golang.org/x/sys/windows"
)

// page stands in for the WebView: a real window, with the calls into the page written down instead of run.
type page struct {
	web.WebView
	window uintptr
	work   chan func()
	calls  []string
	shell  *shell
}

func (p *page) Window() unsafe.Pointer { return *(*unsafe.Pointer)(unsafe.Pointer(&p.window)) }
func (p *page) Dispatch(f func())      { p.work <- f }
func (p *page) Eval(js string) {
	p.calls = append(p.calls, js)
	if js == "bytehole.dock()" {
		go p.shell.command("dock:400,300")
	}
}

// run handles window messages and dispatched calls for a while, as the app's main loop does.
func (p *page) run(d time.Duration) {
	peek, dispatch := user32.NewProc("PeekMessageW"), user32.NewProc("DispatchMessageW")
	var message [64]byte
	for end := time.Now().Add(d); time.Now().Before(end); {
		for {
			if got, _, _ := peek.Call(uintptr(unsafe.Pointer(&message)), 0, 0, 0, 1); got == 0 {
				break
			}
			dispatch.Call(uintptr(unsafe.Pointer(&message)))
		}
		select {
		case f := <-p.work:
			f()
		case <-time.After(2 * time.Millisecond):
		}
	}
}

func (p *page) at() (r rect) {
	getWindowRect.Call(p.window, uintptr(unsafe.Pointer(&r)))
	return
}

func TestDock(t *testing.T) {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	create, send := user32.NewProc("CreateWindowExW"), user32.NewProc("SendMessageW")
	window, _, err := create.Call(0, uintptr(utf16("STATIC")), uintptr(utf16("Dock test")), 0x10CF0000, 120, 140, 900, 640, 0, 0, 0, 0)
	if window == 0 {
		t.Fatal(err)
	}
	p := &page{window: window, work: make(chan func(), 64)}
	s := newShell(p, `C:\\ByteHole.exe`)
	p.shell, activeShell = s, s
	s.oldProc, _, _ = setWindowLongPtr.Call(window, ^uintptr(3), windows.NewCallback(shellProc))
	p.run(200 * time.Millisecond)
	full := p.at()
	_, work := screenOf(window)

	expect := func(shape string) {
		t.Helper()
		if s.shape != shape {
			t.Fatalf("shape is %s, want %s", s.shape, shape)
		}
		at := p.at()
		if shape == shapeFull {
			if at != full {
				t.Fatalf("back at %v, was at %v", at, full)
			}
			return
		}
		if style, _, _ := user32.NewProc("GetWindowLongPtrW").Call(window, ^uintptr(19)); style&0x8 == 0 { // GWL_EXSTYLE, WS_EX_TOPMOST
			t.Fatalf("%s is not above other apps", shape)
		}
		size := shapeSizes[shape]
		if at.right-at.left != s.scaled(size[0]) || at.bottom-at.top != s.scaled(size[1]) {
			t.Fatalf("%s is at %v", shape, at)
		}
		if middle := (at.left + at.right) / 2; shape != shapeMini && (at.top != work.top || middle != (work.left+work.right)/2) {
			t.Fatalf("%s is not at the top centre: %v", shape, at)
		}
	}

	s.command("autodock-on")
	for range 2 { // twice, to catch anything the first round leaves behind
		send.Call(window, wmSysCommand, scMinimize, 0)
		p.run(1100 * time.Millisecond)
		expect(shapeDock)
		screen, _ := screenOf(window)
		other, _, _ := create.Call(0, uintptr(utf16("STATIC")), uintptr(utf16("Full screen")), 0x90000000, 0, 0, uintptr(screen.right), uintptr(screen.bottom), 0, 0, 0, 0)
		setForeground.Call(other)
		p.run(1500 * time.Millisecond)
		expect(shapeDock) // still above an app that fills the screen
		user32.NewProc("DestroyWindow").Call(other)
		s.command("shape:tuck")
		p.run(50 * time.Millisecond)
		expect(shapeTuck)
		s.command("shape:dock")
		p.run(50 * time.Millisecond)
		expect(shapeDock)
		send.Call(window, wmSysCommand, scMinimize, 0) // the taskbar button
		p.run(100 * time.Millisecond)
		expect(shapeFull)
	}

	s.command("shape:mini")
	p.run(50 * time.Millisecond)
	expect(shapeMini)
	s.command("shape:full")
	p.run(50 * time.Millisecond)
	expect(shapeFull)

	// Closed from the dock, it comes back from the tray as the full window.
	send.Call(window, wmSysCommand, scMinimize, 0)
	p.run(1100 * time.Millisecond)
	s.command("hide")
	p.run(50 * time.Millisecond)
	if visible, _, _ := isWindowVisible.Call(window); visible != 0 {
		t.Fatal("still visible after closing the dock")
	}
	s.show()
	p.run(100 * time.Millisecond)
	expect(shapeFull)

	// Maximised windows come back maximised.
	showWindowProc.Call(window, 3)
	p.run(100 * time.Millisecond)
	full = p.at()
	send.Call(window, wmSysCommand, scMinimize, 0)
	p.run(1100 * time.Millisecond)
	expect(shapeDock)
	s.command("shape:full")
	p.run(100 * time.Millisecond)
	expect(shapeFull)

	// With docking off, minimising is left to Windows.
	s.command("autodock-off")
	send.Call(window, wmSysCommand, scMinimize, 0)
	p.run(100 * time.Millisecond)
	if minimised, _, _ := isIconic.Call(window); minimised == 0 || s.shape != shapeFull {
		t.Fatal("did not minimise")
	}
	if last := p.calls[len(p.calls)-1]; !strings.Contains(last, "'full'") {
		t.Fatalf("the page was last told %s", last)
	}
}
