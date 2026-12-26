//go:build windows

package main

import (
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"net/url"
	"runtime"
	"strings"
	"sync"
	"syscall"
	"time"
	"unsafe"

	"github.com/jchv/go-webview2/pkg/edge"
	"golang.org/x/sys/windows"
)

const (
	bridgeWindowClass = "ByteHoleSiteBrowser"
	bridgeWMApp       = 0x8000
	bridgeWMQuit      = 0x0012
	bridgeWMSize      = 0x0005
	bridgeWMMove      = 0x0003
	bridgeWMMoving    = 0x0216
	bridgeWSOverlap   = 0x00CF0000
	bridgeMaxBodySize = 16 << 20
)

var (
	bridgeKernel32     = windows.NewLazySystemDLL("kernel32.dll")
	getCurrentThreadID = bridgeKernel32.NewProc("GetCurrentThreadId")
	registerClassExW   = user32.NewProc("RegisterClassExW")
	createWindowExW    = user32.NewProc("CreateWindowExW")
	defWindowProcW     = user32.NewProc("DefWindowProcW")
	destroyWindowProc  = user32.NewProc("DestroyWindow")
	setWindowTextW     = user32.NewProc("SetWindowTextW")
	getMessageW        = user32.NewProc("GetMessageW")
	translateMessage   = user32.NewProc("TranslateMessage")
	dispatchMessageW   = user32.NewProc("DispatchMessageW")
	postThreadMessageW = user32.NewProc("PostThreadMessageW")

	bridgeClassOnce sync.Once
	bridgeWndMu     sync.RWMutex
	bridgeWindows   = map[uintptr]*webviewBridge{}

	cdpVtbl = cdpHandlerVtbl{
		queryInterface: windows.NewCallback(cdpQueryInterface),
		addRef:         windows.NewCallback(cdpAddRef),
		release:        windows.NewCallback(cdpRelease),
		invoke:         windows.NewCallback(cdpInvoke),
	}
	cdpMu      sync.Mutex
	cdpPending = map[*cdpHandler]*cdpCall{}
)

type bridgeWndClassExW struct {
	cbSize        uint32
	style         uint32
	lpfnWndProc   uintptr
	cbClsExtra    int32
	cbWndExtra    int32
	hInstance     uintptr
	hIcon         uintptr
	hCursor       uintptr
	hbrBackground uintptr
	lpszMenuName  *uint16
	lpszClassName *uint16
	hIconSm       uintptr
}

type bridgeMsg struct {
	hwnd    uintptr
	message uint32
	wParam  uintptr
	lParam  uintptr
	time    uint32
	pt      struct{ x, y int32 }
}

// comTable accesses WebView2 COM methods by their documented vtable index.
type comTable struct{ vtbl *[64]uintptr }

func (c *comTable) call(index int, args ...uintptr) uintptr {
	r, _, _ := syscall.SyscallN(c.vtbl[index], append([]uintptr{uintptr(unsafe.Pointer(c))}, args...)...)
	return r
}

type cdpHandlerVtbl struct {
	queryInterface uintptr
	addRef         uintptr
	release        uintptr
	invoke         uintptr
}

type cdpHandler struct {
	vtbl *cdpHandlerVtbl
}

type cdpResult struct {
	json string
	err  error
}

type cdpCall struct {
	handler *cdpHandler
	ch      chan cdpResult
}

func cdpQueryInterface(_, _, _ uintptr) uintptr { return 0 }
func cdpAddRef(_ uintptr) uintptr               { return 1 }
func cdpRelease(_ uintptr) uintptr              { return 1 }

func cdpInvoke(this *cdpHandler, errCode uintptr, resultPtr *uint16) uintptr {
	var text string
	if resultPtr != nil {
		text = windows.UTF16PtrToString(resultPtr)
	}
	cdpMu.Lock()
	call := cdpPending[this]
	delete(cdpPending, this)
	cdpMu.Unlock()
	if call != nil {
		call.ch <- cdpResult{json: text, err: failed(errCode)}
	}
	return 0
}

// webviewBridge hosts a dedicated Edge WebView2 instance on its own STA thread with an isolated SiteBrowser profile.
type webviewBridge struct {
	dataPath string

	opMu      sync.Mutex
	startOnce sync.Once
	startErr  error
	closed    bool

	threadID uintptr
	hwnd     uintptr
	chromium *edge.Chromium
	core     *comTable
	ctrl     *comTable

	dispatchMu sync.Mutex
	dispatchQ  []func()

	stateMu   sync.Mutex
	navCh     chan struct{}
	signClose chan struct{}
	userAgent string
}

