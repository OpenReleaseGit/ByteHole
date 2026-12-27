//go:build windows

package main

import (
	"bufio"
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"strings"
	"sync"
	"time"
)

const (
	siteBrowserFlag    = "--site-browser"
	maxHelperReplySize = 32 << 20 // 32 MiB JSON line cap for large pages
)

// webviewBridge runs WebView2 site fetches and interactive sign-in windows in dedicated
// helper subprocesses (ByteHole.exe --site-browser ...) so each WebView2 instance owns a
// clean main STA thread, never contends with ByteHole's main UI window, and can always be
// canceled or torn down cleanly without hanging "Waiting for browser...".
type webviewBridge struct {
	dataPath string

	opMu   sync.Mutex
	closed bool
	worker *siteBrowserWorker

	uaMu sync.RWMutex
	ua   string
}

type siteBrowserWorker struct {
	cmd    *exec.Cmd
	stdin  io.WriteCloser
	stdout *bufio.Reader
	stderr *cappedBuffer
	done   chan error
}

type cappedBuffer struct {
	mu  sync.Mutex
	buf bytes.Buffer
	max int
}

func (c *cappedBuffer) Write(p []byte) (int, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.buf.Len() < c.max {
		remain := c.max - c.buf.Len()
		if len(p) > remain {
			c.buf.Write(p[:remain])
		} else {
			c.buf.Write(p)
		}
	}
	return len(p), nil
}

func (c *cappedBuffer) String() string {
	c.mu.Lock()
	defer c.mu.Unlock()
	return strings.TrimSpace(c.buf.String())
}

func newWebViewBridge(dataPath string) *webviewBridge {
	return &webviewBridge{dataPath: dataPath}
}

func (b *webviewBridge) UserAgent() string {
	b.uaMu.RLock()
	defer b.uaMu.RUnlock()
	return b.ua
}

func (b *webviewBridge) setUserAgent(ua string) {
	ua = strings.TrimSpace(ua)
	if ua == "" {
		return
	}
	b.uaMu.Lock()
	b.ua = ua
	b.uaMu.Unlock()
}

func (b *webviewBridge) Close() {
	b.opMu.Lock()
	defer b.opMu.Unlock()
	b.closed = true
	b.stopWorkerLocked()
}

func (b *webviewBridge) helperExe() (string, error) {
	exe, err := os.Executable()
	if err != nil {
		return "", fmt.Errorf("could not locate ByteHole executable: %w", err)
	}
	return exe, nil
}

func (b *webviewBridge) startWorkerLocked() (*siteBrowserWorker, error) {
	if b.closed {
		return nil, errors.New("site browser bridge is closed")
	}
	if b.worker != nil {
		select {
		case <-b.worker.done:
			b.worker = nil
		default:
			return b.worker, nil
		}
	}
	exe, err := b.helperExe()
	if err != nil {
		return nil, err
	}
	cmd := exec.Command(exe, siteBrowserFlag, "worker", "--data", b.dataPath)
	stdin, err := cmd.StdinPipe()
	if err != nil {
		return nil, err
	}
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		_ = stdin.Close()
		return nil, err
	}
	stderr := &cappedBuffer{max: 4096}
	cmd.Stderr = stderr
	if err := cmd.Start(); err != nil {
		_ = stdin.Close()
		return nil, fmt.Errorf("could not start site browser worker: %w", err)
	}
	w := &siteBrowserWorker{
		cmd:    cmd,
		stdin:  stdin,
		stdout: bufio.NewReaderSize(stdout, 64*1024),
		stderr: stderr,
		done:   make(chan error, 1),
	}
	go func() {
		w.done <- cmd.Wait()
	}()
	b.worker = w
	return w, nil
}

func (b *webviewBridge) stopWorkerLocked() {
	w := b.worker
	if w == nil {
		return
	}
	b.worker = nil
	_, _ = w.stdin.Write([]byte("{\"op\":\"quit\"}\n"))
	_ = w.stdin.Close()
	select {
	case <-w.done:
		return
	case <-time.After(2 * time.Second):
	}
	if w.cmd.Process != nil {
		_ = w.cmd.Process.Kill()
	}
	select {
	case <-w.done:
	case <-time.After(2 * time.Second):
	}
}

func (b *webviewBridge) killWorkerLocked() {
	w := b.worker
	if w == nil {
		return
	}
	b.worker = nil
	_ = w.stdin.Close()
	if w.cmd.Process != nil {
		_ = w.cmd.Process.Kill()
	}
	select {
	case <-w.done:
	case <-time.After(2 * time.Second):
	}
}

