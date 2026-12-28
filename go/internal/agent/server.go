// Package agent is the guest side of pocketnix: it serves the app's streams
// (see package protocol) on any listener.
package agent

import (
	"bufio"
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"log"
	"maps"
	"net"
	"os"
	"slices"
	"sync"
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
	// watchers are the watch streams: apps on another guest, which count as
	// connected nowhere but for notifications.
	watchers map[*lockedWriter]struct{}

	// HostStateConfig tunes the host feature.
	HostStateConfig

	// JobsConfig tunes the jobs feature.
	JobsConfig

	// PortWatchConfig tunes the forward feature's port watcher.
	PortWatchConfig

	// Features with state of their own, which reach the agent only through
	// agentCore.
	terminal  *terminal
	forward   *forward
	host      *hostTracker
	wakes     *wakeTracker
	audio     *audio
	files     *files
	hostfs    *hostFolders
	notes     *notifications
	clipboard *clipboard
	jobs      *jobs

	features registry
}

// agentCore is what a feature reaches of the agent outside its own state.
type agentCore interface {
	// config is the config in force.
	config() *File
	// hello is the agent's Hello for a stream at the negotiated version v.
	hello(v int) protocol.Hello
	// pushLatest sends msg() to every control stream (see [Server.pushLatest]).
	pushLatest(msg func() any)
	// event pushes ev to every control stream (see [Server.event]).
	event(ev protocol.Event) error
	// noticeLatest is pushLatest to the watch streams too.
	noticeLatest(msg func() any)
	// notice is event to the watch streams too: it fails only with neither.
	notice(ev protocol.Event) error
	// serves reports whether some control or watch stream's app serves feature
	// at version or later.
	serves(feature string, version int) bool
}

// New loads the config file at path.
func New(path string) (*Server, error) {
	cfg, err := LoadFile(path)
	if err != nil {
		return nil, err
	}
	s := &Server{Version: "dev", path: path, cfg: cfg, controls: map[*lockedWriter]struct{}{}, watchers: map[*lockedWriter]struct{}{}, Updates: NewUpdater()}
	s.terminal = &terminal{core: s}
	s.forward = &forward{core: s, tune: &s.PortWatchConfig}
	s.host = &hostTracker{core: s, tune: &s.HostStateConfig, targets: moduleTargets()}
	s.wakes = &wakeTracker{core: s}
	s.audio = &audio{core: s}
	s.files = &files{core: s, stateDir: &s.StateDir}
	s.hostfs = newHostFolders(s)
	s.notes = newNotifications(s)
	s.clipboard = &clipboard{core: s, transfers: &s.files.transfers}
	s.jobs = &jobs{core: s, tune: &s.JobsConfig}
	s.registerFeatures()
	s.Updates.Configure(cfg.Updates)
	s.Updates.Changed = func() { s.pushLatest(func() any { return s.Updates.State() }) }
	s.Updates.Offline = s.host.knownOffline
	s.forward.configured()
	return s, nil
}

// Reload re-reads the config file and pushes it to every control stream. On
// error the previous config stays.
func (s *Server) Reload() error {
	cfg, err := LoadFile(s.path)
	if err != nil {
		return err
	}
	before := backendFeatures(s.features.featureVersions(), s.config().GUI)
	s.mu.Lock()
	s.cfg = cfg
	s.mu.Unlock()
	s.pushLatest(func() any { return configMessage(s.config()) })
	// The app reads the features map from the Hello, once per stream.
	if !maps.Equal(before, backendFeatures(s.features.featureVersions(), cfg.GUI)) {
		s.closeControls()
	}
	s.Updates.Configure(cfg.Updates)
	s.wakes.changed()
	s.forward.configured()
	return nil
}

// closeControls ends every control stream, so the app says Hello again.
func (s *Server) closeControls() {
	s.mu.Lock()
	defer s.mu.Unlock()
	for w := range s.controls {
		if c, ok := w.w.(io.Closer); ok {
			c.Close()
		}
	}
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
	controls := slices.Collect(maps.Keys(s.controls))
	s.mu.Unlock()
	pushTo(controls, msg)
}

// noticeLatest is [Server.pushLatest] to every control and watch stream.
func (s *Server) noticeLatest(msg func() any) {
	s.mu.Lock()
	both := slices.AppendSeq(slices.Collect(maps.Keys(s.controls)), maps.Keys(s.watchers))
	s.mu.Unlock()
	pushTo(both, msg)
}