func newWebViewBridge(dataPath string) *webviewBridge {
	return &webviewBridge{dataPath: dataPath}
}

func (b *webviewBridge) UserAgent() string {
	b.stateMu.Lock()
	defer b.stateMu.Unlock()
	return b.userAgent
}

func (b *webviewBridge) ensureStarted() error {
	b.startOnce.Do(func() {
		ready := make(chan error, 1)
		go b.runSTA(ready)
		b.startErr = <-ready
	})
	return b.startErr
}

func (b *webviewBridge) runSTA(ready chan<- error) {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()

	if windows.CoInitializeEx(0, windows.COINIT_APARTMENTTHREADED) == nil {
		defer windows.CoUninitialize()
	}
	tid, _, _ := getCurrentThreadID.Call()
	b.threadID = tid

	instance, _, _ := getModuleHandle.Call(0)
	bridgeClassOnce.Do(func() {
		icon, _, _ := loadImage.Call(instance, appIcon, 1, 0, 0, 0x00000040|0x00008000)
		className, _ := syscall.UTF16PtrFromString(bridgeWindowClass)
		wc := bridgeWndClassExW{
			cbSize:        uint32(unsafe.Sizeof(bridgeWndClassExW{})),
			lpfnWndProc:   windows.NewCallback(siteBridgeWndProc),
			hInstance:     instance,
			hIcon:         icon,
			hIconSm:       icon,
			lpszClassName: className,
		}
		registerClassExW.Call(uintptr(unsafe.Pointer(&wc)))
	})

	className, _ := syscall.UTF16PtrFromString(bridgeWindowClass)
	title, _ := syscall.UTF16PtrFromString(appName + " — Browser")
	hwnd, _, err := createWindowExW.Call(
		0,
		uintptr(unsafe.Pointer(className)),
		uintptr(unsafe.Pointer(title)),
		bridgeWSOverlap,
		0, 0, 980, 740,
		0, 0, instance, 0,
	)
	if hwnd == 0 {
		ready <- fmt.Errorf("could not create browser window: %w", err)
		return
	}
	b.hwnd = hwnd
	darken(hwnd)
	bridgeWndMu.Lock()
	bridgeWindows[hwnd] = b
	bridgeWndMu.Unlock()

	chromium := edge.NewChromium()
	chromium.DataPath = b.dataPath
	chromium.NavigationCompletedCallback = func(_ *edge.ICoreWebView2, _ *edge.ICoreWebView2NavigationCompletedEventArgs) {
		b.stateMu.Lock()
		ch := b.navCh
		b.stateMu.Unlock()
		if ch != nil {
			select {
			case ch <- struct{}{}:
			default:
			}
		}
	}
	if !chromium.Embed(hwnd) {
		destroyWindowProc.Call(hwnd)
		bridgeWndMu.Lock()
		delete(bridgeWindows, hwnd)
		bridgeWndMu.Unlock()
		ready <- errors.New("Microsoft Edge WebView2 Runtime is not available")
		return
	}
	chromium.Resize()
	b.chromium = chromium
	b.ctrl = (*comTable)(unsafe.Pointer(chromium.GetController()))
	var core *comTable
	// ICoreWebView2Controller::GetCoreWebView2 is vtable index 25.
	if b.ctrl != nil && failed(b.ctrl.call(25, uintptr(unsafe.Pointer(&core)))) == nil {
		b.core = core
	}
	if b.core == nil {
		destroyWindowProc.Call(hwnd)
		ready <- errors.New("could not access WebView2 core interface")
		return
	}
	showWindowProc.Call(hwnd, swHide)
	ready <- nil

	var msg bridgeMsg
	for {
		r, _, _ := getMessageW.Call(uintptr(unsafe.Pointer(&msg)), 0, 0, 0)
		if int32(r) <= 0 {
			break
		}
		if msg.message == bridgeWMApp {
			b.dispatchMu.Lock()
			q := append([]func(){}, b.dispatchQ...)
			b.dispatchQ = b.dispatchQ[:0]
			b.dispatchMu.Unlock()
			for _, fn := range q {
				fn()
			}
			continue
		}
		translateMessage.Call(uintptr(unsafe.Pointer(&msg)))
		dispatchMessageW.Call(uintptr(unsafe.Pointer(&msg)))
	}

	if b.core != nil {
		b.core.call(2) // Release
		b.core = nil
	}
	if b.ctrl != nil {
		b.ctrl.call(24) // Close
		b.ctrl = nil
	}
	bridgeWndMu.Lock()
	delete(bridgeWindows, hwnd)
	bridgeWndMu.Unlock()
	destroyWindowProc.Call(hwnd)
}