func (b *webviewBridge) Fetch(ctx context.Context, req bridgeRequest) (bridgeResponse, error) {
	b.opMu.Lock()
	defer b.opMu.Unlock()

	if b.closed {
		return bridgeResponse{}, errors.New("site browser bridge is closed")
	}

	payload, err := json.Marshal(siteBrowserPacket{Op: "fetch", Fetch: &req})
	if err != nil {
		return bridgeResponse{}, err
	}
	payload = append(payload, '\n')

	for attempt := 0; attempt < 2; attempt++ {
		w, err := b.startWorkerLocked()
		if err != nil {
			return bridgeResponse{}, err
		}
		if _, err := w.stdin.Write(payload); err != nil {
			b.killWorkerLocked()
			if attempt == 0 {
				continue
			}
			return bridgeResponse{}, fmt.Errorf("could not send request to site browser: %w", err)
		}

		type readResult struct {
			line []byte
			err  error
		}
		ch := make(chan readResult, 1)
		go func() {
			line, rerr := readLineLimited(w.stdout, maxHelperReplySize)
			ch <- readResult{line: line, err: rerr}
		}()

		select {
		case <-ctx.Done():
			b.killWorkerLocked()
			return bridgeResponse{}, ctx.Err()
		case res := <-ch:
			if res.err != nil {
				detail := w.stderr.String()
				b.killWorkerLocked()
				if attempt == 0 && errors.Is(res.err, io.EOF) {
					continue
				}
				if detail != "" {
					return bridgeResponse{}, fmt.Errorf("site browser exited unexpectedly: %s", detail)
				}
				return bridgeResponse{}, fmt.Errorf("site browser failed: %w", res.err)
			}
			var reply siteBrowserReply
			if err := json.Unmarshal(res.line, &reply); err != nil {
				b.killWorkerLocked()
				return bridgeResponse{}, fmt.Errorf("invalid site browser response: %w", err)
			}
			if reply.Error != "" {
				return bridgeResponse{}, errors.New(reply.Error)
			}
			if reply.Fetch == nil {
				return bridgeResponse{}, errors.New("site browser returned an empty response")
			}
			b.setUserAgent(reply.Fetch.UserAgent)
			return *reply.Fetch, nil
		}
	}
	return bridgeResponse{}, errors.New("site browser could not complete the request")
}

func (b *webviewBridge) SignIn(ctx context.Context, req signInRequest) (signInResponse, error) {
	b.opMu.Lock()
	defer b.opMu.Unlock()

	if b.closed {
		return signInResponse{}, errors.New("site browser bridge is closed")
	}

	// Shut down any idle background fetch worker first so the interactive sign-in subprocess
	// gets exclusive, lock-free access to the shared SiteBrowser profile folder.
	b.stopWorkerLocked()

	exe, err := b.helperExe()
	if err != nil {
		return signInResponse{}, err
	}

	payload, err := json.Marshal(siteBrowserPacket{Op: "signin", SignIn: &req})
	if err != nil {
		return signInResponse{}, err
	}
	payload = append(payload, '\n')

	// Do NOT set SysProcAttr{HideWindow: true}: that puts SW_HIDE into STARTUPINFO and can
	// suppress the interactive sign-in window's initial ShowWindow call.
	cmd := exec.CommandContext(ctx, exe, siteBrowserFlag, "signin", "--data", b.dataPath)
	cmd.Stdin = bytes.NewReader(payload)
	var stdout bytes.Buffer
	stderr := &cappedBuffer{max: 4096}
	cmd.Stdout = &stdout
	cmd.Stderr = stderr

	runErr := cmd.Run()
	if ctx.Err() != nil {
		return signInResponse{}, ctx.Err()
	}

	raw := strings.TrimSpace(stdout.String())
	if raw != "" {
		// Read the last non-empty JSON line in case anything else was written.
		lines := strings.Split(raw, "\n")
		var reply siteBrowserReply
		var parseErr error
		for i := len(lines) - 1; i >= 0; i-- {
			line := strings.TrimSpace(lines[i])
			if line == "" {
				continue
			}
			parseErr = json.Unmarshal([]byte(line), &reply)
			if parseErr == nil {
				break
			}
		}
		if parseErr == nil {
			if reply.Error != "" {
				return signInResponse{}, errors.New(reply.Error)
			}
			if reply.SignIn != nil {
				b.setUserAgent(reply.SignIn.UserAgent)
				return *reply.SignIn, nil
			}
		}
	}

	detail := stderr.String()
	if detail != "" {
		return signInResponse{}, fmt.Errorf("browser sign-in could not start WebView2: %s", detail)
	}
	if runErr != nil {
		return signInResponse{}, fmt.Errorf("browser sign-in closed unexpectedly: %w", runErr)
	}
	return signInResponse{}, errors.New("browser sign-in returned no session data")
}

func readLineLimited(r *bufio.Reader, limit int) ([]byte, error) {
	var out []byte
	for {
		chunk, isPrefix, err := r.ReadLine()
		if len(chunk) > 0 {
			if len(out)+len(chunk) > limit {
				return nil, errors.New("site browser response exceeded size limit")
			}
			out = append(out, chunk...)
		}
		if err != nil {
			if errors.Is(err, io.EOF) && len(out) > 0 {
				return out, nil
			}
			return nil, err
		}
		if !isPrefix {
			return out, nil
		}
	}
}
