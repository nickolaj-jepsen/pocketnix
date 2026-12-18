package protocol

import "encoding/json"

// Notifications with ids, actions and closes (the guest's
// org.freedesktop.Notifications daemon, `pocketnix-guest notifyd`). A guest
// [GuestNotify] is answered with the notification's id ([GuestReply].ID),
// which the agent assigns, and its [TypeNotify] event carries it as
// Event.Notification; Android's actions and dismissals come back as control
// requests, which the agent hands to every [GuestSubscribe] connection.

// Why a notification closed, as org.freedesktop.Notifications numbers them.
const (
	ClosedExpired   = 1
	ClosedDismissed = 2
	ClosedByCall    = 3
)

// Urgencies, in GuestRequest.Urgency and Event.Urgency; empty is normal.
const (
	UrgencyLow      = "low"
	UrgencyNormal   = "normal"
	UrgencyCritical = "critical"
)

// NotifyAction is one of a notification's actions. Key "default" is the
// notification's own tap rather than a button.
type NotifyAction struct {
	Key   string `json:"key"`
	Label string `json:"label"`
	// Auth has Android take the action only from an unlocked phone. Questions' only.
	Auth bool `json:"auth,omitempty"`
}

// Asks is every open question ([GuestAsk]), oldest first, each as a notify
// event would carry it. It is the whole set each time: the app withdraws a
// question that isn't in it.
type Asks struct {
	Type string  `json:"type"` // "asks"
	Asks []Event `json:"asks"`
}

// MarshalJSON always writes the type and an asks array, empty rather than null.
func (a Asks) MarshalJSON() ([]byte, error) {
	type wire Asks
	w := wire(a)
	w.Type = TypeAsks
	if w.Asks == nil {
		w.Asks = []Event{}
	}
	return json.Marshal(w)
}

// GuestEvent is pushed on a [GuestSubscribe] connection: Type is
// TypeNotifyAction (with Key) or TypeNotifyClosed (with Reason).
type GuestEvent struct {
	Type   string `json:"type"`
	ID     uint32 `json:"id"`
	Key    string `json:"key,omitempty"`
	Reason uint32 `json:"reason,omitempty"`
}
