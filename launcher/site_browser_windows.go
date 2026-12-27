//go:build windows

package main

import (
	"bufio"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"time"
	"unsafe"

	"github.com/jchv/go-webview2/pkg/edge"
	"golang.org/x/sys/windows"
)

const (
	siteBrowserWindowClass = "ByteHoleSiteBrowser"
	siteBrowserWMApp       = 0x8000 + 1
	siteBrowserWMFinish    = 0x8000 + 2
	siteBrowserWMClose     = 0x0010
	siteBrowserWMDestroy   = 0x0002
	siteBrowserWMSize      = 0x0005
	siteBrowserWMMove      = 0x0003
	siteBrowserWMMoving    = 0x0216
	siteBrowserWMActivate  = 0x0006
	siteBrowserWMShow      = 0x0018
	siteBrowserCSRedraw    = 0x0003 // CS_VREDRAW | CS_HREDRAW
	siteBrowserWSOverlap   = 0x00CF0000
	siteBrowserSWShow      = 5
	siteBrowserSizeMin     = 1 // SIZE_MINIMIZED
	siteBrowserWAInactive  = 0
	siteBrowserSPIWorkArea = 0x0030
	siteBrowserDarkBGR     = 0x000F0708 // #08070F in Win32 COLORREF (0x00BBGGRR)
	siteBrowserErrCanceled = 14         // COREWEBVIEW2_WEB_ERROR_STATUS_OPERATION_CANCELED
)

var (
	sbGdi32              = windows.NewLazySystemDLL("gdi32.dll")
	sbCreateSolidBrush   = sbGdi32.NewProc("CreateSolidBrush")
	sbOle32              = windows.NewLazySystemDLL("ole32.dll")
	sbCoTaskMemFree      = sbOle32.NewProc("CoTaskMemFree")
	sbRegisterClassExW   = user32.NewProc("RegisterClassExW")
	sbCreateWindowExW    = user32.NewProc("CreateWindowExW")
	sbDestroyWindow      = user32.NewProc("DestroyWindow")
	sbDefWindowProcW     = user32.NewProc("DefWindowProcW")
	sbGetMessageW        = user32.NewProc("GetMessageW")
	sbTranslateMessage   = user32.NewProc("TranslateMessage")
	sbDispatchMessageW   = user32.NewProc("DispatchMessageW")
	sbPostMessageW       = user32.NewProc("PostMessageW")
	sbPostQuitMessage    = user32.NewProc("PostQuitMessage")
	sbShowWindow         = user32.NewProc("ShowWindow")
	sbUpdateWindow       = user32.NewProc("UpdateWindow")
	sbSetForegroundWnd   = user32.NewProc("SetForegroundWindow")
	sbSetFocus           = user32.NewProc("SetFocus")
	sbSetWindowTextW     = user32.NewProc("SetWindowTextW")
	sbGetSystemMetrics   = user32.NewProc("GetSystemMetrics")
	sbSystemParamsInfoW  = user32.NewProc("SystemParametersInfoW")
	sbLoadCursorW        = user32.NewProc("LoadCursorW")
	sbLoadImageW         = user32.NewProc("LoadImageW")
	sbHostsMu            sync.RWMutex
	sbHosts              = map[uintptr]*siteBrowserHost{}
)

type sbWndClassExW struct {
	cbSize        uint32
	style         uint32
	lpfnWndProc   uintptr
	cbClsExtra    int32
	cbWndExtra    int32
	hInstance     windows.Handle
	hIcon         windows.Handle
	hCursor       windows.Handle
	hbrBackground windows.Handle
	lpszMenuName  *uint16
	lpszClassName *uint16
	hIconSm       windows.Handle
}

type sbRect struct {
	left   int32
	top    int32
	right  int32
	bottom int32
}

type sbPoint struct {
	x int32
	y int32
}

type sbMsg struct {
	hwnd     uintptr
	message  uint32
	wParam   uintptr
	lParam   uintptr
	time     uint32
	pt       sbPoint
	lPrivate uint32
}

// comTable invokes raw COM vtable methods on ICoreWebView2 / ICoreWebView2Controller / EventArgs.
type comTable struct {
	vtbl *[96]uintptr
}

func (c *comTable) call(index int, args ...uintptr) uintptr {
	all := make([]uintptr, 0, len(args)+1)
	all = append(all, uintptr(unsafe.Pointer(c)))
	all = append(all, args...)
	r, _, _ := syscall.SyscallN(c.vtbl[index], all...)
	return r
}

