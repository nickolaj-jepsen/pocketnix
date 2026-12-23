package main

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"time"
)

// benchDevice is a phone a bench run can run on, with a GUI up; client is the
// script standing in for the guest's client, after it logged the knob's value
// and its window opened in front.
func benchDevice(t *testing.T, up bool, client string) (*fakeDevice, []string) {
	return benchDeviceOpening(t, up, showStrip(fakeWindow("i-1/1", "Editor", false), fakeWindow("i-1/2", benchClientTitle, true)), client)
}

// benchDeviceOpening is benchDevice with a script of its own for the client's window.
func benchDeviceOpening(t *testing.T, up bool, opens, client string) (*fakeDevice, []string) {
	_, d := knobDevice(t, up)
	putFile(filepath.Join(d.state, "control", "gui"), "connected=true ready=true")
	d.setStrip(fakeWindow("i-1/1", "Editor", true))
	// The fake client has no warm-up for its window to come to the front in.
	was := frontTimes
	frontTimes.late = time.Minute
	t.Cleanup(func() { frontTimes = was })
	d.can("dumpsys power | grep -m1 mWakefulness=", "mWakefulness=Awake\n", 0)
	d.can("dumpsys window | grep -E 'mDreamingLockscreen=|isKeyguardShowing=|mShowingLockscreen=' || true", "", 0)
	d.can("settings get global stay_on_while_plugged_in", "0\n", 0)
	d.can("settings put global stay_on_while_plugged_in 7", "", 0)
	d.can("settings put global stay_on_while_plugged_in 0", "", 0)
	d.can("dumpsys battery", "", 0)
	d.can("dumpsys thermalservice | grep -m1 'Thermal Status'", "", 0)
	script := filepath.Join(t.TempDir(), "fake-ssh")
	putFile(script, `case "$1" in
test*) exit 0 ;;
esac
echo "client audio=$(cat "$FAKE_ADB_STATE/control/knob-audio" 2>/dev/null)" >>"$FAKE_ADB_STATE/events"
`+opens+client+`
echo MEASURE-START >&2
echo MEASURE-END >&2
echo '{"frames":1}'
`)
	return d, []string{"run", "--out", filepath.Join(t.TempDir(), "out"), "--quick", "--cooldown", "0s", "--ssh", "sh " + script, "--guest-bench", "/guest/pocketnix-gui-bench"}
}

// benchPlan is the steps of a run that sets audio and puts it back, on a VM that was up.
var benchPlan = []string{
	"stop", "set audio=true up=false", "start",
	"client audio=true",
	"stop", "set audio=false up=false", "start",
}

func TestBenchKnobRestoresAfterTheRun(t *testing.T) {
	d, args := benchDevice(t, true, "")
	args = append(args, "--knob", "audio=true", "noise")
	if err := runBench(args); err != nil {
		t.Fatal(err)
	}
	checkSteps(t, d, benchPlan...)
	if !d.running() || d.knob("audio") != "false" {
		t.Errorf("running=%t audio=%q", d.running(), d.knob("audio"))
	}
	files, _ := filepath.Glob(filepath.Join(args[2], "*noise*.json"))
	if len(files) != 1 {
		t.Fatalf("runs: %q", files)
	}
	b, _ := os.ReadFile(files[0])
	var run struct {
		Knobs map[string]string `json:"knobs"`
	}
	if err := json.Unmarshal(b, &run); err != nil || run.Knobs["audio"] != "true" {
		t.Errorf("the run records %+v (%v)", run, err)
	}
}

func TestBenchKnobRestoresAfterAFailedRun(t *testing.T) {
	d, args := benchDevice(t, true, "exit 3")
	if err := runBench(append(args, "--knob", "audio=true", "noise")); err == nil {
		t.Fatal("the failed client went unnoticed")
	}
	checkSteps(t, d, benchPlan...)
	if !d.running() || d.knob("audio") != "false" {
		t.Errorf("running=%t audio=%q", d.running(), d.knob("audio"))
	}
}