// pushTo is [Server.pushLatest]'s send, to writers.
func pushTo(writers []*lockedWriter, msg func() any) {
	for _, w := range writers {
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

func (s *Server) serves(feature string, version int) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, set := range []map[*lockedWriter]struct{}{s.controls, s.watchers} {
		for w := range set {
			if w.features[feature] >= version {
				return true
			}
		}
	}
	return false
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
		s.forward.ownPort(a.Port, 1)
		defer s.forward.ownPort(a.Port, -1)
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
	var line bytes.Buffer
	hello, err := protocol.ReadHello(io.TeeReader(c, &line))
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
	serve, backend, handedOver := s.features.stream(hello.Stream)
	if serve != nil {
		serve(c, hello, v)
	} else if handedOver {
		s.handOver(c, backend, hello.Stream, line.Bytes(), v)
	} else {
		reject(c, protocol.CodeUnknownStream, fmt.Sprintf("unknown stream %q", hello.Stream))
	}
}

// hello is the agent's Hello for a stream at the negotiated version v.
func (s *Server) hello(v int) protocol.Hello {
	return protocol.Hello{Type: protocol.TypeHello, Version: v, Agent: s.Version, StorageBalloon: s.Balloon != "", Features: backendFeatures(s.features.featureVersions(), s.config().GUI)}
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
	// deadline bounds each write (control and watch streams; PTY output may wait on a busy app).
	deadline bool
	// features is a control or watch stream's app's, from its Hello; nil from a legacy app.
	features map[string]int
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

func (s *Server) serveControl(c net.Conn, hello protocol.Hello, v int) {
	w := &lockedWriter{w: c, deadline: true, features: hello.Features}
	defer s.host.hostLost(w)
	s.serveJSON(c, w, v, jsonLink{s.controls, s.features.snapshotList(), s.features.controlHandler})
}

// serveWatch serves an app that's on another guest ([protocol.StreamWatch]).
func (s *Server) serveWatch(c net.Conn, hello protocol.Hello, v int) {
	w := &lockedWriter{w: c, deadline: true, features: hello.Features}
	s.serveJSON(c, w, v, jsonLink{s.watchers, s.features.watchSnapshotList(), s.features.watchHandler})
}

// A jsonLink is what tells a control stream from a watch stream.
type jsonLink struct {
	// streams is the set that pushes go by, guarded by [Server]'s mu.
	streams   map[*lockedWriter]struct{}
	snapshots []Snapshot
	// handler is the request type's, or nil for one the stream doesn't serve.
	handler func(typ string) ControlHandler
}

// serveJSON serves a stream of JSON lines on c, whose writer is w: the Hello,
// link's snapshots, then pushes and the answers to link's requests.
func (s *Server) serveJSON(c net.Conn, w *lockedWriter, v int, link jsonLink) {
	// Register before taking the snapshots, so a reload in between can't be
	// missed, and hold the writer meanwhile: a push waits until after the
	// Hello and the snapshots, which it then supersedes.
	w.mu.Lock()
	s.mu.Lock()
	link.streams[w] = struct{}{}
	s.mu.Unlock()
	defer func() {
		s.mu.Lock()
		delete(link.streams, w)
		s.mu.Unlock()
	}()
	err := protocol.WriteJSON(unlocked{w}, s.hello(v))
	for _, snapshot := range link.snapshots {
		if err != nil {
			break
		}
		if m := snapshot(v, w.features); m != nil {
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
				log.Printf("control or watch: %v", err)
			}
			return
		}
		var req protocol.Request
		if err := json.Unmarshal(line, &req); err != nil {
			reject(w, protocol.CodeInvalid, "bad message: "+err.Error())
			continue
		}
		if reply, err := controlRequest(link.handler(req.Type), w, req, line, v); err != nil {
			protocol.WriteJSON(w, protocol.Error{Type: protocol.TypeError, Message: err.Error(), Code: codeOf(err), ID: req.ID})
		} else {
			protocol.WriteJSON(w, withID(reply, req.ID))
		}
	}
}

// controlRequest runs one request that came on w with its handler h, nil for
// none, and returns its answer.
func controlRequest(h ControlHandler, w *lockedWriter, req protocol.Request, raw []byte, v int) (any, error) {
	if h != nil {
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
	// Halfway, it would leave the system partly activated. A poweroff isn't
	// refused: the app stops a VM that won't by force.
	if action == protocol.TypeReboot && s.Updates.State().State == protocol.UpdateSwitching {
		return protocol.Errorf(protocol.CodeBusy, "it is switching to another system, which a reboot would cut off")
	}
	log.Printf("%s requested by the app", action)
	if action == protocol.TypeReboot {
		return s.Power.Reboot()
	}
	return s.Power.Poweroff()
}
