package agent_test

import (
	"encoding/json"
	"errors"
	"io"
	"net"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"golang.org/x/sys/unix"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/agent"
	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

func guiConfig(socket string) map[string]any {
	cfg := baseConfig()
	cfg["gui"] = map[string]any{
		"enable":      true,
		"defaults":    map[string]any{"size": "phone", "input": "touch"},
		"appDefaults": map[string]any{"org.gnome.Calculator": map[string]any{"size": "compact"}},
	}
	cfg["guiSocket"] = socket
	return cfg
}

// handoff is a stream the agent handed over, and the Hello that came with it.
type handoff struct {
	net.Conn
	hello map[string]any
}

// fakeBackend accepts handovers on path, answers each stream's Hello the way
// a backend does (naming itself "backend"), and passes the streams on.
func fakeBackend(t *testing.T, path string) <-chan *handoff {
	t.Helper()
	l, err := net.ListenUnix("unix", &net.UnixAddr{Name: path, Net: "unix"})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { l.Close() })
	conns := make(chan *handoff, 4)
	go func() {
		for {
			c, err := l.AcceptUnix()
			if err != nil {
				return
			}
			conns <- handedOver(t, c)
		}
	}()
	return conns
}

// handedOver reads the agent's handover from c, which it closes, and returns
// the stream it carries with its Hello answered.
func handedOver(t *testing.T, c *net.UnixConn) *handoff {
	defer c.Close()
	buf, oob := make([]byte, 1<<16), make([]byte, unix.CmsgSpace(4))
	c.SetReadDeadline(time.Now().Add(5 * time.Second))
	n, oobn, _, _, err := c.ReadMsgUnix(buf, oob)
	if err != nil {
		t.Errorf("reading the handover: %v", err)
		return nil
	}
	msgs, err := unix.ParseSocketControlMessage(oob[:oobn])
	if err != nil || len(msgs) != 1 {
		t.Errorf("the handover's control messages: %v %v", msgs, err)
		return nil
	}
	fds, err := unix.ParseUnixRights(&msgs[0])
	if err != nil || len(fds) != 1 {
		t.Errorf("the handover's descriptors: %v %v", fds, err)
		return nil
	}
	f := os.NewFile(uintptr(fds[0]), "handed over")
	defer f.Close()
	stream, err := net.FileConn(f)
	if err != nil {
		t.Errorf("the handed-over descriptor: %v", err)
		return nil
	}
	var hello map[string]any
	if !strings.HasSuffix(string(buf[:n]), "\n") || json.Unmarshal(buf[:n], &hello) != nil {
		t.Errorf("the handover carries %q, not a JSON line", buf[:n])
	}
	version, _ := hello["version"].(float64)
	if err := protocol.WriteJSON(stream, protocol.Hello{Type: protocol.TypeHello, Version: int(version), Agent: "backend"}); err != nil {
		t.Errorf("answering the Hello: %v", err)
	}
	return &handoff{stream, hello}
}

func accepted(t *testing.T, conns <-chan *handoff) *handoff {
	t.Helper()
	select {
	case c := <-conns:
		if c == nil {
			t.Fatal("no stream in the handover")
		}
		t.Cleanup(func() { c.Close() })
		return c
	case <-time.After(5 * time.Second):
		t.Fatal("the agent never connected to the backend's socket")
	}
	panic("unreachable")
}

func readN(t *testing.T, r net.Conn, n int) string {
	t.Helper()
	r.SetReadDeadline(time.Now().Add(5 * time.Second))
	b := make([]byte, n)
	if _, err := io.ReadFull(r, b); err != nil {
		t.Fatalf("read %d bytes: %v (got %q)", n, err, b)
	}
	return string(b)
}

