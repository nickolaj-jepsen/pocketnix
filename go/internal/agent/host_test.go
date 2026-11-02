package agent_test

import (
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"slices"
	"testing"
	"time"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/client"
	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// startHost serves a guest whose pocketnix-*.target units are [fakeTargets],
// with a guest socket.
func startHost(t *testing.T) (h *harness, active func() []string, hostFile, guestSock string) {
	t.Helper()
	h, _, _, guestSock = startIntegrations(t, nil)
	active, hostFile = fakeTargets(t, h)
	return h, active, hostFile, guestSock
}

// fakeTargets gives h's agent a fake systemctl, which starts and stops units
// that are files in a temp dir, and a host file there. active lists the units.
func fakeTargets(t *testing.T, h *harness) (active func() []string, hostFile string) {
	t.Helper()
	dir := t.TempDir()
	units := filepath.Join(dir, "units")
	must(t, os.Mkdir(units, 0o755))
	systemctl := filepath.Join(dir, "systemctl")
	must(t, os.WriteFile(systemctl, fmt.Appendf(nil, `#!/bin/sh
for a; do
  case $a in
  --*) ;;
  start|stop) verb=$a ;;
  *) if [ $verb = start ]; then touch %[1]s/$a; else rm -f %[1]s/$a; fi ;;
  esac
done
`, units), 0o755))
	h.srv.Systemctl = systemctl
	h.srv.HostFile = filepath.Join(dir, "host.json")
	active = func() []string {
		es, _ := os.ReadDir(units)
		var names []string
		for _, e := range es {
			names = append(names, e.Name())
		}
		return names
	}
	return active, h.srv.HostFile
}

// eventually fails the test unless ok becomes true within 5 s.
func eventually(t *testing.T, what string, ok func() bool) {
	t.Helper()
	for deadline := time.Now().Add(5 * time.Second); !ok(); time.Sleep(10 * time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatalf("no %s within 5s", what)
		}
	}
}

func wantTargets(t *testing.T, active func() []string, want ...string) {
	t.Helper()
	var got []string
	eventually(t, fmt.Sprintf("targets %v", want), func() bool {
		got = active()
		return slices.Equal(got, want)
	})
}

func readHostFile(t *testing.T, path string) protocol.HostState {
	t.Helper()
	var st protocol.HostState
	b, err := os.ReadFile(path)
	must(t, err)
	must(t, json.Unmarshal(b, &st))
	return st
}

func TestHostStateDrivesTargets(t *testing.T) {
	h, active, hostFile, guestSock := startHost(t)
	ctl, err := h.client.Control()
	must(t, err)
	defer ctl.Close()

	must(t, ctl.HostState(protocol.HostState{TimeZone: "Europe/Copenhagen", Online: true, Charging: true}))
	wantTargets(t, active, "pocketnix-charging.target", "pocketnix-online.target", "pocketnix-unmetered.target")
	if st := readHostFile(t, hostFile); !st.Connected || !st.Online || st.TimeZone != "Europe/Copenhagen" {
		t.Errorf("host file: %+v", st)
	}

	// A metered network is online but not unmetered; power saving has its own target.
	must(t, ctl.HostState(protocol.HostState{Online: true, Metered: true, PowerSave: true}))
	wantTargets(t, active, "pocketnix-online.target", "pocketnix-power-save.target")

	text, err := client.Guest(guestSock, protocol.GuestRequest{Type: protocol.GuestHost})
	must(t, err)
	var st protocol.HostState
	must(t, json.Unmarshal([]byte(text), &st))
	if !st.Metered || !st.PowerSave || !st.Connected {
		t.Errorf("pocketnix-guest host: %s", text)
	}

	// The agent runs systemctl on the stream's loss: let it finish before the test's directories go.
	ctl.Close()
	wantTargets(t, active, "pocketnix-power-save.target")
	eventually(t, "a disconnected host file", func() bool { return !readHostFile(t, hostFile).Connected })
}

func TestHostStateLostWithItsStream(t *testing.T) {
	h, active, hostFile, _ := startHost(t)
	first, err := h.client.Control()
	must(t, err)
	defer first.Close()
	must(t, first.HostState(protocol.HostState{Online: true, Charging: true, PowerSave: true}))
	wantTargets(t, active, "pocketnix-charging.target", "pocketnix-online.target", "pocketnix-power-save.target", "pocketnix-unmetered.target")

	// Another stream that never sent a state (the CLI's events) changes nothing when it goes.
	other, err := h.client.Control()
	must(t, err)
	other.Close()
	time.Sleep(100 * time.Millisecond)
	wantTargets(t, active, "pocketnix-charging.target", "pocketnix-online.target", "pocketnix-power-save.target", "pocketnix-unmetered.target")

	// Unknown is not good: no network and no charger, but power saving stays.
	first.Close()
	wantTargets(t, active, "pocketnix-power-save.target")
	eventually(t, "a disconnected host file", func() bool { return !readHostFile(t, hostFile).Connected })
}

