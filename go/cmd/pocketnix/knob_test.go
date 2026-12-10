package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"
)

// fakeKnobList is what a debug build's `knobs` lists, without the current values.
const fakeKnobList = `[
	{"id":"audio","type":"bool","scope":"beforeBoot","visibility":"debugOnly","perGuest":true,"default":"false"},
	{"id":"memoryMb","type":"int","scope":"beforeBoot","visibility":"always","perGuest":true,"default":"2048","min":512,"max":65536},
	{"id":"tcpAddress","type":"string","scope":"beforeBoot","visibility":"debugOnly","perGuest":false,"default":"10.0.2.2:9100"},
	{"id":"guiHashes","type":"bool","scope":"live","visibility":"debugOnly","perGuest":false,"default":"false"},
	{"id":"gui.backend","type":"enum","scope":"live","visibility":"debugOnly","perGuest":true,"default":"wayland","values":["wayland","video"]},
	{"id":"terminal.engine","type":"enum","scope":"live","visibility":"debugOnly","perGuest":false,"default":"termux","values":["termux","ghostty"]}
]`

// fakeKnobs is ControlProvider's knobs and knob methods, over the state's
// knob values. A stored value logs an event saying whether the VM was up.
func fakeKnobs(state, method string, w []string) (string, int) {
	if fakeProviderPackage(strings.Join(w, " ")) == releasePackage {
		return "Result: Bundle[{error=debug builds only}]\n", 0
	}
	var list []map[string]any
	json.Unmarshal([]byte(fakeKnobList), &list)
	for _, k := range list {
		if b, err := os.ReadFile(fakeKnobPath(state, k["id"].(string))); err == nil {
			k["value"] = string(b)
		} else {
			k["value"] = k["default"]
		}
	}
	if method == "knobs" {
		b, _ := json.Marshal(list)
		return "Result: Bundle[{knobs=" + url.QueryEscape(string(b)) + ", ok=true}]\n", 0
	}
	id := w[7]
	if !slices.ContainsFunc(list, func(k map[string]any) bool { return k["id"] == id }) {
		return "Result: Bundle[{error=no knob " + id + " in this build}]\n", 0
	}
	if exists(filepath.Join(state, "control", "knob-refused")) {
		return "Result: Bundle[{error=" + id + " doesn't take it}]\n", 0
	}
	value := ""
	if len(w) > 9 {
		value = contentEscape.ReplaceAllString(strings.TrimPrefix(w[9], "value:s:"), "$1")
	}
	putFile(fakeKnobPath(state, id), value)
	appendFile(filepath.Join(state, "events"), fmt.Sprintf("set %s=%s up=%t\n", id, value, fakeRunning(state)))
	return "Result: Bundle[{value=" + url.QueryEscape(value) + ", ok=true}]\n", 0
}

func fakeKnobPath(state, id string) string { return filepath.Join(state, "control", "knob-"+id) }

// knobDevice is a fake app whose dump follows the fake VM's state, up or down.
func knobDevice(t *testing.T, up bool) (control, *fakeDevice) {
	c, d := testControl(t)
	d.newAppModel()
	putFile(filepath.Join(d.state, "control", "vm-follows"), "")
	d.setRunning(up)
	stopWas, bootWas, pollWas := knobTimes.stop, knobTimes.boot, controlPoll
	// A fake adb call takes a second under -race; a test that expects a timeout shortens it.
	knobTimes.stop, knobTimes.boot, controlPoll = 5*time.Minute, 5*time.Minute, time.Millisecond
	t.Cleanup(func() { knobTimes.stop, knobTimes.boot, controlPoll = stopWas, bootWas, pollWas })
	return c, d
}

func (d *fakeDevice) setKnob(id, value string) { putFile(fakeKnobPath(d.state, id), value) }

func (d *fakeDevice) knob(id string) string {
	b, _ := os.ReadFile(fakeKnobPath(d.state, id))
	return string(b)
}

// vmSteps is the events that change the VM or a knob, in order; a START that
// only brings the app forward isn't one.
func vmSteps(d *fakeDevice) []string {
	steps := []string{}
	for _, l := range strings.Split(d.events(), "\n") {
		switch {
		case strings.HasPrefix(l, "set "), strings.HasPrefix(l, "client "):
			steps = append(steps, l)
		case strings.Contains(l, "action.STOP"):
			steps = append(steps, "stop")
		case strings.Contains(l, "action.START") && strings.Contains(l, "open false"):
			steps = append(steps, "start")
		}
	}
	return steps
}

