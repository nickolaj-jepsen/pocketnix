package main

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

// videoBenchDevice is a phone whose GUI is down until its Desktop is opened, as
// a video guest's is, and whose guest runs its command line as a shell would,
// with a runtime directory of its own. The client logs the display it got, then
// runs client.
func videoBenchDevice(t *testing.T, desktopEnv, client string) (*fakeDevice, []string) {
	d, args := benchDevice(t, true, "")
	putFile(filepath.Join(d.state, "control", "gui"), "connected=false ready=false")
	d.setStrip(fakeDesktop(true))
	// An open Desktop that never comes ends the run in a moment, not in knobTimes.boot.
	was := knobTimes.boot
	knobTimes.boot = 500 * time.Millisecond
	t.Cleanup(func() { knobTimes.boot = was })

	runtime := t.TempDir()
	t.Setenv("XDG_RUNTIME_DIR", runtime)
	t.Setenv("WAYLAND_DISPLAY", "wayland-0")
	if desktopEnv != "" {
		putFile(filepath.Join(runtime, "pocketnix-desktop", "env"), desktopEnv)
	}
	dir := t.TempDir()
	bench := filepath.Join(dir, "guest-bench")
	putFile(bench, `echo "client display=$WAYLAND_DISPLAY" >>"$FAKE_ADB_STATE/events"
`+client+`echo MEASURE-START >&2
echo MEASURE-END >&2
echo '{"frames":1}'
`)
	if err := os.Chmod(bench, 0o755); err != nil {
		t.Fatal(err)
	}
	ssh := filepath.Join(dir, "ssh")
	putFile(ssh, `case "$1" in
test*) exit 0 ;;
esac
exec sh -c "$1"
`)
	return d, append(args, "--ssh", "sh "+ssh, "--guest-bench", bench)
}

// The video desktop's socket is the first free wayland-N, so the client is
// pointed at the one the desktop wrote down, after the Desktop is open.
func TestBenchVideoClientRunsOnTheDesktopsSocket(t *testing.T) {
	d, args := videoBenchDevice(t, "WAYLAND_DISPLAY=wayland-7\nPOCKETNIX_DESKTOP_INSTANCE=abc\n", "")
	if err := runBench(append(args, "--knob", "gui.backend=video", "noise")); err != nil {
		t.Fatal(err)
	}
	events := strings.Split(strings.TrimSpace(d.events()), "\n")
	open, client := -1, -1
	for i, e := range events {
		switch e {
		case "open desktop":
			open = i
		case "client display=wayland-7":
			client = i
		}
	}
	if open < 0 || client < 0 || open > client {
		t.Errorf("want the Desktop opened, then a client on wayland-7: %q", events)
	}
}

func TestBenchVideoWithoutADesktopSaysSo(t *testing.T) {
	d, args := videoBenchDevice(t, "", "")
	err := runBench(append(args, "--knob", "gui.backend=video", "noise"))
	if err == nil || !strings.Contains(err.Error(), "desktop") {
		t.Errorf("err = %v", err)
	}
	if strings.Contains(d.events(), "client ") {
		t.Errorf("a client ran: %q", d.events())
	}
}

// Without the video backend the client keeps the display it was given.
func TestBenchWaylandClientKeepsItsDisplay(t *testing.T) {
	d, args := videoBenchDevice(t, "WAYLAND_DISPLAY=wayland-7\n", showStrip(fakeWindow("i-1/2", benchClientTitle, true)))
	putFile(filepath.Join(d.state, "control", "gui"), "connected=true ready=true")
	if err := runBench(append(args, "--knob", "gui.backend=wayland", "noise")); err != nil {
		t.Fatal(err)
	}
	if got := d.events(); !strings.Contains(got, "client display=wayland-0") || strings.Contains(got, "open desktop") {
		t.Errorf("events = %q", got)
	}
}
