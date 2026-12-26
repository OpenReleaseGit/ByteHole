package main

import (
	"bufio"
	"debug/buildinfo"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"time"

	"golang.org/x/sys/windows"
)

// Before 2.8, ByteHole was a single file people kept wherever they liked, with its data in a folder next to it. The
// installer finds those copies, takes their downloads and settings over, and deletes them.

const (
	searchDepth = 4
	searchTime  = 6 * time.Second
)

// isPortable tells a portable ByteHole or Greedy Torrent from any other file, by the name its program was built under.
func isPortable(exe string) bool {
	info, err := buildinfo.ReadFile(exe)
	if err != nil || info.Main.Path != "bytehole.app/launcher" && info.Main.Path != "greedy.app/launcher" {
		return false
	}
	for _, setting := range info.Settings {
		if setting.Key == "-tags" && strings.Contains(setting.Value, "setup") {
			return false // an installer
		}
	}
	return !isDir(filepath.Join(filepath.Dir(exe), "runtime")) // an installed copy
}

// portableExes lists the portable copies in a folder.
func portableExes(dir string) (found []string) {
	entries, _ := os.ReadDir(dir)
	for _, entry := range entries {
		name := strings.ToLower(entry.Name())
		if entry.Type().IsRegular() && strings.HasSuffix(name, ".exe") && (strings.HasPrefix(name, "bytehole") || strings.HasPrefix(name, "greedytorrent")) {
			if exe := filepath.Join(dir, entry.Name()); isPortable(exe) {
				found = append(found, exe)
			}
		}
	}
	return found
}

// portableData returns the data folders that portable copies left in a folder.
func portableData(dir string) (found []string) {
	for _, name := range []string{oldDataName, dataName} {
		if data := filepath.Join(dir, name); isFile(filepath.Join(data, "settings.properties")) {
			found = append(found, data)
		}
	}
	return found
}

// findPortables returns every folder with a portable copy or its data. It looks where Windows says the copy is, then in
// the usual places, then for a few seconds through the rest of this PC's drives.
func (p places) findPortables() (found []string) {
	seen := map[string]bool{}
	look := func(dir string) {
		dir = filepath.Clean(dir)
		if key := strings.ToLower(dir); !seen[key] {
			seen[key] = true
			// In the user profile, the data folder is the installed app's own.
			if !strings.EqualFold(dir, p.local) && (len(portableExes(dir)) > 0 || len(portableData(dir)) > 0) {
				found = append(found, dir)
			}
		}
	}
	for _, command := range []string{getValue(runKey, appName), getValue(classesKey+torrentType+`\shell\open\command`, "")} {
		if parts := strings.Split(command, `"`); len(parts) > 1 {
			look(filepath.Dir(parts[1]))
		}
	}
	for _, one := range launchers() {
		look(filepath.Dir(one.path))
	}
	var roots []string
	if exe, err := os.Executable(); err == nil {
		look(filepath.Dir(exe))
	}
	for _, id := range []*windows.KNOWNFOLDERID{windows.FOLDERID_Downloads, windows.FOLDERID_Desktop, windows.FOLDERID_Documents, windows.FOLDERID_Profile} {
		if dir, err := windows.KnownFolderPath(id, 0); err == nil {
			roots = append(roots, dir)
		}
	}
	for _, one := range drives() {
		if one.fixed { // a copy on a USB stick may be meant for another PC
			roots = append(roots, one.Path)
		}
	}
	// Level by level through all of them at once, so a full drive can't use up the time before the likely places are seen.
	deadline := time.Now().Add(searchTime)
	for level := 0; level <= searchDepth && len(roots) > 0; level++ {
		var next []string
		for _, dir := range roots {
			if time.Now().After(deadline) {
				return found
			}
			look(dir)
			for _, name := range visibleFolders(dir) {
				if below := filepath.Join(dir, name); !seen[strings.ToLower(below)] && !skipped(name) {
					next = append(next, below)
				}
			}
		}
		roots = next
	}
	return found
}

// skipped names folders that are large and never hold a portable program.
func skipped(name string) bool {
	return slices.Contains([]string{"windows", "program files", "program files (x86)", "programdata", "node_modules", "steamapps", strings.ToLower(dataName)}, strings.ToLower(name))
}

