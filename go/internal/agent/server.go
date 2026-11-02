// Package agent is the guest side of pocketnix: it serves the app's streams
// (see package protocol) on any listener.
package agent

import (
	"bufio"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"log"
	"net"
	"os"
	"strconv"
	"sync"
	"syscall"
	"time"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// Power performs the guest power actions the app may request.
type Power interface {
	Poweroff() error
	Reboot() error
}

// Server serves app connections. Create it with New.
type Server struct {
	Version string
	Power   Power // nil refuses power requests
	// Updates runs the app's update and generation requests.
	Updates *Updater
	// StateDir keeps what must outlive a crash (the file provider's
	// unfinished temporary files); empty keeps nothing.
	StateDir string

	mu       sync.Mutex
	path     string
	cfg      *File
	controls map[*lockedWriter]struct{}
	// clipboard is the latest of Android's clipboard and a guest copy.
	clipboard string
	notes     notifications
	transfers transfers
	// clipWatchers are the guest connections following the clipboard.
	clipWatchers clipWatchers

	// HostFile is where the phone's state goes as JSON; empty writes none.
	HostFile string
	// Systemctl drives the module's pocketnix-*.target units from the
	// phone's state; empty leaves them alone.
	Systemctl string
	// Balloon is a path on the ext4 filesystem whose free space the phone's
	// [protocol.HostState.StorageAvailable] caps; empty caps none.
	Balloon string
	host    hostTracker
	wakes   wakeTracker
	hostfs  hostFolders

	// PortPoll is how often the port watcher polls /proc without hints;
	// zero is PortPollInterval.
	PortPoll time.Duration
	// ProcNet holds the tcp and tcp6 tables the port watcher reads; empty
	// is /proc/net.
	ProcNet string
	ports   portWatch

	features registry
}

// New loads the config file at path.
func New(path string) (*Server, error) {
	cfg, err := LoadFile(path)
	if err != nil {
		return nil, err
	}
	s := &Server{Version: "dev", path: path, cfg: cfg, controls: map[*lockedWriter]struct{}{}, Updates: NewUpdater()}
	s.registerFeatures()
	s.Updates.Configure(cfg.Updates)
	s.Updates.Changed = func() { s.pushLatest(func() any { return s.Updates.State() }) }
	s.Updates.Offline = s.knownOffline
	s.portsConfigured()
	return s, nil
}

// Reload re-reads the config file and pushes it to every control stream. On
// error the previous config stays.
func (s *Server) Reload() error {
	cfg, err := LoadFile(s.path)
	if err != nil {
		return err
	}
	s.mu.Lock()
	s.cfg = cfg
	s.mu.Unlock()
	s.pushLatest(func() any { return configMessage(s.config()) })
	s.Updates.Configure(cfg.Updates)
	s.wakeChanged()
	s.portsConfigured()
	return nil
}

// push sends msg to every control stream.
func (s *Server) push(msg any) {
	s.pushLatest(func() any { return msg })
}

// pushLatest sends msg() to every control stream, called with the stream's
// writer held: a stream that just opened has its snapshot out first, and
// what follows it is never older. A nil msg() sends nothing.
func (s *Server) pushLatest(msg func() any) {
	s.mu.Lock()
	controls := make([]*lockedWriter, 0, len(s.controls))
	for w := range s.controls {
		controls = append(controls, w)
	}
	s.mu.Unlock()
	for _, w := range controls {
		w.mu.Lock()
		var err error
		if m := msg(); m != nil {
			err = protocol.WriteJSON(unlocked{w}, m)
		}
		w.mu.Unlock()
		if err != nil {
			log.Printf("push: %v", err)
		}
	}
}

func (s *Server) config() *File {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.cfg
}

func configMessage(f *File) protocol.Config {
	c := f.Config
	c.Type = protocol.TypeConfig
	c.Audio = f.AudioPipe != ""
	if c.Hostname == "" {
		c.Hostname, _ = os.Hostname()
	}
	return c
}

// Serve accepts connections on l until it fails. A TCP l's port is never
// offered for forwarding.
func (s *Server) Serve(l net.Listener) error {
	if a, ok := l.Addr().(*net.TCPAddr); ok {
		s.ownPort(a.Port, 1)
		defer s.ownPort(a.Port, -1)
	}
	for {
		c, err := l.Accept()
		if err != nil {
			if errors.Is(err, net.ErrClosed) {
				return err
			}
			// Keep serving through transient failures such as EMFILE.
			log.Printf("accept on %v: %v", l.Addr(), err)
			time.Sleep(100 * time.Millisecond)
			continue
		}
		go s.handle(c)
	}
}

func (s *Server) handle(c net.Conn) {
	defer c.Close()
	// A peer that connects and never says hello mustn't hold a goroutine forever.
	c.SetReadDeadline(time.Now().Add(30 * time.Second))
	hello, err := protocol.ReadHello(c)
	if err != nil {
		log.Printf("read hello from %v: %v", c.RemoteAddr(), err)
		return
	}
	c.SetReadDeadline(time.Time{})
	v, ok := protocol.Negotiate(hello.MinVersion, hello.Version)
	if !ok {
		reject(c, "", fmt.Sprintf("the app speaks protocol %d–%d, the agent %d–%d", max(hello.MinVersion, 1), hello.Version, protocol.MinVersion, protocol.Version))
		return
	}
	serve, handedOver := s.features.stream(hello.Stream)
	if serve != nil {
		serve(c, hello, v)
	} else if handedOver {
		reject(c, protocol.CodeUnavailable, fmt.Sprintf("stream %q is served by another process, which this agent can't hand it to", hello.Stream))
	} else {
		reject(c, protocol.CodeUnknownStream, fmt.Sprintf("unknown stream %q", hello.Stream))
	}
}

// hello is the agent's Hello for a stream at the negotiated version v.
func (s *Server) hello(v int) protocol.Hello {
	return protocol.Hello{Type: protocol.TypeHello, Version: v, Agent: s.Version, StorageBalloon: s.Balloon != "", Features: s.features.featureVersions()}
}

// reject answers a Hello, or a control line that isn't a request, with an
// error with code (the protocol's Code*, or "" for any other failure).
func reject(w io.Writer, code, msg string) {
	protocol.WriteJSON(w, protocol.Error{Type: protocol.TypeError, Message: msg, Code: code})
}

// rejectErr rejects with err's text and code.
func rejectErr(w io.Writer, err error) { reject(w, codeOf(err), err.Error()) }

// codeOf is err's error code: the one it carries, or else what a missing or
// forbidden file means.
func codeOf(err error) string {
	if code := protocol.CodeOf(err); code != "" {
		return code
	}
	switch {
	case errors.Is(err, fs.ErrNotExist):
		return protocol.CodeNotFound
	case errors.Is(err, fs.ErrPermission):
		return protocol.CodeDenied
	}
	return ""
}

// lockedWriter serializes whole-message writes from the reply path and from
// config pushes.
type lockedWriter struct {
	mu sync.Mutex
	w  io.Writer
	// deadline bounds each write (control streams; PTY output may wait on a busy app).
	deadline bool
}

func (l *lockedWriter) Write(b []byte) (int, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	return l.write(b)
}

func (l *lockedWriter) write(b []byte) (int, error) {
	c, ok := l.w.(net.Conn)
	if !ok || !l.deadline {
		return l.w.Write(b)
	}
	// A reader that stopped reading (a frozen app) mustn't stall pushes to
	// everyone else: give up on it, and the stream ends.
	c.SetWriteDeadline(time.Now().Add(controlWriteTimeout))
	n, err := c.Write(b)
	if err != nil {
		c.Close()
	}
	return n, err
}

const controlWriteTimeout = 10 * time.Second

// unlocked writes through a lockedWriter whose lock the caller holds.
type unlocked struct{ l *lockedWriter }

func (u unlocked) Write(b []byte) (int, error) { return u.l.write(b) }

func (s *Server) serveControl(c net.Conn, _ protocol.Hello, v int) {
	w := &lockedWriter{w: c, deadline: true}
	// Register before taking the snapshots, so a reload in between can't be
	// missed, and hold the writer meanwhile: a push waits until after the
	// Hello and the snapshots, which it then supersedes.
	w.mu.Lock()
	s.mu.Lock()
	s.controls[w] = struct{}{}
	s.mu.Unlock()
	defer func() {
		s.mu.Lock()
		delete(s.controls, w)
		s.mu.Unlock()
		s.hostLost(w)
	}()
	err := protocol.WriteJSON(unlocked{w}, s.hello(v))
	for _, snapshot := range s.features.snapshotList() {
		if err != nil {
			break
		}
		if m := snapshot(v); m != nil {
			err = protocol.WriteJSON(unlocked{w}, m)
		}
	}
	w.mu.Unlock()
	if err != nil {
		return
	}
	// Only JSON lines follow the Hello, so the reader may read ahead.
	r := bufio.NewReader(c)
	for {
		line, err := protocol.ReadLine(r)
		if err != nil {
			if !errors.Is(err, io.EOF) && !errors.Is(err, net.ErrClosed) {
				log.Printf("control: %v", err)
			}
			return
		}
		var req protocol.Request
		if err := json.Unmarshal(line, &req); err != nil {
			reject(w, protocol.CodeInvalid, "bad message: "+err.Error())
			continue
		}
		if reply, err := s.controlRequest(w, req, line, v); err != nil {
			protocol.WriteJSON(w, protocol.Error{Type: protocol.TypeError, Message: err.Error(), Code: codeOf(err), ID: req.ID})
		} else {
			protocol.WriteJSON(w, withID(reply, req.ID))
		}
	}
}

// controlRequest runs one control request that came on w and returns its
// answer.
func (s *Server) controlRequest(w *lockedWriter, req protocol.Request, raw []byte, v int) (any, error) {
	if h := s.features.controlHandler(req.Type); h != nil {
		return h(w, req, raw, v)
	}
	// Answered, so a newer app's later requests still pair with their replies.
	return nil, protocol.Errorf(protocol.CodeUnknownRequest, "unknown request %q", req.Type)
}

// withID adds the request's id to its answer.
func withID(reply any, id int) any {
	if id == 0 {
		return reply
	}
	b, err := json.Marshal(reply)
	var m map[string]any
	if err != nil || json.Unmarshal(b, &m) != nil {
		return reply
	}
	m["id"] = id
	return m
}

func (s *Server) power(action string) error {
	if s.Power == nil {
		return protocol.Errorf(protocol.CodeDisabled, "%s is disabled on this agent", action)
	}
	log.Printf("%s requested by the app", action)
	if action == protocol.TypeReboot {
		return s.Power.Reboot()
	}
	return s.Power.Poweroff()
}

func (s *Server) serveForward(c net.Conn, h protocol.Hello, v int) {
	port := h.Port
	if port < 1 || port > 65535 {
		reject(c, protocol.CodeInvalid, fmt.Sprintf("port %d out of range", port))
		return
	}
	if !moduleForward(s.config().Forwards, port) {
		if err := s.sessionListener(port); err != nil {
			rejectErr(c, err)
			return
		}
	}
	t, err := net.DialTimeout("tcp", net.JoinHostPort("127.0.0.1", strconv.Itoa(port)), 10*time.Second)
	// A server for "localhost" may listen on ::1 alone (Node, Vite).
	if errors.Is(err, syscall.ECONNREFUSED) {
		if t6, err6 := net.DialTimeout("tcp", net.JoinHostPort("::1", strconv.Itoa(port)), 10*time.Second); err6 == nil {
			t, err = t6, nil
		}
	}
	if err != nil {
		rejectErr(c, err)
		return
	}
	defer t.Close()
	if protocol.WriteJSON(c, s.hello(v)) != nil {
		return
	}
	splice(c, t)
}

// serveUDP relays datagrams between the stream and a UDP socket connected to
// port on the loopback, until the app closes the stream.
func (s *Server) serveUDP(c net.Conn, h protocol.Hello, v int) {
	port := h.Port
	if port < 1 || port > 65535 {
		reject(c, protocol.CodeInvalid, fmt.Sprintf("port %d out of range", port))
		return
	}
	u, err := net.Dial("udp", net.JoinHostPort("127.0.0.1", strconv.Itoa(port)))
	if err != nil {
		rejectErr(c, err)
		return
	}
	defer u.Close()
	if protocol.WriteJSON(c, s.hello(v)) != nil {
		return
	}
	go func() {
		defer c.Close()
		buf := make([]byte, protocol.MaxDatagram)
		for {
			n, err := u.Read(buf)
			// Nothing listening yet (ICMP port unreachable): the service may start later.
			if errors.Is(err, syscall.ECONNREFUSED) {
				continue
			}
			if err != nil || protocol.WriteDatagram(c, buf[:n]) != nil {
				return
			}
		}
	}()
	r := bufio.NewReader(c)
	buf := make([]byte, protocol.MaxDatagram)
	for {
		n, err := protocol.ReadDatagram(r, buf)
		if err != nil {
			return
		}
		u.Write(buf[:n])
	}
}

// splice copies both ways, passing each side's EOF on as a half-close.
func splice(a, b net.Conn) {
	done := make(chan struct{}, 2)
	cp := func(dst, src net.Conn) {
		io.Copy(dst, src)
		if cw, ok := dst.(interface{ CloseWrite() error }); ok {
			cw.CloseWrite()
		} else {
			dst.Close()
		}
		done <- struct{}{}
	}
	go cp(a, b)
	go cp(b, a)
	<-done
	<-done
}

func (s *Server) serveFont(c net.Conn, _ protocol.Hello, v int) {
	path := s.config().Terminal.Theme.Font
	if path == "" {
		reject(c, protocol.CodeDisabled, "no font configured")
		return
	}
	f, err := configuredFile(userHome(s.config().User), path)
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
	h := s.hello(v)
	h.Size = fi.Size()
	if protocol.WriteJSON(c, h) != nil {
		return
	}
	io.CopyN(c, f, fi.Size())
}