func TestGUIHandsTheStreamToTheCompositor(t *testing.T) {
	sock := filepath.Join(t.TempDir(), "gui.sock")
	conns := fakeBackend(t, sock)
	h := start(t, guiConfig(sock), unixAddr)

	app, err := h.client.GUI()
	if err != nil {
		t.Fatal(err)
	}
	defer app.Close()
	comp := accepted(t, conns)

	// Bytes that are no valid frame: the agent mustn't parse them.
	app.Write([]byte("\x00\xff\xff\xffapp"))
	if got := readN(t, comp, 7); got != "\x00\xff\xff\xffapp" {
		t.Errorf("compositor got %q", got)
	}
	comp.Write([]byte("compositor"))
	if got := readN(t, app, 10); got != "compositor" {
		t.Errorf("app got %q", got)
	}

	// The compositor dropping the connection (a newer app won) ends the stream.
	comp.Close()
	app.SetReadDeadline(time.Now().Add(5 * time.Second))
	if n, err := app.Read(make([]byte, 1)); n != 0 || !errors.Is(err, io.EOF) {
		t.Errorf("after the compositor closed: %d bytes, %v; want EOF", n, err)
	}

	// The app going away reaches the compositor as EOF.
	app2, err := h.client.GUI()
	if err != nil {
		t.Fatal(err)
	}
	comp2 := accepted(t, conns)
	app2.Close()
	comp2.SetReadDeadline(time.Now().Add(5 * time.Second))
	if n, err := comp2.Read(make([]byte, 1)); n != 0 || !errors.Is(err, io.EOF) {
		t.Errorf("after the app closed: %d bytes, %v; want EOF", n, err)
	}
}

func TestGUIRefused(t *testing.T) {
	dir := t.TempDir()
	real := filepath.Join(dir, "real.sock")
	conns := fakeBackend(t, real)
	link := filepath.Join(dir, "link.sock")
	if err := os.Symlink(real, link); err != nil {
		t.Fatal(err)
	}
	plain := filepath.Join(dir, "plain")
	os.WriteFile(plain, nil, 0o644)

	off := guiConfig(real)
	off["gui"].(map[string]any)["enable"] = false
	noGUI := baseConfig()
	noGUI["guiSocket"] = real

	for name, tc := range map[string]struct {
		cfg map[string]any
		// The contract's wording; the other refusals' text is the agent's own.
		want string
	}{
		"disabled":   {off, "GUI is not enabled"},
		"absent":     {noGUI, "GUI is not enabled"},
		"missing":    {guiConfig(filepath.Join(dir, "missing.sock")), ""},
		"symlink":    {guiConfig(link), ""},
		"not socket": {guiConfig(plain), ""},
	} {
		t.Run(name, func(t *testing.T) {
			h := start(t, tc.cfg, unixAddr)
			c, err := h.client.GUI()
			var re *protocol.RemoteError
			if !errors.As(err, &re) {
				if c != nil {
					c.Close()
				}
				t.Fatalf("GUI() = %v, want an agent error", err)
			}
			if !strings.Contains(re.Message, tc.want) {
				t.Errorf("error %q, want it to mention %q", re.Message, tc.want)
			}
			// Above all, a symlink must not lead to the socket it points at.
			select {
			case c := <-conns:
				c.Close()
				t.Errorf("a refused GUI stream reached %s", real)
			case <-time.After(100 * time.Millisecond):
			}
		})
	}
}

// dialBackend is a [agent.Handover]'s Dial for the socket at path.
func dialBackend(path string) func(*agent.File) (*net.UnixConn, error) {
	return func(*agent.File) (*net.UnixConn, error) {
		return net.DialUnix("unix", nil, &net.UnixAddr{Name: path, Net: "unix"})
	}
}