func comFailed(hr uintptr) error {
	if int32(hr) < 0 {
		return fmt.Errorf("WebView2 COM error 0x%08X", uint32(hr))
	}
	return nil
}

// cdpHandler implements ICoreWebView2CallDevToolsProtocolMethodCompletedHandler.
type cdpHandler struct {
	vtbl *[4]uintptr
	done func(hr uintptr, jsonOut string)
}

var (
	cdpHandlerMu   sync.Mutex
	cdpHandlerLive = map[uintptr]*cdpHandler{}
	cdpHandlerVtbl = [4]uintptr{
		windows.NewCallback(cdpQueryInterface),
		windows.NewCallback(cdpAddRef),
		windows.NewCallback(cdpRelease),
		windows.NewCallback(cdpInvoke),
	}
)

func newCDPHandler(done func(hr uintptr, jsonOut string)) *cdpHandler {
	h := &cdpHandler{vtbl: &cdpHandlerVtbl, done: done}
	cdpHandlerMu.Lock()
	cdpHandlerLive[uintptr(unsafe.Pointer(h))] = h
	cdpHandlerMu.Unlock()
	return h
}

func cdpQueryInterface(this, _ uintptr, out *uintptr) uintptr {
	if out != nil {
		*out = this
	}
	return 0
}

func cdpAddRef(_ uintptr) uintptr { return 1 }
func cdpRelease(_ uintptr) uintptr { return 1 }

func cdpInvoke(this, hr uintptr, resultPtr *uint16) uintptr {
	cdpHandlerMu.Lock()
	h := cdpHandlerLive[this]
	delete(cdpHandlerLive, this)
	cdpHandlerMu.Unlock()
	if h != nil && h.done != nil {
		out := ""
		if resultPtr != nil {
			out = windows.UTF16PtrToString(resultPtr)
		}
		h.done(hr, out)
	}
	return 0
}

// siteBrowserCommand handles `ByteHole.exe --site-browser <signin|worker> --data <dir>`
// directly on the child process's locked COM-STA main thread (initialized by edge.init()).
func siteBrowserCommand(args []string) bool {
	if len(args) == 0 || args[0] != siteBrowserFlag {
		return false
	}
	mode := ""
	dataPath := ""
	for i := 1; i < len(args); i++ {
		switch args[i] {
		case "--data":
			if i+1 < len(args) {
				dataPath = args[i+1]
				i++
			}
		default:
			if mode == "" {
				mode = args[i]
			}
		}
	}
	if dataPath == "" {
		local, _ := os.UserCacheDir()
		dataPath = filepath.Join(local, appName, "SiteBrowser")
	}
	_ = os.MkdirAll(dataPath, 0755)
	// Paint WebView2 dark from frame 0 so the window never flashes or renders solid white.
	_ = os.Setenv("WEBVIEW2_DEFAULT_BACKGROUND_COLOR", "FF08070F")

	switch mode {
	case "signin":
		runSiteBrowserSignIn(dataPath)
	case "worker":
		runSiteBrowserWorker(dataPath)
	default:
		writeHelperReply(siteBrowserReply{Error: "unknown site-browser mode: " + mode})
	}
	return true
}

func writeHelperReply(reply siteBrowserReply) {
	data, err := json.Marshal(reply)
	if err != nil {
		return
	}
	data = append(data, '\n')
	_, _ = os.Stdout.Write(data)
}

type siteBrowserHost struct {
	hwnd     uintptr
	chromium *edge.Chromium
	ctrl     *comTable
	core     *comTable

	dispatchMu sync.Mutex
	dispatchQ  []func()

	navMu     sync.Mutex
	navWaiter chan struct{}

	// Interactive sign-in mode state (accessed on the STA thread unless locked).
	interactive    bool
	targetURL      string
	targetStarted  bool
	renderingError bool
	closing        bool
	signInResult   signInResponse
	onCloseSignIn  func()
}