func siteBridgeWndProc(hwnd, message, wparam, lparam uintptr) uintptr {
	bridgeWndMu.RLock()
	b := bridgeWindows[hwnd]
	bridgeWndMu.RUnlock()
	if b != nil {
		switch uint32(message) {
		case bridgeWMSize:
			if b.chromium != nil {
				b.chromium.Resize()
			}
			return 0
		case bridgeWMMove, bridgeWMMoving:
			if b.chromium != nil {
				_ = b.chromium.NotifyParentWindowPositionChanged()
			}
			return 0
		case wmClose:
			b.stateMu.Lock()
			ch := b.signClose
			b.signClose = nil
			b.stateMu.Unlock()
			if ch != nil {
				close(ch)
			} else {
				showWindowProc.Call(hwnd, swHide)
			}
			return 0
		}
	}
	r, _, _ := defWindowProcW.Call(hwnd, message, wparam, lparam)
	return r
}

func (b *webviewBridge) dispatch(fn func()) {
	b.dispatchMu.Lock()
	b.dispatchQ = append(b.dispatchQ, fn)
	b.dispatchMu.Unlock()
	postThreadMessageW.Call(b.threadID, bridgeWMApp, 0, 0)
}

func (b *webviewBridge) Close() {
	b.opMu.Lock()
	defer b.opMu.Unlock()
	if b.closed {
		return
	}
	b.closed = true
	if b.threadID != 0 {
		postThreadMessageW.Call(b.threadID, bridgeWMQuit, 0, 0)
	}
}

func (b *webviewBridge) callCDP(ctx context.Context, method string, params any) (string, error) {
	rawParams := "{}"
	if params != nil {
		encoded, err := json.Marshal(params)
		if err != nil {
			return "", err
		}
		rawParams = string(encoded)
	}
	call := &cdpCall{handler: &cdpHandler{vtbl: &cdpVtbl}, ch: make(chan cdpResult, 1)}
	cdpMu.Lock()
	cdpPending[call.handler] = call
	cdpMu.Unlock()

	callErr := make(chan error, 1)
	b.dispatch(func() {
		if b.core == nil {
			callErr <- errors.New("browser is closed")
			return
		}
		// ICoreWebView2::CallDevToolsProtocolMethod is vtable index 36.
		hr := b.core.call(36, uintptr(utf16(method)), uintptr(utf16(rawParams)), uintptr(unsafe.Pointer(call.handler)))
		callErr <- failed(hr)
	})
	if err := <-callErr; err != nil {
		cdpMu.Lock()
		delete(cdpPending, call.handler)
		cdpMu.Unlock()
		return "", err
	}
	select {
	case res := <-call.ch:
		return res.json, res.err
	case <-ctx.Done():
		cdpMu.Lock()
		delete(cdpPending, call.handler)
		cdpMu.Unlock()
		return "", ctx.Err()
	}
}

func (b *webviewBridge) currentSource(ctx context.Context) string {
	ch := make(chan string, 1)
	b.dispatch(func() {
		if b.core == nil {
			ch <- ""
			return
		}
		var ptr *uint16
		// ICoreWebView2::GetSource is vtable index 4.
		if failed(b.core.call(4, uintptr(unsafe.Pointer(&ptr)))) == nil && ptr != nil {
			text := windows.UTF16PtrToString(ptr)
			windows.CoTaskMemFree(unsafe.Pointer(ptr))
			ch <- text
			return
		}
		ch <- ""
	})
	select {
	case s := <-ch:
		return s
	case <-ctx.Done():
		return ""
	}
}

