package main

import (
	"bytes"
	"context"
	"encoding/base64"
	"encoding/json"
	"errors"
	"net/http"
	"strings"
	"testing"
)

type fakeBackend struct {
	ua      string
	fetchFn func(ctx context.Context, req bridgeRequest) (bridgeResponse, error)
	signFn  func(ctx context.Context, req signInRequest) (signInResponse, error)
	closed  bool
}

func (f *fakeBackend) Fetch(ctx context.Context, req bridgeRequest) (bridgeResponse, error) {
	return f.fetchFn(ctx, req)
}
func (f *fakeBackend) SignIn(ctx context.Context, req signInRequest) (signInResponse, error) {
	return f.signFn(ctx, req)
}
func (f *fakeBackend) UserAgent() string { return f.ua }
func (f *fakeBackend) Close()            { f.closed = true }

func TestSiteBridgeAuthAndValidation(t *testing.T) {
	fb := &fakeBackend{
		ua: "Mozilla/5.0 EdgeTest",
		fetchFn: func(_ context.Context, req bridgeRequest) (bridgeResponse, error) {
			return bridgeResponse{
				Status:     200,
				URL:        req.URL,
				BodyBase64: base64.StdEncoding.EncodeToString([]byte{0xD2, 0xE5, 0xF1, 0xF2}), // "Тест" in windows-1251
				Headers:    map[string]string{"content-type": "text/html; charset=Windows-1251"},
				Cookies:    []bridgeCookie{{Name: "cf_clearance", Value: "tok", Domain: ".rutracker.org", Path: "/", Secure: true, HTTPOnly: true}},
				UserAgent:  "Mozilla/5.0 EdgeTest",
			}, nil
		},
		signFn: func(_ context.Context, req signInRequest) (signInResponse, error) {
			return signInResponse{
				URL: req.URL,
				Cookies: []bridgeCookie{
					{Name: "cf_use_ob", Value: "0"},
					{Name: "cf_clearance", Value: "clear123"},
					{Name: "bb_session", Value: "sess456"},
				},
				UserAgent: "Mozilla/5.0 EdgeTest",
			}, nil
		},
	}

	b, err := startSiteBridge(fb)
	if err != nil {
		t.Fatalf("startSiteBridge failed: %v", err)
	}
	defer b.Close()

	if !strings.HasPrefix(b.URL(), "http://127.0.0.1:") {
		t.Fatalf("expected loopback URL, got %s", b.URL())
	}

	// Missing token -> 403.
	resp, err := http.Get(b.URL() + "/health")
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusForbidden {
		t.Fatalf("expected 403 without token, got %d", resp.StatusCode)
	}

	// Wrong token -> 403.
	req, _ := http.NewRequest(http.MethodGet, b.URL()+"/health", nil)
	req.Header.Set("Authorization", "Bearer wrong")
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusForbidden {
		t.Fatalf("expected 403 with wrong token, got %d", resp.StatusCode)
	}

	// Valid /health -> 200.
	req, _ = http.NewRequest(http.MethodGet, b.URL()+"/health", nil)
	req.Header.Set("Authorization", "Bearer "+b.Token())
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on /health, got %d", resp.StatusCode)
	}

	// Reject non-http URL on /fetch.
	req, _ = http.NewRequest(http.MethodPost, b.URL()+"/fetch", bytes.NewBufferString(`{"url":"file:///etc/passwd","method":"GET"}`))
	req.Header.Set("Authorization", "Bearer "+b.Token())
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusBadRequest {
		t.Fatalf("expected 400 for file:// URL, got %d", resp.StatusCode)
	}

	// Valid /fetch preserves raw windows-1251 bytes and headers.
	req, _ = http.NewRequest(http.MethodPost, b.URL()+"/fetch", bytes.NewBufferString(`{"url":"https://rutracker.org/forum/tracker.php","method":"GET"}`))
	req.Header.Set("Authorization", "Bearer "+b.Token())
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on /fetch, got %d", resp.StatusCode)
	}
	var got bridgeResponse
	if err := json.NewDecoder(resp.Body).Decode(&got); err != nil {
		t.Fatal(err)
	}
	raw, err := base64.StdEncoding.DecodeString(got.BodyBase64)
	if err != nil || !bytes.Equal(raw, []byte{0xD2, 0xE5, 0xF1, 0xF2}) {
		t.Fatalf("raw bytes mismatch: %x err=%v", raw, err)
	}
	if got.Headers["content-type"] != "text/html; charset=Windows-1251" {
		t.Fatalf("unexpected headers: %v", got.Headers)
	}

	// Valid /signin builds cookieHeader while stripping cf_use_ob.
	req, _ = http.NewRequest(http.MethodPost, b.URL()+"/signin", bytes.NewBufferString(`{"url":"https://rutracker.org/forum/login.php"}`))
	req.Header.Set("Authorization", "Bearer "+b.Token())
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("expected 200 on /signin, got %d", resp.StatusCode)
	}
	var signed signInResponse
	if err := json.NewDecoder(resp.Body).Decode(&signed); err != nil {
		t.Fatal(err)
	}
	if signed.CookieHeader != "cf_clearance=clear123; bb_session=sess456" {
		t.Fatalf("unexpected cookieHeader: %q", signed.CookieHeader)
	}

	// Backend errors become 502 JSON errors.
	fb.fetchFn = func(_ context.Context, _ bridgeRequest) (bridgeResponse, error) {
		return bridgeResponse{}, errors.New("webview unavailable")
	}
	req, _ = http.NewRequest(http.MethodPost, b.URL()+"/fetch", bytes.NewBufferString(`{"url":"https://rutracker.org/forum/login.php","method":"GET"}`))
	req.Header.Set("Authorization", "Bearer "+b.Token())
	resp, err = http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	if resp.StatusCode != http.StatusBadGateway {
		t.Fatalf("expected 502 on backend error, got %d", resp.StatusCode)
	}
}