func newSiteBrowserHost(dataPath string, title string, interactive bool) (*siteBrowserHost, error) {
	var hInstance windows.Handle
	_ = windows.GetModuleHandleEx(0, nil, &hInstance)

	className, _ := windows.UTF16PtrFromString(siteBrowserWindowClass)
	windowTitle, _ := windows.UTF16PtrFromString(title)
	cursor, _, _ := sbLoadCursorW.Call(0, 32512) // IDC_ARROW
	icon, _, _ := sbLoadImageW.Call(uintptr(hInstance), uintptr(appIcon), 1, 0, 0, 0x8040)
	brush, _, _ := sbCreateSolidBrush.Call(siteBrowserDarkBGR)

	wc := sbWndClassExW{
		cbSize:        uint32(unsafe.Sizeof(sbWndClassExW{})),
		style:         siteBrowserCSRedraw,
		lpfnWndProc:   windows.NewCallback(siteBrowserWndProc),
		hInstance:     hInstance,
		hIcon:         windows.Handle(icon),
		hIconSm:       windows.Handle(icon),
		hCursor:       windows.Handle(cursor),
		hbrBackground: windows.Handle(brush),
		lpszClassName: className,
	}
	_, _, _ = sbRegisterClassExW.Call(uintptr(unsafe.Pointer(&wc)))

	x, y, w, h := siteBrowserBounds(interactive)
	hwnd, _, err := sbCreateWindowExW.Call(
		0,
		uintptr(unsafe.Pointer(className)),
		uintptr(unsafe.Pointer(windowTitle)),
		siteBrowserWSOverlap,
		uintptr(x),
		uintptr(y),
		uintptr(w),
		uintptr(h),
		0,
		0,
		uintptr(hInstance),
		0,
	)
	if hwnd == 0 {
		return nil, fmt.Errorf("CreateWindowExW failed: %v", err)
	}

	host := &siteBrowserHost{
		hwnd:        hwnd,
		interactive: interactive,
	}
	sbHostsMu.Lock()
	sbHosts[hwnd] = host
	sbHostsMu.Unlock()

	darken(hwnd)

	if interactive {
		// Show, paint, and focus BEFORE Embed(hwnd), matching go-webview2's proven
		// CreateWithOptions sequence so WebView2 initializes on a visible, composited HWND.
		_, _, _ = sbShowWindow.Call(hwnd, siteBrowserSWShow)
		_, _, _ = sbUpdateWindow.Call(hwnd)
		_, _, _ = sbSetForegroundWnd.Call(hwnd)
		_, _, _ = sbSetFocus.Call(hwnd)
	}

	chromium := edge.NewChromium()
	chromium.DataPath = dataPath
	chromium.SetPermission(edge.CoreWebView2PermissionKindClipboardRead, edge.CoreWebView2PermissionStateAllow)
	chromium.NavigationCompletedCallback = host.onNavigationCompleted
	host.chromium = chromium

	if !chromium.Embed(hwnd) {
		_, _, _ = sbDestroyWindow.Call(hwnd)
		return nil, errors.New("could not initialize Edge WebView2 controller")
	}

	if controller := chromium.GetController(); controller != nil {
		if ctrl2 := controller.GetICoreWebView2Controller2(); ctrl2 != nil {
			_ = ctrl2.PutDefaultBackgroundColor(edge.COREWEBVIEW2_COLOR{A: 255, R: 8, G: 7, B: 15})
		}
		host.ctrl = (*comTable)(unsafe.Pointer(controller))
		var core *comTable
		// ICoreWebView2Controller::GetCoreWebView2 is vtable index 25.
		if comFailed(host.ctrl.call(25, uintptr(unsafe.Pointer(&core)))) == nil {
			host.core = core
		}
	}

	if settings, err := chromium.GetSettings(); err == nil && settings != nil {
		_ = settings.PutAreDefaultContextMenusEnabled(interactive)
		_ = settings.PutAreDevToolsEnabled(false)
	}

	if interactive {
		chromium.Show()
		chromium.Resize()
		_ = chromium.NotifyParentWindowPositionChanged()
		chromium.Focus()
	} else {
		chromium.Resize()
	}

	return host, nil
}

func siteBrowserBounds(interactive bool) (x, y, w, h int32) {
	if !interactive {
		return -32000, -32000, 980, 740
	}
	var area sbRect
	ok, _, _ := sbSystemParamsInfoW.Call(siteBrowserSPIWorkArea, 0, uintptr(unsafe.Pointer(&area)), 0)
	if ok == 0 || area.right <= area.left || area.bottom <= area.top {
		sw, _, _ := sbGetSystemMetrics.Call(0)
		sh, _, _ := sbGetSystemMetrics.Call(1)
		area = sbRect{left: 0, top: 0, right: int32(sw), bottom: int32(sh)}
	}
	workW := area.right - area.left
	workH := area.bottom - area.top
	w = 980
	h = 740
	if maxW := workW * 9 / 10; maxW > 480 && w > maxW {
		w = maxW
	}
	if maxH := workH * 9 / 10; maxH > 360 && h > maxH {
		h = maxH
	}
	x = area.left + (workW-w)/2
	y = area.top + (workH-h)/2
	return x, y, w, h
}

