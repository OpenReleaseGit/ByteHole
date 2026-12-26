package engine

import (
	"slices"
	"testing"
)

func TestBridgeEnvironment(t *testing.T) {
	base := []string{"PATH=/usr/bin", "JAVA_TOOL_OPTIONS=-Xmx1g", BridgeURLEnv + "=http://127.0.0.1:1", BridgeTokenEnv + "=0123456789abcdef"}
	token := "0123456789abcdef0123456789abcdef"

	got := BridgeEnvironment(base, "http://127.0.0.1:43210", token)
	if slices.Contains(got, "JAVA_TOOL_OPTIONS=-Xmx1g") {
		t.Fatalf("expected JAVA_TOOL_OPTIONS stripped: %v", got)
	}
	if !slices.Contains(got, BridgeURLEnv+"=http://127.0.0.1:43210") {
		t.Fatalf("missing bridge URL in %v", got)
	}
	if !slices.Contains(got, BridgeTokenEnv+"="+token) {
		t.Fatalf("missing bridge token in %v", got)
	}
	if slices.Contains(got, BridgeURLEnv+"=http://127.0.0.1:1") {
		t.Fatalf("stale bridge URL not stripped: %v", got)
	}

	for _, bad := range []string{"http://example.com:8080", "https://127.0.0.1:8080", "http://127.0.0.1:8080/path", "http://127.0.0.1:0", "http://[::1]:8080"} {
		rejected := BridgeEnvironment([]string{"A=1"}, bad, token)
		if len(rejected) != 1 || rejected[0] != "A=1" {
			t.Fatalf("expected %q to be rejected, got %v", bad, rejected)
		}
	}
	if rejected := BridgeEnvironment([]string{"A=1"}, "http://127.0.0.1:8080", "short"); len(rejected) != 1 {
		t.Fatalf("expected short token rejected, got %v", rejected)
	}
	if rejected := BridgeEnvironment([]string{"A=1"}, "http://127.0.0.1:8080", "not-hex-zzzzzzzzzzzzzzzz"); len(rejected) != 1 {
		t.Fatalf("expected non-hex token rejected, got %v", rejected)
	}
}

func TestArgumentsIncludePythonAndUpdater(t *testing.T) {
	args := Arguments(`C:\Program Files\ByteHole`, true, []string{"magnet:?xt=urn:btih:abc"})
	hasPython, hasUpdater, hasGuarded := false, false, false
	for _, a := range args {
		if a == `-Dbytehole.python=C:\Program Files\ByteHole/python/python.exe` || a == `-Dbytehole.python=C:\Program Files\ByteHole\python\python.exe` {
			hasPython = true
		}
		if a == "-Dbytehole.updater=true" {
			hasUpdater = true
		}
		if a == "-Dbytehole.guarded=true" {
			hasGuarded = true
		}
	}
	if !hasPython || !hasUpdater || !hasGuarded {
		t.Fatalf("missing expected JVM flags in %v", args)
	}
}
