package agent_test

import (
	"bufio"
	"encoding/json"
	"net"
	"strings"
	"testing"
	"time"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/client"
	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// connectWatcher opens a watch stream and waits until the agent registered it.
func connectWatcher(t *testing.T, h *harness) *client.Control {
	t.Helper()
	ctl, err := h.client.Watch()
	must(t, err)
	t.Cleanup(func() { ctl.Close() })
	must(t, ctl.Ping())
	return ctl
}

// rawWatcher opens a watch stream for an app that serves features, and
// returns its lines after the Hello.
func rawWatcher(t *testing.T, h *harness, features map[string]int) (net.Conn, *bufio.Reader) {
	t.Helper()
	c, err := h.client.Dial()
	must(t, err)
	t.Cleanup(func() { c.Close() })
	must(t, protocol.WriteJSON(c, protocol.Hello{Type: protocol.TypeHello, Version: protocol.Version, Stream: protocol.StreamWatch, Features: features}))
	r := bufio.NewReader(c)
	var hello protocol.Hello
	readJSON(t, c, r, &hello)
	if hello.Type != protocol.TypeHello {
		t.Fatalf("the agent answered %+v", hello)
	}
	return c, r
}

func readJSON(t *testing.T, c net.Conn, r *bufio.Reader, v any) {
	t.Helper()
	must(t, c.SetReadDeadline(time.Now().Add(5*time.Second)))
	line, err := protocol.ReadLine(r)
	must(t, err)
	must(t, json.Unmarshal(line, v))
}

func TestAWatcherGetsNotificationsAndAnswersThem(t *testing.T) {
	h, _, _, sock := startIntegrations(t, nil)
	watcher := connectWatcher(t, h)
	sub, err := client.Subscribe(sock)
	must(t, err)
	defer sub.Close()

	n, err := client.GuestCall(sock, protocol.GuestRequest{Type: protocol.GuestNotify, Title: "build", Body: "done", Actions: []protocol.NotifyAction{{Key: "ok", Label: "OK"}}})
	must(t, err)
	if ev := eventOf(t, watcher, protocol.TypeNotify); ev.Title != "build" || ev.Notification != n.ID {
		t.Errorf("event = %+v, want notification %d", ev, n.ID)
	}
	must(t, watcher.NotifyAction(n.ID, "ok"))
	must(t, watcher.NotifyClosed(n.ID, protocol.ClosedDismissed))
	for _, want := range []protocol.GuestEvent{
		{Type: protocol.TypeNotifyAction, ID: n.ID, Key: "ok"},
		{Type: protocol.TypeNotifyClosed, ID: n.ID, Reason: protocol.ClosedDismissed},
	} {
		if ev, err := sub.Next(); err != nil || ev != want {
			t.Errorf("the subscriber got %+v, %v, want %+v", ev, err, want)
		}
	}
	_, err = client.GuestCall(sock, protocol.GuestRequest{Type: protocol.GuestNotifyClose, ID: n.ID})
	must(t, err)
	if ev := eventOf(t, watcher, protocol.TypeNotifyClose); ev.Notification != n.ID {
		t.Errorf("event = %+v, want a close of %d", ev, n.ID)
	}
}

// TestAWatcherIsNoConnectedApp: what needs the app fails at once with only a
// watcher there, as it does with nobody.
func TestAWatcherIsNoConnectedApp(t *testing.T) {
	h, _, _, sock := startIntegrations(t, nil)
	connectWatcher(t, h)
	for _, req := range []protocol.GuestRequest{
		{Type: protocol.GuestOpen, URL: "https://nixos.org"},
		{Type: protocol.GuestPick},
		{Type: protocol.GuestSave, Name: "a.txt"},
		{Type: protocol.GuestShare, Text: "a"},
		{Type: protocol.GuestCopy, Text: "a"},
	} {
		t.Run(req.Type, func(t *testing.T) {
			wantCode(t, result(t, guestAsync(sock, req)).err, protocol.CodeUnavailable)
		})
	}
	var host protocol.HostState
	text, err := client.Guest(sock, protocol.GuestRequest{Type: protocol.GuestHost})
	must(t, err)
	must(t, json.Unmarshal([]byte(text), &host))
	if host.Connected {
		t.Errorf("host = %s, want not connected", text)
	}
}

// TestAWatcherGetsNothingElse: whatever an app on this guest gets, the
// watcher's lines are its pong and the notification after it all.
func TestAWatcherGetsNothingElse(t *testing.T) {
	h, _, _, sock := startIntegrations(t, map[string]any{"power": map[string]any{"wakeLocks": map[string]any{"enable": true}}})
	// Without the notify feature's questions, so no asks snapshot either.
	c, r := rawWatcher(t, h, map[string]int{protocol.FeatureNotify: 1})
	must(t, protocol.WriteJSON(c, protocol.Request{Type: protocol.TypePing}))
	var first protocol.Envelope
	readJSON(t, c, r, &first)
	if first.Type != protocol.TypePong {
		t.Errorf("the first line after the Hello is %q, want a pong", first.Type)
	}

	ctl := connectApp(t, h)
	recvConfig(t, ctl)
	<-ctl.Wakes()
	_, err := client.Guest(sock, protocol.GuestRequest{Type: protocol.GuestCopy, Text: "secret"})
	must(t, err)
	eventOf(t, ctl, protocol.TypeGuestClipboard)
	_, err = client.Guest(sock, protocol.GuestRequest{Type: protocol.GuestOpen, URL: "https://nixos.org"})
	must(t, err)
	eventOf(t, ctl, protocol.TypeOpen)
	must(t, h.srv.Reload())
	recvConfig(t, ctl)
	h.srv.Inhibited("make")
	select {
	case <-ctl.Wakes():
	case <-time.After(5 * time.Second):
		t.Fatal("no wake push within 5s")
	}

	_, err = client.Guest(sock, protocol.GuestRequest{Type: protocol.GuestNotify, Body: "last"})
	must(t, err)
	var next protocol.Event
	readJSON(t, c, r, &next)
	if next.Type != protocol.TypeNotify || next.Body != "last" {
		t.Errorf("the watcher got %+v before the notification", next)
	}
}

func TestAWatcherMayOnlyAsk(t *testing.T) {
	h, _, _, sock := startIntegrations(t, nil)
	h.srv.Power = noopPower{}
	must(t, connectApp(t, h).SetClipboard("the app's"))
	watcher := connectWatcher(t, h)
	for name, ask := range map[string]func() error{
		protocol.TypePoweroff:     watcher.Poweroff,
		protocol.TypeSetClipboard: func() error { return watcher.SetClipboard("the watcher's") },
		protocol.TypeHostState:    func() error { return watcher.HostState(protocol.HostState{Online: true}) },
		protocol.TypeHistory:      func() error { _, err := watcher.History(0); return err },
	} {
		t.Run(name, func(t *testing.T) { wantCode(t, ask(), protocol.CodeUnknownRequest) })
	}
	if got, err := client.Guest(sock, protocol.GuestRequest{Type: protocol.GuestPaste}); err != nil || got != "the app's" {
		t.Errorf("paste = %q, %v", got, err)
	}
	must(t, watcher.Ping())
}

func TestAWatcherListsSessions(t *testing.T) {
	h := start(t, ptyConfig(`echo started; exec cat`), unixAddr)
	tab, _ := detached(t, h)
	if !listed(t, connectWatcher(t, h), tab) {
		t.Errorf("session %q isn't listed", tab)
	}
}

func TestAWatchersEndLeavesTheHostState(t *testing.T) {
	h, _, _, sock := startIntegrations(t, nil)
	watcher := connectWatcher(t, h)
	must(t, connectApp(t, h).HostState(protocol.HostState{TimeZone: "Asia/Tokyo"}))
	must(t, watcher.Close())
	eventually(t, "end of the watch stream", func() bool { return h.srv.Watchers() == 0 })
	text, err := client.Guest(sock, protocol.GuestRequest{Type: protocol.GuestHost})
	must(t, err)
	if !strings.Contains(text, `"connected":true`) {
		t.Errorf("host = %s, want still connected", text)
	}
}

func TestAWatcherGetsTheOpenAsks(t *testing.T) {
	h, _, _, sock := startIntegrations(t, nil)
	ctl := connectApp(t, h)
	guestAsync(sock, question(""))
	id := waitAsks(t, ctl, 1)[0].Notification

	c, r := rawWatcher(t, h, map[string]int{protocol.FeatureNotify: protocol.NotifyAskVersion})
	var got protocol.Asks
	readJSON(t, c, r, &got)
	if got.Type != protocol.TypeAsks || len(got.Asks) != 1 || got.Asks[0].Notification != id {
		t.Errorf("the first push = %+v, want question %d", got, id)
	}

	old, r := rawWatcher(t, h, map[string]int{protocol.FeatureNotify: protocol.NotifyAskVersion - 1})
	must(t, protocol.WriteJSON(old, protocol.Request{Type: protocol.TypePing}))
	var first protocol.Envelope
	readJSON(t, old, r, &first)
	if first.Type != protocol.TypePong {
		t.Errorf("an app without questions got %q first", first.Type)
	}
}

func TestAskIsShownByAWatcher(t *testing.T) {
	h, _, _, sock := startIntegrations(t, nil)
	watcher := connectWatcher(t, h)
	reply := guestAsync(sock, question(""))
	must(t, watcher.NotifyAction(waitAsks(t, watcher, 1)[0].Notification, "yes"))
	if r := result(t, reply); r.err != nil || r.reply.Text != "yes" {
		t.Errorf("reply = %+v, %v", r.reply, r.err)
	}
	waitAsks(t, watcher, 0)
}

// TestAskNeedsAWatcherThatCanShowIt: a watching app too old for questions
// doesn't keep one waiting.
func TestAskNeedsAWatcherThatCanShowIt(t *testing.T) {
	h, _, _, sock := startIntegrations(t, nil)
	rawWatcher(t, h, map[string]int{protocol.FeatureNotify: protocol.NotifyAskVersion - 1})
	wantCode(t, result(t, guestAsync(sock, question(""))).err, protocol.CodeUnavailable)
}

// oneConn is a listener that accepts conn alone.
type oneConn struct{ conn chan net.Conn }

func (l oneConn) Accept() (net.Conn, error) {
	if c, ok := <-l.conn; ok {
		return c, nil
	}
	return nil, net.ErrClosed
}
func (oneConn) Close() error   { return nil }
func (oneConn) Addr() net.Addr { return &net.UnixAddr{} }

// TestAStuckWatcherDoesNotHoldUpAnAnswer: a watching phone that stopped
// reading costs the program that asked nothing.
func TestAStuckWatcherDoesNotHoldUpAnAnswer(t *testing.T) {
	h, _, _, sock := startIntegrations(t, nil)
	ctl := connectApp(t, h)
	// A pipe buffers nothing, so the first push after the Hello is stuck.
	c, stuck := net.Pipe()
	t.Cleanup(func() { stuck.Close() })
	l := oneConn{make(chan net.Conn, 1)}
	l.conn <- c
	close(l.conn)
	go h.srv.Serve(l)
	must(t, protocol.WriteJSON(stuck, protocol.Hello{Type: protocol.TypeHello, Version: protocol.Version, Stream: protocol.StreamWatch}))
	_, err := protocol.ReadHello(stuck)
	must(t, err)

	reply := guestAsync(sock, question(""))
	must(t, ctl.NotifyAction(waitAsks(t, ctl, 1)[0].Notification, "yes"))
	if r := result(t, reply); r.err != nil || r.reply.Text != "yes" {
		t.Errorf("reply = %+v, %v", r.reply, r.err)
	}
	waitAsks(t, ctl, 0)
	if h.srv.Watchers() != 1 {
		t.Error("the watcher wasn't stuck: its stream ended first")
	}
}
