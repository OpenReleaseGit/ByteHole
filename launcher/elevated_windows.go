package main

import (
	"bufio"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"time"

	"bytehole.app/launcher/engine"
	"github.com/Microsoft/go-winio"
	"golang.org/x/sys/windows"
	"golang.org/x/sys/windows/registry"
	"golang.org/x/sys/windows/svc"
	"golang.org/x/sys/windows/svc/mgr"
)

// Setup's window runs without administrator rights. For the program folder and the guard it starts a second copy of
// itself, which brings up the one administrator prompt, and the two talk over a pipe.

const goAhead = "go\n"

// message is one line from that copy: how far along it is, that it waits for a go-ahead, or how it ended.
type message struct {
	What     string  `json:"what,omitempty"`
	Progress float64 `json:"progress,omitempty"`
	Waiting  bool    `json:"waiting,omitempty"`
	Done     bool    `json:"done,omitempty"`
	Problem  string  `json:"problem,omitempty"`
}

// ---- The window's side ----

// asAdministrator runs a job in an administrator copy of this program. Whenever the job waits, next decides whether it
// may go on.
func asAdministrator(job, dir string, more []string, say report, next func() error) error {
	name := fmt.Sprintf(`\\.\pipe\ByteHole.Setup.%d.%d`, os.Getpid(), time.Now().UnixNano())
	user, err := windows.GetCurrentProcessToken().GetTokenUser()
	if err != nil {
		return err
	}
	// Administrators, because the prompt may have been answered with someone else's account.
	listener, err := winio.ListenPipe(name, &winio.PipeConfig{SecurityDescriptor: "D:P(A;;GA;;;BA)(A;;GA;;;SY)(A;;GA;;;" + user.User.Sid.String() + ")"})
	if err != nil {
		return err
	}
	defer listener.Close()
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	command := windows.ComposeCommandLine(append([]string{"--elevated", job, "--pipe", name, "--dir", dir}, more...))
	text := func(value string) *uint16 { return (*uint16)(utf16(value)) }
	if err := windows.ShellExecute(0, text("runas"), text(exe), text(command), text(filepath.Dir(exe)), windows.SW_SHOWNORMAL); err != nil {
		if errors.Is(err, windows.ERROR_CANCELLED) {
			return errors.New("ByteHole needs your permission for this. Nothing was changed.")
		}
		return fmt.Errorf("Windows did not give permission: %w", err)
	}
	connected := make(chan net.Conn, 1)
	go func() {
		if pipe, err := listener.Accept(); err == nil {
			connected <- pipe
		}
	}()
	var pipe net.Conn
	select {
	case pipe = <-connected:
	case <-time.After(time.Minute):
		return errors.New("the part of Setup with administrator rights did not start")
	}
	defer pipe.Close()
	for lines := bufio.NewScanner(pipe); lines.Scan(); {
		var m message
		if err := json.Unmarshal(lines.Bytes(), &m); err != nil {
			return err
		}
		switch {
		case m.Problem != "":
			return errors.New(m.Problem)
		case m.Done:
			return nil
		case m.Waiting:
			if err := next(); err != nil {
				return err // closing the pipe ends the other side
			}
			if _, err := pipe.Write([]byte(goAhead)); err != nil {
				return err
			}
		default:
			say(m.What, m.Progress)
		}
	}
	return errors.New("the part of Setup with administrator rights stopped unexpectedly")
}

// ---- The administrator's side ----

// elevated runs the job this copy was started for.
func elevated(job string, options map[string]string) {
	wait := 10 * time.Second
	pipe, err := winio.DialPipe(options["pipe"], &wait)
	if err != nil {
		os.Exit(1)
	}
	defer pipe.Close()
	tell := func(m message) {
		line, _ := json.Marshal(m)
		pipe.Write(append(line, '\n'))
	}
	say := func(what string, progress float64) { tell(message{What: what, Progress: progress}) }
	pause := func() error {
		tell(message{Waiting: true})
		if line, err := bufio.NewReader(pipe).ReadString('\n'); err != nil || line != goAhead {
			return errors.New("stopped")
		}
		return nil
	}
	dir := options["dir"]
	switch job {
	case "install":
		err = installProgram(dir, say, pause)
	case "remove":
		_, leave := options["leave"]
		err = removeEverything(dir, options["data"], leave, say, pause)
	default:
		err = errors.New("unknown job")
	}
	if err != nil {
		tell(message{Problem: sentence(err)})
		return
	}
	tell(message{Done: true})
}

