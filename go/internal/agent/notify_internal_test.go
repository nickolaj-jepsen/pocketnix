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

// TestNotificationIDsStartAnew: a question an earlier agent left on the phone
// mustn't share its id with a new one.
func TestNotificationIDsStartAnew(t *testing.T) {
	first, second := newNotifications(&stubCore{}), newNotifications(&stubCore{})
	if a, b := first.id(0), second.id(0); a == b {
		t.Errorf("two agents both start at id %d", a)
	}
}