func siteBrowserWndProc(hwnd, msg, wp, lp uintptr) uintptr {
	sbHostsMu.RLock()
	h := sbHosts[hwnd]
	sbHostsMu.RUnlock()
	if h == nil {
		r, _, _ := sbDefWindowProcW.Call(hwnd, msg, wp, lp)
		return r
	}

	switch msg {
	case siteBrowserWMApp:
		h.drainDispatch()
		return 0
	case siteBrowserWMFinish:
		_, _, _ = sbDestroyWindow.Call(hwnd)
		return 0
	case siteBrowserWMSize:
		if h.chromium != nil && wp != siteBrowserSizeMin {
			if h.interactive {
				h.chromium.Show()
			}
			h.chromium.Resize()
		}
		return 0
	case siteBrowserWMMove, siteBrowserWMMoving:
		if h.chromium != nil {
			_ = h.chromium.NotifyParentWindowPositionChanged()
		}
		return 0
	case siteBrowserWMActivate:
		if h.interactive && h.chromium != nil && wp != siteBrowserWAInactive {
			h.chromium.Focus()
		}
		return 0
	case siteBrowserWMShow:
		if h.interactive && h.chromium != nil && wp != 0 {
			h.chromium.Show()
			h.chromium.Resize()
		}
		return 0
	case siteBrowserWMClose:
		if h.interactive && h.onCloseSignIn != nil {
			if !h.closing {
				h.closing = true
				h.onCloseSignIn()
			}
			return 0
		}
		_, _, _ = sbDestroyWindow.Call(hwnd)
		return 0
	case siteBrowserWMDestroy:
		sbHostsMu.Lock()
		delete(sbHosts, hwnd)
		sbHostsMu.Unlock()
		_, _, _ = sbPostQuitMessage.Call(0)
		return 0
	}
	r, _, _ := sbDefWindowProcW.Call(hwnd, msg, wp, lp)
	return r
}

func (h *siteBrowserHost) drainDispatch() {
	h.dispatchMu.Lock()
	q := append([]func(){}, h.dispatchQ...)
	h.dispatchQ = nil
	h.dispatchMu.Unlock()
	for _, fn := range q {
		fn()
	}
}

// dispatch posts a window message (PostMessageW) to hwnd rather than PostThreadMessageW so
// callbacks are never silently dropped during Win32 drag/resize modal loops.
func (h *siteBrowserHost) dispatch(fn func()) bool {
	if h == nil || h.hwnd == 0 {
		return false
	}
	h.dispatchMu.Lock()
	h.dispatchQ = append(h.dispatchQ, fn)
	h.dispatchMu.Unlock()
	ok, _, _ := sbPostMessageW.Call(h.hwnd, siteBrowserWMApp, 0, 0)
	return ok != 0
}

func (h *siteBrowserHost) postFinish() {
	if h != nil && h.hwnd != 0 {
		_, _, _ = sbPostMessageW.Call(h.hwnd, siteBrowserWMFinish, 0, 0)
	}
}

func (h *siteBrowserHost) runMessageLoop() {
	var msg sbMsg
	for {
		r, _, _ := sbGetMessageW.Call(uintptr(unsafe.Pointer(&msg)), 0, 0, 0)
		if int32(r) <= 0 {
			return
		}
		_, _, _ = sbTranslateMessage.Call(uintptr(unsafe.Pointer(&msg)))
		_, _, _ = sbDispatchMessageW.Call(uintptr(unsafe.Pointer(&msg)))
	}
}