// installProgram puts the program in a folder only administrators can change, and sets up the guard.
func installProgram(dir string, say report, pause func() error) error {
	if err := protectedDir(dir); err != nil {
		return err
	}
	draft := filepath.Join(dir, ".new")
	os.RemoveAll(draft)
	if err := os.MkdirAll(draft, 0o755); err != nil {
		return err
	}
	defer os.RemoveAll(draft)
	if err := extract(payload, draft, func(done float64) { say("Unpacking", 0.05+0.65*done) }); err != nil {
		return err
	}
	if err := pause(); err != nil { // while the window closes a running ByteHole
		return err
	}
	say("Moving in", 0.74)
	if err := stopGuard(); err != nil {
		return err
	}
	if err := swapIn(draft, dir); err != nil {
		return err
	}
	if before := programDir(); before != "" && !strings.EqualFold(before, dir) {
		removeProgram(before)
	}
	say("Setting up the folder lock", 0.8)
	if err := installGuard(dir); err != nil {
		return fmt.Errorf("the service that locks your ByteHole folder could not be set up: %w", err)
	}
	return nil
}

// protectedDir makes the program folder. Outside Program Files it takes everyone else's right to change it, because
// the guard trusts the program in it.
func protectedDir(dir string) error {
	for at := dir; at != filepath.Dir(at); at = filepath.Dir(at) {
		if info, err := os.Lstat(at); err == nil && info.Mode()&(fs.ModeSymlink|fs.ModeIrregular) != 0 {
			return errors.New("That folder is a link to another one. Pick the real folder.")
		}
	}
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return err
	}
	programs, err := windows.KnownFolderPath(windows.FOLDERID_ProgramFiles, 0)
	if err != nil {
		return err
	}
	if within(dir, programs) {
		return nil
	}
	descriptor, err := windows.SecurityDescriptorFromString("O:BAD:P(A;OICI;FA;;;BA)(A;OICI;FA;;;SY)(A;OICI;0x1200a9;;;BU)")
	if err != nil {
		return err
	}
	owner, _, err := descriptor.Owner()
	if err != nil {
		return err
	}
	acl, _, err := descriptor.DACL()
	if err != nil {
		return err
	}
	return windows.SetNamedSecurityInfo(dir, windows.SE_FILE_OBJECT, windows.OWNER_SECURITY_INFORMATION|
		windows.DACL_SECURITY_INFORMATION|windows.PROTECTED_DACL_SECURITY_INFORMATION, owner, nil, acl, nil)
}

const guardExe = "ByteHoleGuard.exe"

func installGuard(dir string) error {
	home, err := guardDir()
	if err != nil {
		return err
	}
	if err := os.MkdirAll(home, 0o755); err != nil {
		return err
	}
	exe := filepath.Join(home, guardExe)
	if err := retry(func() error { return copyFile(filepath.Join(dir, "app", guardExe), exe) }); err != nil {
		return err
	}
	key, _, err := registry.CreateKey(registry.LOCAL_MACHINE, engine.Key, registry.SET_VALUE)
	if err != nil {
		return err
	}
	defer key.Close()
	if err := key.SetStringValue("Program", dir); err != nil {
		return err
	}
	manager, err := mgr.Connect()
	if err != nil {
		return err
	}
	defer manager.Disconnect()
	config := mgr.Config{StartType: mgr.StartManual, DisplayName: "ByteHole Guard",
		Description: "Lets only ByteHole change the files in your ByteHole folder. It runs while ByteHole is open."}
	service, err := manager.OpenService(engine.Service)
	if err != nil {
		if service, err = manager.CreateService(engine.Service, exe, config); err != nil {
			return err
		}
	}
	defer service.Close()
	// Whoever uses this PC may start it and see whether it runs, nothing more.
	descriptor, err := windows.SecurityDescriptorFromString("D:(A;;CCLCSWRPWPDTLOCRSDRCWDWO;;;SY)(A;;CCDCLCSWRPWPDTLOCRSDRCWDWO;;;BA)(A;;LCRPLORC;;;IU)")
	if err != nil {
		return err
	}
	acl, _, err := descriptor.DACL()
	if err != nil {
		return err
	}
	return windows.SetSecurityInfo(service.Handle, windows.SE_SERVICE, windows.DACL_SECURITY_INFORMATION, nil, nil, acl, nil)
}

