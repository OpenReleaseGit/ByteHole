// ByteHole Guard is a small Windows service that starts ByteHole's download service one step more trusted than ordinary
// programs. Windows calls that step "medium plus" integrity. The app marks its download folder with it, and from then on
// Windows itself refuses every change to that folder by programs below it, while reading and copying still work.
//
// The download service still runs as the user who opened ByteHole, without administrator rights. The guard only ever
// starts that one program, from the folder the installer noted. It runs while ByteHole does and stops by itself.
package main

import (
	"bufio"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"strings"
	"sync"
	"time"
	"unicode/utf16"
	"unsafe"

	"bytehole.app/launcher/engine"
	"github.com/Microsoft/go-winio"
	"golang.org/x/sys/windows"
	"golang.org/x/sys/windows/registry"
	"golang.org/x/sys/windows/svc"
)

const (
	mediumPlus = "S-1-16-8448"
	mediumRID  = 0x2000
	plusRID    = 0x2100

	idleTime    = time.Minute      // without anyone connected, before the service stops
	savingTime  = 15 * time.Second // for the download service to save and leave
	requestTime = 10 * time.Second
	longestLine = 1 << 20
)

func main() {
	if err := svc.Run(engine.Service, &guard{clients: map[net.Conn]bool{}}); err != nil { // not started by Windows
		fmt.Fprintln(os.Stderr, "ByteHole starts this service by itself.")
		os.Exit(1)
	}
}

type guard struct {
	mutex    sync.Mutex
	clients  map[net.Conn]bool
	lastSeen time.Time
	work     sync.WaitGroup
	starting sync.Mutex // one at a time, so no process inherits another's pipes
}

func (g *guard) Execute(_ []string, requests <-chan svc.ChangeRequest, status chan<- svc.Status) (bool, uint32) {
	status <- svc.Status{State: svc.StartPending}
	// The signed-in user may connect; no one can from another PC.
	listener, err := winio.ListenPipe(engine.Pipe, &winio.PipeConfig{SecurityDescriptor: "D:P(A;;GA;;;SY)(A;;GRGW;;;IU)"})
	if err != nil {
		return false, 1
	}
	g.lastSeen = time.Now()
	go g.listen(listener)
	status <- svc.Status{State: svc.Running, Accepts: svc.AcceptStop | svc.AcceptShutdown}
	idle := time.NewTicker(10 * time.Second)
	defer idle.Stop()
	for running := true; running; {
		select {
		case request := <-requests:
			switch request.Cmd {
			case svc.Interrogate:
				status <- request.CurrentStatus
			case svc.Stop, svc.Shutdown:
				running = false
			}
		case <-idle.C:
			g.mutex.Lock()
			running = len(g.clients) > 0 || time.Since(g.lastSeen) < idleTime
			g.mutex.Unlock()
		}
	}
	status <- svc.Status{State: svc.StopPending, WaitHint: uint32((savingTime + 5*time.Second).Milliseconds())}
	listener.Close()
	g.mutex.Lock()
	for client := range g.clients {
		client.Close()
	}
	g.mutex.Unlock()
	g.work.Wait()
	return false, 0
}

func (g *guard) listen(listener net.Listener) {
	for {
		client, err := listener.Accept()
		if err != nil {
			return
		}
		g.mutex.Lock()
		g.clients[client] = true
		g.mutex.Unlock()
		g.work.Go(func() {
			if err := g.serve(client); err != nil {
				fmt.Fprintf(client, "BYTEHOLE_GUARD %s\n", strings.ReplaceAll(err.Error(), "\n", " "))
			}
			client.Close()
			g.mutex.Lock()
			delete(g.clients, client)
			g.lastSeen = time.Now()
			g.mutex.Unlock()
		})
	}
}

// serve starts the download service for one launcher and connects the two until either is done.
func (g *guard) serve(client net.Conn) error {
	client.SetReadDeadline(time.Now().Add(requestTime))
	input := bufio.NewReader(io.LimitReader(client, longestLine))
	line, err := input.ReadBytes('\n')
	if err != nil {
		return err
	}
	client.SetReadDeadline(time.Time{})
	var request engine.Request
	if err := json.Unmarshal(line, &request); err != nil {
		return err
	}
	token, err := trustedToken(client)
	if err != nil {
		return err
	}
	defer token.Close()
	key, err := registry.OpenKey(registry.LOCAL_MACHINE, engine.Key, registry.QUERY_VALUE)
	if err != nil {
		return errors.New("the installation is incomplete")
	}
	dir, _, err := key.GetStringValue("Program")
	key.Close()
	if err != nil {
		return err
	}
	g.starting.Lock()
	process, stdin, stdout, err := start(token, dir, request)
	g.starting.Unlock()
	if err != nil {
		return err
	}
	defer windows.CloseHandle(process)
	ended := make(chan struct{})
	go func() {
		input.ReadByte() // a word from the launcher, or its end
		stdin.Close()    // tells the download service to save and leave
		if state, _ := windows.WaitForSingleObject(process, uint32(savingTime.Milliseconds())); state != windows.WAIT_OBJECT_0 {
			windows.TerminateProcess(process, 1)
		}
		close(ended)
	}()
	if _, err := io.Copy(client, stdout); err != nil {
		io.Copy(io.Discard, stdout) // the launcher is gone, but the service may still have something to say while it saves
	}
	stdout.Close()
	client.Close() // it has left by itself
	<-ended
	return nil
}

