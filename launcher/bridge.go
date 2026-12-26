package main

import (
	"context"
	"crypto/rand"
	"crypto/subtle"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"net/url"
	"strings"
	"time"

	"bytehole.app/launcher/engine"
)

const (
	maxBridgeReqBytes    = 2 << 20
	minFetchTimeoutMs    = 5_000
	defaultFetchTimeout  = 45_000
	maxFetchTimeoutMs    = 120_000
	minSignInTimeoutMs   = 10_000
	defaultSignInTimeout = 300_000
	maxSignInTimeoutMs   = 600_000
)

type bridgeCookie struct {
	Name     string `json:"name"`
	Value    string `json:"value"`
	Domain   string `json:"domain"`
	Path     string `json:"path"`
	Secure   bool   `json:"secure"`
	HTTPOnly bool   `json:"httpOnly"`
	Expires  int64  `json:"expires"`
}

type bridgeRequest struct {
	URL       string            `json:"url"`
	Method    string            `json:"method"`
	Form      string            `json:"form"`
	Headers   map[string]string `json:"headers"`
	Cookies   string            `json:"cookies"`
	TimeoutMs int               `json:"timeoutMs"`
}

type bridgeResponse struct {
	Status     int               `json:"status"`
	URL        string            `json:"url"`
	BodyBase64 string            `json:"bodyBase64"`
	Magnet     string            `json:"magnet,omitempty"`
	Headers    map[string]string `json:"headers"`
	Cookies    []bridgeCookie    `json:"cookies"`
	UserAgent  string            `json:"userAgent"`
}

type signInRequest struct {
	URL       string `json:"url"`
	Title     string `json:"title"`
	TimeoutMs int    `json:"timeoutMs"`
}

type signInResponse struct {
	URL          string         `json:"url"`
	CookieHeader string         `json:"cookieHeader"`
	Cookies      []bridgeCookie `json:"cookies"`
	UserAgent    string         `json:"userAgent"`
}

type bridgeBackend interface {
	Fetch(ctx context.Context, req bridgeRequest) (bridgeResponse, error)
	SignIn(ctx context.Context, req signInRequest) (signInResponse, error)
	UserAgent() string
	Close()
}

// siteBridge exposes the launcher's Edge WebView2 worker strictly on 127.0.0.1 with a per-launch random bearer token.
type siteBridge struct {
	listener net.Listener
	server   *http.Server
	token    string
	backend  bridgeBackend
}

func startSiteBridge(backend bridgeBackend) (*siteBridge, error) {
	if backend == nil {
		return nil, errors.New("missing bridge backend")
	}
	raw := make([]byte, 32)
	if _, err := rand.Read(raw); err != nil {
		return nil, err
	}
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return nil, err
	}
	b := &siteBridge{
		listener: listener,
		token:    hex.EncodeToString(raw),
		backend:  backend,
	}
	b.server = &http.Server{
		Handler:           http.HandlerFunc(b.serveHTTP),
		ReadHeaderTimeout: 10 * time.Second,
	}
	go b.server.Serve(listener)
	return b, nil
}

func (b *siteBridge) URL() string {
	if b == nil {
		return ""
	}
	return "http://" + b.listener.Addr().String()
}

func (b *siteBridge) Token() string {
	if b == nil {
		return ""
	}
	return b.token
}

func (b *siteBridge) Env(base []string) []string {
	if b == nil {
		return engine.Environment(base)
	}
	return engine.BridgeEnvironment(base, b.URL(), b.Token())
}

