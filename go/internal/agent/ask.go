package agent

import (
	"context"
	"os"
	"slices"
	"strings"
	"time"
	"unicode/utf16"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// ask is an open question: a guest program waits for its answer.
type ask struct {
	ref string // the guest's name for it, or ""
	ev  protocol.Event
	// done takes the first answer; whoever sends it removes the ask first.
	done chan protocol.GuestReply
}

const (
	// maxAsks bounds the open questions: each holds one of maxGuestConns,
	// which the notifications daemon and the clipboard bridge need too.
	maxAsks = 16
	// askWait ends a question nobody answers.
	askWait = 24 * time.Hour
	// maxAskText is where Android cuts a notification's text without a word
	// (Notification.MAX_CHARSEQUENCE_LENGTH), in UTF-16 units.
	maxAskText = 1024
)

// ask serves GuestAsk: it answers when the user does. However it ends, the
// question leaves every connected app.
func (n *notifications) ask(ctx context.Context, req protocol.GuestRequest, _ *os.File) (protocol.GuestReply, error) {
	var none protocol.GuestReply
	if err := checkAsk(req); err != nil {
		return none, err
	}
	if !n.core.serves(protocol.FeatureNotify, protocol.NotifyAskVersion) {
		return none, protocol.Errorf(protocol.CodeUnavailable, "no connected pocketnix app can show a question")
	}
	a := &ask{ref: req.Ref, done: make(chan protocol.GuestReply, 1), ev: protocol.Event{
		Type: protocol.TypeNotify, Title: req.Title, Body: req.Body,
		AppName: req.AppName, Urgency: protocol.UrgencyCritical, Actions: req.Actions,
	}}
	if err := n.open(a); err != nil {
		return none, err
	}
	defer func() {
		n.settle(func(b *ask) bool { return b == a }, none)
		go n.pushAsks()
	}()
	// Not waited for: a stream that stopped reading would hold up the answer
	// that came on another. Pushes that overtake each other end on the latest set.
	go n.pushAsks()
	select {
	case reply := <-a.done:
		return reply, nil
	case <-ctx.Done():
		return none, errCancelled
	}
}

// open adds a to the open questions, with an id of its own.
func (n *notifications) open(a *ask) error {
	n.mu.Lock()
	defer n.mu.Unlock()
	if len(n.asks) >= maxAsks {
		return protocol.Errorf(protocol.CodeBusy, "%d questions are open already", maxAsks)
	}
	a.ev.Notification = n.idLocked(0)
	n.asks = append(n.asks, a)
	return nil
}

func checkAsk(req protocol.GuestRequest) error {
	if req.Body == "" {
		return protocol.Errorf(protocol.CodeInvalid, "an empty question")
	}
	for _, text := range []string{req.Title, req.Body} {
		if len(utf16.Encode([]rune(text))) > maxAskText {
			return protocol.Errorf(protocol.CodeInvalid, "more than %d characters, which Android would cut", maxAskText)
		}
	}
	if len(req.Actions) == 0 || len(req.Actions) > protocol.MaxAskChoices {
		return protocol.Errorf(protocol.CodeInvalid, "a question has 1 to %d choices", protocol.MaxAskChoices)
	}
	seen := map[string]bool{}
	for _, c := range req.Actions {
		// "default" is the notification's tap, not a button.
		if c.Key == "" || c.Key == "default" || seen[c.Key] {
			return protocol.Errorf(protocol.CodeInvalid, "choice %q is empty, reserved or repeated", c.Key)
		}
		seen[c.Key] = true
	}
	return nil
}

// settle ends the open questions that match with reply.
func (n *notifications) settle(match func(*ask) bool, reply protocol.GuestReply) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.asks = slices.DeleteFunc(n.asks, func(a *ask) bool {
		if !match(a) {
			return false
		}
		a.done <- reply
		return true
	})
}

// answerAsk settles the open question req names; mine is false when none is.
func (n *notifications) answerAsk(req protocol.Request) (mine bool, err error) {
	n.mu.Lock()
	i := slices.IndexFunc(n.asks, func(a *ask) bool { return a.ev.Notification == req.Notification })
	var a *ask
	if i >= 0 {
		a = n.asks[i]
	}
	n.mu.Unlock()
	if a == nil {
		return false, nil
	}
	reply := protocol.GuestReply{Cancelled: true}
	if req.Type == protocol.TypeNotifyAction {
		if !slices.ContainsFunc(a.ev.Actions, func(c protocol.NotifyAction) bool { return c.Key == req.Key }) {
			return true, protocol.Errorf(protocol.CodeInvalid, "the question has no choice %q", req.Key)
		}
		reply = protocol.GuestReply{Text: req.Key}
	}
	n.settle(func(b *ask) bool { return b == a }, reply)
	return true, nil
}

// cancelAsks serves GuestAskCancel.
func (n *notifications) cancelAsks(ref string) error {
	if ref == "" {
		return protocol.Errorf(protocol.CodeInvalid, "no ref")
	}
	n.settle(func(a *ask) bool { return a.ref == ref || strings.HasPrefix(a.ref, ref+"/") }, protocol.GuestReply{Cancelled: true})
	return nil
}

// pushAsks sends every app, a watching one too, the open questions. An app too old for them
// ignores the push. Called without n.mu: the message takes it while a
// stream's writer is held.
func (n *notifications) pushAsks() {
	n.core.noticeLatest(func() any { return n.asksMessage() })
}

// asksMessage is the open questions as the app gets them.
func (n *notifications) asksMessage() protocol.Asks {
	n.mu.Lock()
	defer n.mu.Unlock()
	var m protocol.Asks
	for _, a := range n.asks {
		m.Asks = append(m.Asks, a.ev)
	}
	return m
}