// TestHandoverPassesTheHello: any registered kind can be out of process. Its
// backend gets the app's Hello at the negotiated version, unknown fields too,
// and the app's answer is the backend's, with the agent's nowhere before it.
func TestHandoverPassesTheHello(t *testing.T) {
	sock := filepath.Join(t.TempDir(), "backend.sock")
	conns := fakeBackend(t, sock)
	h := start(t, baseConfig(), unixAddr)
	h.srv.Register(agent.Feature{
		Name: "probe", Version: 1,
		OutOfProcess: map[string]agent.Handover{"probe": {Dial: dialBackend(sock)}},
	})

	app, err := h.client.Dial()
	must(t, err)
	defer app.Close()
	// A range only partly this agent's: the version it picks is what the backend must see.
	must(t, protocol.WriteJSON(app, map[string]any{"type": "hello", "version": protocol.Version + 5, "minVersion": 1, "stream": "probe", "teleport": "yes"}))
	reply, err := protocol.ReadHello(app)
	must(t, err)
	if reply.Agent != "backend" || reply.Version != protocol.Version {
		t.Errorf("the app's answer = %+v, want the backend's at version %d", reply, protocol.Version)
	}

	back := accepted(t, conns)
	if back.hello["stream"] != "probe" || back.hello["teleport"] != "yes" {
		t.Errorf("the backend's Hello = %v, want the app's fields", back.hello)
	}
	if back.hello["version"] != float64(protocol.Version) {
		t.Errorf("the backend's version = %v, want %d", back.hello["version"], protocol.Version)
	}

	// Past the Hello the stream is the app's and the backend's alone.
	app.Write([]byte("app"))
	if got := readN(t, back, 3); got != "app" {
		t.Errorf("backend got %q", got)
	}
}

// TestHandoverBackendDown: no backend at the socket gets the app an
// "unavailable" error, and a later backend still gets the stream.
func TestHandoverBackendDown(t *testing.T) {
	dir := t.TempDir()
	stale := filepath.Join(dir, "stale.sock")
	l, err := net.ListenUnix("unix", &net.UnixAddr{Name: stale, Net: "unix"})
	must(t, err)
	l.SetUnlinkOnClose(false)
	l.Close()

	for name, cfg := range map[string]map[string]any{
		"gui, no socket":       guiConfig(filepath.Join(dir, "missing.sock")),
		"gui, nothing listens": guiConfig(stale),
		"gui, no directory":    guiConfig(filepath.Join(dir, "missing", "gui.sock")),
	} {
		t.Run(name, func(t *testing.T) {
			h := start(t, cfg, unixAddr)
			c, err := h.client.GUI()
			if c != nil {
				c.Close()
			}
			if !protocol.HasCode(err, protocol.CodeUnavailable) {
				t.Errorf("GUI() = %v, want code %q", err, protocol.CodeUnavailable)
			}
		})
	}

	t.Run("another kind, then up", func(t *testing.T) {
		sock := filepath.Join(dir, "later.sock")
		h := start(t, baseConfig(), unixAddr)
		h.srv.Register(agent.Feature{
			Name: "probe", Version: 1,
			OutOfProcess: map[string]agent.Handover{"probe": {Dial: dialBackend(sock)}},
		})
		open := func() (*protocol.Hello, net.Conn, error) {
			c, err := h.client.Dial()
			must(t, err)
			must(t, protocol.WriteJSON(c, protocol.Hello{Type: protocol.TypeHello, Version: protocol.Version, Stream: "probe"}))
			reply, err := protocol.ReadHello(c)
			return &reply, c, err
		}
		_, c, err := open()
		c.Close()
		if !protocol.HasCode(err, protocol.CodeUnavailable) {
			t.Errorf("with the backend down: %v, want code %q", err, protocol.CodeUnavailable)
		}
		conns := fakeBackend(t, sock)
		reply, c, err := open()
		must(t, err)
		defer c.Close()
		if reply.Agent != "backend" {
			t.Errorf("with the backend up: %+v", reply)
		}
		accepted(t, conns)
	})
}