func (h *siteBrowserHost) onNavigationCompleted(_ *edge.ICoreWebView2, args *edge.ICoreWebView2NavigationCompletedEventArgs) {
	h.navMu.Lock()
	ch := h.navWaiter
	h.navWaiter = nil
	h.navMu.Unlock()
	if ch != nil {
		close(ch)
	}

	if !h.interactive || h.closing || args == nil {
		return
	}

	var isSuccess int32 = 1
	var errStatus uint32
	argsTable := (*comTable)(unsafe.Pointer(args))
	// ICoreWebView2NavigationCompletedEventArgs: GetIsSuccess=3, GetWebErrorStatus=4.
	_ = argsTable.call(3, uintptr(unsafe.Pointer(&isSuccess)))
	_ = argsTable.call(4, uintptr(unsafe.Pointer(&errStatus)))

	if h.renderingError {
		h.renderingError = false
		return
	}
	if !h.targetStarted {
		return
	}
	if isSuccess == 0 && errStatus != siteBrowserErrCanceled {
		failedURL := h.currentSourceDirect()
		if failedURL == "" || strings.HasPrefix(strings.ToLower(failedURL), "about:") {
			failedURL = h.targetURL
		}
		h.renderingError = true
		h.chromium.NavigateToString(signInErrorHTML(failedURL, errStatus))
	}
}

func (h *siteBrowserHost) currentSourceDirect() string {
	if h.core == nil {
		return ""
	}
	var ptr *uint16
	// ICoreWebView2::GetSource is vtable index 4.
	if comFailed(h.core.call(4, uintptr(unsafe.Pointer(&ptr)))) != nil || ptr == nil {
		return ""
	}
	defer sbCoTaskMemFree.Call(uintptr(unsafe.Pointer(ptr)))
	return windows.UTF16PtrToString(ptr)
}

func (h *siteBrowserHost) currentSource(ctx context.Context) string {
	ch := make(chan string, 1)
	if !h.dispatch(func() {
		ch <- h.currentSourceDirect()
	}) {
		return ""
	}
	select {
	case s := <-ch:
		return s
	case <-ctx.Done():
		return ""
	}
}

func (h *siteBrowserHost) callCDP(ctx context.Context, method string, params any) (string, error) {
	if h.core == nil {
		return "", errors.New("WebView2 core is unavailable")
	}
	paramJSON := "{}"
	if params != nil {
		raw, err := json.Marshal(params)
		if err != nil {
			return "", err
		}
		paramJSON = string(raw)
	}
	type cdpResult struct {
		out string
		err error
	}
	done := make(chan cdpResult, 1)
	callErr := make(chan error, 1)
	ok := h.dispatch(func() {
		mPtr, err := windows.UTF16PtrFromString(method)
		if err != nil {
			callErr <- err
			return
		}
		pPtr, err := windows.UTF16PtrFromString(paramJSON)
		if err != nil {
			callErr <- err
			return
		}
		handler := newCDPHandler(func(hr uintptr, jsonOut string) {
			done <- cdpResult{out: jsonOut, err: comFailed(hr)}
		})
		// ICoreWebView2::CallDevToolsProtocolMethod is vtable index 61.
		hr := h.core.call(61, uintptr(unsafe.Pointer(mPtr)), uintptr(unsafe.Pointer(pPtr)), uintptr(unsafe.Pointer(handler)))
		callErr <- comFailed(hr)
	})
	if !ok {
		return "", errors.New("site browser window is closed")
	}
	select {
	case err := <-callErr:
		if err != nil {
			return "", err
		}
	case <-ctx.Done():
		return "", ctx.Err()
	}
	select {
	case res := <-done:
		return res.out, res.err
	case <-ctx.Done():
		return "", ctx.Err()
	}
}

func (h *siteBrowserHost) evalString(ctx context.Context, expr string) (string, error) {
	raw, err := h.callCDP(ctx, "Runtime.evaluate", map[string]any{
		"expression":    expr,
		"returnByValue": true,
		"awaitPromise":  true,
	})
	if err != nil {
		return "", err
	}
	var envelope struct {
		Result struct {
			Value any `json:"value"`
		} `json:"result"`
		ExceptionDetails *struct {
			Text string `json:"text"`
		} `json:"exceptionDetails"`
	}
	if err := json.Unmarshal([]byte(raw), &envelope); err != nil {
		return "", err
	}
	if envelope.ExceptionDetails != nil {
		return "", errors.New(envelope.ExceptionDetails.Text)
	}
	if s, ok := envelope.Result.Value.(string); ok {
		return s, nil
	}
	return "", nil
}

func (h *siteBrowserHost) detectUserAgent(ctx context.Context) string {
	raw, err := h.callCDP(ctx, "Browser.getVersion", nil)
	if err == nil {
		var parsed struct {
			UserAgent string `json:"userAgent"`
		}
		if json.Unmarshal([]byte(raw), &parsed) == nil && parsed.UserAgent != "" {
			return parsed.UserAgent
		}
	}
	if ua, err := h.evalString(ctx, "navigator.userAgent"); err == nil && ua != "" {
		return ua
	}
	return ""
}