func (b *webviewBridge) detectUserAgent(ctx context.Context) string {
	if existing := b.UserAgent(); existing != "" {
		return existing
	}
	if raw, err := b.callCDP(ctx, "Browser.getVersion", map[string]any{}); err == nil {
		var ver struct {
			UserAgent string `json:"userAgent"`
		}
		if json.Unmarshal([]byte(raw), &ver) == nil && ver.UserAgent != "" {
			b.stateMu.Lock()
			b.userAgent = ver.UserAgent
			b.stateMu.Unlock()
			return ver.UserAgent
		}
	}
	if ua, err := b.evalString(ctx, "navigator.userAgent"); err == nil && ua != "" {
		b.stateMu.Lock()
		b.userAgent = ua
		b.stateMu.Unlock()
		return ua
	}
	return ""
}

func (b *webviewBridge) evalString(ctx context.Context, expr string) (string, error) {
	raw, err := b.callCDP(ctx, "Runtime.evaluate", map[string]any{
		"expression":    expr,
		"awaitPromise":  true,
		"returnByValue": true,
	})
	if err != nil {
		return "", err
	}
	var parsed struct {
		Result struct {
			Value any `json:"value"`
		} `json:"result"`
		ExceptionDetails *struct {
			Text string `json:"text"`
		} `json:"exceptionDetails"`
	}
	if err := json.Unmarshal([]byte(raw), &parsed); err != nil {
		return "", err
	}
	if parsed.ExceptionDetails != nil {
		return "", errors.New(parsed.ExceptionDetails.Text)
	}
	s, _ := parsed.Result.Value.(string)
	return s, nil
}

