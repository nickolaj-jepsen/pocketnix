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
