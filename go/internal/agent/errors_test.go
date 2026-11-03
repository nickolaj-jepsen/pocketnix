package agent_test

import (
	"bufio"
	"encoding/json"
	"errors"
	"io"
	"net"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/client"
	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// TestErrorCodes covers each error code with a site that sends it, as a client
// gets it: needs-builds ends an operation, so it comes as Updates.ErrorCode.
func TestErrorCodes(t *testing.T) {
	// Short names: a subtest's name is in its unix socket's path, which has a length limit.
	for _, tc := range []struct {
		code, site string
		fail       func(t *testing.T) error
	}{
		{protocol.CodeUnknownRequest, "control", func(t *testing.T) error {
			h, _, _, _ := startIntegrations(t, nil)
			return controlError(t, h, protocol.Request{Type: "no-such-request"})
		}},
		{protocol.CodeUnknownRequest, "guest", func(t *testing.T) error {
			_, _, _, sock := startIntegrations(t, nil)
			_, err := guestReply(t, sock, protocol.GuestRequest{Type: "no-such-request"})
			return err
		}},
		{protocol.CodeUnknownStream, "hello", func(t *testing.T) error {
			h, _, _, _ := startIntegrations(t, nil)
			c, err := h.client.Dial()
			if err != nil {
				t.Fatal(err)
			}
			defer c.Close()
			protocol.WriteJSON(c, protocol.Hello{Type: protocol.TypeHello, Version: protocol.Version, Stream: "no-such-stream"})
			_, err = protocol.ReadHello(c)
			return err
		}},
		{protocol.CodeUnknownOp, "file", func(t *testing.T) error {
			h, _, _, _ := startIntegrations(t, nil)
			_, err := h.client.File(protocol.Hello{Op: "no-such-op"})
			return err
		}},
		{protocol.CodeDisabled, "poweroff", func(t *testing.T) error {
			h, _, _, _ := startIntegrations(t, nil)
			ctl, err := h.client.Control()
			if err != nil {
				t.Fatal(err)
			}
			defer ctl.Close()
			return ctl.Poweroff()
		}},
		{protocol.CodeDisabled, "audio", func(t *testing.T) error {
			h, _, _, _ := startIntegrations(t, nil)
			_, err := h.client.Audio()
			return err
		}},
		{protocol.CodeDisabled, "gui", func(t *testing.T) error {
			h, _, _, _ := startIntegrations(t, nil)
			_, err := h.client.GUI()
			return err
		}},
		{protocol.CodeUnavailable, "open", func(t *testing.T) error {
			_, _, _, sock := startIntegrations(t, nil)
			_, err := guestReply(t, sock, protocol.GuestRequest{Type: protocol.GuestOpen, URL: "https://example.org"})
			return err
		}},
		{protocol.CodeNotFound, "pty", func(t *testing.T) error {
			h, _, _, _ := startIntegrations(t, nil)
			_, err := h.client.PTY("no-such-profile", 24, 80)
			return err
		}},
		{protocol.CodeNotFound, "read", func(t *testing.T) error {
			h, _, _, _ := startIntegrations(t, nil)
			_, err := h.client.ReadFile("missing")
			return err
		}},
		{protocol.CodeInvalid, "forward", func(t *testing.T) error {
			h, _, _, _ := startIntegrations(t, nil)
			_, err := h.client.Forward(70000)
			return err
		}},
		{protocol.CodeInvalid, "line", func(t *testing.T) error {
			_, _, _, sock := startIntegrations(t, nil)
			c, err := net.Dial("unix", sock)
			if err != nil {
				t.Fatal(err)
			}
			defer c.Close()
			c.Write([]byte("{\n"))
			_, err = readGuestReply(t, c)
			return err
		}},
		{protocol.CodeDenied, "write", func(t *testing.T) error {
			h, _, _, _ := startIntegrations(t, nil)
			return h.client.WriteFile("", []byte("x"))
		}},
		{protocol.CodeNeedsBuilds, "apply", func(t *testing.T) error {
			ctl := startWouldBuild(t)
			_, err := ctl.Run(func() error { return ctl.UpdateApplyWith("", false) })
			return err
		}},
		{protocol.CodeNeedsBuilds, "add", func(t *testing.T) error {
			ctl := startWouldBuild(t)
			_, err := ctl.Run(func() error { return ctl.PackageAdd([]string{"portal"}, false) })
			return err
		}},
		{protocol.CodeNeedsBuilds, "run", func(t *testing.T) error {
			ctl := startWouldBuild(t)
			_, err := ctl.Run(func() error { return ctl.RunPackage("portal", false) })
			return err
		}},
		{protocol.CodeBusy, "check", func(t *testing.T) error {
			g := newFakeGuest(t)
			ctl := startUpdates(t, g, buildHost)
			must(t, os.WriteFile(filepath.Join(g.dir, "hang"), nil, 0o644))
			must(t, ctl.UpdateCheck())
			if _, err := ctl.WaitUpdates(func(u protocol.Updates) bool { return u.State == protocol.UpdateChecking }); err != nil {
				t.Fatal(err)
			}
			defer ctl.UpdateCancel()
			return ctl.UpdateCheck()
		}},
	} {
		t.Run(tc.code+"/"+tc.site, func(t *testing.T) {
			if err := tc.fail(t); !protocol.HasCode(err, tc.code) {
				t.Errorf("got %v (code %q), want code %q", err, protocol.CodeOf(err), tc.code)
			}
		})
	}
}

// startWouldBuild starts a managed guest where everything would build on the phone.
func startWouldBuild(t *testing.T) *client.Control {
	t.Helper()
	g := newManagedGuest(t)
	ctl, _ := startManaged(t, g)
	g.dryRun(t, dryRun)
	return ctl
}

// An operation's code goes with its error: neither a later failure without a
// code nor a success keeps it.
func TestUpdatesErrorCodeFollowsItsError(t *testing.T) {
	g := newManagedGuest(t)
	ctl, _ := startManaged(t, g)
	g.dryRun(t, dryRun)

	u, _ := ctl.Run(func() error { return ctl.UpdateApplyWith("", false) })
	if u.Error == "" || u.ErrorCode != protocol.CodeNeedsBuilds {
		t.Fatalf("a blocked apply: error %q, code %q", u.Error, u.ErrorCode)
	}

	show := g.read(t, "show.json")
	g.write(t, "show.json", "not json")
	u, _ = ctl.Run(func() error { return ctl.UpdateCheckPin("") })
	if u.Error == "" || u.ErrorCode != "" {
		t.Fatalf("a failure without a code: error %q, code %q", u.Error, u.ErrorCode)
	}
	g.write(t, "show.json", show)

	u, _ = ctl.Run(func() error { return ctl.UpdateApplyWith("", false) })
	if u.ErrorCode != protocol.CodeNeedsBuilds {
		t.Fatalf("blocked again: error %q, code %q", u.Error, u.ErrorCode)
	}
	u, err := ctl.Run(func() error { return ctl.UpdateApplyWith("", true) })
	if err != nil || u.Error != "" || u.ErrorCode != "" {
		t.Fatalf("a success: %v, error %q, code %q", err, u.Error, u.ErrorCode)
	}
}

// Apps that predate codes match this prefix.
func TestUnknownRequestPrefix(t *testing.T) {
	h, _, _, sock := startIntegrations(t, nil)
	if err := controlError(t, h, protocol.Request{Type: "no-such-request"}); err == nil || !strings.HasPrefix(err.(*protocol.RemoteError).Message, "unknown request") {
		t.Errorf("control: %v", err)
	}
	reply, _ := guestReply(t, sock, protocol.GuestRequest{Type: "no-such-request"})
	if !strings.HasPrefix(reply.Error, "unknown request") || reply.Code != protocol.CodeUnknownRequest {
		t.Errorf("guest socket: %+v", reply)
	}
}

// controlError sends req on a fresh control stream and returns the error
// that answers it, skipping the pushes before it.
func controlError(t *testing.T, h *harness, req protocol.Request) error {
	t.Helper()
	c, err := h.client.Dial()
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	protocol.WriteJSON(c, protocol.Hello{Type: protocol.TypeHello, Version: protocol.Version, Stream: protocol.StreamControl})
	if _, err := protocol.ReadHello(c); err != nil {
		t.Fatal(err)
	}
	req.ID = 7
	protocol.WriteJSON(c, req)
	r := bufio.NewReader(c)
	for {
		line, err := protocol.ReadLine(r)
		if err != nil {
			t.Fatal(err)
		}
		var e protocol.Error
		if json.Unmarshal(line, &e) == nil && e.ID == req.ID {
			if e.Type != protocol.TypeError {
				return nil
			}
			return &protocol.RemoteError{Message: e.Message, Code: e.Code}
		}
	}
}

// guestReply sends req on the guest socket and returns the reply as it came,
// and its error with the reply's code.
func guestReply(t *testing.T, sock string, req protocol.GuestRequest) (protocol.GuestReply, error) {
	t.Helper()
	c, err := net.Dial("unix", sock)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	protocol.WriteJSON(c, req)
	return readGuestReply(t, c)
}

func readGuestReply(t *testing.T, r io.Reader) (protocol.GuestReply, error) {
	t.Helper()
	line, err := protocol.ReadLine(r)
	if err != nil {
		t.Fatal(err)
	}
	var reply protocol.GuestReply
	if err := json.Unmarshal(line, &reply); err != nil {
		t.Fatal(err)
	}
	if reply.Error == "" {
		return reply, nil
	}
	return reply, protocol.WithCode(reply.Code, errors.New(reply.Error))
}

// TestUpdatesDisabled: under updates.disabled, every operation that would change
// the machine's system or store is refused by code. The guest is managed and has
// generation 1, which the same requests are served on without the flag: nothing but
// the flag can be what refuses them.
func TestUpdatesDisabled(t *testing.T) {
	requests := []protocol.Request{
		{Type: protocol.TypeReclaim},
		{Type: protocol.TypeSwitchGeneration, Generation: 1},
		{Type: protocol.TypeUpdateCheck},
		{Type: protocol.TypeUpdateApply},
		{Type: protocol.TypePackageAdd, Packages: []string{"hello"}},
		{Type: protocol.TypePackageRemove, Packages: []string{"hello"}},
		{Type: protocol.TypeRun, Package: "hello"},
	}
	for _, req := range requests {
		t.Run(req.Type, func(t *testing.T) {
			_, h := startManagedUpdates(t, newManagedGuest(t), map[string]any{"disabled": true})
			if err := controlError(t, h, req); protocol.CodeOf(err) != protocol.CodeDisabled {
				t.Errorf("disabled: %v, want code %s", err, protocol.CodeDisabled)
			}
			waitUpdaterIdle(t, h)

			_, h = startManagedUpdates(t, newManagedGuest(t), map[string]any{})
			if err := controlError(t, h, req); protocol.CodeOf(err) == protocol.CodeDisabled {
				t.Errorf("without the flag: %v, so something else refuses it", err)
			}
			waitUpdaterIdle(t, h)
		})
	}
}

// waitUpdaterIdle returns once what a request started has ended: its fake guest
// is in a TempDir, which the test's end removes.
func waitUpdaterIdle(t *testing.T, h *harness) {
	t.Helper()
	deadline := time.Now().Add(30 * time.Second)
	for h.srv.Updates.State().State != protocol.UpdateIdle {
		if time.Now().After(deadline) {
			t.Fatalf("the updater is still %s", h.srv.Updates.State().State)
		}
		time.Sleep(5 * time.Millisecond)
	}
}