func (b *webviewBridge) getCookies(ctx context.Context, urls ...string) []bridgeCookie {
	var clean []string
	seen := map[string]bool{}
	for _, raw := range urls {
		if u, err := validateTargetURL(raw); err == nil {
			origin := u.Scheme + "://" + u.Host + "/"
			if !seen[origin] {
				seen[origin] = true
				clean = append(clean, origin)
			}
			if !seen[raw] {
				seen[raw] = true
				clean = append(clean, raw)
			}
		}
	}
	if len(clean) == 0 {
		return nil
	}
	raw, err := b.callCDP(ctx, "Network.getCookies", map[string]any{"urls": clean})
	if err != nil {
		return nil
	}
	var reply struct {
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
	if json.Unmarshal([]byte(raw), &reply) != nil {
		return nil
	}
	var out []bridgeCookie
	for _, c := range reply.Cookies {
		if isIgnoredCookie(c.Name) {
			continue
		}
		out = append(out, bridgeCookie{
			Name:     c.Name,
			Value:    c.Value,
			Domain:   c.Domain,
			Path:     c.Path,
			Secure:   c.Secure,
			HTTPOnly: c.HTTPOnly,
			Expires:  int64(c.Expires),
		})
	}
	return out
}

func (b *webviewBridge) syncIncomingCookies(ctx context.Context, targetURL, cookieHeader string) {
	pairs := parseCookieHeader(cookieHeader)
	if len(pairs) == 0 {
		return
	}
	existing := b.getCookies(ctx, targetURL)
	hasClearance := false
	for _, c := range existing {
		if strings.EqualFold(c.Name, "cf_clearance") {
			hasClearance = true
			break
		}
	}
	for _, pair := range pairs {
		if strings.EqualFold(pair[0], "cf_clearance") && hasClearance {
			continue
		}
		_, _ = b.callCDP(ctx, "Network.setCookie", map[string]any{
			"url":   targetURL,
			"name":  pair[0],
			"value": pair[1],
			"path":  "/",
		})
	}
}

func (b *webviewBridge) navigateAndWait(ctx context.Context, targetURL string, waitForChallenge bool) error {
	navCh := make(chan struct{}, 4)
	b.stateMu.Lock()
	b.navCh = navCh
	b.stateMu.Unlock()
	defer func() {
		b.stateMu.Lock()
		if b.navCh == navCh {
			b.navCh = nil
		}
		b.stateMu.Unlock()
	}()

	b.dispatch(func() {
		if b.chromium != nil {
			b.chromium.Navigate(targetURL)
		}
	})

	select {
	case <-navCh:
	case <-ctx.Done():
		return ctx.Err()
	}

	if !waitForChallenge {
		return nil
	}
	ticker := time.NewTicker(450 * time.Millisecond)
	defer ticker.Stop()
	for {
		stillChallenge, err := b.isCurrentPageChallenge(ctx)
		if err == nil && !stillChallenge {
			return nil
		}
		select {
		case <-navCh:
		case <-ticker.C:
		case <-ctx.Done():
			return nil // Return what we have so caller sees current response instead of losing context.
		}
	}
}

func (b *webviewBridge) isCurrentPageChallenge(ctx context.Context) (bool, error) {
	state, err := b.evalString(ctx, `(function(){
		var t = (document.title || '').toLowerCase();
		var b = (document.body ? document.body.innerText : '').toLowerCase();
		var cf = !!(document.getElementById('challenge-error-text') || document.getElementById('challenge-running') || document.getElementById('challenge-stage') || document.querySelector('meta[http-equiv="refresh"][content*="/cdn-cgi/"]'));
		return (t.indexOf('just a moment') >= 0 || cf || (b.length < 2000 && b.indexOf('enable javascript and cookies to continue') >= 0)) ? 'yes' : 'no';
	})()`)
	if err != nil {
		return true, err
	}
	return state == "yes", nil
}

func (b *webviewBridge) jsFetch(ctx context.Context, req bridgeRequest) (bridgeResponse, error) {
	safeHeaders := map[string]string{}
	for k, v := range req.Headers {
		lower := strings.ToLower(strings.TrimSpace(k))
		switch lower {
		case "", "host", "user-agent", "cookie", "referer", "origin", "content-length", "connection":
			continue
		default:
			safeHeaders[k] = v
		}
	}
	if req.Method == "POST" {
		safeHeaders["Content-Type"] = "application/x-www-form-urlencoded"
	}
	payload, err := json.Marshal(map[string]any{
		"url":     req.URL,
		"method":  req.Method,
		"form":    req.Form,
		"headers": safeHeaders,
		"maxSize": bridgeMaxBodySize,
	})
	if err != nil {
		return bridgeResponse{}, err
	}
	expr := `(async function(cfg){
		try {
			var opts = { method: cfg.method, credentials: 'include', redirect: 'follow', headers: cfg.headers || {} };
			if (cfg.method === 'POST') opts.body = cfg.form || '';
			var resp = await fetch(cfg.url, opts);
			var buf = new Uint8Array(await resp.arrayBuffer());
			if (buf.length > cfg.maxSize) return JSON.stringify({ error: 'its answer is too large' });
			var bin = '';
			for (var i = 0; i < buf.length; i += 0x8000) {
				bin += String.fromCharCode.apply(null, buf.subarray(i, Math.min(i + 0x8000, buf.length)));
			}
			var headers = {};
			resp.headers.forEach(function(v, k){ headers[k.toLowerCase()] = v; });
			return JSON.stringify({ status: resp.status, url: resp.url || cfg.url, headers: headers, bodyBase64: btoa(bin) });
		} catch (e) {
			return JSON.stringify({ error: String(e && e.message ? e.message : e) });
		}
	})(` + string(payload) + `)`

	raw, err := b.evalString(ctx, expr)
	if err != nil {
		return bridgeResponse{}, err
	}
	var res struct {
		Status     int               `json:"status"`
		URL        string            `json:"url"`
		Headers    map[string]string `json:"headers"`
		BodyBase64 string            `json:"bodyBase64"`
		Error      string            `json:"error"`
	}
	if err := json.Unmarshal([]byte(raw), &res); err != nil {
		return bridgeResponse{}, err
	}
	if res.Error != "" {
		return bridgeResponse{}, errors.New(res.Error)
	}
	return bridgeResponse{
		Status:     res.Status,
		URL:        res.URL,
		BodyBase64: res.BodyBase64,
		Headers:    res.Headers,
	}, nil
}

func sameOrigin(a, b string) bool {
	ua, ea := url.Parse(a)
	ub, eb := url.Parse(b)
	return ea == nil && eb == nil && ua.Scheme != "" && strings.EqualFold(ua.Scheme, ub.Scheme) && strings.EqualFold(ua.Host, ub.Host)
}

func looksLikeDownload(raw string) bool {
	lower := strings.ToLower(raw)
	return strings.HasSuffix(lower, ".torrent") || strings.Contains(lower, "dl.php")
}

func (b *webviewBridge) Fetch(ctx context.Context, req bridgeRequest) (bridgeResponse, error) {
	b.opMu.Lock()
	defer b.opMu.Unlock()
	if b.closed {
		return bridgeResponse{}, errors.New("browser bridge is closed")
	}
	if err := b.ensureStarted(); err != nil {
		return bridgeResponse{}, err
	}

	target, err := url.Parse(req.URL)
	if err != nil {
		return bridgeResponse{}, err
	}
	origin := target.Scheme + "://" + target.Host + "/"
	b.syncIncomingCookies(ctx, req.URL, req.Cookies)

	current := b.currentSource(ctx)
	if !sameOrigin(current, req.URL) {
		navTarget := origin
		if req.Method == "GET" && !looksLikeDownload(req.URL) {
			navTarget = req.URL
		}
		if err := b.navigateAndWait(ctx, navTarget, true); err != nil {
			return bridgeResponse{}, err
		}
	}

	reply, err := b.jsFetch(ctx, req)
	if err != nil {
		// Retry once after navigating directly to the target page (handles origin/navigation resets).
		navTarget := origin
		if req.Method == "GET" && !looksLikeDownload(req.URL) {
			navTarget = req.URL
		}
		if navErr := b.navigateAndWait(ctx, navTarget, true); navErr != nil {
			return bridgeResponse{}, err
		}
		reply, err = b.jsFetch(ctx, req)
		if err != nil {
			return bridgeResponse{}, err
		}
	}

	rawBody, _ := base64.StdEncoding.DecodeString(reply.BodyBase64)
	if isChallengeResponse(reply.Status, reply.Headers, rawBody) {
		navTarget := origin
		if req.Method == "GET" && !looksLikeDownload(req.URL) {
			navTarget = req.URL
		}
		// Navigate so Cloudflare's JS challenge executes in the real browser context before retrying fetch.
		if err := b.navigateAndWait(ctx, navTarget, true); err == nil {
			if retried, rerr := b.jsFetch(ctx, req); rerr == nil {
				reply = retried
			}
		}
	}

	reply.Cookies = b.getCookies(ctx, req.URL, reply.URL)
	reply.UserAgent = b.detectUserAgent(ctx)
	return reply, nil
}

func (b *webviewBridge) SignIn(ctx context.Context, req signInRequest) (signInResponse, error) {
	b.opMu.Lock()
	defer b.opMu.Unlock()
	if b.closed {
		return signInResponse{}, errors.New("browser bridge is closed")
	}
	if err := b.ensureStarted(); err != nil {
		return signInResponse{}, err
	}

	closeCh := make(chan struct{})
	b.stateMu.Lock()
	b.signClose = closeCh
	b.stateMu.Unlock()

	caption := appName + " — " + req.Title + " (close this window when signed in)"
	b.dispatch(func() {
		setWindowTextW.Call(b.hwnd, uintptr(utf16(caption)))
		sw, _, _ := getSystemMetrics.Call(0) // SM_CXSCREEN
		sh, _, _ := getSystemMetrics.Call(1) // SM_CYSCREEN
		const width, height = 980, 740
		x := (int(sw) - width) / 2
		y := (int(sh) - height) / 2
		if x < 0 {
			x = 0
		}
		if y < 0 {
			y = 0
		}
		setWindowPos.Call(b.hwnd, 0, uintptr(x), uintptr(y), width, height, 0x0040) // SWP_SHOWWINDOW
		showWindowProc.Call(b.hwnd, swShow)
		setForeground.Call(b.hwnd)
		if b.chromium != nil {
			b.chromium.Resize()
			b.chromium.Navigate(req.URL)
		}
	})

	var waitErr error
	select {
	case <-closeCh:
	case <-ctx.Done():
		waitErr = ctx.Err()
		b.stateMu.Lock()
		b.signClose = nil
		b.stateMu.Unlock()
	}

	captureCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	finalURL := b.currentSource(captureCtx)
	if finalURL == "" || finalURL == "about:blank" {
		finalURL = req.URL
	}
	cookies := b.getCookies(captureCtx, req.URL, finalURL)
	ua := b.detectUserAgent(captureCtx)

	doneHide := make(chan struct{})
	b.dispatch(func() {
		showWindowProc.Call(b.hwnd, swHide)
		if b.chromium != nil {
			b.chromium.Navigate("about:blank")
		}
		close(doneHide)
	})
	<-doneHide

	if waitErr != nil {
		return signInResponse{}, waitErr
	}
	return signInResponse{
		URL:          finalURL,
		CookieHeader: buildCookieHeader(cookies),
		Cookies:      cookies,
		UserAgent:    ua,
	}, nil
}