func TestHelloSaysWhetherTheStorageBalloonCaps(t *testing.T) {
	h := start(t, baseConfig(), tcpAddr)
	hello := func() protocol.Hello {
		t.Helper()
		c, err := h.client.Dial()
		must(t, err)
		defer c.Close()
		must(t, protocol.WriteJSON(c, protocol.Hello{Type: protocol.TypeHello, Version: protocol.Version, Stream: protocol.StreamControl}))
		got, err := protocol.ReadHello(c)
		must(t, err)
		return got
	}
	if hello().StorageBalloon {
		t.Error("an agent without a balloon says it caps")
	}
	h.srv.Balloon = "/"
	if !hello().StorageBalloon {
		t.Error("an agent with a balloon doesn't say it caps")
	}
}

// Two agents in one process share nothing: an audio stream or a host state on
// one leaves the other's alone.
func TestTwoServers(t *testing.T) {
	pipeA, soundA := soundPipe(t)
	pipeB, soundB := soundPipe(t)
	a, _, _, guestA := startIntegrations(t, map[string]any{"audioPipe": pipeA})
	b, _, _, guestB := startIntegrations(t, map[string]any{"audioPipe": pipeB})
	activeA, fileA := fakeTargets(t, a)
	activeB, fileB := fakeTargets(t, b)

	streamA, err := a.client.Audio()
	must(t, err)
	defer streamA.Close()
	// On one agent a newer stream ends the older; across two it must not.
	streamB, err := b.client.Audio()
	must(t, err)
	defer streamB.Close()
	soundA.Write([]byte("a-one"))
	if got := readN(t, streamA, 5); got != "a-one" {
		t.Errorf("a's stream carried %q", got)
	}
	soundB.Write([]byte("b-one"))
	soundA.Write([]byte("a-two"))
	if got := readN(t, streamB, 5); got != "b-one" {
		t.Errorf("b's stream carried %q", got)
	}
	if got := readN(t, streamA, 5); got != "a-two" {
		t.Errorf("a's stream carried %q after a write to b's pipe", got)
	}

	ctlA, err := a.client.Control()
	must(t, err)
	defer ctlA.Close()
	ctlB, err := b.client.Control()
	must(t, err)
	defer ctlB.Close()
	must(t, ctlA.HostState(protocol.HostState{Online: true, Charging: true}))
	wantTargets(t, activeA, "pocketnix-charging.target", "pocketnix-online.target", "pocketnix-unmetered.target")
	if got := activeB(); len(got) != 0 {
		t.Errorf("a's host state reached b's targets: %v", got)
	}
	// Online on both: b starts its own unit though a's is active.
	must(t, ctlB.HostState(protocol.HostState{Online: true, Metered: true}))
	wantTargets(t, activeB, "pocketnix-online.target")
	wantTargets(t, activeA, "pocketnix-charging.target", "pocketnix-online.target", "pocketnix-unmetered.target")
	if st := readHostFile(t, fileA); st.Metered || !st.Charging {
		t.Errorf("a's host file took b's state: %+v", st)
	}
	if st := readHostFile(t, fileB); !st.Metered || st.Charging {
		t.Errorf("b's host file took a's state: %+v", st)
	}
	guestState := func(sock string) protocol.HostState {
		t.Helper()
		text, err := client.Guest(sock, protocol.GuestRequest{Type: protocol.GuestHost})
		must(t, err)
		var st protocol.HostState
		must(t, json.Unmarshal([]byte(text), &st))
		return st
	}
	if st := guestState(guestA); st.Metered || !st.Charging {
		t.Errorf("a's guest sees b's state: %+v", st)
	}
	if st := guestState(guestB); !st.Metered || st.Charging {
		t.Errorf("b's guest sees a's state: %+v", st)
	}

	// One app going leaves the other's phone known. Each stops its targets
	// before the test's directories go.
	ctlA.Close()
	wantTargets(t, activeA)
	wantTargets(t, activeB, "pocketnix-online.target")
	if st := guestState(guestB); !st.Connected || !st.Online {
		t.Errorf("a's app going reached b's state: %+v", st)
	}
	ctlB.Close()
	wantTargets(t, activeB)
}
