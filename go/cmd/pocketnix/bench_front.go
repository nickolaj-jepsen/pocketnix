package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"slices"
	"time"
)

// benchClientTitle mirrors the title that pocketnix-gui-bench's client gives its window (compositor/src/bench/client.rs).
const benchClientTitle = "pocketnix-gui-bench"

// frontTimes are the waits for the window a run measures; tests change them.
var frontTimes = struct {
	// window is for it to come and take the focus.
	window time.Duration
	// warmup comes before a client's own warm-up: its window can draw before it's in front.
	warmup time.Duration
	// late is how far into the measured part it may still come to the front.
	late time.Duration
}{window: 30 * time.Second, warmup: 4 * time.Second}

var (
	// errNotInFront means a run's window would have been measured out of sight, where it hardly draws.
	errNotInFront = errors.New("the window to measure isn't in front")
	errFrontLate  = fmt.Errorf("%w: it wasn't by the start of the measured part; a longer --warmup gives it time", errNotInFront)
)

// stripWindow is a window in the shell's strip (ControlProvider's stripJson); Kind is a WindowKind's wire name.
type stripWindow struct {
	Kind    string `json:"kind"`
	ID      string `json:"id"`
	Title   string `json:"title"`
	Live    bool   `json:"live"`
	Focused bool   `json:"focused"`
}

func isDesktop(w stripWindow) bool { return w.Kind == "desktop" }

// newBenchClient picks a client's window that isn't among had.
func newBenchClient(had []stripWindow) func(stripWindow) bool {
	return func(w stripWindow) bool {
		return w.Kind == "window" && w.Title == benchClientTitle && !slices.ContainsFunc(had, func(h stripWindow) bool { return h.ID == w.ID })
	}
}

// strip lists the live windows in the shell's strip, from left to right.
func (c control) strip() ([]stripWindow, error) {
	out, err := c.shell()
	if err != nil {
		return nil, err
	}
	var s struct {
		Columns []struct {
			Windows []stripWindow `json:"windows"`
		} `json:"columns"`
	}
	if err := json.Unmarshal([]byte(out), &s); err != nil {
		return nil, fmt.Errorf("shell: %w", err)
	}
	var live []stripWindow
	for _, column := range s.Columns {
		for _, w := range column.Windows {
			if w.Live {
				live = append(live, w)
			}
		}
	}
	return live, nil
}

// bringToFront waits for a window that pick takes, and moves the strip to it
// unless it has the focus. It returns nil once the strip says it has: an error
// wrapping errNotInFront after frontTimes.window, or ctx's error.
func (c control) bringToFront(ctx context.Context, pick func(stripWindow) bool) error {
	find := func() (stripWindow, bool, error) {
		windows, err := c.strip()
		i := slices.IndexFunc(windows, pick)
		if err != nil || i < 0 {
			return stripWindow{}, false, err
		}
		return windows[i], true, nil
	}
	seen := ""
	err := pollUntil(ctx, frontTimes.window, func() (bool, error) {
		w, ok, err := find()
		if err != nil || !ok || w.Focused {
			return ok && w.Focused, err
		}
		seen = w.ID
		if _, err := c.call("shell-go", w.ID); err != nil {
			return false, err
		}
		w, ok, err = find()
		return ok && w.Focused, err
	})
	switch {
	case !errors.Is(err, errNotYet):
		return err
	case seen == "":
		return fmt.Errorf("%w: it isn't in the app's strip after %s", errNotInFront, frontTimes.window)
	}
	return fmt.Errorf("%w: the strip went to %s and it didn't get the focus within %s", errNotInFront, seen, frontTimes.window)
}

// closedWithin is whether done is closed, or gets closed within d.
func closedWithin(done <-chan struct{}, d time.Duration) bool {
	select {
	case <-done:
		return true
	default:
	}
	select {
	case <-done:
		return true
	case <-time.After(d):
		return false
	}
}