// replacePortable takes over what the portable copies hold and deletes them. Only the app's own files go: anything
// else in their folders stays, and so does a copy whose downloads could not be taken over.
func (p places) replacePortable(dir string, portables []string) error {
	var sources []string
	for _, portable := range portables {
		sources = append(sources, portableData(portable)...)
	}
	// Oldest first, so the one used last has the final word.
	slices.SortStableFunc(sources, func(a, b string) int { return lastUsed(a).Compare(lastUsed(b)) })
	for _, data := range sources {
		if err := p.takeOver(data); err != nil {
			return err
		}
		forget(data)
	}
	for _, portable := range portables {
		for _, exe := range portableExes(portable) {
			if !strings.EqualFold(filepath.Dir(exe), dir) {
				retry(func() error { return os.Remove(exe) })
			}
		}
	}
	return nil
}

func lastUsed(data string) (last time.Time) {
	for _, name := range []string{"settings.properties", "session.state"} {
		if info, err := os.Stat(filepath.Join(data, name)); err == nil && info.ModTime().After(last) {
			last = info.ModTime()
		}
	}
	return last
}

// takeOver copies a portable copy's downloads and settings into the user profile. If there are some already, the two
// lists become one, and the settings used last are kept.
func (p places) takeOver(from string) error {
	files, err := dataFiles(from)
	if err != nil {
		return err
	}
	to := p.data()
	newer := lastUsed(from).After(lastUsed(to))
	for _, name := range files {
		source, target := filepath.Join(from, name), filepath.Join(to, name)
		info, err := os.Stat(source)
		if err != nil {
			return err
		}
		switch exists := isFile(target); {
		case name == "running.lock":
			continue
		case exists && name == blockedName:
			if err := addLines(source, target); err != nil {
				return err
			}
			continue
		case exists && (!newer || isRecord(name)): // the first record holds this PC's original settings
			continue
		}
		if err := os.MkdirAll(filepath.Dir(target), 0o755); err != nil {
			return err
		}
		// Only a complete copy gets the real name.
		draft := target + ".tmp"
		if err := copyFile(source, draft); err != nil {
			os.Remove(draft)
			return err
		}
		os.Chtimes(draft, info.ModTime(), info.ModTime())
		if err := retry(func() error { return os.Rename(draft, target) }); err != nil {
			os.Remove(draft)
			return err
		}
	}
	return nil
}

func isRecord(name string) bool {
	for _, change := range changes {
		if change.record == name {
			return true
		}
	}
	return false
}

// addLines adds the lines of one file that another lacks.
func addLines(from, to string) error {
	have := readLines(to)
	for _, line := range readLines(from) {
		if !slices.Contains(have, line) {
			have = append(have, line)
		}
	}
	return writeLines(to, have)
}

func readLines(path string) []string {
	text, _ := os.ReadFile(path)
	return strings.FieldsFunc(string(text), func(c rune) bool { return c == '\r' || c == '\n' })
}

func writeLines(path string, lines []string) error {
	return os.WriteFile(path, []byte(strings.Join(lines, "\r\n")+"\r\n"), 0o644)
}

// downloads is the folder the app writes downloads to. Config.java has the same rule.
func (p places) downloads() string {
	dir := setting(filepath.Join(p.data(), "settings.properties"), "downloadDir")
	if dir == "" {
		profile, err := windows.KnownFolderPath(windows.FOLDERID_Profile, 0)
		if err != nil {
			return ""
		}
		dir = filepath.Join(profile, "Downloads")
	}
	if dir = filepath.Clean(dir); strings.EqualFold(filepath.Base(dir), appName) {
		return dir
	}
	return filepath.Join(dir, appName)
}

// setting reads one value from a Java properties file.
func setting(path, name string) string {
	file, err := os.Open(path)
	if err != nil {
		return ""
	}
	defer file.Close()
	for lines := bufio.NewScanner(file); lines.Scan(); {
		key, value, found := strings.Cut(lines.Text(), "=")
		if !found || strings.TrimSpace(key) != name {
			continue
		}
		var text []rune
		for escaped := []rune(value); len(escaped) > 0; escaped = escaped[1:] {
			if escaped[0] == '\\' && len(escaped) > 1 {
				escaped = escaped[1:]
				if escaped[0] == 'u' && len(escaped) > 4 {
					if code, err := strconv.ParseUint(string(escaped[1:5]), 16, 16); err == nil {
						text, escaped = append(text, rune(code)), escaped[4:]
						continue
					}
				}
			}
			text = append(text, escaped[0])
		}
		return string(text)
	}
	return ""
}
