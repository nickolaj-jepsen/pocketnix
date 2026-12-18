package agent

import (
	"net"
	"testing"
	"testing/synctest"
	"time"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

type stubCore struct{ cfg *File }

func (c *stubCore) config() *File             { return c.cfg }
func (*stubCore) hello(int) protocol.Hello    { return protocol.Hello{Type: protocol.TypeHello} }
func (*stubCore) pushLatest(func() any)       {}
func (*stubCore) event(protocol.Event) error  { return nil }
func (*stubCore) noticeLatest(func() any)     {}
func (*stubCore) notice(protocol.Event) error { return nil }
func (*stubCore) serves(string, int) bool     { return false }

// ptyless is a terminal with one session, "tab", that has no program or pty,
// so it runs on a fake clock; closing the conn drops the session's stream.
func ptyless(t *testing.T, limit time.Duration) (*terminal, net.Conn) {
	t.Helper()
	term := &terminal{core: &stubCore{cfg: &File{detachedTimeout: limit}}}
	c, app := net.Pipe()
	a := &attachment{c: c, w: &lockedWriter{w: c}}
	s := &session{id: "tab", t: term, place: term.reserve(), exited: make(chan struct{}), life: newLifecycle(a, false)}
	close(s.exited)
	term.add(s)
	go s.serve(a)
	return term, app
}

func TestDetachedLimitCountsFromTheLastDetach(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		term, app := ptyless(t, time.Hour)
		lives := func(when string) {
			t.Helper()
			synctest.Wait()
			if term.session("tab") == nil {
				t.Fatalf("the session is gone %s", when)
			}
		}
		app.Close()
		time.Sleep(40 * time.Minute)

		c, app := net.Pipe()
		defer app.Close()
		go term.reattach(c, protocol.Hello{Tab: "tab"}, protocol.Version)
		if _, err := protocol.ReadHello(app); err != nil {
			t.Fatal(err)
		}
		time.Sleep(40 * time.Minute)
		lives("with a stream attached, at the first detach's limit")

		app.Close()
		time.Sleep(59 * time.Minute)
		lives("before the second detach's limit")
		time.Sleep(2 * time.Minute)
		synctest.Wait()
		if term.session("tab") != nil {
			t.Error("the session is kept past the second detach's limit")
		}
		if term.places != 0 {
			t.Errorf("%d places held once the session is gone, want 0", term.places)
		}
	})
}

func TestDetachedSessionIsKeptWithoutALimit(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		term, app := ptyless(t, 0)
		app.Close()
		time.Sleep(10_000 * time.Hour)
		synctest.Wait()
		if term.session("tab") == nil {
			t.Error("a detached session ended with no limit set")
		}
	})
}

// freePlaces counts the places left under MaxSessions by taking them.
func freePlaces(term *terminal) int {
	n := 0
	for term.reserve() != nil {
		n++
	}
	return n
}

func TestPlaceReleasedTwiceIsGivenBackOnce(t *testing.T) {
	term := &terminal{}
	p := term.reserve()
	term.reserve()
	p.release()
	p.release()
	if n := freePlaces(term); n != MaxSessions-1 {
		t.Errorf("%d places free with one held, want %d", n, MaxSessions-1)
	}
}

// The program has started by the time its Hello is written.
func TestFailedHelloWriteGivesItsPlaceBack(t *testing.T) {
	cfg := &File{Shell: "/bin/sh"}
	cfg.Terminal.Profiles = []protocol.Profile{{Name: "t", Command: "exec cat"}}
	term := &terminal{core: &stubCore{cfg: cfg}}
	c, app := net.Pipe()
	app.Close()
	term.servePTY(c, protocol.Hello{Profile: "t", Rows: 24, Cols: 80}, protocol.Version)
	if len(term.sessions) != 0 {
		t.Errorf("%d sessions after a failed Hello, want none", len(term.sessions))
	}
	if n := freePlaces(term); n != MaxSessions {
		t.Errorf("%d places free after a failed Hello, want %d", n, MaxSessions)
	}
}
