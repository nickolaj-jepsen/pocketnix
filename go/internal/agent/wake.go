package agent

import (
	"cmp"
	"log"
	"slices"
	"strings"
	"sync"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// inhibitor is one entry of logind's ListInhibitors.
type inhibitor struct {
	What, Who, Why, Mode string
	UID, PID             uint32
}

// wakeOf is the wake state a list of inhibitors makes: block-mode sleep or
// idle inhibitors whose who isn't ignored, sorted and without repeats so
// that an unchanged set is an unchanged state.
func wakeOf(list []inhibitor, c WakeLocksConfig) protocol.Wake {
	w := protocol.Wake{Type: protocol.TypeWake, Holders: []protocol.WakeHolder{}}
	if !c.Enable {
		return w
	}
	for _, i := range list {
		what := strings.Split(i.What, ":")
		if i.Mode != "block" || !(slices.Contains(what, "sleep") || slices.Contains(what, "idle")) || slices.Contains(c.Ignore, i.Who) {
			continue
		}
		w.Holders = append(w.Holders, protocol.WakeHolder{Who: i.Who, Why: i.Why})
	}
	slices.SortFunc(w.Holders, func(a, b protocol.WakeHolder) int {
		return cmp.Or(strings.Compare(a.Who, b.Who), strings.Compare(a.Why, b.Why))
	})
	w.Holders = slices.Compact(w.Holders)
	w.Held = len(w.Holders) > 0
	return w
}

// wakeTracker is the host feature's wake state: logind's last inhibitor
// list and the wake state the app last heard.
type wakeTracker struct {
	core agentCore

	mu   sync.Mutex
	list []inhibitor
	last protocol.Wake
}

// snapshot is the current wake state, for a control stream that just opened.
func (t *wakeTracker) snapshot() protocol.Wake {
	t.mu.Lock()
	defer t.mu.Unlock()
	return wakeOf(t.list, t.core.config().Power.WakeLocks)
}

// setInhibitors takes logind's list (nil: unknown) and pushes the wake
// state when it changed.
func (t *wakeTracker) setInhibitors(list []inhibitor) {
	t.mu.Lock()
	t.list = list
	t.mu.Unlock()
	t.changed()
}

// changed pushes the wake state if it differs from the last one pushed:
// after a new inhibitor list, or a config that filters it differently.
func (t *wakeTracker) changed() {
	t.mu.Lock()
	w := wakeOf(t.list, t.core.config().Power.WakeLocks)
	same := w.Held == t.last.Held && slices.Equal(w.Holders, t.last.Holders)
	t.last = w
	t.mu.Unlock()
	if same {
		return
	}
	if w.Held {
		log.Printf("asking the phone to stay awake for %v", w.Holders)
	} else {
		log.Printf("nothing keeps the phone awake")
	}
	t.core.pushLatest(func() any { return t.snapshot() })
}
