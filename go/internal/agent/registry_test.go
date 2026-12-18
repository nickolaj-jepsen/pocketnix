package agent_test

import (
	"bufio"
	"encoding/json"
	"net"
	"os"
	"slices"
	"testing"
	"time"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/agent"
	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// TestRegistryDuplicatePanics: a feature whose name, or a key in one of its
// namespaces, is taken panics, and registers none of itself.
func TestRegistryDuplicatePanics(t *testing.T) {
	h := start(t, baseConfig(), tcpAddr)
	probe := map[string]agent.StreamHandler{"probe": func(net.Conn, protocol.Hello, int) {}}
	guest := func(net.Conn, *bufio.Reader, protocol.GuestRequest, []*os.File) protocol.GuestReply {
		return protocol.GuestReply{}
	}
	for _, tc := range []struct {
		name string
		f    agent.Feature
	}{
		{"name", agent.Feature{Name: "terminal", Streams: probe}},
		{"stream", agent.Feature{Name: "probe", Streams: map[string]agent.StreamHandler{"pty": func(net.Conn, protocol.Hello, int) {}}}},
		{"stream handed over", agent.Feature{Name: "probe", Streams: probe, OutOfProcess: map[string]agent.Handover{"gui": {}}}},
		{"stream in and out of process", agent.Feature{Name: "probe", Streams: probe, OutOfProcess: map[string]agent.Handover{"probe": {}}}},
		{"control request", agent.Feature{Name: "probe", Streams: probe, Control: map[string]agent.ControlHandler{"ping": nil}}},
		{"guest request", agent.Feature{Name: "probe", Streams: probe, Guest: map[string]agent.GuestHandler{"copy": guest}}},
		{"guest request held as a stream", agent.Feature{Name: "probe", Streams: probe, Guest: map[string]agent.GuestHandler{"subscribe": guest}}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			defer func() {
				if recover() == nil {
					t.Fatal("Register didn't panic")
				}
			}()
			h.srv.Register(tc.f)
		})
	}

	// None of the panicking features took "probe" or its stream.
	h.srv.Register(agent.Feature{Name: "probe", Version: 1, Streams: probe})
}

// TestWatchNamesAControlRequest: a watch request the feature has no handler
// of its own for panics, and registers none of the feature.
func TestWatchNamesAControlRequest(t *testing.T) {
	h := start(t, baseConfig(), tcpAddr)
	// "ping" is a control request, but another feature's.
	for _, typ := range []string{"teleport", "ping"} {
		t.Run(typ, func(t *testing.T) {
			defer func() {
				if recover() == nil {
					t.Fatal("Register didn't panic")
				}
			}()
			h.srv.Register(agent.Feature{Name: "probe", Watch: []string{typ}})
		})
	}
	h.srv.Register(agent.Feature{Name: "probe", Version: 1})
}

// TestSnapshotOrder: a new control stream gets the Hello, then Config,
// Updates, Wake and PortListeners, in that order.
func TestSnapshotOrder(t *testing.T) {
	h := start(t, baseConfig(), tcpAddr)
	c, r := openStream(t, h, protocol.StreamControl, protocol.Version)
	defer c.Close()
	var got []string
	for range 4 {
		line, err := protocol.ReadLine(r)
		must(t, err)
		var env protocol.Envelope
		must(t, json.Unmarshal(line, &env))
		got = append(got, env.Type)
	}
	if want := []string{"config", "updates", "wake", "port-listeners"}; !slices.Equal(got, want) {
		t.Errorf("snapshots = %v, want %v", got, want)
	}
}

// TestFeaturesFromRegistry: the Hello's features map is the registered
// features', a feature registered later included.
func TestFeaturesFromRegistry(t *testing.T) {
	h := start(t, baseConfig(), tcpAddr)
	h.srv.Register(agent.Feature{Name: "teleport", Version: 3})
	ctl, err := h.client.Control()
	must(t, err)
	defer ctl.Close()
	for name, want := range map[string]int{"teleport": 3, "terminal": 2, "clipboard": 1} {
		if ctl.Features[name] != want {
			t.Errorf("features[%q] = %d, want %d (map %v)", name, ctl.Features[name], want, ctl.Features)
		}
	}
}

// TestNegotiatedVersionReachesHandler: an app newer than the agent gets the
// agent's version, in its stream handler, in its snapshots and in the Hello.
func TestNegotiatedVersionReachesHandler(t *testing.T) {
	h := start(t, baseConfig(), tcpAddr)
	streamV, snapshotV := make(chan int, 1), make(chan int, 1)
	h.srv.Register(agent.Feature{
		Name: "probe", Version: 1,
		Streams:   map[string]agent.StreamHandler{"probe": func(_ net.Conn, _ protocol.Hello, v int) { streamV <- v }},
		Snapshots: []agent.Snapshot{func(v int, _ map[string]int) any { snapshotV <- v; return nil }},
	})
	const app = 9
	// Protocol 1 is the only version this agent speaks.
	const negotiated = 1

	c, _ := openStream(t, h, "probe", app)
	defer c.Close()
	if v := receive(t, streamV); v != negotiated {
		t.Errorf("stream handler got version %d, want %d", v, negotiated)
	}

	// openStream checks the control stream's Hello carries it too.
	ctl, _ := openStream(t, h, protocol.StreamControl, app)
	defer ctl.Close()
	if v := receive(t, snapshotV); v != negotiated {
		t.Errorf("snapshot got version %d, want %d", v, negotiated)
	}
}

// openStream sends a Hello for stream at version (min 1), and for a control
// stream reads the agent's Hello, checking it carries protocol 1.
func openStream(t *testing.T, h *harness, stream string, version int) (net.Conn, *bufio.Reader) {
	t.Helper()
	c, err := h.client.Dial()
	must(t, err)
	must(t, protocol.WriteJSON(c, protocol.Hello{Type: protocol.TypeHello, Version: version, MinVersion: 1, Stream: stream}))
	r := bufio.NewReader(c)
	if stream == protocol.StreamControl {
		line, err := protocol.ReadLine(r)
		must(t, err)
		var hello protocol.Hello
		must(t, json.Unmarshal(line, &hello))
		if hello.Type != protocol.TypeHello || hello.Version != 1 {
			t.Fatalf("agent's Hello = %s, want a hello at version 1", line)
		}
	}
	return c, r
}

func receive(t *testing.T, ch <-chan int) int {
	t.Helper()
	select {
	case v := <-ch:
		return v
	case <-time.After(10 * time.Second):
		t.Fatal("the handler never ran")
		return 0
	}
}