func TestBenchKnobRestoresAfterAnInterrupt(t *testing.T) {
	d, args := benchDevice(t, true, "exec sleep 3600")
	go func() {
		for !hasEvent(d.events(), "client ") {
			time.Sleep(time.Millisecond)
		}
		syscall.Kill(syscall.Getpid(), syscall.SIGINT)
	}()
	began := time.Now()
	if err := runBench(append(args, "--knob", "audio=true", "noise")); err == nil {
		t.Fatal("an interrupted run succeeded")
	}
	if took := time.Since(began); took > 10*time.Minute {
		t.Errorf("the interrupt took %s to end the client", took)
	}
	checkSteps(t, d, benchPlan...)
	if d.knob("audio") != "false" {
		t.Errorf("audio = %q", d.knob("audio"))
	}
}

func TestBenchKnobStartsAStoppedVMAndStopsIt(t *testing.T) {
	d, args := benchDevice(t, false, "")
	if err := runBench(append(args, "--knob", "audio=true", "noise")); err != nil {
		t.Fatal(err)
	}
	checkSteps(t, d, "set audio=true up=false", "start", "client audio=true", "stop", "set audio=false up=false")
	if d.running() {
		t.Error("the VM stayed up")
	}
}

func TestBenchKnobUnchangedValueDoesNotRestart(t *testing.T) {
	d, args := benchDevice(t, true, "")
	d.setKnob("audio", "true")
	if err := runBench(append(args, "--knob", "audio=true", "noise")); err != nil {
		t.Fatal(err)
	}
	checkSteps(t, d, "client audio=true")
}

// The restore can fail too, and then the error says how to do it by hand.
func TestBenchKnobSaysWhenItCantRestore(t *testing.T) {
	d, args := benchDevice(t, true, "")
	// Stopping works once, for the run; the phone goes away before the restore's.
	go func() {
		for !hasEvent(d.events(), "client ") {
			time.Sleep(time.Millisecond)
		}
		d.drop("action.STOP", "", "adb: device offline")
	}()
	err := runBench(append(args, "--knob", "audio=true", "noise"))
	if err == nil || !strings.Contains(err.Error(), "control knob audio 'false'") {
		t.Errorf("err = %v", err)
	}
	if d.knob("audio") != "true" {
		t.Errorf("audio = %q", d.knob("audio"))
	}
}

func TestBenchKnobRefusals(t *testing.T) {
	for _, tt := range []struct {
		name string
		args []string
		want error
	}{
		{"unknown id", []string{"--knob", "nope=1"}, errUnknownKnob},
		{"out of range", []string{"--knob", "memoryMb=1"}, errKnobValue},
		// The second knob is the bad one: the first must not have gone through.
		{"second is bad", []string{"--knob", "audio=true", "--knob", "memoryMb=1"}, errKnobValue},
	} {
		t.Run(tt.name, func(t *testing.T) {
			d, args := benchDevice(t, true, "")
			if err := runBench(append(append(args, tt.args...), "noise")); !errors.Is(err, tt.want) {
				t.Errorf("err = %v, want %v", err, tt.want)
			}
			checkSteps(t, d)
			if !d.running() {
				t.Error("the VM stopped")
			}
		})
	}
}

func TestBenchKnobNeedsAnApp(t *testing.T) {
	_, args := benchDevice(t, true, "")
	err := runBench(append(args, "--local", "--knob", "audio=true", "noise"))
	if err == nil || !strings.Contains(err.Error(), "--local") {
		t.Errorf("err = %v", err)
	}
}

func TestBenchKnobMalformed(t *testing.T) {
	for _, flags := range [][]string{{"--knob", "audio"}, {"--knob", "=true"}, {"--knob", "audio=true", "--knob", "audio=false"}} {
		d, args := benchDevice(t, true, "")
		if err := runBench(append(append(args, flags...), "noise")); err == nil {
			t.Errorf("%q was accepted", flags)
		}
		checkSteps(t, d)
	}
}

func TestBenchKnobRefusesALockedPhoneWithoutRestarting(t *testing.T) {
	d, args := benchDevice(t, true, "")
	d.can("dumpsys power | grep -m1 mWakefulness=", "mWakefulness=Asleep\n", 0)
	if err := runBench(append(args, "--knob", "audio=true", "noise")); !errors.Is(err, errPhoneLocked) {
		t.Errorf("err = %v", err)
	}
	checkSteps(t, d)
}
