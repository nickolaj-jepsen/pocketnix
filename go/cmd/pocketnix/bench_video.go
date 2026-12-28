package main

import (
	"context"
	"fmt"
	"strings"
	"time"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/adb"
)

const (
	backendKnob  = "gui.backend"
	backendVideo = "video"
)

// openDesktop opens the video backend's desktop by its entry in the main menu, which
// lists it once the guest's GUI has connected, and waits for the GUI to be up:
// a video guest is ready only with a view on screen.
func (c control) openDesktop(ctx context.Context, timeout time.Duration) error {
	deadline := time.Now().Add(timeout)
	for {
		_, err := c.call("main-menu", "", "label0:s:Desktop")
		if err == nil {
			break
		}
		if time.Now().After(deadline) {
			return fmt.Errorf("opening the Desktop: %w", err)
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(controlPoll):
		}
	}
	_, err := c.until(ctx, -1, 1, timeout, func(dump string) bool { return strings.Contains(dump, guiUp) })
	if err != nil {
		return fmt.Errorf("after opening the Desktop: %w", err)
	}
	return nil
}

// guestCommand is the shell line that runs the client bin in the guest. On the
// video backend the client belongs on the desktop's own Wayland socket, which
// sway picks as the first free wayland-N and the desktop unit records in
// $XDG_RUNTIME_DIR/pocketnix-desktop/env (`videoUnits` in nix/gui-units.nix).
// The line goes through sh, as the guest user's login shell may not be one.
func guestCommand(bin string, args []string, video bool) string {
	quoted := make([]string, len(args))
	for i, a := range args {
		quoted[i] = adb.ShellQuote(a)
	}
	cmd := adb.ShellQuote(bin) + " " + strings.Join(quoted, " ")
	if !video {
		return cmd
	}
	script := `r=${XDG_RUNTIME_DIR:-/run/user/$(id -u)}; f=$r/pocketnix-desktop/env
d=$(sed -n 's/^WAYLAND_DISPLAY=//p' "$f" 2>/dev/null)
[ -n "$d" ] || { echo "the video desktop isn't running: $f has no WAYLAND_DISPLAY" >&2; exit 1; }
XDG_RUNTIME_DIR=$r WAYLAND_DISPLAY=$d exec ` + cmd
	return "sh -c " + adb.ShellQuote(script)
}
