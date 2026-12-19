package agent

import (
	"bufio"
	"log"
	"math/rand/v2"
	"net"
	"sync"
	"time"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// notifications is the notify feature: it assigns notification ids and feeds
// the app's answers to the guest's subscribers (the notifications daemon).
type notifications struct {
	core agentCore

	mu            sync.Mutex
	last, lastAsk uint32
	subs          map[chan protocol.GuestEvent]struct{}
	// asks are the open questions, oldest first.
	asks []*ask
}

// Start both sequences at random: a notice left on the phone across an
// agent restart shouldn't answer a new one.
func newNotifications(core agentCore) *notifications {
	return &notifications{core: core, last: rand.Uint32N(1 << 30), lastAsk: rand.Uint32N(askBit)}
}

const (
	// libnotify holds signed ids. Reserve the other half for questions:
	// an ordinary replacement must never change what an answer approves.
	askBit uint32 = 1 << 31
	// maxActions bounds a notification's actions; Android shows three buttons.
	maxActions = 16
	// subscriberBacklog is how many events a slow subscriber may fall behind before losing some.
	subscriberBacklog = 64
)

// id returns the id a notify gets: replaces when set, else a fresh one.
func (n *notifications) id(replaces uint32) uint32 {
	n.mu.Lock()
	defer n.mu.Unlock()
	if replaces != 0 {
		// A replaced id handed out before a restart mustn't come round again soon.
		n.last = max(n.last, replaces)
		return replaces
	}
	n.last++
	if n.last == askBit {
		n.last = 1
	}
	return n.last
}

func (n *notifications) subscribe() chan protocol.GuestEvent {
	ch := make(chan protocol.GuestEvent, subscriberBacklog)
	n.mu.Lock()
	if n.subs == nil {
		n.subs = map[chan protocol.GuestEvent]struct{}{}
	}
	n.subs[ch] = struct{}{}
	n.mu.Unlock()
	return ch
}

func (n *notifications) unsubscribe(ch chan protocol.GuestEvent) {
	n.mu.Lock()
	delete(n.subs, ch)
	n.mu.Unlock()
}

func (n *notifications) publish(ev protocol.GuestEvent) {
	n.mu.Lock()
	defer n.mu.Unlock()
	for ch := range n.subs {
		select {
		case ch <- ev:
		default:
			log.Printf("notification subscriber fell behind; dropped %s %d", ev.Type, ev.ID)
		}
	}
}

// guestNotify serves GuestNotify and GuestNotifyClose.
func (n *notifications) guestNotify(req protocol.GuestRequest) (protocol.GuestReply, error) {
	if req.Replaces&askBit != 0 || req.ID&askBit != 0 {
		return protocol.GuestReply{}, protocol.Errorf(protocol.CodeInvalid, "reserved question id")
	}
	if req.Type == protocol.GuestNotifyClose {
		if req.ID == 0 {
			return protocol.GuestReply{}, protocol.Errorf(protocol.CodeInvalid, "no notification id")
		}
		return protocol.GuestReply{}, n.core.notice(protocol.Event{Type: protocol.TypeNotifyClose, Notification: req.ID})
	}
	if req.Title == "" && req.Body == "" {
		return protocol.GuestReply{}, protocol.Errorf(protocol.CodeInvalid, "an empty notification")
	}
	switch req.Urgency {
	case "", protocol.UrgencyLow, protocol.UrgencyNormal, protocol.UrgencyCritical:
	default:
		return protocol.GuestReply{}, protocol.Errorf(protocol.CodeInvalid, "unknown urgency %q", req.Urgency)
	}
	if len(req.Actions) > maxActions {
		return protocol.GuestReply{}, protocol.Errorf(protocol.CodeInvalid, "more than %d actions", maxActions)
	}
	for _, a := range req.Actions {
		if a.Key == "" {
			return protocol.GuestReply{}, protocol.Errorf(protocol.CodeInvalid, "an action without a key")
		}
		// An older app wouldn't ask for the unlock.
		if a.Auth {
			return protocol.GuestReply{}, protocol.Errorf(protocol.CodeInvalid, "only a question's action can need the unlock")
		}
	}
	id := n.id(req.Replaces)
	err := n.core.notice(protocol.Event{
		Type: protocol.TypeNotify, Title: req.Title, Body: req.Body,
		Notification: id, AppName: req.AppName, Urgency: req.Urgency, Actions: req.Actions,
	})
	if err != nil {
		return protocol.GuestReply{}, err
	}
	return protocol.GuestReply{ID: id}, nil
}

// fromApp settles the question an action or a dismissal is for, and hands any
// other to the subscribers; with none (no daemon runs) it goes nowhere.
func (n *notifications) fromApp(req protocol.Request) error {
	if req.Notification == 0 {
		return protocol.Errorf(protocol.CodeInvalid, "no notification id")
	}
	ev := protocol.GuestEvent{Type: req.Type, ID: req.Notification}
	if req.Type == protocol.TypeNotifyAction {
		if req.Key == "" {
			return protocol.Errorf(protocol.CodeInvalid, "no action key")
		}
		ev.Key = req.Key
	} else {
		ev.Reason = req.Reason
		if ev.Reason == 0 {
			ev.Reason = protocol.ClosedDismissed
		}
	}
	if req.Notification&askBit != 0 {
		return n.answerAsk(req)
	}
	n.publish(ev)
	return nil
}

// subscribeGuest serves a GuestSubscribe on c.
func (n *notifications) subscribeGuest(c net.Conn, r *bufio.Reader, _ protocol.GuestRequest) {
	ch := n.subscribe()
	defer n.unsubscribe(ch)
	serveSubscription(c, r, ch)
}

// serveSubscription answers a subscription on c, then writes it what ch
// brings until the guest closes it; r is c's reader, which may hold nothing
// but its EOF.
func serveSubscription[T any](c net.Conn, r *bufio.Reader, ch <-chan T) {
	if protocol.WriteJSON(c, protocol.GuestReply{}) != nil {
		return
	}
	gone := make(chan struct{})
	go func() {
		defer close(gone)
		for {
			if _, err := r.ReadByte(); err != nil {
				return
			}
		}
	}()
	for {
		select {
		case ev := <-ch:
			// A subscriber that stopped reading mustn't hold its slot forever.
			c.SetWriteDeadline(time.Now().Add(controlWriteTimeout))
			if protocol.WriteJSON(c, ev) != nil {
				return
			}
		case <-gone:
			return
		}
	}
}
