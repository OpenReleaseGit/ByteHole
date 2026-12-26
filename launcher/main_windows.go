// Greedy Torrent launcher: one exe that carries the Java runtime and the app.
// It unpacks both to %LOCALAPPDATA%\GreedyTorrent on first use, then starts the app and exits.
package main

import (
	"archive/zip"
	"bytes"
	"crypto/sha256"
	_ "embed"
	"encoding/hex"
	"fmt"
	"io"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"unsafe"
)

// The runtime is kept apart from the app so an update leaves javaw.exe, and the firewall rule that names it, in place.
//
//go:embed runtime.zip
var runtimeZip []byte

//go:embed app.zip
var appZip []byte

func main() {
	if err := launch(); err != nil {
		title, _ := syscall.UTF16PtrFromString("Greedy Torrent")
		text, _ := syscall.UTF16PtrFromString("Greedy Torrent could not start.\n\n" + err.Error())
		const iconError = 0x10
		syscall.NewLazyDLL("user32.dll").NewProc("MessageBoxW").Call(0, uintptr(unsafe.Pointer(text)), uintptr(unsafe.Pointer(title)), iconError)
		os.Exit(1)
	}
}

func launch() error {
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	cache, err := os.UserCacheDir() // %LOCALAPPDATA%
	if err != nil {
		return err
	}
	base := filepath.Join(cache, "GreedyTorrent")
	runtime, err := unpack(base, "runtime", runtimeZip)
	if err != nil {
		return err
	}
	app, err := unpack(base, "app", appZip)
	if err != nil {
		return err
	}

	args := []string{
		"-Xms64m", "-Xmx512m", "-XX:+UseSerialGC",
		"--enable-native-access=ALL-UNNAMED",
		"--sun-misc-unsafe-memory-access=allow",
		"-Dfile.encoding=UTF-8",
		"-Dgreedy.home=" + filepath.Dir(exe),
		"-Dorg.lwjgl.librarypath=" + filepath.Join(app, "native"),
		"-Dlibtorrent4j.jni.path=" + filepath.Join(app, "native", "libtorrent4j.dll"),
		"-cp", filepath.Join(app, "lib", "*"),
		"app.greedy.Main",
	}
	cmd := exec.Command(filepath.Join(runtime, "bin", "javaw.exe"), append(args, os.Args[1:]...)...)
	// Options meant for other Java programs on this PC must not reach ours.
	for _, entry := range os.Environ() {
		name, _, _ := strings.Cut(entry, "=")
		switch strings.ToUpper(name) {
		case "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS", "CLASSPATH":
		default:
			cmd.Env = append(cmd.Env, entry)
		}
	}
	return cmd.Start()
}

// unpack extracts an archive once into a folder named after its contents and returns that folder.
func unpack(base, name string, archive []byte) (string, error) {
	sum := sha256.Sum256(archive)
	target := filepath.Join(base, name+"-"+hex.EncodeToString(sum[:6]))
	if isDir(target) {
		return target, nil
	}
	if err := os.MkdirAll(base, 0o755); err != nil {
		return "", err
	}
	// Extract beside the target and rename, so an interrupted first run never looks finished.
	temp, err := os.MkdirTemp(base, "unpacking-")
	if err != nil {
		return "", err
	}
	defer os.RemoveAll(temp)
	if err := extract(archive, temp); err != nil {
		return "", fmt.Errorf("unpacking %s: %w", name, err)
	}
	if err := os.Rename(temp, target); err != nil && !isDir(target) {
		return "", err
	}
	removeOld(base, name, target)
	return target, nil
}

func extract(archive []byte, into string) error {
	reader, err := zip.NewReader(bytes.NewReader(archive), int64(len(archive)))
	if err != nil {
		return err
	}
	for _, entry := range reader.File {
		if !filepath.IsLocal(entry.Name) {
			return fmt.Errorf("unexpected path %q", entry.Name)
		}
		path := filepath.Join(into, entry.Name)
		if entry.FileInfo().IsDir() {
			continue
		}
		if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
			return err
		}
		if err := writeEntry(entry, path); err != nil {
			return err
		}
	}
	return nil
}

func writeEntry(entry *zip.File, path string) error {
	in, err := entry.Open()
	if err != nil {
		return err
	}
	defer in.Close()
	out, err := os.Create(path)
	if err != nil {
		return err
	}
	if _, err := io.Copy(out, in); err != nil {
		out.Close()
		return err
	}
	return out.Close()
}

// removeOld clears earlier versions. A version that is still running keeps its files locked and is left alone.
func removeOld(base, name, keep string) {
	old, _ := filepath.Glob(filepath.Join(base, name+"-*"))
	for _, dir := range old {
		if dir != keep {
			os.RemoveAll(dir)
		}
	}
}

func isDir(path string) bool {
	info, err := os.Stat(path)
	return err == nil && info.IsDir()
}
