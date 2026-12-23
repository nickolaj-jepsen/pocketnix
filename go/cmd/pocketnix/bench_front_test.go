package main

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/adb"
)

func fakeWindow(id, title string, focused bool) stripWindow {
	return stripWindow{Kind: "window", ID: id, Title: title, Live: true, Focused: focused}
}

func fakeDesktop(focused bool) stripWindow {
	return stripWindow{Kind: "desktop", ID: "desktop", Title: "Desktop", Live: true, Focused: focused}
}

// stripOf is a strip with a column for each of windows, as the app answers it.
func stripOf(windows ...stripWindow) string {
	type column struct {
		Windows []stripWindow `json:"windows"`
	}
	columns := []column{}
	for _, w := range windows {
		columns = append(columns, column{[]stripWindow{w}})
	}
	b, _ := json.Marshal(map[string]any{"host": "local", "launcher": false, "held": false, "columns": columns})
	return string(b)
}

func (d *fakeDevice) setStrip(windows ...stripWindow) {
	putFile(filepath.Join(d.state, "control-shell"), stripOf(windows...))
}

// showStrip is the shell line that makes windows the app's strip, all at once.
func showStrip(windows ...stripWindow) string {
	return `s="$FAKE_ADB_STATE/control-shell"; echo ` + adb.ShellQuote(stripOf(windows...)) + ` >"$s.new" && mv "$s.new" "$s"` + "\n"
}

// awaitShellGo is the shell line that waits for the strip to be sent somewhere.
const awaitShellGo = `while [ ! -s "$FAKE_ADB_STATE/control-shell-go" ]; do sleep 0.01; done` + "\n"

// sentTo is where the strip was last sent, as the app got it.
func (d *fakeDevice) sentTo() string {
	b, _ := os.ReadFile(filepath.Join(d.state, "control-shell-go"))
	return string(b)
}

func TestNewBenchClientPicksTheWindowThatWasntThere(t *testing.T) {
	pick := newBenchClient([]stripWindow{fakeWindow("i-1/4", benchClientTitle, false)})
	for _, tt := range []struct {
		name string
		w    stripWindow
		want bool
	}{
		{"the new client's", fakeWindow("i-1/5", benchClientTitle, false), true},
		{"the last run's", fakeWindow("i-1/4", benchClientTitle, true), false},
		{"another app's", fakeWindow("i-1/6", "Editor", true), false},
		{"a terminal that runs it", stripWindow{Kind: "terminal", ID: "7", Title: benchClientTitle, Live: true}, false},
	} {
		if got := pick(tt.w); got != tt.want {
			t.Errorf("%s: picked %t", tt.name, got)
		}
	}
}

func TestStripListsLiveWindowsOfEveryColumn(t *testing.T) {
	c, d := testControl(t)
	putFile(filepath.Join(d.state, "control-shell"), `{"host":"local","launcher":false,"held":false,"columns":[`+
		`{"windows":[{"kind":"terminal","saved":"a","live":true,"id":"3","title":"fish","focused":false,"unseen":false,"fullscreen":false}]},`+
		`{"windows":[{"kind":"window","saved":"b","live":false},{"kind":"window","saved":"i-1/4","live":true,"id":"i-1/4","title":"Editor","focused":true,"unseen":false,"fullscreen":false}]}]}`)
	got, err := c.strip()
	if err != nil {
		t.Fatal(err)
	}
	if len(got) != 2 || got[0].ID != "3" || got[1] != fakeWindow("i-1/4", "Editor", true) {
		t.Errorf("strip = %+v", got)
	}
}

// A window opened over ssh comes without the focus, at the strip's end.
var (
	clientBehind  = showStrip(fakeWindow("i-1/1", "Editor", true), fakeWindow("i-1/2", benchClientTitle, false))
	clientInFront = showStrip(fakeWindow("i-1/1", "Editor", false), fakeWindow("i-1/2", benchClientTitle, true))
)

func TestBenchBringsTheClientsWindowToTheFront(t *testing.T) {
	d, args := benchDeviceOpening(t, true, clientBehind+awaitShellGo+clientInFront, "")
	if err := runBench(append(args, "noise")); err != nil {
		t.Fatal(err)
	}
	if got := d.sentTo(); got != "--arg i-1/2" {
		t.Errorf("the strip was sent to %q", got)
	}
}

func TestBenchLeavesAWindowThatCameInFront(t *testing.T) {
	d, args := benchDevice(t, true, "")
	if err := runBench(append(args, "noise")); err != nil {
		t.Fatal(err)
	}
	if got := d.sentTo(); got != "" {
		t.Errorf("the strip was sent to %q", got)
	}
}

// The client would go on for its whole run: the failure ends it.
func TestBenchFailsWhenItsWindowCantBeInFront(t *testing.T) {
	for name, opens := range map[string]string{"no window": "", "no focus": clientBehind} {
		t.Run(name, func(t *testing.T) {
			_, args := benchDeviceOpening(t, true, opens, "exec sleep 3600")
			frontTimes.window = 200 * time.Millisecond
			if err := runBench(append(args, "noise")); !errors.Is(err, errNotInFront) || errors.Is(err, errFrontLate) {
				t.Errorf("err = %v", err)
			}
		})
	}
}

func TestBenchRefusesToMeasureBeforeItsWindowIsInFront(t *testing.T) {
	_, args := benchDeviceOpening(t, true, clientBehind, "")
	frontTimes.late = 0
	if err := runBench(append(args, "noise")); !errors.Is(err, errFrontLate) {
		t.Errorf("err = %v", err)
	}
	if runs, _ := filepath.Glob(filepath.Join(args[2], "*.json")); len(runs) != 0 {
		t.Errorf("it kept %q", runs)
	}
}

// The client's own failure isn't put down to its window.
func TestBenchSaysWhatTheClientFailedOf(t *testing.T) {
	_, args := benchDeviceOpening(t, true, "", "echo no display >&2; exit 3")
	if err := runBench(append(args, "noise")); err == nil || errors.Is(err, errNotInFront) || !strings.Contains(err.Error(), "no display") {
		t.Errorf("err = %v", err)
	}
}

func TestBenchVideoFailsWithTheDesktopOutOfSight(t *testing.T) {
	d, args := videoBenchDevice(t, "WAYLAND_DISPLAY=wayland-7\n", "")
	d.setStrip(fakeWindow("3", "fish", true), fakeDesktop(false))
	frontTimes.window = 200 * time.Millisecond
	if err := runBench(append(args, "--knob", "gui.backend=video", "noise")); !errors.Is(err, errNotInFront) {
		t.Errorf("err = %v", err)
	}
	if got := d.sentTo(); got != "--arg desktop" {
		t.Errorf("the strip was sent to %q", got)
	}
	if strings.Contains(d.events(), "client ") {
		t.Errorf("a client ran: %q", d.events())
	}
}
