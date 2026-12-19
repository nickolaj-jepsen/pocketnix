package agent

import (
	"math"
	"testing"
)

// TestNotificationIDsFitAnInt32: libnotify holds an id as one.
func TestNotificationIDsFitAnInt32(t *testing.T) {
	for range 100 {
		if id := newNotifications(&stubCore{}).id(0); id == 0 || id > math.MaxInt32 {
			t.Fatalf("first id %d", id)
		}
	}
}

func TestNotificationIDsWrapWithinInt32(t *testing.T) {
	n := newNotifications(&stubCore{})
	n.id(math.MaxInt32)
	if id := n.id(0); id != 1 {
		t.Errorf("after the last signed id: %d", id)
	}
}

func TestNotificationIDsStartAnew(t *testing.T) {
	first, second := newNotifications(&stubCore{}), newNotifications(&stubCore{})
	if a, b := first.id(0), second.id(0); a == b {
		t.Errorf("two agents both start at id %d", a)
	}
	a, b := &ask{}, &ask{}
	if first.open(a) != nil || second.open(b) != nil || a.ev.Notification == b.ev.Notification {
		t.Errorf("first question ids %d and %d", a.ev.Notification, b.ev.Notification)
	}
}