func decodeCDPCookies(raw string) []bridgeCookie {
	var parsed struct {
		Cookies []struct {
			Name     string  `json:"name"`
			Value    string  `json:"value"`
			Domain   string  `json:"domain"`
			Path     string  `json:"path"`
			Secure   bool    `json:"secure"`
			HTTPOnly bool    `json:"httpOnly"`
			Expires  float64 `json:"expires"`
		} `json:"cookies"`
	}
	if json.Unmarshal([]byte(raw), &parsed) != nil {
		return nil
	}
	out := make([]bridgeCookie, 0, len(parsed.Cookies))
	for _, c := range parsed.Cookies {
		if isIgnoredCookie(c.Name) {
			continue
		}
		exp := int64(0)
		if c.Expires > 0 {
			exp = int64(c.Expires)
		}
		out = append(out, bridgeCookie{
			Name:     c.Name,
			Value:    c.Value,
			Domain:   c.Domain,
			Path:     c.Path,
			Secure:   c.Secure,
			HTTPOnly: c.HTTPOnly,
			Expires:  exp,
		})
	}
	return out
}

func (h *siteBrowserHost) getCookies(ctx context.Context, urls ...string) []bridgeCookie {
	var clean []string
	var hosts []string
	seenURL := map[string]bool{}
	for _, u := range urls {
		u = strings.TrimSpace(u)
		if u == "" || seenURL[u] {
			continue
		}
		if !strings.HasPrefix(strings.ToLower(u), "http://") && !strings.HasPrefix(strings.ToLower(u), "https://") {
			continue
		}
		seenURL[u] = true
		clean = append(clean, u)
		if host := hostFromURL(u); host != "" {
			hosts = append(hosts, host)
		}
	}
	var primary []bridgeCookie
	if len(clean) > 0 {
		if raw, err := h.callCDP(ctx, "Network.getCookies", map[string]any{"urls": clean}); err == nil {
			primary = decodeCDPCookies(raw)
		}
	}
	var all []bridgeCookie
	if len(hosts) > 0 {
		if raw, err := h.callCDP(ctx, "Storage.getCookies", map[string]any{}); err == nil {
			all = decodeCDPCookies(raw)
		}
	}
	return mergeBridgeCookies(primary, all, hosts...)
}

func (h *siteBrowserHost) syncIncomingCookies(ctx context.Context, targetURL, cookieHeader string) {
	pairs := parseCookieHeader(cookieHeader)
	if len(pairs) == 0 {
		return
	}
	existing := map[string]string{}
	for _, c := range h.getCookies(ctx, targetURL) {
		existing[c.Name] = c.Value
	}
	for _, pair := range pairs {
		if cur, ok := existing[pair[0]]; ok && cur == pair[1] {
			continue
		}
		_, _ = h.callCDP(ctx, "Network.setCookie", map[string]any{
			"url":   targetURL,
			"name":  pair[0],
			"value": pair[1],
			"path":  "/",
		})
	}
}

func (h *siteBrowserHost) navigateAndWait(ctx context.Context, targetURL string, waitForChallenge bool) error {
	ch := make(chan struct{})
	h.navMu.Lock()
	h.navWaiter = ch
	h.navMu.Unlock()

	if !h.dispatch(func() {
		h.chromium.Navigate(targetURL)
	}) {
		return errors.New("site browser window is closed")
	}

	select {
	case <-ch:
	case <-ctx.Done():
		return ctx.Err()
	}

	if !waitForChallenge {
		return nil
	}

	deadline := time.Now().Add(25 * time.Second)
	if d, ok := ctx.Deadline(); ok && d.Before(deadline) {
		deadline = d
	}
	for time.Now().Before(deadline) {
		challenged, err := h.isCurrentPageChallenge(ctx)
		if err != nil || !challenged {
			return nil
		}
		select {
		case <-time.After(750 * time.Millisecond):
		case <-ctx.Done():
			return ctx.Err()
		}
	}
	return nil
}

func (h *siteBrowserHost) isCurrentPageChallenge(ctx context.Context) (bool, error) {
	raw, err := h.evalString(ctx, `(() => {
		const t = (document.title || '').toLowerCase();
		const b = (document.body && document.body.innerText ? document.body.innerText : '').toLowerCase();
		return (t.includes('just a moment') || b.includes('checking your browser') || b.includes('enable javascript and cookies to continue') || !!document.querySelector('#challenge-running, #cf-challenge-running')) ? '1' : '0';
	})()`)
	if err != nil {
		return false, err
	}
	return raw == "1", nil
}