// stopGuard stops the service and waits until ByteHole has saved and left.
func stopGuard() error {
	manager, err := mgr.Connect()
	if err != nil {
		return err
	}
	defer manager.Disconnect()
	service, err := manager.OpenService(engine.Service)
	if err != nil {
		return nil // not installed
	}
	defer service.Close()
	stopped := func() bool {
		status, err := service.Query()
		return err == nil && status.State == svc.Stopped
	}
	if stopped() {
		return nil
	}
	service.Control(svc.Stop)
	if !waitFor(30*time.Second, stopped) {
		return errors.New("the ByteHole Guard service did not stop")
	}
	return nil
}

func removeGuard() error {
	if err := stopGuard(); err != nil {
		return err
	}
	manager, err := mgr.Connect()
	if err != nil {
		return err
	}
	defer manager.Disconnect()
	if service, err := manager.OpenService(engine.Service); err == nil {
		err = service.Delete()
		service.Close()
		if err != nil && !errors.Is(err, windows.ERROR_SERVICE_MARKED_FOR_DELETE) {
			return err
		}
	}
	registry.DeleteKey(registry.LOCAL_MACHINE, engine.Key)
	home, err := guardDir()
	if err != nil {
		return err
	}
	err = retry(func() error { return os.Remove(filepath.Join(home, guardExe)) })
	os.Remove(home)
	if errors.Is(err, fs.ErrNotExist) {
		return nil
	}
	return err
}

// removeEverything takes back what ByteHole changed in Windows and, once the window agrees, deletes the program.
func removeEverything(dir, data string, leave bool, say report, pause func() error) error {
	if !isFile(filepath.Join(dir, exeName)) { // never delete anything on the word of a wrong folder
		return errors.New("ByteHole could not be found in " + dir)
	}
	say("Taking back ByteHole's changes in Windows", 0.2)
	unlockFolders(filepath.Join(data, lockedName))
	if !leave {
		undo := exec.Command("powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", filepath.Join(dir, "app", "undo.ps1"),
			"-Data", data, "-Program", filepath.Join(dir, "runtime", "bin", "javaw.exe"))
		undo.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
		undo.Run() // each part that worked has deleted its record
	}
	if err := pause(); err != nil {
		return err
	}
	say("Deleting the program", 0.6)
	if err := removeGuard(); err != nil {
		return fmt.Errorf("the ByteHole Guard service could not be removed: %w", err)
	}
	if err := removeProgram(dir); err != nil {
		return fmt.Errorf("some files could not be deleted: %w", err)
	}
	return nil
}

// unlockFolders takes the lock off the folders the app noted, and forgets those that worked.
func unlockFolders(list string) {
	var left []string
	for _, folder := range readLines(list) {
		if isDir(folder) && isLocked(folder) && setLock(folder, false) != nil {
			left = append(left, folder)
		}
	}
	if len(left) == 0 {
		os.Remove(list)
	} else {
		writeLines(list, left)
	}
}

// keepsPermissions reports whether a drive can protect files at all, which USB sticks often can't.
func keepsPermissions(dir string) bool {
	var flags uint32
	root, _ := syscall.UTF16PtrFromString(filepath.VolumeName(dir) + `\`)
	err := windows.GetVolumeInformation(root, nil, 0, nil, nil, &flags, nil, 0)
	return err == nil && flags&windows.FILE_PERSISTENT_ACLS != 0
}
