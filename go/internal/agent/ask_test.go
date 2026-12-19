package agent_test

import (
	"context"
	"encoding/json"
	"errors"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/client"
	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

func question(ref string) protocol.GuestRequest {
	return protocol.GuestRequest{
		Type: protocol.GuestAsk, Title: "Deploy?", Body: "to prod", AppName: "ci", Ref: ref,
		Actions: []protocol.NotifyAction{{Key: "yes", Label: "Yes", Auth: true}, {Key: "no", Label: "No"}},
	}
}

// waitAsks returns the first push of the open questions with n of them.
func waitAsks(t *testing.T, ctl *client.Control, n int) []protocol.Event {
	t.Helper()
	timeout := time.After(5 * time.Second)
	for {
		select {
		case a, ok := <-ctl.Asks():
			if !ok {
				t.Fatal("the control stream ended")
			}
			if len(a.Asks) == n {
				return a.Asks
			}
		case <-timeout:
			t.Fatalf("no push of %d questions within 5s", n)
		}
	}
}

func wantCode(t *testing.T, err error, code string) {
	t.Helper()
	if !protocol.HasCode(err, code) {
		t.Errorf("error %v (code %q), want code %q", err, protocol.CodeOf(err), code)
	}
}

func TestAskReturnsTheChosenKey(t *testing.T) {
	h, _, _, sock := startIntegrations(t, nil)
	ctl := connectApp(t, h)
	reply := guestAsync(sock, question(""))
	ev := waitAsks(t, ctl, 1)[0]
	if ev.Type != protocol.TypeNotify || ev.Title != "Deploy?" || ev.Body != "to prod" || ev.AppName != "ci" || ev.Urgency != protocol.UrgencyCritical {
		t.Errorf("question = %+v", ev)
	}
	if want := question("").Actions; !equalJSON(ev.Actions, want) {
		t.Errorf("choices = %+v, want %+v", ev.Actions, want)
	}
	must(t, ctl.NotifyAction(ev.Notification, "yes"))
	if r := result(t, reply); r.err != nil || r.reply.Text != "yes" || r.reply.Cancelled {
		t.Errorf("reply = %+v, %v", r.reply, r.err)
	}
	waitAsks(t, ctl, 0)
}

func TestAskFailsWithoutAnAppThatCanShowIt(t *testing.T) {
	h, _, _, sock := startIntegrations(t, nil)
	_, err := client.GuestCall(sock, question(""))
	wantCode(t, err, protocol.CodeUnavailable)

	old, err := h.client.Dial()
	must(t, err)
	defer old.Close()
	must(t, protocol.WriteJSON(old, protocol.Hello{Type: protocol.TypeHello, Version: protocol.Version, Stream: protocol.StreamControl, Features: map[string]int{protocol.FeatureNotify: 1}}))
	_, err = protocol.ReadHello(old)
	must(t, err)
	_, err = client.GuestCall(sock, question(""))
	wantCode(t, err, protocol.CodeUnavailable)
}

func TestAHungUpAskIsWithdrawn(t *testing.T) {
	h, _, _, sock := startIntegrations(t, nil)
	ctl := connectApp(t, h)
	ctx, hangUp := context.WithCancel(context.Background())
	defer hangUp()
	ended := make(chan error, 1)
	go func() {
		_, err := client.GuestCallContext(ctx, sock, question(""))
		ended <- err
	}()
	waitAsks(t, ctl, 1)
	hangUp()
	waitAsks(t, ctl, 0)
	if err := <-ended; !errors.Is(err, context.Canceled) {
		t.Errorf("the ask ended with %v", err)
	}
}

func TestADismissedAskIsCancelled(t *testing.T) {
	h, _, _, sock := startIntegrations(t, nil)
	ctl := connectApp(t, h)
	reply := guestAsync(sock, question(""))
	must(t, ctl.NotifyClosed(waitAsks(t, ctl, 1)[0].Notification, protocol.ClosedDismissed))
	if r := result(t, reply); r.err != nil || !r.reply.Cancelled || r.reply.Text != "" {
		t.Errorf("reply = %+v, %v", r.reply, r.err)
	}
}

func TestAnUnknownChoiceLeavesTheAskOpen(t *testing.T) {
	h, _, _, sock := startIntegrations(t, nil)
	ctl := connectApp(t, h)
	reply := guestAsync(sock, question(""))
	id := waitAsks(t, ctl, 1)[0].Notification
	wantCode(t, ctl.NotifyAction(id, "maybe"), protocol.CodeInvalid)
	// A new stream's snapshot still lists it.
	if got := waitAsks(t, connectApp(t, h), 1)[0].Notification; got != id {
		t.Errorf("open question %d, want %d", got, id)
	}
	must(t, ctl.NotifyAction(id, "no"))
	if r := result(t, reply); r.reply.Text != "no" {
		t.Errorf("reply = %+v, %v", r.reply, r.err)
	}
}

func TestAskCancelEndsOnlyItsRef(t *testing.T) {
	h, _, _, sock := startIntegrations(t, nil)
	ctl := connectApp(t, h)
	replies := map[string]<-chan guestResult{}
	for i, ref := range []string{"a/1", "a/2", "ab/1"} {
		replies[ref] = guestAsync(sock, question(ref))
		waitAsks(t, ctl, i+1)
	}
	for _, step := range []struct{ cancel, ends string }{{"a/1", "a/1"}, {"a", "a/2"}} {
		_, err := client.GuestCall(sock, protocol.GuestRequest{Type: protocol.GuestAskCancel, Ref: step.cancel})
		must(t, err)
		if r := result(t, replies[step.ends]); !r.reply.Cancelled {
			t.Errorf("cancelling %q answered %q with %+v, %v", step.cancel, step.ends, r.reply, r.err)
		}
		delete(replies, step.ends)
		left := waitAsks(t, ctl, len(replies))
		for ref, ch := range replies {
			select {
			case r := <-ch:
				t.Errorf("cancelling %q ended %q: %+v, %v (open: %+v)", step.cancel, ref, r.reply, r.err, left)
			default:
			}
		}
	}
	_, err := client.GuestCall(sock, protocol.GuestRequest{Type: protocol.GuestAskCancel, Ref: "none"})
	must(t, err)
}

func TestAReconnectingAppGetsTheOpenAsks(t *testing.T) {
	h, _, _, sock := startIntegrations(t, nil)
	ctl := connectApp(t, h)
	waitAsks(t, ctl, 0)
	reply := guestAsync(sock, question(""))
	id := waitAsks(t, ctl, 1)[0].Notification
	must(t, ctl.Close())

	again := connectApp(t, h)
	// The first push on a new stream, not just some later one.
	first := <-again.Asks()
	if len(first.Asks) != 1 || first.Asks[0].Notification != id {
		t.Errorf("first push = %+v, want question %d", first, id)
	}

	legacy, r := openStream(t, h, protocol.StreamControl, protocol.Version)
	defer legacy.Close()
	must(t, protocol.WriteJSON(legacy, protocol.Request{Type: protocol.TypePing, ID: 1}))
	for {
		line, err := protocol.ReadLine(r)
		must(t, err)
		var env protocol.Envelope
		must(t, json.Unmarshal(line, &env))
		if env.Type == protocol.TypeAsks {
			t.Errorf("a legacy app got %s", line)
		}
		if env.Type == protocol.TypePong {
			break
		}
	}
	must(t, again.NotifyAction(id, "yes"))
	if r := result(t, reply); r.reply.Text != "yes" {
		t.Errorf("reply = %+v, %v", r.reply, r.err)
	}
}

func TestAskRefusesWhatAndroidWouldCut(t *testing.T) {
	h, _, _, sock := startIntegrations(t, nil)
	connectApp(t, h)
	for name, change := range map[string]func(*protocol.GuestRequest){
		"no body":    func(r *protocol.GuestRequest) { r.Body = "" },
		"long body":  func(r *protocol.GuestRequest) { r.Body = strings.Repeat("x", 1025) },
		"wide body":  func(r *protocol.GuestRequest) { r.Body = strings.Repeat("\U0001F600", 513) },
		"long title": func(r *protocol.GuestRequest) { r.Title = strings.Repeat("x", 1025) },
		"no choice":  func(r *protocol.GuestRequest) { r.Actions = nil },
		"four choices": func(r *protocol.GuestRequest) {
			r.Actions = []protocol.NotifyAction{{Key: "a"}, {Key: "b"}, {Key: "c"}, {Key: "d"}}
		},
		"empty key":    func(r *protocol.GuestRequest) { r.Actions = []protocol.NotifyAction{{Label: "a"}} },
		"repeated key": func(r *protocol.GuestRequest) { r.Actions = []protocol.NotifyAction{{Key: "a"}, {Key: "a"}} },
		"the tap":      func(r *protocol.GuestRequest) { r.Actions = []protocol.NotifyAction{{Key: "default"}} },
	} {
		t.Run(name, func(t *testing.T) {
			req := question("")
			change(&req)
			_, err := client.GuestCall(sock, req)
			wantCode(t, err, protocol.CodeInvalid)
		})
	}
}

func TestOpenAsksAreBounded(t *testing.T) {
	h, _, _, sock := startIntegrations(t, nil)
	ctl := connectApp(t, h)
	// Far more than the bound, so it needn't be named here.
	const many = 40
	results := make(chan guestResult, many)
	ctx, hangUp := context.WithCancel(context.Background())
	defer hangUp()
	for range many {
		go func() {
			r, err := client.GuestCallContext(ctx, sock, question(""))
			results <- guestResult{r, err}
		}()
	}
	select {
	case r := <-results:
		wantCode(t, r.err, protocol.CodeBusy)
	case <-time.After(5 * time.Second):
		t.Fatal("no question was refused within 5s")
	}
	hangUp()
	waitAsks(t, ctl, 0)
}

func TestNotifyRefusesAuth(t *testing.T) {
	h, _, _, sock := startIntegrations(t, nil)
	connectApp(t, h)
	_, err := client.GuestCall(sock, protocol.GuestRequest{Type: protocol.GuestNotify, Body: "x", Actions: question("").Actions})
	wantCode(t, err, protocol.CodeInvalid)
}

func TestANotificationCannotReplaceOrCloseAQuestion(t *testing.T) {
	h, _, _, sock := startIntegrations(t, nil)
	ctl := connectApp(t, h)
	reply := guestAsync(sock, question(""))
	id := waitAsks(t, ctl, 1)[0].Notification
	_, err := client.GuestCall(sock, protocol.GuestRequest{
		Type: protocol.GuestNotify, Replaces: id, Body: "build done",
		Actions: []protocol.NotifyAction{{Key: "yes", Label: "OK"}},
	})
	wantCode(t, err, protocol.CodeInvalid)
	_, err = client.GuestCall(sock, protocol.GuestRequest{Type: protocol.GuestNotifyClose, ID: id})
	wantCode(t, err, protocol.CodeInvalid)
	must(t, ctl.NotifyAction(id, "no"))
	if r := result(t, reply); r.err != nil || r.reply.Text != "no" {
		t.Errorf("reply = %+v, %v", r.reply, r.err)
	}
}

// TestQuestionsHaveIdsOfTheirOwn: no two open questions share one, nor does a notification.
func TestQuestionsHaveIdsOfTheirOwn(t *testing.T) {
	h, _, _, sock := startIntegrations(t, nil)
	ctl := connectApp(t, h)
	guestAsync(sock, question(""))
	waitAsks(t, ctl, 1)
	guestAsync(sock, question(""))
	n, err := client.GuestCall(sock, protocol.GuestRequest{Type: protocol.GuestNotify, Body: "x"})
	must(t, err)
	ids := []uint32{n.ID}
	for _, ev := range waitAsks(t, ctl, 2) {
		ids = append(ids, ev.Notification)
	}
	slices.Sort(ids)
	if len(slices.Compact(ids)) != 3 {
		t.Errorf("ids = %v", ids)
	}
}
