package agent_test

import (
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/agent"
	"github.com/nickolaj-jepsen/pocketnix/go/internal/client"
	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// waitFile waits for a session to make path, within 20 s.
func waitFile(t *testing.T, path string) {
	t.Helper()
	for deadline := time.Now().Add(20 * time.Second); ; time.Sleep(20 * time.Millisecond) {
		if _, err := os.Stat(path); err == nil {
			return
		}
		if time.Now().After(deadline) {
			t.Fatalf("no %s within 20s", path)
		}
	}
}

// detached opens a reattachable session, reads up to its "started" and drops
// the stream; it returns once the agent has the session detached, with the
// session's tab and the bytes read.
func detached(t *testing.T, h *harness) (string, int64) {
	t.Helper()
	p, err := h.client.OpenPTY(client.PTYOptions{Reattach: true, Rows: 24, Cols: 80})
	must(t, err)
	readUntil(t, p, "started")
	off := p.Received()
	p.Drop()
	eventually(t, "the dropped stream's detach", func() bool { return !h.srv.Attached(p.Tab) })
	return p.Tab, off
}

func TestPTYReattachReplaysWhatWasMissed(t *testing.T) {
	dir := t.TempDir()
	goOn, printed := filepath.Join(dir, "go"), filepath.Join(dir, "printed")
	h := start(t, ptyConfig(`echo started; until [ -e `+goOn+` ]; do sleep 0.05; done; echo missed-output; touch `+printed+`; exec cat`), unixAddr)
	tab, off := detached(t, h)
	must(t, os.WriteFile(goOn, nil, 0o644))
	waitFile(t, printed)

	p, err := h.client.OpenPTY(client.PTYOptions{Tab: tab, Offset: off})
	must(t, err)
	defer p.Close()
	if p.Tab != tab || p.Offset != off {
		t.Errorf("reattached tab %q at %d, want %q at %d", p.Tab, p.Offset, tab, off)
	}
	p.Write([]byte("live-input\r"))
	out := readUntil(t, p, "live-input")
	if n := strings.Count(out, "missed-output"); n != 1 || strings.Contains(out, "started") {
		t.Errorf("reattached output %q: want the missed line once and nothing read before", out)
	}
}

func TestPTYCloseFrameEndsSession(t *testing.T) {
	pidFile := filepath.Join(t.TempDir(), "pid")
	h := start(t, ptyConfig(`echo $$ > `+pidFile+`; echo started; exec sleep 3600`), unixAddr)
	p, err := h.client.OpenPTY(client.PTYOptions{Reattach: true, Rows: 24, Cols: 80})
	must(t, err)
	readUntil(t, p, "started")
	b, err := os.ReadFile(pidFile)
	must(t, err)
	pid, _ := strconv.Atoi(strings.TrimSpace(string(b)))
	p.Close()
	for deadline := time.Now().Add(10 * time.Second); syscall.Kill(pid, 0) == nil; time.Sleep(50 * time.Millisecond) {
		if time.Now().After(deadline) {
			t.Fatalf("session process %d still alive after its tab closed", pid)
		}
	}
	eventually(t, "the closed session's refusal", func() bool {
		_, err := h.client.OpenPTY(client.PTYOptions{Tab: p.Tab})
		return protocol.HasCode(err, protocol.CodeNotFound)
	})
}

func TestPTYReattachRefusals(t *testing.T) {
	h := start(t, ptyConfig(`echo started; exec cat`), unixAddr)
	if _, err := h.client.OpenPTY(client.PTYOptions{Tab: "00000000deadbeef"}); !protocol.HasCode(err, protocol.CodeNotFound) {
		t.Errorf("reattach to an unknown tab: %v, want %s", err, protocol.CodeNotFound)
	}
	tab, _ := detached(t, h)
	if _, err := h.client.OpenPTY(client.PTYOptions{Tab: tab, Offset: 1 << 40}); !protocol.HasCode(err, protocol.CodeInvalid) {
		t.Errorf("reattach past the session's output: %v, want %s", err, protocol.CodeInvalid)
	}
	if _, err := h.client.OpenPTY(client.PTYOptions{Tab: tab, Offset: -1}); !protocol.HasCode(err, protocol.CodeInvalid) {
		t.Errorf("reattach at a negative offset: %v, want %s", err, protocol.CodeInvalid)
	}
}

// A session whose app doesn't reattach ends with its stream, so no other
// stream takes it over.
func TestPTYLegacySessionRefusesReattach(t *testing.T) {
	h := start(t, ptyConfig(`echo started; exec cat`), unixAddr)
	p, err := h.client.OpenPTY(client.PTYOptions{Rows: 24, Cols: 80})
	must(t, err)
	defer p.Close()
	readUntil(t, p, "started")
	if _, err := h.client.OpenPTY(client.PTYOptions{Tab: p.Tab}); !protocol.HasCode(err, protocol.CodeInvalid) {
		t.Errorf("reattach to a legacy session: %v, want %s", err, protocol.CodeInvalid)
	}
}

func TestPTYHungUpSessionRefusesReattach(t *testing.T) {
	hupped := filepath.Join(t.TempDir(), "hupped")
	// Outlives the hang-up, until the agent's kill.
	h := start(t, ptyConfig(`trap 'touch `+hupped+`' HUP; echo started; while :; do sleep 0.05; done`), unixAddr)
	p, err := h.client.OpenPTY(client.PTYOptions{Reattach: true, Rows: 24, Cols: 80})
	must(t, err)
	readUntil(t, p, "started")
	p.Close()
	waitFile(t, hupped)
	if _, err := h.client.OpenPTY(client.PTYOptions{Tab: p.Tab}); !protocol.HasCode(err, protocol.CodeNotFound) {
		t.Errorf("reattach to a hung-up session: %v, want %s", err, protocol.CodeNotFound)
	}
}

func TestPTYReattachAtTheEndGetsOnlyLiveOutput(t *testing.T) {
	h := start(t, ptyConfig(`echo started; exec cat`), unixAddr)
	p, err := h.client.OpenPTY(client.PTYOptions{Reattach: true, Rows: 24, Cols: 80})
	must(t, err)
	readUntil(t, p, "started\r\n")
	end := p.Received()
	p.Drop()

	r, err := h.client.OpenPTY(client.PTYOptions{Tab: p.Tab, Offset: end})
	must(t, err)
	defer r.Close()
	if r.Offset != end {
		t.Errorf("reattached at %d, want %d", r.Offset, end)
	}
	r.Write([]byte("live-input\r"))
	if out := readUntil(t, r, "live-input"); !strings.HasPrefix(out, "live-input") {
		t.Errorf("reattached output %q: want the live echo first", out)
	}
}

// A second stream naming an attached tab takes it over: the first ends, and
// the session runs on.
func TestPTYSecondAttachWins(t *testing.T) {
	h := start(t, ptyConfig(`echo started; exec cat`), unixAddr)
	first, err := h.client.OpenPTY(client.PTYOptions{Reattach: true, Rows: 24, Cols: 80})
	must(t, err)
	defer first.Drop()
	readUntil(t, first, "started")

	second, err := h.client.OpenPTY(client.PTYOptions{Tab: first.Tab, Offset: first.Received()})
	must(t, err)
	defer second.Close()
	ended := make(chan struct{})
	go func() {
		drain(first)
		close(ended)
	}()
	select {
	case <-ended:
	case <-time.After(5 * time.Second):
		t.Fatal("the first stream still open after a second attached")
	}
	second.Write([]byte("live-input\r"))
	readUntil(t, second, "live-input")
}

// A detached session that prints more than the ring holds runs on, and a
// reattach from an offset the ring dropped gets the ring from its start.
func TestPTYDetachedFloodNeitherBlocksNorGrows(t *testing.T) {
	dir := t.TempDir()
	goOn, printed := filepath.Join(dir, "go"), filepath.Join(dir, "printed")
	h := start(t, ptyConfig(`echo started; until [ -e `+goOn+` ]; do sleep 0.05; done; head -c 3000000 /dev/zero | tr '\0' x; echo; echo flood-done; touch `+printed+`; exec cat`), unixAddr)
	tab, _ := detached(t, h)
	must(t, os.WriteFile(goOn, nil, 0o644))
	waitFile(t, printed)

	p, err := h.client.OpenPTY(client.PTYOptions{Tab: tab})
	must(t, err)
	defer p.Close()
	// Up to the session's end: nothing follows the flood's last line.
	readUntil(t, p, "flood-done\r\n")
	if end := p.Received(); p.Offset != end-agent.SessionRing {
		t.Errorf("the replay starts at %d, want the session's end %d less the ring's %d", p.Offset, end, agent.SessionRing)
	}
}

func TestPTYReloadKeepsDetachedSession(t *testing.T) {
	h := start(t, ptyConfig(`echo started; exec cat`), unixAddr)
	tab, off := detached(t, h)
	must(t, h.srv.Reload())
	p, err := h.client.OpenPTY(client.PTYOptions{Tab: tab, Offset: off})
	must(t, err)
	defer p.Close()
	if p.Tab != tab {
		t.Errorf("reattached tab %q, want %q", p.Tab, tab)
	}
	p.Write([]byte("after-reload\r"))
	readUntil(t, p, "after-reload")
}

// A session that exits while detached keeps its last output and status for
// the reattach.
func TestPTYExitWhileDetachedIsReported(t *testing.T) {
	dir := t.TempDir()
	goOn, printed := filepath.Join(dir, "go"), filepath.Join(dir, "printed")
	h := start(t, ptyConfig(`echo started; until [ -e `+goOn+` ]; do sleep 0.05; done; echo last-words; touch `+printed+`; exit 5`), unixAddr)
	tab, off := detached(t, h)
	must(t, os.WriteFile(goOn, nil, 0o644))
	waitFile(t, printed)
	eventually(t, "the program's exit", func() bool { return h.srv.Exited(tab) })
	ctl, err := h.client.Control()
	must(t, err)
	defer ctl.Close()
	if !listed(t, ctl, tab) {
		t.Errorf("session %q, exited while detached, is not listed before a reattach reads its exit", tab)
	}

	p, err := h.client.OpenPTY(client.PTYOptions{Tab: tab, Offset: off})
	must(t, err)
	defer p.Close()
	readUntil(t, p, "last-words")
	drain(p)
	if status, err := p.Exit(); err != nil || status != 5 {
		t.Errorf("exit = %d, %v; want 5", status, err)
	}
	eventually(t, "the read exit's removal from the list", func() bool { return !listed(t, ctl, tab) })
}

// listed reports whether the sessions request names tab.
func listed(t *testing.T, ctl *client.Control, tab string) bool {
	t.Helper()
	list, err := ctl.Sessions()
	must(t, err)
	for _, s := range list {
		if s.Tab == tab {
			return true
		}
	}
	return false
}

// The list names the sessions a reattach can take, with where their output
// is, and not a legacy peer's or a hung-up one.
func TestSessionsListsWhatAReattachCanTake(t *testing.T) {
	h := start(t, ptyConfig(`echo started; exec cat`), unixAddr)
	tab, off := detached(t, h)
	legacy, err := h.client.OpenPTY(client.PTYOptions{Rows: 24, Cols: 80})
	must(t, err)
	defer legacy.Close()
	readUntil(t, legacy, "started")
	closed, err := h.client.OpenPTY(client.PTYOptions{Reattach: true, Rows: 24, Cols: 80})
	must(t, err)
	readUntil(t, closed, "started")
	closed.Close()

	ctl, err := h.client.Control()
	must(t, err)
	defer ctl.Close()
	eventually(t, "the closed session's removal", func() bool {
		list, err := ctl.Sessions()
		must(t, err)
		for _, s := range list {
			if s.Tab == closed.Tab {
				return false
			}
		}
		return true
	})
	list, err := ctl.Sessions()
	must(t, err)
	var got *protocol.SessionInfo
	for i, s := range list {
		if s.Tab == legacy.Tab {
			t.Errorf("a legacy peer's session %q is listed", s.Tab)
		}
		if s.Tab == tab {
			got = &list[i]
		}
	}
	if got == nil {
		t.Fatalf("detached session %q not in %v", tab, list)
	}
	if got.Profile != "t" || got.End < off {
		t.Errorf("listed %+v, want profile t and an end of at least %d", *got, off)
	}
}
