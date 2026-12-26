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

func TestCarryOverAndForgetLeaveOtherFilesAlone(t *testing.T) {
	portable, local := t.TempDir(), t.TempDir()
	p := places{local: local}
	put(t, portable, `ByteHoleData\Film\film.mkv`, `ByteHoleData\running.lock`, `ByteHoleData\settings.properties`, `ByteHoleData\song.mp3`,
		`ByteHoleData\torrents\deep\b.resume`, `ByteHoleData\windows-before.json`)
	if err := p.carryOver(portable); err != nil {
		t.Fatal(err)
	}
	expectFiles(t, local, `ByteHoleData\settings.properties`, `ByteHoleData\torrents\deep\b.resume`, `ByteHoleData\windows-before.json`)
	if err := forget(portableData(portable)); err != nil {
		t.Fatal(err)
	}
	expectFiles(t, portable, `ByteHoleData\Film\film.mkv`, `ByteHoleData\song.mp3`)
	if err := forget(p.data(), snapshotName); err != nil {
		t.Fatal(err)
	}
	expectFiles(t, local, `ByteHoleData\windows-before.json`)
	if err := forget(p.data()); err != nil || isDir(p.data()) {
		t.Fatal("the empty data folder is still there", err)
	}
}

func TestSwapInPutsTheOldVersionBackWhenItFails(t *testing.T) {
	dir := t.TempDir()
	put(t, dir, exeName, `app\old.jar`, `runtime\old.dll`, `.new\`+exeName, `.new\app\new.jar`) // no new runtime
	if err := swapIn(filepath.Join(dir, ".new"), dir); err == nil {
		t.Fatal("half a program was accepted")
	}
	os.RemoveAll(filepath.Join(dir, ".new"))
	expectFiles(t, dir, exeName, `app\old.jar`, `runtime\old.dll`)

	put(t, dir, `.new\`+exeName, `.new\app\new.jar`, `.new\runtime\new.dll`)
	if err := swapIn(filepath.Join(dir, ".new"), dir); err != nil {
		t.Fatal(err)
	}
	expectFiles(t, dir, exeName, `app\new.jar`, `runtime\new.dll`)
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