func (h *siteBrowserHost) jsFetch(ctx context.Context, req bridgeRequest) (bridgeResponse, error) {
	reqJSON, err := json.Marshal(map[string]any{
		"url":     req.URL,
		"method":  req.Method,
		"form":    req.Form,
		"headers": req.Headers,
	})
	if err != nil {
		return bridgeResponse{}, err
	}
	script := fmt.Sprintf(`(async () => {
		const cfg = %s;
		const headers = {};
		for (const [k, v] of Object.entries(cfg.headers || {})) {
			const low = k.toLowerCase();
			if (low === 'cookie' || low === 'user-agent' || low === 'host' || low === 'content-length' || low === 'origin' || low === 'referer') continue;
			headers[k] = v;
		}
		const init = { method: cfg.method || 'GET', credentials: 'include', redirect: 'follow', headers };
		if (cfg.method === 'POST') {
			if (!Object.keys(headers).some(k => k.toLowerCase() === 'content-type')) {
				headers['Content-Type'] = 'application/x-www-form-urlencoded';
			}
			init.body = cfg.form || '';
		}
		let resp;
		try {
			resp = await fetch(cfg.url, init);
		} catch (e) {
			return JSON.stringify({ error: String(e && e.message ? e.message : e) });
		}
		const buf = new Uint8Array(await resp.arrayBuffer());
		let bin = '';
		const step = 0x8000;
		for (let i = 0; i < buf.length; i += step) {
			bin += String.fromCharCode.apply(null, buf.subarray(i, i + step));
		}
		const outHeaders = {};
		resp.headers.forEach((v, k) => { outHeaders[k.toLowerCase()] = v; });
		return JSON.stringify({
			status: resp.status,
			url: resp.url || cfg.url,
			headers: outHeaders,
			bodyBase64: btoa(bin)
		});
	})()`, string(reqJSON))

	raw, err := h.evalString(ctx, script)
	if err != nil {
		return bridgeResponse{}, err
	}
	if raw == "" {
		return bridgeResponse{}, errors.New("empty response from browser fetch")
	}
	var parsed struct {
		Status     int               `json:"status"`
		URL        string            `json:"url"`
		Headers    map[string]string `json:"headers"`
		BodyBase64 string            `json:"bodyBase64"`
		Error      string            `json:"error"`
	}
	if err := json.Unmarshal([]byte(raw), &parsed); err != nil {
		return bridgeResponse{}, err
	}
	if parsed.Error != "" {
		return bridgeResponse{}, errors.New(parsed.Error)
	}
	return bridgeResponse{
		Status:     parsed.Status,
		URL:        parsed.URL,
		Headers:    parsed.Headers,
		BodyBase64: parsed.BodyBase64,
	}, nil
}

func (h *siteBrowserHost) fetch(ctx context.Context, req bridgeRequest) (bridgeResponse, error) {
	target, err := validateTargetURL(req.URL)
	if err != nil {
		return bridgeResponse{}, err
	}
	origin := target.Scheme + "://" + target.Host + "/"

	if req.Cookies != "" {
		h.syncIncomingCookies(ctx, req.URL, req.Cookies)
	}

	cur := h.currentSource(ctx)
	curURL, _ := validateTargetURL(cur)
	if curURL == nil || !strings.EqualFold(curURL.Scheme+"://"+curURL.Host, target.Scheme+"://"+target.Host) {
		navTarget := origin
		if req.Method == "GET" {
			navTarget = req.URL
		}
		if err := h.navigateAndWait(ctx, navTarget, true); err != nil {
			return bridgeResponse{}, err
		}
	}

	resp, err := h.jsFetch(ctx, req)
	if err != nil {
		if navErr := h.navigateAndWait(ctx, origin, true); navErr != nil {
			return bridgeResponse{}, err
		}
		resp, err = h.jsFetch(ctx, req)
		if err != nil {
			return bridgeResponse{}, err
		}
	}

	decoded, _ := base64.StdEncoding.DecodeString(resp.BodyBase64)
	if isChallengeResponse(resp.Status, resp.Headers, decoded) {
		navTarget := origin
		if req.Method == "GET" {
			navTarget = req.URL
		}
		if navErr := h.navigateAndWait(ctx, navTarget, true); navErr == nil {
			if retryResp, retryErr := h.jsFetch(ctx, req); retryErr == nil {
				resp = retryResp
			}
		}
	}

	resp.Cookies = h.getCookies(ctx, req.URL, resp.URL)
	resp.UserAgent = h.detectUserAgent(ctx)
	return resp, nil
}

