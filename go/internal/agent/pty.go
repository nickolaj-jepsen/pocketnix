package agent

import (
	"bufio"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"os"
	"os/exec"
	"os/user"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
	"unsafe"

	"github.com/creack/pty"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// exitDrain bounds how long output is still forwarded after the session's
// process exits: a background child holding the tty open must not keep the
// tab alive.
const exitDrain = 500 * time.Millisecond

// SessionRing is how many of a session's latest output bytes the agent keeps
// for a reattach; a detached session's older output is dropped.
const SessionRing = 1 << 20

// hangupGrace is how long a hung-up session gets to exit before it's killed.
const hangupGrace = 10 * time.Second

// MaxSessions is [protocol.MaxSessions]; a new session past it is refused with
// [protocol.CodeBusy].
const MaxSessions = protocol.MaxSessions

// terminal is the terminal feature: tabs on a pty, the theme's font and the
// shell history. A tab's session outlives its stream when the app can
// reattach it ([protocol.TerminalReattachVersion]); otherwise each session is
// its stream's.
type terminal struct {
	core agentCore

	mu       sync.Mutex
	sessions map[string]*session
	places   int // places held, at most MaxSessions
}

// place is one of the MaxSessions places, held from before a session starts
// until it's forgotten.
type place struct {
	t        *terminal
	released bool // guarded by t.mu
}

// ptyChunk is the most a pty read or a replay's frame carries.
const ptyChunk = 32 * 1024

// session is one tab's program on a pty, with at most one stream attached.
type session struct {
	id    string
	t     *terminal
	place *place
	// profile and command are what the tab asked for, for a tab the app opens
	// for the session after a restart.
	profile, command string
	cmd              *exec.Cmd
	ptmx             *os.File
	exited           chan struct{} // closed once the program is reaped

	mu     sync.Mutex
	ring   ring
	att    *attachment // nil while detached
	done   bool        // the program exited and its output is all in ring
	status int32
	hungUp bool // the tab is gone: nothing reattaches
	// expiry ends the session when it has been detached for
	// File.DetachedTimeout; nil while attached or with no limit.
	expiry *time.Timer
	// expiries counts the timers armed, so one that fired while a reattach
	// stopped it doesn't act on a later detach's.
	expiries uint64
	// legacy: its stream's app doesn't serve TerminalReattachVersion, so the
	// session is that stream's alone.
	legacy bool
}

// attachment is a pty stream showing a session.
type attachment struct {
	c net.Conn
	w *lockedWriter
	// reattach: the app serves TerminalReattachVersion, so a stream that ends
	// without FrameClose is a lost link, not a hang-up.
	reattach bool
}

func newAttachment(c net.Conn, hello protocol.Hello) *attachment {
	return &attachment{c: c, w: &lockedWriter{w: c}, reattach: hello.Tab != "" || hello.Features[protocol.FeatureTerminal] >= protocol.TerminalReattachVersion}
}

// servePTY runs a login shell for one tab, or reattaches the session the
// Hello names, and serves the stream until it ends.
func (t *terminal) servePTY(c net.Conn, hello protocol.Hello, v int) {
	if hello.Tab != "" {
		t.reattach(c, hello, v)
		return
	}
	cfg := t.core.config()
	prof, ok := cfg.profile(hello.Profile)
	if !ok {
		reject(c, protocol.CodeNotFound, fmt.Sprintf("unknown profile %q", hello.Profile))
		return
	}
	if hello.Command != "" {
		prof.Command = hello.Command
	}
	place := t.reserve()
	if place == nil {
		reject(c, protocol.CodeBusy, fmt.Sprintf("the agent keeps at most %d sessions", MaxSessions))
		return
	}
	cmd, err := sessionCommand(cfg, prof)
	if err != nil {
		place.release()
		rejectErr(c, err)
		return
	}
	tab := newTabID()
	// The compositor reads it from a client's environment to place its windows.
	cmd.Env = append(cmd.Env, "POCKETNIX_TAB="+tab)
	ws := &pty.Winsize{Rows: clampSize(hello.Rows, 24), Cols: clampSize(hello.Cols, 80)}
	ptmx, err := startPTY(cmd, ws)
	if err != nil {
		place.release()
		reject(c, codeOf(err), "start session: "+err.Error())
		return
	}
	a := newAttachment(c, hello)
	h := t.core.hello(v)
	h.Tab = tab
	if protocol.WriteJSON(a.w, h) != nil {
		place.release()
		cmd.Process.Kill()
		cmd.Wait()
		ptmx.Close()
		return
	}
	s := &session{id: tab, t: t, place: place, profile: prof.Name, command: hello.Command, cmd: cmd, ptmx: ptmx, exited: make(chan struct{}), ring: ring{size: SessionRing}, att: a, legacy: !a.reattach}
	t.add(s)
	go s.run(t)
	s.serve(a)
}

// reattach makes c the stream of the session hello names, which first gets
// the session's output from hello's offset on; a stream attached before ends.
func (t *terminal) reattach(c net.Conn, hello protocol.Hello, v int) {
	s := t.session(hello.Tab)
	if s == nil {
		reject(c, protocol.CodeNotFound, fmt.Sprintf("no session %q", hello.Tab))
		return
	}
	a := newAttachment(c, hello)
	s.mu.Lock()
	if s.hungUp {
		s.mu.Unlock()
		reject(c, protocol.CodeNotFound, fmt.Sprintf("session %q is ending", hello.Tab))
		return
	}
	if s.legacy {
		s.mu.Unlock()
		reject(c, protocol.CodeInvalid, fmt.Sprintf("session %q ends with its stream", hello.Tab))
		return
	}
	if hello.Offset < 0 || hello.Offset > s.ring.end {
		end := s.ring.end
		s.mu.Unlock()
		reject(c, protocol.CodeInvalid, fmt.Sprintf("offset %d is outside the session's %d bytes", hello.Offset, end))
		return
	}
	replay, from := s.ring.since(hello.Offset)
	// Output past it goes to a, behind the replay.
	end := s.ring.end
	done, status, old := s.done, s.status, s.att
	// Held until the replay is out: live output waits behind it.
	a.w.mu.Lock()
	if !done {
		s.att = a
		s.stopExpiry()
	}
	s.mu.Unlock()
	if old != nil {
		old.c.Close()
	}
	h := t.core.hello(v)
	h.Tab, h.Offset, h.End = s.id, from, end
	err := protocol.WriteJSON(unlocked{a.w}, h)
	for len(replay) > 0 && err == nil {
		n := min(len(replay), ptyChunk)
		err = protocol.WriteFrame(unlocked{a.w}, protocol.FrameData, replay[:n])
		replay = replay[n:]
	}
	a.w.mu.Unlock()
	if done {
		if err == nil && protocol.WriteFrame(a.w, protocol.FrameExit, protocol.EncodeExit(status)) == nil {
			t.remove(s)
		}
		return
	}
	if err != nil {
		s.lost(a)
		return
	}
	if hello.Rows > 0 && hello.Cols > 0 {
		setsize(s.ptmx, &pty.Winsize{Rows: clampSize(hello.Rows, 24), Cols: clampSize(hello.Cols, 80)})
	}
	s.serve(a)
}

// reserve takes a place for a session about to start, or returns nil when
// none is left. The session holds it until [terminal.remove]; one that doesn't
// start has its place released instead.
func (t *terminal) reserve() *place {
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.places >= MaxSessions {
		return nil
	}
	t.places++
	return &place{t: t}
}

// release gives the place back; releasing it again does nothing.
func (p *place) release() {
	p.t.mu.Lock()
	defer p.t.mu.Unlock()
	p.releaseLocked()
}

// releaseLocked is release with the terminal's mu held.
func (p *place) releaseLocked() {
	if !p.released {
		p.released = true
		p.t.places--
	}
}

func (t *terminal) add(s *session) {
	t.mu.Lock()
	defer t.mu.Unlock()
	if t.sessions == nil {
		t.sessions = map[string]*session{}
	}
	t.sessions[s.id] = s
}

func (t *terminal) session(id string) *session {
	t.mu.Lock()
	defer t.mu.Unlock()
	return t.sessions[id]
}

// remove forgets s and gives its place back in one step, so a session gone
// from the list has left room for another.
func (t *terminal) remove(s *session) {
	t.mu.Lock()
	delete(t.sessions, s.id)
	s.place.releaseLocked()
	t.mu.Unlock()
	s.mu.Lock()
	s.stopExpiry()
	s.mu.Unlock()
}

// startExpiry limits a detached session to File.DetachedTimeout, with s.mu
// held. The limit counts from the detach, and through the program's exit.
func (s *session) startExpiry() {
	d := s.t.core.config().detachedTimeout
	if d <= 0 || s.expiry != nil || s.hungUp {
		return
	}
	s.expiries++
	n := s.expiries
	s.expiry = time.AfterFunc(d, func() { s.expire(n) })
}

// stopExpiry cancels startExpiry's limit, with s.mu held.
func (s *session) stopExpiry() {
	if s.expiry != nil {
		s.expiry.Stop()
		s.expiry = nil
	}
}

// expire ends the session unless a stream has been attached since, or timer n
// isn't the one armed: the way a closed tab does, so a program still running
// is hung up.
func (s *session) expire(n uint64) {
	s.mu.Lock()
	if s.att != nil || s.expiry == nil || s.expiries != n {
		s.mu.Unlock()
		return
	}
	first := s.markHungUp()
	s.mu.Unlock()
	if first {
		s.signalHangup()
	}
	s.t.remove(s)
}

// run forwards the session's output until its program exits, then reports
// the exit to the stream attached, or keeps it for a reattach.
func (s *session) run(t *terminal) {
	outDone := make(chan struct{})
	go func() {
		defer close(outDone)
		s.pump()
	}()
	status := waitStatus(s.cmd.Wait())
	close(s.exited)
	select {
	case <-outDone:
	case <-time.After(exitDrain):
		// A background child still holds the tty: hang it up, as a closed
		// terminal would, which also ends the read.
		s.ptmx.Close()
		<-outDone
	}
	s.ptmx.Close()
	s.mu.Lock()
	s.done, s.status = true, status
	a, keep := s.att, s.att == nil && !s.hungUp
	if keep {
		s.startExpiry()
	}
	s.mu.Unlock()
	if a != nil {
		if protocol.WriteFrame(a.w, protocol.FrameExit, protocol.EncodeExit(status)) != nil && a.reattach {
			// The exit didn't reach the app: kept, it goes to the reattach.
			s.mu.Lock()
			if s.att == a {
				s.att = nil
			}
			keep = s.att == nil && !s.hungUp
			if keep {
				s.startExpiry()
			}
			s.mu.Unlock()
		}
		a.c.Close()
	}
	if !keep {
		t.remove(s)
	}
}

// pump copies the pty's output into the ring and to the stream attached. A
// detached session's program never waits on it.
func (s *session) pump() {
	buf := make([]byte, ptyChunk)
	for {
		n, err := s.ptmx.Read(buf)
		if n > 0 {
			s.mu.Lock()
			s.ring.write(buf[:n])
			a := s.att
			s.mu.Unlock()
			if a != nil && protocol.WriteFrame(a.w, protocol.FrameData, buf[:n]) != nil {
				s.lost(a)
			}
		}
		if err != nil {
			return
		}
	}
}

// serve takes a's frames until its stream ends.
func (s *session) serve(a *attachment) {
	// Only frames follow the Hello, so the reader may read ahead.
	in := bufio.NewReaderSize(a.c, ptyChunk)
	for {
		typ, payload, err := protocol.ReadFrame(in)
		if err != nil {
			s.lost(a)
			return
		}
		switch typ {
		case protocol.FrameData:
			// A failed write is a session ending: its exit still comes.
			s.ptmx.Write(payload)
		case protocol.FrameResize:
			sz, err := protocol.DecodeWinsize(payload)
			if err != nil {
				log.Printf("pty: %v", err)
				continue
			}
			setsize(s.ptmx, &pty.Winsize{Rows: sz.Rows, Cols: sz.Cols, X: sz.X, Y: sz.Y})
		case protocol.FrameClose:
			s.hangup()
		}
	}
}

// lost ends a's stream: an app that can reattach leaves the session
// detached, any other's stream was its tab, so the session is hung up.
func (s *session) lost(a *attachment) {
	s.mu.Lock()
	current := s.att == a
	if current {
		s.att = nil
	}
	// Decided under the same hold as the detach, so run never keeps a session
	// nobody can reattach.
	first := !a.reattach && s.att == nil && s.markHungUp()
	if current && a.reattach {
		s.startExpiry()
	}
	s.mu.Unlock()
	a.c.Close()
	if first {
		s.signalHangup()
	}
}

// hangup ends the session as a closed terminal does, once.
func (s *session) hangup() {
	s.mu.Lock()
	first := s.markHungUp()
	s.mu.Unlock()
	if first {
		s.signalHangup()
	}
}

// markHungUp marks the session's tab gone, with s.mu held; it reports whether
// it was the first to.
func (s *session) markHungUp() bool {
	first := !s.hungUp
	s.hungUp = true
	return first
}

// signalHangup hangs the program up, then kills it if it lingers.
func (s *session) signalHangup() {
	select {
	case <-s.exited:
		return
	default:
	}
	pid := s.cmd.Process.Pid
	hangup(pid)
	// A shell that ignores SIGHUP would keep the session alive with no tab
	// left to end it.
	go func() {
		select {
		case <-s.exited:
		case <-time.After(hangupGrace):
			syscall.Kill(-pid, syscall.SIGKILL)
		}
	}()
}

// ring keeps the last size bytes of a session's output, at their offsets in
// it. It grows to size as output comes, so a quiet session costs little.
type ring struct {
	buf  []byte // byte at offset o is at o % size
	size int
	end  int64 // the bytes ever written
}

func (r *ring) write(p []byte) {
	if len(p) > r.size {
		r.end += int64(len(p) - r.size)
		p = p[len(p)-r.size:]
	}
	if len(r.buf) < r.size {
		// Growing, buf holds offsets [0, end) unless a write skipped past it.
		grow := r.size - len(r.buf)
		if r.end == int64(len(r.buf)) {
			grow = min(grow, len(p))
		}
		if need := len(r.buf) + grow; need > cap(r.buf) {
			b := make([]byte, len(r.buf), min(max(2*cap(r.buf), need, 4096), r.size))
			copy(b, r.buf)
			r.buf = b
		}
		r.buf = r.buf[:len(r.buf)+grow]
	}
	for len(p) > 0 {
		n := copy(r.buf[int(r.end%int64(r.size)):], p)
		p = p[n:]
		r.end += int64(n)
	}
}

// since copies the bytes from off on, or from the oldest kept when off is
// older, and returns where they start.
func (r *ring) since(off int64) ([]byte, int64) {
	off = max(off, r.end-int64(r.size), 0)
	out := make([]byte, 0, r.end-off)
	for o := off; o < r.end; {
		i := int(o % int64(r.size))
		n := min(int64(r.size-i), r.end-o)
		out = append(out, r.buf[i:i+int(n)]...)
		o += n
	}
	return out, off
}

// serveFont sends the theme's font file.
func (t *terminal) serveFont(c net.Conn, _ protocol.Hello, v int) {
	cfg := t.core.config()
	path := cfg.Terminal.Theme.Font
	if path == "" {
		reject(c, protocol.CodeDisabled, "no font configured")
		return
	}
	f, err := configuredFile(userHome(cfg.User), path)
	if err != nil {
		rejectErr(c, err)
		return
	}
	defer f.Close()
	fi, err := f.Stat()
	if err == nil && !fi.Mode().IsRegular() {
		err = fmt.Errorf("font %s is not a regular file", path)
	}
	if err != nil {
		rejectErr(c, err)
		return
	}
	h := t.core.hello(v)
	h.Size = fi.Size()
	if protocol.WriteJSON(c, h) != nil {
		return
	}
	io.CopyN(c, f, fi.Size())
}

// list answers a sessions request with the sessions a reattach can take,
// oldest tab id first.
func (t *terminal) list(protocol.Request) (any, error) {
	t.mu.Lock()
	all := make([]*session, 0, len(t.sessions))
	for _, s := range t.sessions {
		all = append(all, s)
	}
	t.mu.Unlock()
	out := protocol.Sessions{Type: protocol.TypeSessions, Sessions: []protocol.SessionInfo{}}
	for _, s := range all {
		s.mu.Lock()
		if !s.legacy && !s.hungUp {
			out.Sessions = append(out.Sessions, protocol.SessionInfo{Tab: s.id, Profile: s.profile, Command: s.command, End: s.ring.end})
		}
		s.mu.Unlock()
	}
	sort.Slice(out.Sessions, func(i, j int) bool { return out.Sessions[i].Tab < out.Sessions[j].Tab })
	return out, nil
}

// history answers a history request from the session user's shell history.
func (t *terminal) history(req protocol.Request) (any, error) {
	entries, err := history(t.core.config(), req.Limit)
	return protocol.History{Type: protocol.TypeHistory, Entries: entries}, err
}

// hangup signals the session's group: closing the master would hang up the
// whole tty, but the session may still be draining output.
func hangup(pid int) {
	syscall.Kill(-pid, syscall.SIGHUP)
	syscall.Kill(-pid, syscall.SIGCONT)
}

// newTabID is random, so an id from before an agent restart, still in a
// running app's environment, never names a new tab.
func newTabID() string {
	b := make([]byte, 8)
	rand.Read(b)
	return hex.EncodeToString(b)
}

func clampSize(v int, def uint16) uint16 {
	if v < 1 || v > 0xffff {
		return def
	}
	return uint16(v)
}

// sessionCommand builds the login-shell command for prof as the configured user.
func sessionCommand(cfg *File, prof protocol.Profile) (*exec.Cmd, error) {
	u, err := sessionUser(cfg.User)
	if err != nil {
		return nil, err
	}
	shell := cfg.Shell
	if shell == "" {
		shell = u.shell
	}
	args := []string{"-l"}
	if prof.Command != "" {
		args = append(args, "-c", prof.Command)
	}
	cmd := exec.Command(shell, args...)
	// argv[0] as a bare name, as login(1) runs it.
	cmd.Args[0] = filepath.Base(shell)
	cmd.Dir = u.home
	if _, err := os.Stat(u.home); err != nil {
		cmd.Dir = "/"
	}
	cmd.Env = sessionEnv(u, shell)
	if u.uid != os.Getuid() {
		cmd.SysProcAttr = &syscall.SysProcAttr{
			Credential: &syscall.Credential{Uid: uint32(u.uid), Gid: uint32(u.gid), Groups: u.groups},
		}
	}
	return cmd, nil
}

type sessUser struct {
	name, home, shell string
	uid, gid          int
	groups            []uint32
}

func sessionUser(name string) (*sessUser, error) {
	var u *user.User
	var err error
	if name == "" {
		u, err = user.Current()
	} else {
		u, err = user.Lookup(name)
	}
	if err != nil {
		return nil, fmt.Errorf("session user: %w", err)
	}
	su := &sessUser{name: u.Username, home: u.HomeDir, shell: loginShell(u.Username)}
	su.uid, _ = strconv.Atoi(u.Uid)
	su.gid, _ = strconv.Atoi(u.Gid)
	if gids, err := u.GroupIds(); err == nil {
		for _, g := range gids {
			if n, err := strconv.Atoi(g); err == nil {
				su.groups = append(su.groups, uint32(n))
			}
		}
	}
	return su, nil
}

func sessionEnv(u *sessUser, shell string) []string {
	env := []string{
		"HOME=" + u.home,
		"USER=" + u.name,
		"LOGNAME=" + u.name,
		"SHELL=" + shell,
		"TERM=xterm-256color",
		"COLORTERM=truecolor",
	}
	// The login shell's profile sets the real PATH; this only has to find it.
	path := os.Getenv("PATH")
	if path == "" {
		path = "/run/wrappers/bin:/run/current-system/sw/bin:/usr/bin:/bin"
	}
	env = append(env, "PATH="+path)
	// The last two are a remote's agent's, for its tabs alone: the machine's
	// own sessions keep their desktop's display.
	for _, k := range []string{"LANG", "LOCALE_ARCHIVE", "TZDIR", "POCKETNIX_GUEST_SOCKET", "WAYLAND_DISPLAY"} {
		if v, ok := os.LookupEnv(k); ok {
			env = append(env, k+"="+v)
		}
	}
	if rt := runtimeDir(u.uid); dirExists(rt) {
		env = append(env, "XDG_RUNTIME_DIR="+rt)
		if fi, err := os.Stat(rt + "/bus"); err == nil && fi.Mode().Type() == os.ModeSocket {
			env = append(env, "DBUS_SESSION_BUS_ADDRESS=unix:path="+rt+"/bus")
		}
	}
	return env
}

// runtimeDir is the user's $XDG_RUNTIME_DIR: which their user manager keeps,
// or an agent running as that user has been told.
func runtimeDir(uid int) string {
	if d := os.Getenv("XDG_RUNTIME_DIR"); uid == os.Getuid() && filepath.IsAbs(d) {
		return d
	}
	return fmt.Sprintf("/run/user/%d", uid)
}

func dirExists(p string) bool {
	fi, err := os.Stat(p)
	return err == nil && fi.IsDir()
}

// startPTY starts cmd on a new pty whose slave belongs to the session user,
// as login(1) leaves it.
func startPTY(cmd *exec.Cmd, ws *pty.Winsize) (*os.File, error) {
	master, tty, err := pty.Open()
	if err != nil {
		return nil, err
	}
	defer tty.Close()
	ptmx, err := pollable(master)
	if err != nil {
		return nil, err
	}
	if err := setsize(ptmx, ws); err != nil {
		ptmx.Close()
		return nil, err
	}
	if cred := credential(cmd); cred != nil {
		gid := int(cred.Gid)
		if g, err := user.LookupGroup("tty"); err == nil {
			gid, _ = strconv.Atoi(g.Gid)
		}
		tty.Chown(int(cred.Uid), gid)
		tty.Chmod(0o620)
	}
	cmd.Stdin, cmd.Stdout, cmd.Stderr = tty, tty, tty
	if cmd.SysProcAttr == nil {
		cmd.SysProcAttr = &syscall.SysProcAttr{}
	}
	cmd.SysProcAttr.Setsid = true
	cmd.SysProcAttr.Setctty = true
	if err := cmd.Start(); err != nil {
		ptmx.Close()
		return nil, err
	}
	return ptmx, nil
}

// pollable swaps f for a non-blocking copy in Go's poller, whose Close ends
// a blocked Read: a plain *os.File defers the close until the Read returns,
// which a background child holding the tty open can put off indefinitely.
func pollable(f *os.File) (*os.File, error) {
	defer f.Close()
	sc, err := f.SyscallConn()
	if err != nil {
		return nil, err
	}
	fd := -1
	var dupErr error
	sc.Control(func(raw uintptr) { fd, dupErr = syscall.Dup(int(raw)) })
	if dupErr != nil {
		return nil, dupErr
	}
	syscall.CloseOnExec(fd)
	if err := syscall.SetNonblock(fd, true); err != nil {
		syscall.Close(fd)
		return nil, err
	}
	return os.NewFile(uintptr(fd), f.Name()), nil
}

// setsize is pty.Setsize without Fd(), which would take f out of the poller.
func setsize(f *os.File, ws *pty.Winsize) error {
	sc, err := f.SyscallConn()
	if err != nil {
		return err
	}
	var errno syscall.Errno
	if err := sc.Control(func(fd uintptr) {
		_, _, errno = syscall.Syscall(syscall.SYS_IOCTL, fd, syscall.TIOCSWINSZ, uintptr(unsafe.Pointer(ws)))
	}); err != nil {
		return err
	}
	if errno != 0 {
		return errno
	}
	return nil
}

func credential(cmd *exec.Cmd) *syscall.Credential {
	if cmd.SysProcAttr == nil {
		return nil
	}
	return cmd.SysProcAttr.Credential
}

// waitStatus maps cmd.Wait's result to a FrameExit status.
func waitStatus(err error) int32 {
	if err == nil {
		return 0
	}
	var ee *exec.ExitError
	if errors.As(err, &ee) {
		if ws, ok := ee.Sys().(syscall.WaitStatus); ok && ws.Signaled() {
			return -int32(ws.Signal())
		}
		return int32(ee.ExitCode())
	}
	return -1
}

// loginShell reads the user's shell from /etc/passwd; os/user doesn't expose it.
func loginShell(name string) string {
	b, err := os.ReadFile("/etc/passwd")
	if err != nil {
		return "/bin/sh"
	}
	for _, line := range strings.Split(string(b), "\n") {
		f := strings.Split(line, ":")
		if len(f) >= 7 && f[0] == name && f[6] != "" {
			return f[6]
		}
	}
	return "/bin/sh"
}
