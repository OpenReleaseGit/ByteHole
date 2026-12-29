package main

import (
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"

	"golang.org/x/sys/windows"
)

func put(t *testing.T, dir string, files ...string) {
	t.Helper()
	for _, name := range files {
		path := filepath.Join(dir, name)
		if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
			t.Fatal(err)
		}
		if err := os.WriteFile(path, []byte(name), 0o644); err != nil {
			t.Fatal(err)
		}
	}
}

func expectFiles(t *testing.T, dir string, want ...string) {
	t.Helper()
	var got []string
	filepath.WalkDir(dir, func(path string, entry os.DirEntry, err error) error {
		if err == nil && !entry.IsDir() {
			name, _ := filepath.Rel(dir, path)
			got = append(got, name)
		}
		return nil
	})
	if strings.Join(got, "|") != strings.Join(want, "|") {
		t.Fatalf("%s holds %q, want %q", dir, got, want)
	}
}

func TestCheckDir(t *testing.T) {
	root := t.TempDir()
	if dir, err := checkDir(root); err != nil || dir != filepath.Join(root, appName) {
		t.Fatalf("got %q, %v", dir, err)
	}
	if dir, err := checkDir(filepath.Join(root, "bytehole")); err != nil || dir != filepath.Join(root, "bytehole") {
		t.Fatalf("got %q, %v", dir, err)
	}
	put(t, root, `Mine\ByteHole\app\something.txt`)
	for _, bad := range []string{filepath.Join(root, "Mine"), `\\server\share`, "relative", "", `Q:\Nowhere`} {
		if dir, err := checkDir(bad); err == nil {
			t.Errorf("%q was accepted as %q", bad, dir)
		}
	}
}

