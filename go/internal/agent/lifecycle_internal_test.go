package agent

import (
	"slices"
	"testing"
	"time"
)

// Every state a session can be in, and what each event then asks for.
func TestLifecycle(t *testing.T) {
	own, next := &attachment{}, &attachment{}
	// The limit armed on the way to a state, and the one an event would arm.
	end := time.Date(2026, 1, 1, 12, 0, 0, 0, time.UTC)
	later := end.Add(time.Hour)
	noLimit := time.Time{}

	events := map[string]func(*lifecycle) todo{
		"another stream attaches":        func(l *lifecycle) todo { return l.attach(next) },
		"its stream is lost":             func(l *lifecycle) todo { return l.lost(own, later) },
		"its stream is lost, no limit":   func(l *lifecycle) todo { return l.lost(own, noLimit) },
		"a replaced stream is lost":      func(l *lifecycle) todo { return l.lost(next, later) },
		"a stream asks for the close":    func(l *lifecycle) todo { return l.closeAsked() },
		"the program exits":              func(l *lifecycle) todo { return l.exited(later) },
		"the program exits, no limit":    func(l *lifecycle) todo { return l.exited(noLimit) },
		"the exit is delivered":          func(l *lifecycle) todo { return l.exitSent(own, true, later) },
		"the exit is not delivered":      func(l *lifecycle) todo { return l.exitSent(own, false, later) },
		"the exit is not, no limit":      func(l *lifecycle) todo { return l.exitSent(own, false, noLimit) },
		"the limit is reached":           func(l *lifecycle) todo { return l.limitReached(end) },
		"a stopped limit's timer is run": func(l *lifecycle) todo { return l.limitReached(end.Add(-time.Nanosecond)) },
	}
	var (
		exits    = []string{"the program exits", "the program exits, no limit"}
		sent     = []string{"the exit is delivered", "the exit is not delivered", "the exit is not, no limit"}
		attaches = []string{"another stream attaches"}
	)

	for _, tc := range []struct {
		name    string
		legacy  bool
		reached func(*lifecycle)
		stream  *attachment
		refusal refusal
		// asks holds the events that ask for something; never those that
		// can't come in this state. Any other asks for nothing.
		asks  map[string]todo
		never []string
	}{
		{
			name:    "attached",
			reached: func(*lifecycle) {},
			stream:  own,
			asks: map[string]todo{
				"another stream attaches":     {end: own},
				"its stream is lost":          {arm: later},
				"a stream asks for the close": {hangUp: true},
				"the program exits":           {sendExit: own},
				"the program exits, no limit": {sendExit: own},
			},
			never: sent,
		},
		{
			name:    "attached, its app can't reattach",
			legacy:  true,
			reached: func(*lifecycle) {},
			stream:  own,
			refusal: refusedLegacy,
			asks: map[string]todo{
				"its stream is lost":           {hangUp: true},
				"its stream is lost, no limit": {hangUp: true},
				"a stream asks for the close":  {hangUp: true},
				"the program exits":            {sendExit: own},
				"the program exits, no limit":  {sendExit: own},
			},
			never: slices.Concat(sent, attaches),
		},
		{
			name:    "detached",
			reached: func(l *lifecycle) { l.lost(own, end) },
			asks: map[string]todo{
				"another stream attaches":     {disarm: true},
				"a stream asks for the close": {hangUp: true},
				"the limit is reached":        {hangUp: true, forget: true, disarm: true},
			},
			never: sent,
		},
		{
			name:    "detached, no limit",
			reached: func(l *lifecycle) { l.lost(own, noLimit) },
			asks: map[string]todo{
				"a stream asks for the close": {hangUp: true},
				"the program exits":           {arm: later},
			},
			never: sent,
		},
		{
			name: "attached again",
			reached: func(l *lifecycle) {
				l.lost(next, end)
				l.attach(next)
				l.lost(next, end)
				l.attach(own)
			},
			stream: own,
			asks: map[string]todo{
				"another stream attaches":     {end: own},
				"its stream is lost":          {arm: later},
				"a stream asks for the close": {hangUp: true},
				"the program exits":           {sendExit: own},
				"the program exits, no limit": {sendExit: own},
			},
			never: sent,
		},
		{
			name:    "exit going out",
			reached: func(l *lifecycle) { l.exited(end) },
			stream:  own,
			asks: map[string]todo{
				"another stream attaches":     {end: own, sendExit: next},
				"its stream is lost":          {arm: later},
				"a stream asks for the close": {hangUp: true},
				"the exit is delivered":       {forget: true},
				"the exit is not delivered":   {arm: later},
			},
			never: exits,
		},
		{
			name:    "exit going out, its app can't reattach",
			legacy:  true,
			reached: func(l *lifecycle) { l.exited(end) },
			stream:  own,
			refusal: refusedLegacy,
			asks: map[string]todo{
				"its stream is lost":           {hangUp: true},
				"its stream is lost, no limit": {hangUp: true},
				"a stream asks for the close":  {hangUp: true},
				"the exit is delivered":        {forget: true},
				"the exit is not delivered":    {forget: true},
				"the exit is not, no limit":    {forget: true},
			},
			never: slices.Concat(exits, attaches),
		},
		{
			name:    "exit kept",
			reached: func(l *lifecycle) { l.lost(own, end); l.exited(later) },
			asks: map[string]todo{
				"another stream attaches":     {sendExit: next},
				"a stream asks for the close": {hangUp: true},
				"the exit is delivered":       {forget: true, disarm: true},
				"the limit is reached":        {hangUp: true, forget: true, disarm: true},
			},
			never: exits,
		},
		{
			name:    "exit kept after it failed to go out, no limit",
			reached: func(l *lifecycle) { l.exited(noLimit); l.exitSent(own, false, noLimit) },
			asks: map[string]todo{
				"another stream attaches":     {sendExit: next},
				"a stream asks for the close": {hangUp: true},
				"the exit is delivered":       {forget: true},
				"the exit is not delivered":   {arm: later},
			},
			never: exits,
		},
		{
			name:    "ending, its stream open",
			reached: func(l *lifecycle) { l.closeAsked() },
			stream:  own,
			refusal: refusedEnding,
			asks: map[string]todo{
				"the program exits":           {sendExit: own},
				"the program exits, no limit": {sendExit: own},
			},
			never: slices.Concat(sent, attaches),
		},
		{
			name:    "ending",
			reached: func(l *lifecycle) { l.closeAsked(); l.lost(own, end) },
			refusal: refusedEnding,
			asks: map[string]todo{
				"the program exits":           {forget: true},
				"the program exits, no limit": {forget: true},
			},
			never: slices.Concat(sent, attaches),
		},
		{
			name:    "ending, its app can't reattach",
			legacy:  true,
			reached: func(l *lifecycle) { l.lost(own, end) },
			refusal: refusedEnding,
			asks: map[string]todo{
				"the program exits":           {forget: true},
				"the program exits, no limit": {forget: true},
			},
			never: slices.Concat(sent, attaches),
		},
		{
			name:    "ending, closed while the limit counted",
			reached: func(l *lifecycle) { l.lost(own, end); l.closeAsked() },
			refusal: refusedEnding,
			asks: map[string]todo{
				"the program exits":           {forget: true, disarm: true},
				"the program exits, no limit": {forget: true, disarm: true},
				"the limit is reached":        {forget: true, disarm: true},
			},
			never: slices.Concat(sent, attaches),
		},
		{
			name:    "ending, exit going out",
			reached: func(l *lifecycle) { l.closeAsked(); l.exited(end) },
			stream:  own,
			refusal: refusedEnding,
			asks: map[string]todo{
				"the exit is delivered":     {forget: true},
				"the exit is not delivered": {forget: true},
				"the exit is not, no limit": {forget: true},
			},
			never: slices.Concat(exits, attaches),
		},
		{
			name:    "gone at its limit, the program still running",
			reached: func(l *lifecycle) { l.lost(own, end); l.limitReached(end) },
			refusal: refusedEnding,
			never:   slices.Concat(sent, attaches),
		},
		{
			name:    "gone, its exit delivered",
			reached: func(l *lifecycle) { l.lost(own, noLimit); l.exited(noLimit); l.exitSent(own, true, noLimit) },
			asks: map[string]todo{
				// A reattach that found the session before it was forgotten.
				"another stream attaches":     {sendExit: next},
				"a stream asks for the close": {hangUp: true},
			},
			never: exits,
		},
	} {
		t.Run(tc.name, func(t *testing.T) {
			state := func() *lifecycle {
				l := newLifecycle(own, tc.legacy)
				tc.reached(&l)
				return &l
			}
			if got := state().stream(); got != tc.stream {
				t.Errorf("stream attached: %v, want %v", got != nil, tc.stream != nil)
			}
			if got := state().refusal(); got != tc.refusal {
				t.Errorf("refusal = %v, want %v", got, tc.refusal)
			}
			for name := range tc.asks {
				if events[name] == nil || slices.Contains(tc.never, name) {
					t.Errorf("%q is no event of this state", name)
				}
			}
			for name, event := range events {
				if slices.Contains(tc.never, name) {
					continue
				}
				if got := event(state()); got != tc.asks[name] {
					t.Errorf("%s: %+v, want %+v", name, got, tc.asks[name])
				}
			}
		})
	}
}
