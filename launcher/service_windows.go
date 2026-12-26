package main

import (
	"encoding/json"
	"fmt"
	"io"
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
)

// startService starts the download service, through the guard when that is installed. It returns the service's output
// and what tells it to save and leave, which waits until it has.
func startService(dir string, items []string, bridge *siteBridge) (output io.Reader, quit func(), err error) {
	if programDir() != "" {
		if output, quit, err = startGuarded(items, bridge); err == nil {
			return output, quit, nil
		}
		// Without the guard ByteHole still runs. The service notices, and tells the user if its folder is locked.
	}
	service := exec.Command(engine.Program(dir), engine.Arguments(dir, false, items)...)
	service.SysProcAttr = &syscall.SysProcAttr{HideWindow: true}
	service.Env = bridge.Env(os.Environ())
	stdin, err := service.StdinPipe()
	if err != nil {
		return nil, nil, err
	}
	stdout, err := service.StdoutPipe()
	if err != nil {
		return nil, nil, err
	}
	if err := service.Start(); err != nil {
		return nil, nil, err
	}
	return stdout, func() {
		stdin.Close()
		done := make(chan struct{})
		go func() { service.Wait(); close(done) }()
		select {
		case <-done:
		case <-time.After(15 * time.Second):
			service.Process.Kill()
		}
	}, nil
}

func startGuarded(items []string, bridge *siteBridge) (io.Reader, func(), error) {
	wait := 2 * time.Second
	pipe, err := winio.DialPipe(engine.Pipe, &wait)
	for end := time.Now().Add(15 * time.Second); err != nil; pipe, err = winio.DialPipe(engine.Pipe, &wait) {
		if time.Now().After(end) {
			return nil, nil, err
		}
		if err := wakeGuard(); err != nil {
			return nil, nil, err
		}
		time.Sleep(200 * time.Millisecond)
	}
	for i, item := range items {
		// The guard starts the service in another folder than this one.
		if full, err := filepath.Abs(item); err == nil && !strings.HasPrefix(strings.ToLower(item), "magnet:") {
			items[i] = full
		}
	}
	request, _ := json.Marshal(engine.Request{Items: items, BridgeURL: bridge.URL(), BridgeToken: bridge.Token()})
	if _, err := pipe.Write(append(request, '\n')); err != nil {
		pipe.Close()
		return nil, nil, err
	}
	ended := make(chan struct{})
	reader, writer := io.Pipe()
	go func() {
		io.Copy(writer, pipe)
		writer.Close()
		close(ended)
	}()
	return reader, func() {
		go io.Copy(io.Discard, reader)
		pipe.Write([]byte("quit\n"))
		select {
		case <-ended:
		case <-time.After(20 * time.Second):
		}
		pipe.Close()
	}, nil
}

// wakeGuard starts the guard. The installer allowed everyone who uses this PC to do that.
func wakeGuard() error {
	manager, err := windows.OpenSCManager(nil, nil, windows.SC_MANAGER_CONNECT)
	if err != nil {
		return err
	}
	defer windows.CloseServiceHandle(manager)
	name, _ := syscall.UTF16PtrFromString(engine.Service)
	service, err := windows.OpenService(manager, name, windows.SERVICE_START)
	if err != nil {
		return err
	}
	defer windows.CloseServiceHandle(service)
	if err := windows.StartService(service, 0, nil); err != nil && err != windows.ERROR_SERVICE_ALREADY_RUNNING {
		return err
	}
	return nil
}

// programDir is the folder an administrator installed ByteHole in, or "".
func programDir() string {
	key, err := registry.OpenKey(registry.LOCAL_MACHINE, engine.Key, registry.QUERY_VALUE)
	if err != nil {
		return ""
	}
	defer key.Close()
	dir, _, _ := key.GetStringValue("Program")
	return dir
}

func guardDir() (string, error) {
	programs, err := windows.KnownFolderPath(windows.FOLDERID_ProgramFiles, 0)
	if err != nil {
		return "", fmt.Errorf("Windows has no Program Files folder: %w", err)
	}
	return filepath.Join(programs, "ByteHole Guard"), nil
}