// TestHandoverRefusesAVersionMismatch: the agent negotiates before it reaches
// for the backend, so an app it can't speak to never gets there.
func TestHandoverRefusesAVersionMismatch(t *testing.T) {
	sock := filepath.Join(t.TempDir(), "backend.sock")
	conns := fakeBackend(t, sock)
	h := start(t, baseConfig(), unixAddr)
	h.srv.Register(agent.Feature{
		Name: "probe", Version: 1,
		OutOfProcess: map[string]agent.Handover{"probe": {Dial: dialBackend(sock)}},
	})
	c, err := h.client.Dial()
	must(t, err)
	defer c.Close()
	must(t, protocol.WriteJSON(c, protocol.Hello{Type: protocol.TypeHello, Version: protocol.Version + 5, MinVersion: protocol.Version + 1, Stream: "probe"}))
	if _, err := protocol.ReadHello(c); err == nil {
		t.Error("an app outside the agent's range got a Hello")
	}
	select {
	case b := <-conns:
		b.Close()
		t.Error("the stream reached the backend")
	case <-time.After(100 * time.Millisecond):
	}
}

// TestHandoverBackendDropsTheStream: a backend that takes the stream and
// closes it (a compositor that doesn't know this handover) ends the app's
// stream rather than leaving it waiting for a Hello, and the agent goes on.
func TestHandoverBackendDropsTheStream(t *testing.T) {
	sock := filepath.Join(t.TempDir(), "gui.sock")
	l, err := net.ListenUnix("unix", &net.UnixAddr{Name: sock, Net: "unix"})
	must(t, err)
	defer l.Close()
	go func() {
		for {
			c, err := l.AcceptUnix()
			if err != nil {
				return
			}
			buf, oob := make([]byte, 1<<16), make([]byte, unix.CmsgSpace(4))
			_, oobn, _, _, _ := c.ReadMsgUnix(buf, oob)
			if msgs, err := unix.ParseSocketControlMessage(oob[:oobn]); err == nil && len(msgs) == 1 {
				fds, _ := unix.ParseUnixRights(&msgs[0])
				for _, fd := range fds {
					unix.Close(fd)
				}
			}
			c.Close()
		}
	}()
	h := start(t, guiConfig(sock), unixAddr)
	for range 2 {
		if c, err := h.client.GUI(); !errors.Is(err, io.EOF) {
			if c != nil {
				c.Close()
			}
			t.Errorf("GUI() = %v, want EOF", err)
		}
	}
}

func TestGUIConfigPushed(t *testing.T) {
	h := start(t, guiConfig(""), unixAddr)
	ctl, err := h.client.Control()
	if err != nil {
		t.Fatal(err)
	}
	defer ctl.Close()
	cfg := recvConfig(t, ctl)
	want := &protocol.GUI{
		Enable:      true,
		Defaults:    protocol.AppSettings{Size: "phone", Input: "touch"},
		AppDefaults: map[string]protocol.AppSettings{"org.gnome.Calculator": {Size: "compact"}},
	}
	if !equalJSON(cfg.GUI, want) {
		t.Errorf("gui = %+v, want %+v", cfg.GUI, want)
	}
}

func TestGUIConfigRejectsUnknownSettings(t *testing.T) {
	for _, set := range []func(map[string]any){
		func(g map[string]any) { g["defaults"] = map[string]any{"size": "huge"} },
		func(g map[string]any) { g["appDefaults"] = map[string]any{"foot": map[string]any{"input": "pen"}} },
	} {
		cfg := guiConfig("")
		set(cfg["gui"].(map[string]any))
		h := &harness{t: t, cfg: filepath.Join(t.TempDir(), "agent.json")}
		h.write(cfg)
		if _, err := agent.New(h.cfg); err == nil {
			t.Errorf("config %v loaded", cfg["gui"])
		}
	}
}

func TestPTYTabID(t *testing.T) {
	h := start(t, ptyConfig(`echo "tab:$POCKETNIX_TAB."`), unixAddr)
	seen := map[string]bool{}
	for range 2 {
		p, err := h.client.PTY("", 24, 80)
		if err != nil {
			t.Fatal(err)
		}
		if p.Tab == "" || seen[p.Tab] {
			t.Fatalf("tab id %q (seen %v)", p.Tab, seen)
		}
		seen[p.Tab] = true
		readUntil(t, p, "tab:"+p.Tab+".")
		p.Close()
	}
}
