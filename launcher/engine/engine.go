// Package engine knows how the download service is started. The launcher and the guard both start it.
package engine

import (
	"net/url"
	"path/filepath"
	"strconv"
	"strings"
)

const (
	// Pipe is where the guard takes requests to start the download service.
	Pipe = `\\.\pipe\ByteHole.Guard`
	// Service is the guard's name in Windows.
	Service = "ByteHoleGuard"
	// Key is where the installer notes, for administrators only to change, which folder the program is in.
	Key = `Software\ByteHole`

	// BridgeURLEnv and BridgeTokenEnv pass the launcher's local WebView2 bridge address and bearer token to the Java service.
	BridgeURLEnv   = "BYTEHOLE_BRIDGE_URL"
	BridgeTokenEnv = "BYTEHOLE_BRIDGE_TOKEN"
)

// Program returns the program file of the download service.
func Program(dir string) string { return filepath.Join(dir, "runtime", "bin", "javaw.exe") }

// Arguments returns what it is started with. The items are torrent files and magnet links to add.
func Arguments(dir string, guarded bool, items []string) []string {
	app := filepath.Join(dir, "app")
	arguments := []string{
		"-Xms64m", "-Xmx512m", "-XX:+UseSerialGC",
		"--enable-native-access=ALL-UNNAMED",
		"--sun-misc-unsafe-memory-access=allow",
		"-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8",
		"-Dbytehole.program=" + dir,
		"-Dbytehole.python=" + filepath.Join(dir, "python", "python.exe"),
		"-Dbytehole.updater=true",
		"-Dlibtorrent4j.jni.path=" + filepath.Join(app, "native", "libtorrent4j.dll"),
	}
	if guarded {
		arguments = append(arguments, "-Dbytehole.guarded=true")
	}
	return append(append(arguments, "-cp", filepath.Join(app, "lib", "*"), "app.bytehole.Main"), items...)
}

// Environment leaves out options meant for other Java programs on this PC, which must not reach ours.
func Environment(all []string) (kept []string) {
	for _, entry := range all {
		name, _, _ := strings.Cut(entry, "=")
		switch strings.ToUpper(name) {
		case "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS", "CLASSPATH", BridgeURLEnv, BridgeTokenEnv:
		default:
			kept = append(kept, entry)
		}
	}
	return kept
}

// BridgeEnvironment appends the validated loopback bridge address and bearer token to an environment list.
func BridgeEnvironment(base []string, rawURL, token string) []string {
	out := Environment(base)
	if !ValidBridgeURL(rawURL) || !ValidBridgeToken(token) {
		return out
	}
	return append(out, BridgeURLEnv+"="+rawURL, BridgeTokenEnv+"="+token)
}

// ValidBridgeURL reports whether rawURL is strictly an HTTP 127.0.0.1:<port> loopback origin with no path or query.
func ValidBridgeURL(rawURL string) bool {
	u, err := url.Parse(rawURL)
	if err != nil || u.Scheme != "http" || u.User != nil || u.Path != "" || u.RawQuery != "" || u.Fragment != "" {
		return false
	}
	if u.Hostname() != "127.0.0.1" {
		return false
	}
	port, err := strconv.Atoi(u.Port())
	return err == nil && port > 0 && port <= 65535
}

// ValidBridgeToken reports whether token is a non-empty hexadecimal secret of reasonable length.
func ValidBridgeToken(token string) bool {
	if len(token) < 16 || len(token) > 128 {
		return false
	}
	for i := 0; i < len(token); i++ {
		c := token[i]
		if !((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')) {
			return false
		}
	}
	return true
}

// Request is the one line the launcher sends the guard. Everything after it means "save and leave".
type Request struct {
	Items       []string `json:"items"`
	BridgeURL   string   `json:"bridgeUrl,omitempty"`
	BridgeToken string   `json:"bridgeToken,omitempty"`
}
