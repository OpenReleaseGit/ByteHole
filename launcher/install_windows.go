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

// Installing, updating and removing ByteHole. It installs for the current user, so none of it needs an administrator;
// only undoing Overdrive and some of the security settings does, because they apply to the whole PC.

const (
	uninstallKey = `Software\Microsoft\Windows\CurrentVersion\Uninstall\` + appName
	approvedKey  = `Software\Microsoft\Windows\CurrentVersion\Explorer\StartupApproved\Run`
	dataName     = "ByteHoleData"
	oldDataName  = "GreedyTorrentData" // from the app's first name
	exeName      = appName + ".exe"
	oldExeName   = "GreedyTorrent.exe"
	blockedName  = "blocked-folders.txt" // the folders programs can't run from
)

// The records of what the app changed in Windows. Each exists exactly while its change is in place, and the last one is
// the only one that can be undone without an administrator.
var changes = []struct{ record, name string }{
	{"windows-before.json", "Overdrive"},
	{"security-scripts.json", "the block on scripts and installers"},
	{"security-unscanned.json", "the Defender exception"},
	{blockedName, "the block on programs in your downloads folder"},
}

// What the installer puts in its folder. Removing ByteHole deletes these and nothing else there.
var installed = []string{exeName, "app", "runtime"}

// What the app keeps in its data folder: these folders, and files of these kinds next to them. Copying and removing
// go by this list, so a download someone saved in there is never touched. Add to it when the app stores something new.
var (
	dataFolders = []string{"torrents", "inbox", "voice"}
	dataKinds   = []string{".properties", ".state", ".txt", ".json", ".ps1", ".log", ".lock", ".dat", ".tmp"}
)

var version = "0.0.0" // set by build.sh

// places are the folders of the current user that installing touches.
type places struct{ local, programs, desktop string }

func findPlaces() (p places, err error) {
	for _, want := range []struct {
		id *windows.KNOWNFOLDERID
		to *string
	}{{windows.FOLDERID_LocalAppData, &p.local}, {windows.FOLDERID_Programs, &p.programs}, {windows.FOLDERID_Desktop, &p.desktop}} {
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

func (p places) defaultDir() string { return filepath.Join(p.local, "Programs", appName) }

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
	probe, err := os.MkdirTemp(existing, "bytehole-")
	if err != nil {
		return "", errors.New("Windows doesn't let ByteHole save there. Pick a folder of your own.")
	}
	os.Remove(probe)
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
		if strings.EqualFold(filepath.Base(one.path), "javaw.exe") && (within(one.path, p.cache()) ||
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
	Dir     string `json:"dir"`
	Desktop bool   `json:"desktop"`

	portables func() []string // the older copies to replace
}

// report tells the window what is happening and how far along it is, from 0 to 1.
type report func(what string, progress float64)

func (p places) install(options installOptions, say report) error {
	say("Closing ByteHole", 0.02)
	previous := installedAt()
	dir, err := checkDir(options.Dir)
	if err != nil {
		return err
	}
	portables := options.portables() // before closing them, since a running copy gives away where it is
	if err := p.closeRunning(previous); err != nil {
		return err
	}
	draft := filepath.Join(dir, ".new")
	os.RemoveAll(draft)
	if err := os.MkdirAll(draft, 0o755); err != nil {
		return err
	}
	defer os.RemoveAll(draft)
	if err := extract(payload, draft, func(done float64) { say("Unpacking", 0.05+0.75*done) }); err != nil {
		return err
	}
	say("Moving in", 0.82)
	if err := swapIn(draft, dir); err != nil {
		return err
	}
	exe := filepath.Join(dir, exeName)
	if previous != "" && !strings.EqualFold(previous, dir) {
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
	p.removeUnpacked()
	say("Done", 1)
	return nil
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
			records, names = append(records, change.record), append(names, change.name)
		}
	}
	return records, names
}

// needsPermission reports whether undoing the changes brings up the administrator prompt.
func (p places) needsPermission() bool {
	records, _ := p.inPlace()
	return len(records) > 0 && records[0] != blockedName
}

func (p places) uninstall(dir string, options removeOptions, say report) error {
	say("Closing ByteHole", 0.05)
	if err := p.closeRunning(dir); err != nil {
		return err
	}
	// Before anything is deleted, because undoing needs the app's own scripts and records.
	if records, _ := p.inPlace(); len(records) > 0 {
		say("Taking back ByteHole's changes in Windows", 0.2)
		p.unblockFolders()
		if records, _ = p.inPlace(); len(records) > 0 && !options.Leave {
			p.undoAsAdministrator(dir)
		}
	}
	keep, names := p.inPlace()
	if len(names) > 0 && !options.Leave {
		return names
	}
	say("Removing ByteHole from Windows", 0.5)
	unregister(filepath.Join(dir, exeName))
	for _, path := range p.shortcuts() {
		os.Remove(path)
	}
	say("Deleting the program", 0.6)
	if err := removeProgram(dir); err != nil {
		return fmt.Errorf("some files could not be deleted: %w", err)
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

// unblockFolders lets programs run again in the folders where the app stopped them, and forgets those that worked.
func (p places) unblockFolders() {
	list := filepath.Join(p.data(), blockedName)
	var left []string
	for _, folder := range readLines(list) {
		if isDir(folder) && hiddenCommand("icacls.exe", folder, "/remove:d", "*S-1-1-0", "/q").Run() != nil {
			left = append(left, folder)
		}
	}
	if len(left) == 0 {
		os.Remove(list)
	} else {
		writeLines(list, left)
	}
}

// undoAsAdministrator runs undo.ps1, which takes back the rest after a single administrator prompt.
func (p places) undoAsAdministrator(dir string) {
	arguments := fmt.Sprintf(`-NoProfile -ExecutionPolicy Bypass -File "%s" -Data "%s" -Program "%s"`,
		filepath.Join(dir, "app", "undo.ps1"), p.data(), filepath.Join(dir, "runtime", "bin", "javaw.exe"))
	hiddenCommand("powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
		"try { Start-Process powershell.exe -Verb RunAs -WindowStyle Hidden -Wait -ArgumentList '"+strings.ReplaceAll(arguments, "'", "''")+"' } catch { exit 5 }").Run()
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