func runSiteBrowserSignIn(dataPath string) {
	reader := bufio.NewReader(os.Stdin)
	line, err := readLineLimited(reader, maxBridgeReqBytes)
	if err != nil {
		writeHelperReply(siteBrowserReply{Error: "could not read sign-in request: " + err.Error()})
		return
	}
	var cmd siteBrowserPacket
	if err := json.Unmarshal(line, &cmd); err != nil || cmd.SignIn == nil {
		writeHelperReply(siteBrowserReply{Error: "invalid sign-in request"})
		return
	}
	req := *cmd.SignIn
	title := strings.TrimSpace(req.Title)
	if title == "" {
		title = "Sign in"
	}
	fullTitle := appName + " — " + title + " (close this window when signed in)"

	host, err := newSiteBrowserHost(dataPath, fullTitle, true)
	if err != nil {
		writeHelperReply(siteBrowserReply{Error: err.Error()})
		return
	}
	host.targetURL = req.URL

	// Render a crisp dark loading screen immediately, then navigate to the target site
	// on the next message-loop tick so the user never sees a blank white window.
	host.chromium.NavigateToString(signInLoadingHTML(req.URL))
	go func() {
		time.Sleep(120 * time.Millisecond)
		host.dispatch(func() {
			if host.closing {
				return
			}
			host.targetStarted = true
			host.chromium.Show()
			host.chromium.Resize()
			host.chromium.Navigate(req.URL)
		})
	}()

	var resultMu sync.Mutex
	result := signInResponse{URL: req.URL}

	host.onCloseSignIn = func() {
		savingTitle, _ := windows.UTF16PtrFromString(appName + " — Saving sign-in…")
		_, _, _ = sbSetWindowTextW.Call(host.hwnd, uintptr(unsafe.Pointer(savingTitle)))
		go func() {
			captureCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()

			finalURL := host.currentSource(captureCtx)
			if finalURL == "" || strings.HasPrefix(strings.ToLower(finalURL), "about:") {
				finalURL = req.URL
			}
			cookies := host.getCookies(captureCtx, req.URL, finalURL)
			ua := host.detectUserAgent(captureCtx)

			resultMu.Lock()
			result = signInResponse{
				URL:          finalURL,
				Cookies:      cookies,
				CookieHeader: buildCookieHeader(cookies),
				UserAgent:    ua,
			}
			resultMu.Unlock()
			host.postFinish()
		}()
	}

	host.runMessageLoop()

	resultMu.Lock()
	out := result
	resultMu.Unlock()
	writeHelperReply(siteBrowserReply{SignIn: &out})
}

func runSiteBrowserWorker(dataPath string) {
	host, err := newSiteBrowserHost(dataPath, appName+" Site Browser", false)
	if err != nil {
		writeHelperReply(siteBrowserReply{Error: err.Error()})
		return
	}

	go func() {
		reader := bufio.NewReader(os.Stdin)
		for {
			line, err := readLineLimited(reader, maxBridgeReqBytes)
			if err != nil {
				host.postFinish()
				return
			}
			var cmd siteBrowserPacket
			if err := json.Unmarshal(line, &cmd); err != nil {
				writeHelperReply(siteBrowserReply{Error: "invalid command"})
				continue
			}
			switch cmd.Op {
			case "quit":
				host.postFinish()
				return
			case "fetch":
				if cmd.Fetch == nil {
					writeHelperReply(siteBrowserReply{Error: "missing fetch request"})
					continue
				}
				timeout := clampMs(cmd.Fetch.TimeoutMs, minFetchTimeoutMs, defaultFetchTimeout, maxFetchTimeoutMs)
				ctx, cancel := context.WithTimeout(context.Background(), time.Duration(timeout)*time.Millisecond)
				resp, ferr := host.fetch(ctx, *cmd.Fetch)
				cancel()
				if ferr != nil {
					writeHelperReply(siteBrowserReply{Error: ferr.Error()})
				} else {
					writeHelperReply(siteBrowserReply{Fetch: &resp})
				}
			default:
				writeHelperReply(siteBrowserReply{Error: "unsupported op: " + cmd.Op})
			}
		}
	}()

	host.runMessageLoop()
}