// trustedToken makes the identity for the download service: that of the user who is connected, one step more trusted.
func trustedToken(client net.Conn) (windows.Token, error) {
	pipe, ok := client.(interface{ Fd() uintptr })
	if !ok {
		return 0, errors.New("unexpected connection")
	}
	var id, session uint32
	if err := windows.GetNamedPipeClientProcessId(windows.Handle(pipe.Fd()), &id); err != nil {
		return 0, err
	}
	process, err := windows.OpenProcess(windows.PROCESS_QUERY_LIMITED_INFORMATION, false, id)
	if err != nil {
		return 0, err
	}
	defer windows.CloseHandle(process)
	var caller windows.Token
	if err := windows.OpenProcessToken(process, windows.TOKEN_QUERY, &caller); err != nil {
		return 0, err
	}
	defer caller.Close()
	// A sandboxed program, such as part of a browser, must not get out of its sandbox this way.
	if level, err := integrity(caller); err != nil || level < mediumRID {
		return 0, errors.New("this program may not start ByteHole")
	}
	if err := windows.ProcessIdToSessionId(id, &session); err != nil {
		return 0, err
	}
	var user windows.Token
	if err := windows.WTSQueryUserToken(session, &user); err != nil {
		return 0, err
	}
	defer user.Close()
	who, err := caller.GetTokenUser()
	if err != nil {
		return 0, err
	}
	owner, err := user.GetTokenUser()
	if err != nil {
		return 0, err
	}
	if !windows.EqualSid(who.User.Sid, owner.User.Sid) {
		return 0, errors.New("this program belongs to someone else")
	}
	var token windows.Token
	if err := windows.DuplicateTokenEx(user, windows.MAXIMUM_ALLOWED, nil, windows.SecurityIdentification, windows.TokenPrimary, &token); err != nil {
		return 0, err
	}
	if level, err := integrity(token); err == nil && level >= plusRID {
		return token, nil // with User Account Control off, everything is more trusted than this already
	}
	sid, err := windows.StringToSid(mediumPlus)
	if err == nil {
		label := windows.Tokenmandatorylabel{Label: windows.SIDAndAttributes{Sid: sid, Attributes: windows.SE_GROUP_INTEGRITY}}
		err = windows.SetTokenInformation(token, windows.TokenIntegrityLevel, (*byte)(unsafe.Pointer(&label)), label.Size())
	}
	if err != nil {
		token.Close()
		return 0, err
	}
	return token, nil
}

func integrity(token windows.Token) (uint32, error) {
	buffer := make([]byte, 256)
	var size uint32
	if err := windows.GetTokenInformation(token, windows.TokenIntegrityLevel, &buffer[0], uint32(len(buffer)), &size); err != nil {
		return 0, err
	}
	sid := (*windows.Tokenmandatorylabel)(unsafe.Pointer(&buffer[0])).Label.Sid
	return sid.SubAuthority(uint32(sid.SubAuthorityCount()) - 1), nil
}

// start runs the download service on the user's desktop and returns the ends of its pipes.
func start(token windows.Token, dir string, request engine.Request) (process windows.Handle, stdin, stdout *os.File, err error) {
	childIn, stdin, err := pipe(true)
	if err != nil {
		return 0, nil, nil, err
	}
	defer windows.CloseHandle(childIn)
	childOut, stdout, err := pipe(false)
	if err != nil {
		stdin.Close()
		return 0, nil, nil, err
	}
	defer windows.CloseHandle(childOut)
	defer func() {
		if err != nil {
			stdin.Close()
			stdout.Close()
		}
	}()
	entries, err := token.Environ(false)
	if err != nil {
		return 0, nil, nil, err
	}
	var environment []uint16
	for _, entry := range engine.BridgeEnvironment(entries, request.BridgeURL, request.BridgeToken) {
		environment = append(append(environment, utf16.Encode([]rune(entry))...), 0)
	}
	environment = append(environment, 0)
	program := engine.Program(dir)
	command, err := windows.UTF16PtrFromString(windows.ComposeCommandLine(append([]string{program}, engine.Arguments(dir, true, request.Items)...)))
	if err != nil {
		return 0, nil, nil, err
	}
	path, err := windows.UTF16PtrFromString(program)
	if err != nil {
		return 0, nil, nil, err
	}
	folder, err := windows.UTF16PtrFromString(dir)
	if err != nil {
		return 0, nil, nil, err
	}
	desktop, _ := windows.UTF16PtrFromString(`winsta0\default`)
	info := windows.StartupInfo{Desktop: desktop, Flags: windows.STARTF_USESTDHANDLES | windows.STARTF_USESHOWWINDOW, StdInput: childIn, StdOutput: childOut}
	info.Cb = uint32(unsafe.Sizeof(info))
	var made windows.ProcessInformation
	if err = windows.CreateProcessAsUser(token, path, command, nil, nil, true, windows.CREATE_UNICODE_ENVIRONMENT, &environment[0], folder, &info, &made); err != nil {
		return 0, nil, nil, err
	}
	windows.CloseHandle(made.Thread)
	return made.Process, stdin, stdout, nil
}

// pipe returns a pipe with one end for the new process to inherit and one for the guard, who writes to it or reads.
func pipe(writes bool) (child windows.Handle, ours *os.File, err error) {
	var read, write windows.Handle
	if err = windows.CreatePipe(&read, &write, nil, 0); err != nil {
		return 0, nil, err
	}
	child, mine := write, read
	if writes {
		child, mine = read, write
	}
	if err = windows.SetHandleInformation(child, windows.HANDLE_FLAG_INHERIT, windows.HANDLE_FLAG_INHERIT); err != nil {
		windows.CloseHandle(read)
		windows.CloseHandle(write)
		return 0, nil, err
	}
	return child, os.NewFile(uintptr(mine), "pipe"), nil
}