func checkSteps(t *testing.T, d *fakeDevice, want ...string) {
	t.Helper()
	if got := vmSteps(d); !slices.Equal(got, append([]string{}, want...)) {
		t.Errorf("steps = %q, want %q", got, want)
	}
}

// stopCommand and startCommand are what the app gets from a restart, whatever their quoting.
const (
	stopCommand  = "am start -n " + debugPackage + "/" + activityClass + " -a " + actionStop
	startCommand = "am start -n " + debugPackage + "/" + activityClass + " -a " + actionStart + " --ez open false"
)

func TestControlKnobPrintsTheValue(t *testing.T) {
	_, d := knobDevice(t, true)
	d.setKnob("audio", "true")
	out, err := stdoutOf(t, func() error { return runControl([]string{"knob", "audio"}) })
	if err != nil {
		t.Fatal(err)
	}
	if out != "true\n" {
		t.Errorf("printed %q", out)
	}
	checkSteps(t, d)
}

func TestControlKnobListsWhatTheAppReports(t *testing.T) {
	_, d := knobDevice(t, true)
	d.setKnob("memoryMb", "4096")
	out, err := stdoutOf(t, func() error { return runControl([]string{"knob"}) })
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(out, "memoryMb=4096\tint beforeBoot always\n") {
		t.Errorf("no memoryMb line in:\n%s", out)
	}
}

// The acceptance: a boot never sees the old value, and the VM is really down when it's set.
func TestControlKnobBeforeBootStopsSetsStarts(t *testing.T) {
	_, d := knobDevice(t, true)
	out, err := stdoutOf(t, func() error { return runControl([]string{"knob", "audio", "true"}) })
	if err != nil {
		t.Fatal(err)
	}
	checkSteps(t, d, "stop", "set audio=true up=false", "start")
	if !d.running() || d.knob("audio") != "true" || out != "true\n" {
		t.Errorf("running=%t audio=%q printed %q", d.running(), d.knob("audio"), out)
	}
}

func TestControlKnobUnchangedValueDoesNothing(t *testing.T) {
	_, d := knobDevice(t, true)
	d.setKnob("memoryMb", "4096")
	// The same number in another spelling.
	out, err := stdoutOf(t, func() error { return runControl([]string{"knob", "memoryMb", "04096"}) })
	if err != nil {
		t.Fatal(err)
	}
	checkSteps(t, d)
	if !d.running() || out != "4096\n" {
		t.Errorf("running=%t printed %q", d.running(), out)
	}
}

func TestControlKnobLeavesAStoppedVMStopped(t *testing.T) {
	_, d := knobDevice(t, false)
	if err := runControl([]string{"knob", "audio", "true"}); err != nil {
		t.Fatal(err)
	}
	checkSteps(t, d, "set audio=true up=false")
	if d.running() {
		t.Error("the VM started")
	}
}

func TestControlKnobLiveLeavesARunningVMAlone(t *testing.T) {
	_, d := knobDevice(t, true)
	if err := runControl([]string{"knob", "guiHashes", "true"}); err != nil {
		t.Fatal(err)
	}
	checkSteps(t, d, "set guiHashes=true up=true")
}

func TestControlKnobValueRoundTripsThroughContent(t *testing.T) {
	_, d := knobDevice(t, false)
	if err := runControl([]string{"knob", "tcpAddress", "192.168.1.5:9200"}); err != nil {
		t.Fatal(err)
	}
	if got := d.knob("tcpAddress"); got != "192.168.1.5:9200" {
		t.Errorf("stored %q", got)
	}
	if err := runControl([]string{"knob", "tcpAddress", ""}); err != nil {
		t.Fatal(err)
	}
	if got := d.knob("tcpAddress"); got != "" {
		t.Errorf("stored %q", got)
	}
}

func TestControlKnobRefusesBeforeChangingAnything(t *testing.T) {
	for _, tt := range []struct {
		args []string
		want error
	}{
		{[]string{"knob", "nope"}, errUnknownKnob},
		{[]string{"knob", "nope", "1"}, errUnknownKnob},
		{[]string{"knob", "audio", "yes"}, errKnobValue},
		{[]string{"knob", "memoryMb", "many"}, errKnobValue},
		{[]string{"knob", "memoryMb", "100"}, errKnobValue},
		{[]string{"knob", "memoryMb", "70000"}, errKnobValue},
		{[]string{"knob", "terminal.engine", "vt100"}, errKnobValue},
	} {
		t.Run(strings.Join(tt.args, " "), func(t *testing.T) {
			_, d := knobDevice(t, true)
			if err := runControl(tt.args); !errors.Is(err, tt.want) {
				t.Errorf("err = %v, want %v", err, tt.want)
			}
			checkSteps(t, d)
		})
	}
}