func TestBrowse(t *testing.T) {
	root := t.TempDir()
	put(t, root, `Films\a.txt`, `Hidden\b.txt`, `Music\c.txt`, `file.txt`)
	hidden, _ := windows.UTF16PtrFromString(filepath.Join(root, "Hidden"))
	windows.SetFileAttributes(hidden, windows.FILE_ATTRIBUTE_HIDDEN)
	found := browse(filepath.Join(root, "Not", "There"))
	if found.Path != root || found.Parent != filepath.Dir(root) || strings.Join(found.Folders, "|") != "Films|Music" || len(found.Drives) == 0 {
		t.Fatalf("%+v", found)
	}
	if top := browse(`C:\`); top.Path != `C:\` || top.Parent != "" {
		t.Fatalf("%+v", top)
	}
}

func TestTakeOverAndForgetLeaveOtherFilesAlone(t *testing.T) {
	portable, local := t.TempDir(), t.TempDir()
	p, data := places{local: local}, filepath.Join(portable, dataName)
	put(t, data, `Film\film.mkv`, `running.lock`, `settings.properties`, `song.mp3`, `torrents\deep\b.resume`, `windows-before.json`, `chatgpt.dat`, `voice\model\voice.bin`, `tunnel\cloudflared.exe`)
	if err := p.replacePortable(`C:\Elsewhere`, []string{portable}); err != nil {
		t.Fatal(err)
	}
	expectFiles(t, p.data(), `chatgpt.dat`, `settings.properties`, `torrents\deep\b.resume`, `tunnel\cloudflared.exe`, `voice\model\voice.bin`, `windows-before.json`)
	expectFiles(t, data, `Film\film.mkv`, `song.mp3`)
	if err := forget(p.data(), "windows-before.json"); err != nil {
		t.Fatal(err)
	}
	expectFiles(t, p.data(), `windows-before.json`)
	if err := forget(p.data()); err != nil || isDir(p.data()) {
		t.Fatal("the empty data folder is still there", err)
	}
}

// With downloads in the installed app and in a portable copy, none may be lost.
func TestTakeOverJoinsTwoLists(t *testing.T) {
	portable := t.TempDir()
	p, data := places{local: t.TempDir()}, filepath.Join(portable, dataName)
	put(t, p.data(), `settings.properties`, `torrents\a`, `both.txt`, `windows-before.json`, blockedName)
	put(t, data, `settings.properties`, `torrents\b`, `both.txt`, `windows-before.json`, blockedName)
	write := func(dir, name, text string) { os.WriteFile(filepath.Join(dir, name), []byte(text), 0o644) }
	write(data, "both.txt", "portable")
	write(data, "windows-before.json", "portable")
	write(data, blockedName, "D:\\My films\nE:\\Two\n")
	write(p.data(), blockedName, "C:\\One\r\nD:\\My films\r\n")
	long := time.Now().Add(-time.Hour)
	os.Chtimes(filepath.Join(p.data(), "settings.properties"), long, long)
	if err := p.replacePortable(`C:\Elsewhere`, []string{portable}); err != nil {
		t.Fatal(err)
	}
	expectFiles(t, p.data(), blockedName, `both.txt`, `settings.properties`, `torrents\a`, `torrents\b`, `windows-before.json`)
	read := func(name string) string { text, _ := os.ReadFile(filepath.Join(p.data(), name)); return string(text) }
	if read("both.txt") != "portable" || read("windows-before.json") != "windows-before.json" {
		t.Fatal("the wrong file was kept")
	}
	if got := strings.Join(readLines(filepath.Join(p.data(), blockedName)), "|"); got != `C:\One|D:\My films|E:\Two` {
		t.Fatal(got)
	}
	if isDir(data) {
		t.Fatal("the portable data is still there")
	}
}

func TestDownloadsFolderIsRefused(t *testing.T) {
	local := t.TempDir()
	p := places{local: local}
	put(t, p.data(), "settings.properties")
	for value, want := range map[string]string{`D\:\\Users\\Zo\u00eb\\Downloads`: `D:\Users\Zoë\Downloads\ByteHole`, `D\:\\bytehole`: `D:\bytehole`, `D\:\\`: `D:\ByteHole`} {
		os.WriteFile(filepath.Join(p.data(), "settings.properties"), []byte("#x\r\nother=1\r\ndownloadDir="+value+"\r\n"), 0o644)
		if got := p.downloads(); got != want {
			t.Errorf("%s gives %s, want %s", value, got, want)
		}
	}
}

func TestLeftInPlace(t *testing.T) {
	p := places{local: t.TempDir()}
	if records, _ := p.inPlace(); len(records) > 0 {
		t.Fatal(records)
	}
	put(t, p.data(), "overdrive-applied")
	if _, names := p.inPlace(); len(names) != 1 || names[0] != "Overdrive" {
		t.Fatal(names)
	}
	put(t, p.data(), blockedName, "windows-before.json", "security-scripts.json")
	if _, names := p.inPlace(); names.Error() != "ByteHole couldn't undo Overdrive, the block on scripts and installers and the block on programs in your downloads folder, so nothing was removed yet." {
		t.Fatal(names)
	}
	os.WriteFile(filepath.Join(p.data(), lockedName), []byte("Q:\\Gone\r\n"), 0o644)
	if unlockFolders(filepath.Join(p.data(), lockedName)); isFile(filepath.Join(p.data(), lockedName)) {
		t.Fatal("a folder that no longer exists still counts as locked")
	}
}

func TestSwapInPutsTheOldVersionBackWhenItFails(t *testing.T) {
	dir := t.TempDir()
	put(t, dir, exeName, `app\old.jar`, `runtime\old.dll`, `python\old.dll`, `.new\`+exeName, `.new\app\new.jar`) // no new runtime/python
	if err := swapIn(filepath.Join(dir, ".new"), dir); err == nil {
		t.Fatal("half a program was accepted")
	}
	os.RemoveAll(filepath.Join(dir, ".new"))
	expectFiles(t, dir, exeName, `app\old.jar`, `python\old.dll`, `runtime\old.dll`)

	put(t, dir, `.new\`+exeName, `.new\app\new.jar`, `.new\runtime\new.dll`, `.new\python\new.dll`)
	if err := swapIn(filepath.Join(dir, ".new"), dir); err != nil {
		t.Fatal(err)
	}
	expectFiles(t, dir, exeName, `app\new.jar`, `python\new.dll`, `runtime\new.dll`)
}

func TestUnregisterTakesBackOnlyItsOwnEntries(t *testing.T) {
	if getValue(classesKey+torrentType, "") != "" || getValue(runKey, appName) != "" {
		t.Skip("ByteHole is registered on this PC")
	}
	exe := `C:\Test\ByteHole.exe`
	register(exe)
	setValue(runKey, appName, `"`+exe+`" --tray`)
	unregister(`C:\Other\ByteHole.exe`)
	if !isDefault() || getValue(runKey, appName) == "" || getValue(classesKey+`magnet`, "") == "" {
		t.Fatal("another copy's entries were removed")
	}
	unregister(exe)
	for _, left := range []string{getValue(classesKey+torrentType, ""), getValue(classesKey+magnetType, ""), getValue(classesKey+`magnet`, ""), getValue(classesKey+`.torrent`, ""),
		getValue(runKey, appName), getValue(`Software\RegisteredApplications`, appName), getValue(`Software\`+appName+`\Capabilities`, "ApplicationName")} {
		if left != "" {
			t.Errorf("left behind: %s", left)
		}
	}
}

// The installer's message must close the window even when closing normally only hides it.
func TestQuitMessage(t *testing.T) {
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	window, _, err := user32.NewProc("CreateWindowExW").Call(0, uintptr(utf16("STATIC")), uintptr(utf16("Quit test")), 0x10CF0000, 0, 0, 300, 200, 0, 0, 0, 0)
	if window == 0 {
		t.Fatal(err)
	}
	p := &page{window: window, work: make(chan func(), 8)}
	s := newShell(p, `C:\ByteHole.exe`)
	activeShell = s
	s.oldProc, _, _ = setWindowLongPtr.Call(window, ^uintptr(3), windows.NewCallback(shellProc))
	postMessage.Call(window, wmClose, 0, 0)
	p.run(100 * time.Millisecond)
	if !s.hidden.Load() {
		t.Fatal("closing did not hide the window")
	}
	postMessage.Call(window, uintptr(quitMessage), 0, 0)
	p.run(200 * time.Millisecond)
	if exists, _, _ := user32.NewProc("IsWindow").Call(window); exists != 0 {
		t.Fatal("still there after being asked to quit")
	}
}

// The service must get to save its downloads even when the launcher in front of it is ended.
func TestCloseRunningLetsTheServiceSave(t *testing.T) {
	if len(launchers()) != 0 {
		t.Skip("ByteHole is running on this PC")
	}
	dir := t.TempDir()
	self, _ := os.Executable()
	launcher, service, saved := filepath.Join(dir, exeName), filepath.Join(dir, "runtime", "bin", "javaw.exe"), filepath.Join(dir, "saved")
	os.MkdirAll(filepath.Dir(service), 0o755)
	if copyFile(self, launcher) != nil || copyFile(self, service) != nil {
		t.Fatal("could not set up")
	}
	command := exec.Command(launcher)
	command.Env = append(os.Environ(), "STAND_IN=launcher", "SERVICE="+service, "SAVED="+saved)
	if err := command.Start(); err != nil {
		t.Fatal(err)
	}
	go command.Wait()
	p := places{local: t.TempDir()}
	if !waitFor(10*time.Second, func() bool { return len(p.services(dir)) == 1 && isFile(saved+".started") }) {
		t.Fatal("the stand-ins did not start")
	}
	if err := p.closeRunning(dir); err != nil {
		t.Fatal(err)
	}
	if !isFile(saved) {
		t.Fatal("the service was ended before it had saved")
	}
}

// TestMain lets copies of this test program play the launcher and the service.
func TestMain(m *testing.M) {
	switch os.Getenv("STAND_IN") {
	case "launcher":
		service := exec.Command(os.Getenv("SERVICE"))
		service.Env = append(os.Environ(), "STAND_IN=service")
		service.StdinPipe()
		service.Start()
		service.Wait()
	case "service":
		os.WriteFile(os.Getenv("SAVED")+".started", nil, 0o644)
		os.Stdin.Read(make([]byte, 1)) // returns when the launcher is gone
		time.Sleep(2 * time.Second)
		os.WriteFile(os.Getenv("SAVED"), nil, 0o644)
	default:
		os.Exit(m.Run())
	}
}