func TestChallengeAndCookieHelpers(t *testing.T) {
	if !isChallengeResponse(403, map[string]string{"cf-mitigated": "challenge"}, []byte("hi")) {
		t.Fatal("expected cf-mitigated header detected")
	}
	if !isChallengeResponse(503, map[string]string{}, []byte("<title>Just a moment...</title>")) {
		t.Fatal("expected 503 Just a moment detected")
	}
	if isChallengeResponse(200, map[string]string{}, []byte("<html><body>normal page</body></html>")) {
		t.Fatal("normal 200 should not be a challenge")
	}
	parsed := parseCookieHeader("Cookie: cf_use_ob=0; bb_session=abc; cf_clearance=xyz")
	if len(parsed) != 2 || parsed[0][0] != "bb_session" || parsed[1][0] != "cf_clearance" {
		t.Fatalf("unexpected parsed cookies: %v", parsed)
	}
}

func TestCookieDomainMatchingAndMerge(t *testing.T) {
	if !cookieMatchesHosts(".rutracker.org", "rutracker.org") {
		t.Fatal("expected .rutracker.org to match rutracker.org")
	}
	if !cookieMatchesHosts("rutracker.org", "www.rutracker.org") {
		t.Fatal("expected rutracker.org to match www.rutracker.org")
	}
	if !cookieMatchesHosts("login.rutracker.org", "rutracker.org") {
		t.Fatal("expected subdomain cookie to match base domain")
	}
	if cookieMatchesHosts(".google.com", "rutracker.org") {
		t.Fatal("google.com must not match rutracker.org")
	}
	if cookieMatchesHosts("other.co.uk", "site.co.uk") {
		t.Fatal("distinct co.uk domains must not match")
	}

	merged := mergeBridgeCookies(
		[]bridgeCookie{
			{Name: "cf_use_ob", Value: "0", Domain: ".rutracker.org"},
			{Name: "cf_clearance", Value: "primary_cf", Domain: ".rutracker.org", HTTPOnly: true, Secure: true},
		},
		[]bridgeCookie{
			{Name: "cf_clearance", Value: "duplicate_cf", Domain: ".rutracker.org"},
			{Name: "bb_session", Value: "sess_http_only", Domain: ".rutracker.org", HTTPOnly: true},
			{Name: "__Secure-1PSID", Value: "google_leak", Domain: ".google.com"},
		},
		"rutracker.org",
	)
	if len(merged) != 2 {
		t.Fatalf("expected 2 merged cookies, got %+v", merged)
	}
	if merged[0].Name != "cf_clearance" || merged[0].Value != "primary_cf" {
		t.Fatalf("unexpected first cookie: %+v", merged[0])
	}
	if merged[1].Name != "bb_session" || merged[1].Value != "sess_http_only" {
		t.Fatalf("unexpected second cookie: %+v", merged[1])
	}
}

func TestSignInHTMLAndErrorDescriptions(t *testing.T) {
	summary, hint := webErrorDescription(10)
	if !strings.Contains(strings.ToLower(summary), "reset") || !strings.Contains(strings.ToLower(hint), "vpn") {
		t.Fatalf("unexpected reset error description: %q / %q", summary, hint)
	}
	dnsSummary, _ := webErrorDescription(13)
	if !strings.Contains(strings.ToLower(dnsSummary), "dns") {
		t.Fatalf("unexpected DNS description: %q", dnsSummary)
	}

	loading := signInLoadingHTML("https://rutracker.org/forum/login.php")
	if !strings.Contains(loading, "#08070F") || !strings.Contains(loading, "rutracker.org") {
		t.Fatalf("loading HTML missing dark theme or host: %s", loading)
	}
	errPage := signInErrorHTML("https://rutracker.org/forum/login.php", 10)
	if !strings.Contains(errPage, "#08070F") || !strings.Contains(errPage, "Try again") || !strings.Contains(errPage, "rutracker.org") {
		t.Fatalf("error HTML missing dark theme, Retry button, or host: %s", errPage)
	}

	pkt := siteBrowserPacket{
		Op:     "signin",
		SignIn: &signInRequest{URL: "https://rutracker.org/forum/login.php", Title: "Sign in to RuTracker"},
	}
	raw, err := json.Marshal(pkt)
	if err != nil {
		t.Fatal(err)
	}
	var roundTripped siteBrowserPacket
	if err := json.Unmarshal(raw, &roundTripped); err != nil {
		t.Fatal(err)
	}
	if roundTripped.Op != "signin" || roundTripped.SignIn == nil || roundTripped.SignIn.URL != pkt.SignIn.URL {
		t.Fatalf("unexpected round-trip packet: %+v", roundTripped)
	}
}
