// Package engine knows how the download service is started. The launcher and the guard both start it.
package engine

import (
	"path/filepath"
	"strings"
)

const (
	// Pipe is where the guard takes requests to start the download service.
	Pipe = `\\.\pipe\ByteHole.Guard`
	// Service is the guard's name in Windows.
	Service = "ByteHoleGuard"
	// Key is where the installer notes, for administrators only to change, which folder the program is in.
	Key = `Software\ByteHole`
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
		case "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS", "CLASSPATH":
		default:
			kept = append(kept, entry)
		}
	}
	return kept
}

// Request is the one line the launcher sends the guard. Everything after it means "save and leave".
type Request struct {
	Items []string `json:"items"`
}