// A release build's provider refuses every method, so its DebugOnly knobs can't be reached.
func TestControlKnobOnAReleaseBuild(t *testing.T) {
	_, d := knobDevice(t, true)
	err := runControl([]string{"--package", releasePackage, "knob", "audio", "true"})
	if err == nil || !strings.Contains(err.Error(), "debug builds only") {
		t.Errorf("err = %v", err)
	}
	checkSteps(t, d)
}

func TestControlKnobTooManyArguments(t *testing.T) {
	knobDevice(t, true)
	if err := runControl([]string{"knob", "audio", "true", "false"}); !errors.Is(err, errUsage) {
		t.Errorf("err = %v", err)
	}
}

func TestControlKnobStopFailsSetsNothing(t *testing.T) {
	_, d := knobDevice(t, true)
	knobTimes.stop = 200 * time.Millisecond
	// The action goes out and the VM just stays up.
	d.can(stopCommand, "", 0)
	err := runControl([]string{"knob", "audio", "true"})
	if err == nil || !errors.Is(err, errNotYet) || !strings.Contains(err.Error(), "audio stay") {
		t.Errorf("err = %v", err)
	}
	checkSteps(t, d)
	if !d.running() || d.knob("audio") != "" {
		t.Errorf("running=%t audio=%q", d.running(), d.knob("audio"))
	}
}

func TestControlKnobStopActionFails(t *testing.T) {
	_, d := knobDevice(t, true)
	d.drop("action.STOP", "", "adb: device offline")
	if err := runControl([]string{"knob", "audio", "true"}); err == nil || !strings.Contains(err.Error(), "audio stay") {
		t.Errorf("err = %v", err)
	}
	if d.knob("audio") != "" {
		t.Errorf("audio = %q", d.knob("audio"))
	}
}

func TestControlKnobStartFailsKeepsTheValue(t *testing.T) {
	_, d := knobDevice(t, true)
	knobTimes.boot = 200 * time.Millisecond
	d.can(startCommand, "", 0)
	err := runControl([]string{"knob", "audio", "true"})
	if err == nil || !errors.Is(err, errNotYet) || !strings.Contains(err.Error(), "the VM is down") {
		t.Errorf("err = %v", err)
	}
	checkSteps(t, d, "stop", "set audio=true up=false")
	if d.running() || d.knob("audio") != "true" {
		t.Errorf("running=%t audio=%q", d.running(), d.knob("audio"))
	}
}

// A guest that fails to boot ends the wait at once, with what the app says.
func TestControlKnobStartFailureEndsTheWait(t *testing.T) {
	_, d := knobDevice(t, true)
	putFile(filepath.Join(d.state, "control", "vm-fails"), "state=Failed(message=no memory) phase=Failed link=Down host=null")
	began := time.Now()
	err := runControl([]string{"knob", "memoryMb", "65536"})
	if err == nil || !strings.Contains(err.Error(), "no memory") {
		t.Errorf("err = %v", err)
	}
	if took := time.Since(began); took >= knobTimes.boot {
		t.Errorf("waited out the whole %s", took)
	}
}

func TestControlKnobRefusedValueStartsTheVMAgain(t *testing.T) {
	_, d := knobDevice(t, true)
	putFile(filepath.Join(d.state, "control", "knob-refused"), "")
	err := runControl([]string{"knob", "audio", "true"})
	if err == nil || !strings.Contains(err.Error(), "doesn't take it") {
		t.Errorf("err = %v", err)
	}
	checkSteps(t, d, "stop", "start")
	if !d.running() {
		t.Error("the VM stayed stopped")
	}
}

func TestKnobParse(t *testing.T) {
	min, max := 512, 1024
	k := knobInfo{ID: "m", Type: "int", Min: &min, Max: &max}
	for value, want := range map[string]string{"512": "512", "01024": "1024"} {
		if got, err := k.parse(value); err != nil || got != want {
			t.Errorf("parse(%q) = %q, %v", value, got, err)
		}
	}
	// A type this CLI doesn't know goes to the app, which checks it.
	if got, err := (knobInfo{ID: "x", Type: "later"}).parse("v"); err != nil || got != "v" {
		t.Errorf("unknown type: %q, %v", got, err)
	}
}
