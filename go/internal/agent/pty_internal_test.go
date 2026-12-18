package agent

import (
	"net"
	"testing"
	"time"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

type stubCore struct{ cfg *File }

func (c *stubCore) config() *File            { return c.cfg }
func (*stubCore) hello(int) protocol.Hello   { return protocol.Hello{Type: protocol.TypeHello} }
func (*stubCore) pushLatest(func() any)      {}
func (*stubCore) event(protocol.Event) error { return nil }

// A limit that fires while a reattach holds the session, and so finds a later
// detach's limit armed when it gets the session, leaves that one to count.
func TestExpiryFiredDuringAReattachLeavesTheNextDetachsLimit(t *testing.T) {
	core := &stubCore{cfg: &File{detachedTimeout: time.Millisecond}}
	term := &terminal{core: core}
	s := &session{id: "tab", t: term, place: term.reserve(), exited: make(chan struct{})}
	close(s.exited)
	term.sessions = map[string]*session{s.id: s}

	s.mu.Lock()
	s.startExpiry()
	// Long enough for the timer to fire and wait for s.mu.
	time.Sleep(50 * time.Millisecond)
	s.stopExpiry() // the reattach
	core.cfg = &File{detachedTimeout: time.Hour}
	s.startExpiry() // the next detach
	s.mu.Unlock()

	// Long enough for the fired timer to take s.mu.
	time.Sleep(50 * time.Millisecond)
	s.mu.Lock()
	hungUp := s.hungUp
	s.mu.Unlock()
	if hungUp || term.session(s.id) == nil {
		t.Error("the limit stopped by the reattach ended the session")
	}
	s.mu.Lock()
	s.stopExpiry()
	s.mu.Unlock()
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
