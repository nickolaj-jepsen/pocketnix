package transport

import (
	"encoding/json"
	"errors"
	"net"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/mdlayher/vsock"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/agent"
	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// vsockPeer is a real stream that says it came from a vsock CID, the one thing
// a test without /dev/vhost-vsock can't get from the kernel.
type vsockPeer struct {
	*net.UnixConn
	cid uint32
}

func (p vsockPeer) RemoteAddr() net.Addr { return &vsock.Addr{ContextID: p.cid, Port: 1234} }

// peers is a listener that accepts what's sent to it.
type peers chan net.Conn

func (p peers) Addr() net.Addr { return &net.UnixAddr{Name: "peers", Net: "unix"} }
func (p peers) Close() error   { close(p); return nil }
func (p peers) Accept() (net.Conn, error) {
	c, ok := <-p
	if !ok {
		return nil, net.ErrClosed
	}
	return c, nil
}

// connect is a new peer at cid: the app's end of a stream the listener accepts.
func (p peers) connect(t *testing.T, cid uint32) net.Conn {
	t.Helper()
	dir := t.TempDir()
	l, err := net.ListenUnix("unix", &net.UnixAddr{Name: filepath.Join(dir, "s"), Net: "unix"})
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	app, err := net.Dial("unix", l.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { app.Close() })
	server, err := l.AcceptUnix()
	if err != nil {
		t.Fatal(err)
	}
	p <- vsockPeer{server, cid}
	return app
}

// TestHandoverAdmission (B6): the agent behind the vsock listener hands a
// stream kind to another process only for the host. A peer at another CID
// has its connection closed with no Hello read and no backend dialed.
func TestHandoverAdmission(t *testing.T) {
	dir := t.TempDir()
	cfg := filepath.Join(dir, "agent.json")
	if err := os.WriteFile(cfg, []byte(`{"shell":"/bin/sh"}`), 0o644); err != nil {
		t.Fatal(err)
	}
	srv, err := agent.New(cfg)
	if err != nil {
		t.Fatal(err)
	}
	backend, err := net.ListenUnix("unix", &net.UnixAddr{Name: filepath.Join(dir, "backend.sock"), Net: "unix"})
	if err != nil {
		t.Fatal(err)
	}
	defer backend.Close()
	dials := make(chan struct{}, 8)
	srv.Register(agent.Feature{
		Name: "probe", Version: 1,
		OutOfProcess: map[string]agent.Handover{"probe": {Dial: func(*agent.File) (*net.UnixConn, error) {
			dials <- struct{}{}
			return net.DialUnix("unix", nil, backend.Addr().(*net.UnixAddr))
		}}},
	})
	l := make(peers)
	defer close(l)
	go srv.Serve(hostOnly{l})

	hello := func(c net.Conn) {
		t.Helper()
		line, err := json.Marshal(protocol.Hello{Type: protocol.TypeHello, Version: protocol.Version, Stream: "probe"})
		if err != nil {
			t.Fatal(err)
		}
		// A closed peer's write may fail: what counts is what comes back.
		c.Write(append(line, '\n'))
		c.SetReadDeadline(time.Now().Add(5 * time.Second))
	}

	// The guest's own process, and another VM's.
	for _, cid := range []uint32{vsock.Local, 3} {
		c := l.connect(t, cid)
		hello(c)
		// EOF, or a reset when the Hello went unread; a timeout is a peer still served.
		if n, err := c.Read(make([]byte, 1)); n != 0 || err == nil || errors.Is(err, os.ErrDeadlineExceeded) {
			t.Errorf("CID %d: read %d bytes, %v; want the connection closed", cid, n, err)
		}
	}
	if len(dials) != 0 {
		t.Fatalf("a refused peer reached the backend's Dial %d times", len(dials))
	}

	// The host is why any of this exists, and shows the path is live.
	c := l.connect(t, vsock.Host)
	hello(c)
	select {
	case <-dials:
	case <-time.After(5 * time.Second):
		t.Fatal("the host's stream never reached the backend")
	}
}
