package main

import (
	"errors"
	"fmt"
	"io/fs"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strings"
	"syscall"
	"time"
	"unsafe"

	"golang.org/x/sys/windows"
	"golang.org/x/sys/windows/registry"
)

// Installing, updating and removing ByteHole. The program goes where only an administrator can change it, which is
// elevated_windows.go's part. Everything here belongs to the current user: shortcuts, settings and downloads.

const (
	uninstallKey = `Software\Microsoft\Windows\CurrentVersion\Uninstall\` + appName
	approvedKey  = `Software\Microsoft\Windows\CurrentVersion\Explorer\StartupApproved\Run`
	dataName     = "ByteHoleData"
	oldDataName  = "GreedyTorrentData" // from the app's first name
	exeName      = appName + ".exe"
	oldExeName   = "GreedyTorrent.exe"
	blockedName  = "blocked-folders.txt" // the folders programs can't run from
	lockedName   = "locked-folders.txt"  // the folders only ByteHole can change
)

// The records of what the app changed in Windows. Each exists exactly while its change is in place.
var changes = []struct{ record, name string }{
	{"windows-before.json", "Overdrive"},
	{"overdrive-applied", "Overdrive"}, // still there when the record above was lost
	{"security-scripts.json", "the block on scripts and installers"},
	{"security-unscanned.json", "the Defender exception"},
	{lockedName, "the lock on your ByteHole folder"},
	{blockedName, "the block on programs in your downloads folder"},
}

// What the installer puts in its folder. Removing ByteHole deletes these and nothing else there.
var installed = []string{exeName, "app", "runtime", "python"}

// What the app keeps in its data folder: these folders, and files of these kinds next to them. Copying and removing
// go by this list, so a download someone saved in there is never touched. Add to it when the app stores something new.
var (
	dataFolders = []string{"torrents", "inbox", "voice", "plugins", "update", "tunnel"}
	dataKinds   = []string{".properties", ".state", ".txt", ".json", ".ps1", ".log", ".lock", ".dat", ".tmp"}
)

var version = "0.0.0" // set by build.sh

// places are the folders of the current user that installing touches.
type places struct{ local, programs, desktop, shared string }

func findPlaces() (p places, err error) {
	for _, want := range []struct {
		id *windows.KNOWNFOLDERID
		to *string
	}{{windows.FOLDERID_LocalAppData, &p.local}, {windows.FOLDERID_Programs, &p.programs}, {windows.FOLDERID_Desktop, &p.desktop},
		{windows.FOLDERID_ProgramFiles, &p.shared}} {
		if *want.to, err = windows.KnownFolderPath(want.id, windows.KF_FLAG_CREATE); err != nil {
			return p, err
		}
	}
	return p, nil
}

func (p places) data() string  { return filepath.Join(p.local, dataName) }
func (p places) cache() string { return filepath.Join(p.local, appName) }
func (p places) shortcuts() []string {
	return []string{filepath.Join(p.programs, appName+".lnk"), filepath.Join(p.desktop, appName+".lnk")}
}

// installedAt returns the folder ByteHole is installed in, or "".
func installedAt() string {
	if dir := getValue(uninstallKey, "InstallLocation"); dir != "" && isFile(filepath.Join(dir, exeName)) {
		return dir
	}
	return ""
}

func (p places) defaultDir() string { return filepath.Join(p.shared, appName) }

// oldDir is where version 2.8 went. An update moves it, because any program could change it there.
func (p places) oldDir() string { return filepath.Join(p.local, "Programs", appName) }

// checkDir turns the folder the user picked into the one to install in, or says why it can't be used.
func checkDir(picked string) (string, error) {
	dir := filepath.Clean(strings.TrimSpace(picked))
	if len(filepath.VolumeName(dir)) != 2 || !filepath.IsAbs(dir) {
		return "", errors.New("Pick a folder on one of this PC's drives.")
	}
	if !strings.EqualFold(filepath.Base(dir), appName) {
		dir = filepath.Join(dir, appName) // never spread the program's files among someone's own
	}
	if !isFile(filepath.Join(dir, exeName)) {
		for _, name := range installed {
			if _, err := os.Lstat(filepath.Join(dir, name)); err == nil {
				return "", errors.New("That folder already holds other files. Pick a different one.")
			}
		}
	}
	if p, err := findPlaces(); err == nil {
		// Programs are blocked from running in there, ByteHole's own included.
		if downloads := p.downloads(); strings.EqualFold(dir, downloads) || within(dir, downloads) {
			return "", errors.New("Your downloads go in that folder. Pick a different one for the program.")
		}
	}
	existing := dir
	for !isDir(existing) {
		if existing == filepath.Dir(existing) {
			return "", errors.New("That drive isn't available.")
		}
		existing = filepath.Dir(existing)
	}
	if !keepsPermissions(dir) {
		return "", errors.New("That drive can't protect the program's files. Pick a different one.")
	}
	var free uint64
	path, _ := syscall.UTF16PtrFromString(existing)
	if need := payloadSize() * 5 / 4; windows.GetDiskFreeSpaceEx(path, &free, nil, nil) == nil && free < need {
		return "", fmt.Errorf("That drive is too full. ByteHole needs %d MB.", need>>20)
	}
	return dir, nil
}

// ---- Copies that are running ----

type process struct {
	id   uint32
	path string
}

func processes() (all []process) {
	snapshot, err := windows.CreateToolhelp32Snapshot(windows.TH32CS_SNAPPROCESS, 0)
	if err != nil {
		return nil
	}
	defer windows.CloseHandle(snapshot)
	entry := windows.ProcessEntry32{}
	entry.Size = uint32(unsafe.Sizeof(entry))
	for err = windows.Process32First(snapshot, &entry); err == nil; err = windows.Process32Next(snapshot, &entry) {
		handle, err := windows.OpenProcess(windows.PROCESS_QUERY_LIMITED_INFORMATION, false, entry.ProcessID)
		if err != nil { // another user's, or Windows' own
			continue
		}
		buffer := make([]uint16, 1024)
		size := uint32(len(buffer))
		if windows.QueryFullProcessImageName(handle, 0, &buffer[0], &size) == nil {
			all = append(all, process{entry.ProcessID, windows.UTF16ToString(buffer[:size])})
		}
		windows.CloseHandle(handle)
	}
	return all
}

// launchers finds running copies of ByteHole, installed or portable, other than this process.
func launchers() (found []process) {
	for _, p := range processes() {
		name := filepath.Base(p.path)
		if p.id != uint32(os.Getpid()) && (strings.EqualFold(name, exeName) || strings.EqualFold(name, oldExeName)) {
			found = append(found, p)
		}
	}
	return found
}

// services finds the download services that belong to them.
func (p places) services(dir string) (found []process) {
	for _, one := range processes() {
		if within(one.path, filepath.Join(p.data(), "tunnel")) || strings.EqualFold(filepath.Base(one.path), "javaw.exe") && (within(one.path, p.cache()) ||
			within(one.path, filepath.Join(p.local, "GreedyTorrent")) || dir != "" && within(one.path, filepath.Join(dir, "runtime"))) {
			found = append(found, one)
		}
	}
	return found
}

func within(path, dir string) bool {
	return strings.HasPrefix(strings.ToLower(path), strings.ToLower(filepath.Clean(dir))+`\`)
}

func terminate(all []process) {
	for _, p := range all {
		if handle, err := windows.OpenProcess(windows.PROCESS_TERMINATE, false, p.id); err == nil {
			windows.TerminateProcess(handle, 0)
			windows.CloseHandle(handle)
		}
	}
}

// waitFor checks a condition until it holds or the time is up.
func waitFor(limit time.Duration, done func() bool) bool {
	for end := time.Now().Add(limit); ; time.Sleep(150 * time.Millisecond) {
		if done() {
			return true
		}
		if time.Now().After(end) {
			return false
		}
	}
}

// closeRunning asks ByteHole to quit and waits until its downloads are saved.
func (p places) closeRunning(dir string) error {
	window := func() uintptr {
		found, _, _ := findWindow.Call(uintptr(utf16(windowClass)), uintptr(utf16(appName)))
		return found
	}
	if at := window(); at != 0 {
		postMessage.Call(at, uintptr(quitMessage), 0, 0)
		if waitFor(4*time.Second, func() bool { return window() == 0 }) {
			waitFor(16*time.Second, func() bool { return len(launchers()) == 0 })
		}
	}
	// Versions before 2.4 don't know that message. Ending their window is safe: the service behind it notices, saves
	// and leaves by itself.
	terminate(launchers())
	if !waitFor(20*time.Second, func() bool { return len(p.services(dir)) == 0 }) {
		terminate(p.services(dir))
	}
	if !waitFor(5*time.Second, func() bool { return len(launchers())+len(p.services(dir)) == 0 }) {
		return errors.New("ByteHole is still running. Quit it from the icon next to the clock and try again.")
	}
	return nil
}

// ---- The data folder ----

// dataFiles lists what the app itself keeps in a data folder, relative to it.
func dataFiles(data string) (files []string, err error) {
	err = filepath.WalkDir(data, func(path string, entry fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		name, _ := filepath.Rel(data, path)
		top := !strings.Contains(name, `\`)
		switch {
		case name == ".":
		case entry.IsDir():
			if top && !slices.Contains(dataFolders, strings.ToLower(name)) {
				return filepath.SkipDir
			}
		case !top || slices.Contains(dataKinds, strings.ToLower(filepath.Ext(name))):
			files = append(files, name)
		}
		return nil
	})
	return files, err
}

// forget deletes the app's own files from a data folder, and the folder too if that leaves it empty.
func forget(data string, keep ...string) error {
	files, err := dataFiles(data)
	if errors.Is(err, fs.ErrNotExist) {
		return nil
	}
	var problems []error
	for _, name := range files {
		if !slices.Contains(keep, name) {
			problems = append(problems, retry(func() error { return os.Remove(filepath.Join(data, name)) }))
		}
	}
	for _, folder := range dataFolders {
		removeEmpty(filepath.Join(data, folder))
	}
	os.Remove(data)
	return errors.Join(append(problems, err)...)
}

// removeEmpty removes a folder and those inside it, as long as they hold no files.
func removeEmpty(dir string) {
	entries, _ := os.ReadDir(dir)
	for _, entry := range entries {
		if entry.IsDir() {
			removeEmpty(filepath.Join(dir, entry.Name()))
		}
	}
	os.Remove(dir)
}

// ---- Installing ----

type installOptions struct {
	Dir      string `json:"dir"`
	Desktop  bool   `json:"desktop"`
	Language string `json:"language"`

	portables func() []string // the older copies to replace
}

// report tells the window what is happening and how far along it is, from 0 to 1.
type report func(what string, progress float64)

func (p places) install(options installOptions, say report) error {
	say("Asking for your permission", 0.02)
	previous := installedAt()
	dir, err := checkDir(options.Dir)
	if err != nil {
		return err
	}
	portables := options.portables() // before closing them, since a running copy gives away where it is
	// Unpacking comes first, so ByteHole is only closed once the new version is ready.
	if err := asAdministrator("install", dir, nil, say, func() error { return p.closeRunning(previous) }); err != nil {
		return err
	}
	exe := filepath.Join(dir, exeName)
	if previous != "" && !strings.EqualFold(previous, dir) && isDir(previous) {
		removeProgram(previous)
	}
	say("Adding shortcuts", 0.86)
	for i, path := range p.shortcuts() {
		if i == 0 || options.Desktop {
			if err := makeShortcut(path, exe, dir, "Torrent downloader built for speed"); err != nil {
				return fmt.Errorf("the shortcut could not be made: %w", err)
			}
		} else {
			os.Remove(path)
		}
	}
	setValue(uninstallKey, "DisplayName", appName)
	setValue(uninstallKey, "DisplayVersion", version)
	setValue(uninstallKey, "Publisher", appName)
	setValue(uninstallKey, "DisplayIcon", exe)
	setValue(uninstallKey, "InstallLocation", dir)
	setValue(uninstallKey, "InstallDate", time.Now().Format("20060102"))
	setValue(uninstallKey, "UninstallString", `"`+exe+`" --uninstall`)
	setValue(uninstallKey, "QuietUninstallString", `"`+exe+`" --uninstall --quiet`)
	setValue(uninstallKey, "URLInfoAbout", "https://github.com/zodyking/bytehole")
	if key, err := registry.OpenKey(registry.CURRENT_USER, uninstallKey, registry.SET_VALUE); err == nil {
		key.SetDWordValue("EstimatedSize", uint32(payloadSize()>>10))
		key.SetDWordValue("NoModify", 1)
		key.SetDWordValue("NoRepair", 1)
		key.Close()
	}
	if getValue(uninstallKey, "UninstallString") == "" {
		return errors.New("Windows did not let ByteHole add itself to the list of installed apps")
	}
	refreshRegistration(exe) // the torrent app and startup entries may still point at the portable version
	say("Bringing your downloads over", 0.92)
	if err := p.replacePortable(dir, portables); err != nil {
		return fmt.Errorf("the downloads of your older ByteHole could not be brought over: %w", err)
	}
	if err := p.saveLanguage(options.Language); err != nil {
		return fmt.Errorf("the language choice could not be saved: %w", err)
	}
	p.removeUnpacked()
	say("Done", 1)
	return nil
}

var allowedLanguages = map[string]bool{
	"en": true, "es": true, "fr": true, "de": true, "pt": true, "it": true,
	"ru": true, "ja": true, "zh-CN": true, "ko": true, "ar": true, "hi": true,
}

func cleanLanguage(lang string) string {
	if allowedLanguages[lang] {
		return lang
	}
	return "en"
}

// saveLanguage writes the installer's System Language so the first launch uses it. An existing choice is kept.
func (p places) saveLanguage(lang string) error {
	lang = cleanLanguage(lang)
	if err := os.MkdirAll(p.data(), 0o755); err != nil {
		return err
	}
	path := filepath.Join(p.data(), "settings.properties")
	if setting(path, "language") != "" {
		return nil
	}
	file, err := os.OpenFile(path, os.O_CREATE|os.O_WRONLY|os.O_APPEND, 0o644)
	if err != nil {
		return err
	}
	defer file.Close()
	_, err = fmt.Fprintf(file, "language=%s\r\n", lang)
	return err
}

// swapIn puts the new program files in place, and the old ones back if that fails halfway.
func swapIn(draft, dir string) error {
	old := filepath.Join(dir, ".old")
	os.RemoveAll(old)
	if err := os.MkdirAll(old, 0o755); err != nil {
		return err
	}
	defer os.RemoveAll(old)
	var undo []func()
	move := func(from, to string) error {
		err := retry(func() error { return os.Rename(from, to) })
		if err == nil {
			undo = append(undo, func() { os.Rename(to, from) })
		}
		return err
	}
	for _, name := range installed {
		err := move(filepath.Join(dir, name), filepath.Join(old, name))
		if err == nil || errors.Is(err, fs.ErrNotExist) {
			err = move(filepath.Join(draft, name), filepath.Join(dir, name))
		}
		if err != nil {
			slices.Reverse(undo)
			for _, step := range undo {
				step()
			}
			return err
		}
	}
	return nil
}

// removeUnpacked clears the copies of the app that the portable version unpacked into the user profile.
func (p places) removeUnpacked() {
	for _, pattern := range []string{"runtime-*", "app-*", "unpacking-*"} {
		found, _ := filepath.Glob(filepath.Join(p.cache(), pattern))
		for _, dir := range found {
			os.RemoveAll(dir)
		}
	}
	os.RemoveAll(filepath.Join(p.local, "GreedyTorrent"))
}

// retry gives virus scanners and closing programs a moment to let go of a file. A missing file needs no waiting.
func retry(try func() error) (err error) {
	for range 12 {
		if err = try(); err == nil || errors.Is(err, fs.ErrNotExist) {
			return err
		}
		time.Sleep(250 * time.Millisecond)
	}
	return err
}

// ---- Removing ----

// leftInPlace means Windows still has changes that ByteHole made, because the administrator prompt was declined or
// something refused to be undone. Nothing has been removed at that point.
type leftInPlace []string

func (names leftInPlace) Error() string {
	text := names[0]
	if last := len(names) - 1; last > 0 {
		text = strings.Join(names[:last], ", ") + " and " + names[last]
	}
	return "ByteHole couldn't undo " + text + ", so nothing was removed yet."
}

type removeOptions struct {
	Forget bool `json:"forget"` // also delete the download list and settings
	Leave  bool `json:"leave"`  // remove ByteHole even if some of its changes in Windows can't be undone
}

// inPlace lists the records of the changes ByteHole made in Windows that are still there, and what they are called.
func (p places) inPlace() (records []string, names leftInPlace) {
	for _, change := range changes {
		if isFile(filepath.Join(p.data(), change.record)) {
			records = append(records, change.record)
			if !slices.Contains(names, change.name) {
				names = append(names, change.name)
			}
		}
	}
	return records, names
}

func (p places) uninstall(dir string, options removeOptions, say report) error {
	say("Closing ByteHole", 0.02)
	if err := p.closeRunning(dir); err != nil {
		return err
	}
	say("Asking for your permission", 0.05)
	more := []string{"--data", p.data()}
	if options.Leave {
		more = append(more, "--leave")
	}
	var keep []string
	// The changes in Windows go before anything is deleted, because undoing them needs the app's own scripts and records.
	err := asAdministrator("remove", dir, more, say, func() error {
		records, names := p.inPlace()
		if keep = records; len(names) > 0 && !options.Leave {
			return names
		}
		return nil
	})
	if err != nil {
		return err
	}
	say("Removing ByteHole from Windows", 0.8)
	unregister(filepath.Join(dir, exeName))
	for _, path := range p.shortcuts() {
		os.Remove(path)
	}
	retry(func() error { return os.RemoveAll(p.cache()) })
	if options.Forget {
		say("Forgetting your list and settings", 0.85)
		// Whatever stays in place in Windows keeps its record, the only way to undo it later.
		if err := forget(p.data(), keep...); err != nil {
			return fmt.Errorf("some settings could not be deleted: %w", err)
		}
	}
	deleteTree(uninstallKey) // last, so a removal that failed can be tried again
	say("Done", 1)
	return nil
}

func removeProgram(dir string) error {
	var problems []error
	for _, name := range append([]string{".new", ".old"}, installed...) {
		problems = append(problems, retry(func() error { return os.RemoveAll(filepath.Join(dir, name)) }))
	}
	os.Remove(dir) // only when nothing else is in it
	return errors.Join(problems...)
}

func hiddenCommand(program string, arguments ...string) *exec.Cmd {
	command := exec.Command(program, arguments...)
	command.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
	return command
}

// unregister takes back everything register and the startup switch wrote, unless it now belongs to another copy.
func unregister(exe string) {
	ours := func(command string) bool {
		return strings.Contains(strings.ToLower(command), strings.ToLower(`"`+exe+`"`))
	}
	if ours(getValue(runKey, appName)) {
		deleteValue(runKey, appName)
		deleteValue(approvedKey, appName)
	}
	if ours(getValue(classesKey+`magnet\shell\open\command`, "")) {
		deleteTree(classesKey + `magnet`)
	}
	if !ours(getValue(classesKey+torrentType+`\shell\open\command`, "")) {
		return
	}
	deleteTree(classesKey + torrentType)
	deleteTree(classesKey + magnetType)
	if getValue(classesKey+`.torrent`, "") == torrentType {
		deleteValue(classesKey+`.torrent`, "")
	}
	deleteValue(classesKey+`.torrent\OpenWithProgids`, torrentType)
	deleteValue(`Software\RegisteredApplications`, appName)
	deleteTree(`Software\` + appName)
	shChangeNotify.Call(0x08000000, 0, 0, 0) // SHCNE_ASSOCCHANGED
}

func deleteValue(path, name string) {
	if key, err := registry.OpenKey(registry.CURRENT_USER, path, registry.SET_VALUE); err == nil {
		key.DeleteValue(name)
		key.Close()
	}
}

func deleteTree(path string) {
	if key, err := registry.OpenKey(registry.CURRENT_USER, path, registry.ENUMERATE_SUB_KEYS); err == nil {
		names, _ := key.ReadSubKeyNames(-1)
		key.Close()
		for _, name := range names {
			deleteTree(path + `\` + name)
		}
		registry.DeleteKey(registry.CURRENT_USER, path)
	}
}