func (b *siteBridge) Close() {
	if b == nil {
		return
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	_ = b.server.Shutdown(ctx)
	b.backend.Close()
}

func (b *siteBridge) serveHTTP(w http.ResponseWriter, r *http.Request) {
	if r.Host != b.listener.Addr().String() {
		writeBridgeError(w, http.StatusForbidden, "forbidden host")
		return
	}
	auth := r.Header.Get("Authorization")
	expected := "Bearer " + b.token
	if len(auth) != len(expected) || subtle.ConstantTimeCompare([]byte(auth), []byte(expected)) != 1 {
		writeBridgeError(w, http.StatusForbidden, "forbidden")
		return
	}
	switch {
	case r.Method == http.MethodGet && r.URL.Path == "/health":
		writeBridgeJSON(w, http.StatusOK, map[string]any{"ok": true, "userAgent": b.backend.UserAgent()})
	case r.Method == http.MethodPost && r.URL.Path == "/fetch":
		b.handleFetch(w, r)
	case r.Method == http.MethodPost && r.URL.Path == "/signin":
		b.handleSignIn(w, r)
	default:
		writeBridgeError(w, http.StatusNotFound, "not found")
	}
}

func (b *siteBridge) handleFetch(w http.ResponseWriter, r *http.Request) {
	var req bridgeRequest
	if err := decodeBridgeBody(r.Body, &req); err != nil {
		writeBridgeError(w, http.StatusBadRequest, err.Error())
		return
	}
	if _, err := validateTargetURL(req.URL); err != nil {
		writeBridgeError(w, http.StatusBadRequest, err.Error())
		return
	}
	req.Method = strings.ToUpper(strings.TrimSpace(req.Method))
	if req.Method == "" {
		req.Method = http.MethodGet
	}
	if req.Method != http.MethodGet && req.Method != http.MethodPost {
		writeBridgeError(w, http.StatusBadRequest, "method must be GET or POST")
		return
	}
	timeout := clampMs(req.TimeoutMs, minFetchTimeoutMs, defaultFetchTimeout, maxFetchTimeoutMs)
	ctx, cancel := context.WithTimeout(r.Context(), time.Duration(timeout)*time.Millisecond)
	defer cancel()

	reply, err := b.backend.Fetch(ctx, req)
	if err != nil {
		status := http.StatusBadGateway
		if errors.Is(err, context.DeadlineExceeded) {
			status = http.StatusGatewayTimeout
		}
		writeBridgeError(w, status, err.Error())
		return
	}
	if reply.Headers == nil {
		reply.Headers = map[string]string{}
	}
	if reply.Cookies == nil {
		reply.Cookies = []bridgeCookie{}
	}
	writeBridgeJSON(w, http.StatusOK, reply)
}

func (b *siteBridge) handleSignIn(w http.ResponseWriter, r *http.Request) {
	var req signInRequest
	if err := decodeBridgeBody(r.Body, &req); err != nil {
		writeBridgeError(w, http.StatusBadRequest, err.Error())
		return
	}
	target, err := validateTargetURL(req.URL)
	if err != nil {
		writeBridgeError(w, http.StatusBadRequest, err.Error())
		return
	}
	if strings.TrimSpace(req.Title) == "" {
		req.Title = "Sign in to " + target.Hostname()
	}
	timeout := clampMs(req.TimeoutMs, minSignInTimeoutMs, defaultSignInTimeout, maxSignInTimeoutMs)
	ctx, cancel := context.WithTimeout(r.Context(), time.Duration(timeout)*time.Millisecond)
	defer cancel()

	reply, err := b.backend.SignIn(ctx, req)
	if err != nil {
		status := http.StatusBadGateway
		if errors.Is(err, context.DeadlineExceeded) {
			status = http.StatusGatewayTimeout
		}
		writeBridgeError(w, status, err.Error())
		return
	}
	if reply.Cookies == nil {
		reply.Cookies = []bridgeCookie{}
	}
	if reply.CookieHeader == "" && len(reply.Cookies) > 0 {
		reply.CookieHeader = buildCookieHeader(reply.Cookies)
	}
	writeBridgeJSON(w, http.StatusOK, reply)
}

func decodeBridgeBody(body io.Reader, dst any) error {
	data, err := io.ReadAll(io.LimitReader(body, maxBridgeReqBytes+1))
	if err != nil {
		return errors.New("could not read request")
	}
	if len(data) > maxBridgeReqBytes {
		return errors.New("request is too large")
	}
	if err := json.Unmarshal(data, dst); err != nil {
		return errors.New("request is not valid JSON")
	}
	return nil
}

func validateTargetURL(raw string) (*url.URL, error) {
	u, err := url.Parse(strings.TrimSpace(raw))
	if err != nil || u.Hostname() == "" || u.User != nil {
		return nil, errors.New("address must be a plain http or https URL")
	}
	scheme := strings.ToLower(u.Scheme)
	if scheme != "http" && scheme != "https" {
		return nil, errors.New("address must start with http or https")
	}
	return u, nil
}

func clampMs(given, low, fallback, high int) int {
	if given <= 0 {
		return fallback
	}
	if given < low {
		return low
	}
	if given > high {
		return high
	}
	return given
}

func writeBridgeJSON(w http.ResponseWriter, status int, payload any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(payload)
}

func writeBridgeError(w http.ResponseWriter, status int, message string) {
	writeBridgeJSON(w, status, map[string]string{"error": message})
}

func isIgnoredCookie(name string) bool {
	lower := strings.ToLower(strings.TrimSpace(name))
	return lower == "" || lower == "cf_use_ob" || lower == "cf_ob_info"
}

func buildCookieHeader(cookies []bridgeCookie) string {
	var parts []string
	seen := map[string]bool{}
	for _, c := range cookies {
		if isIgnoredCookie(c.Name) || seen[c.Name] {
			continue
		}
		seen[c.Name] = true
		parts = append(parts, c.Name+"="+c.Value)
	}
	return strings.Join(parts, "; ")
}

func parseCookieHeader(raw string) [][2]string {
	clean := strings.TrimSpace(raw)
	if len(clean) >= 7 && strings.EqualFold(clean[:7], "cookie:") {
		clean = strings.TrimSpace(clean[7:])
	}
	clean = strings.NewReplacer("\r", " ", "\n", " ").Replace(clean)
	var out [][2]string
	for _, part := range strings.Split(clean, ";") {
		name, value, ok := strings.Cut(part, "=")
		name = strings.TrimSpace(name)
		if !ok || isIgnoredCookie(name) {
			continue
		}
		out = append(out, [2]string{name, strings.TrimSpace(value)})
	}
	return out
}

func isChallengeResponse(status int, headers map[string]string, body []byte) bool {
	for k, v := range headers {
		if strings.EqualFold(k, "cf-mitigated") && strings.Contains(strings.ToLower(v), "challenge") {
			return true
		}
	}
	if status != 403 && status != 503 && !(status == 200 && len(body) < 16384) {
		return false
	}
	limit := len(body)
	if limit > 65536 {
		limit = 65536
	}
	sample := strings.ToLower(string(body[:limit]))
	if strings.Contains(sample, "<title>just a moment") || strings.Contains(sample, "challenge-error-text") || strings.Contains(sample, "enable javascript and cookies to continue") {
		return true
	}
	return (status == 403 || status == 503) && (strings.Contains(sample, "cf-browser-verification") || strings.Contains(sample, "cf_chl_opt") || strings.Contains(sample, "checking your browser before accessing"))
}
