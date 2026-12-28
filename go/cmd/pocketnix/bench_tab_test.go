package main

import (
	"encoding/json"
	"errors"
	"math"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

const tabWorkload = "tab:yes | head -c 200M"

// tabDevice is a phone with no GUI, whose guest can't be reached by --ssh, as a tab: run
// needs neither; reaction is what the workload's line does in the tab.
func tabDevice(t *testing.T, reaction fakeReaction) (*fakeDevice, []string) {
	d, _ := benchDevice(t, true, "")
	os.Remove(filepath.Join(d.state, "control", "gui"))
	reaction.Typed = `^ exec sh -c `
	d.react(
		fakeReaction{Typed: `pocketnix-bench-ready`, Output: []string{"pocketnix-bench-ready-42"}},
		reaction,
	)
	was := tabTimes
	tabTimes.poll, tabTimes.settle, tabTimes.shown = time.Millisecond, time.Millisecond, 10*time.Millisecond
	t.Cleanup(func() { tabTimes = was })
	return d, []string{"run", "--out", filepath.Join(t.TempDir(), "out"), "--reps", "1", "--cooldown", "0s", "--ssh", "false"}
}

var tabEnds = fakeReaction{Output: []string{"[Process completed - press Enter to close]"}, Appended: 200_000_000, Ends: true}

func readRun(t *testing.T, dir string) map[string]any {
	t.Helper()
	files, _ := filepath.Glob(filepath.Join(dir, "*.json"))
	if len(files) != 1 {
		t.Fatalf("runs: %q", files)
	}
	b, err := os.ReadFile(files[0])
	if err != nil {
		t.Fatal(err)
	}
	var r map[string]any
	if err := json.Unmarshal(b, &r); err != nil {
		t.Fatal(err)
	}
	return r
}

func TestBenchTabRunsItsCommandAndRecordsTheTabsCounters(t *testing.T) {
	d, args := tabDevice(t, tabEnds)
	if err := runBench(append(args, "--knob", engineKnob+"=termux", tabWorkload)); err != nil {
		t.Fatal(err)
	}
	typed, _ := os.ReadFile(filepath.Join(d.state, "control", "typed"))
	if !strings.Contains(string(typed), "exec sh -c 'yes | head -c 200M'") {
		t.Errorf("typed:\n%s", typed)
	}
	r := readRun(t, args[2])
	if e := dig(r, "terminal", "engine"); e != "termux" {
		t.Errorf("engine %v", e)
	}
	if b := num(dig(r, "terminal", "bytesAppended")); b != 200_000_000 {
		t.Errorf("bytes %v", b)
	}
	if s := num(dig(r, "terminal", "seconds")); s != 1 {
		t.Errorf("seconds %v, want the fake clock's one read", s)
	}
	if n := num(dig(r, "terminal", "draws")); !(n > 0) {
		t.Errorf("draws %v", n)
	}
	if before, peak := num(dig(r, "android", "anonKb", "before")), num(dig(r, "android", "anonKb", "peak")); !(before > 0 && peak >= before) {
		t.Errorf("memory before %v, peak %v", before, peak)
	}
	if fakeTabExists(d.state, 1) {
		t.Error("the run's tab is still open")
	}
	if d.knob(engineKnob) != "ghostty" {
		t.Errorf("the knob wasn't put back: %q", d.knob(engineKnob))
	}
}

func TestBenchTabKnowsAnOlderAppsEnd(t *testing.T) {
	d, args := tabDevice(t, fakeReaction{Output: []string{"[Process completed - press Enter]"}, Appended: 1, Ends: true})
	if err := runBench(append(args, tabWorkload)); err != nil {
		t.Fatal(err)
	}
	if fakeTabExists(d.state, 1) {
		t.Error("the run's tab is still open")
	}
}

func TestBenchTabFailsAndClosesItsTabWhenTheCommandFails(t *testing.T) {
	d, args := tabDevice(t, fakeReaction{Output: []string{"[Process completed (code 1) - press Enter to close]"}, Ends: true})
	if err := runBench(append(args, tabWorkload)); err == nil {
		t.Fatal("the failed command went unnoticed")
	}
	if fakeTabExists(d.state, 1) {
		t.Error("the run's tab is still open")
	}
}

func TestBenchTabRefusesATabThatIsntShowing(t *testing.T) {
	d, args := tabDevice(t, tabEnds)
	putFile(filepath.Join(d.state, "control", "hidden"), "")
	if err := runBench(append(args, tabWorkload)); !errors.Is(err, errTabNotShown) {
		t.Errorf("err = %v", err)
	}
	if fakeTabExists(d.state, 1) {
		t.Error("the run's tab is still open")
	}
}

func TestBenchTabRefusesAnEngineTheBuildFellBackFrom(t *testing.T) {
	d, args := tabDevice(t, tabEnds)
	putFile(filepath.Join(d.state, "control", "only-engine"), "ghostty")
	err := runBench(append(args, "--knob", engineKnob+"=termux", tabWorkload))
	if err == nil || !strings.Contains(err.Error(), engineKnob) {
		t.Errorf("err = %v", err)
	}
	if d.knob(engineKnob) != "ghostty" {
		t.Errorf("the knob wasn't put back: %q", d.knob(engineKnob))
	}
}

func TestBenchTabEndsACommandPastItsTimeout(t *testing.T) {
	d, args := tabDevice(t, fakeReaction{Appended: 1})
	err := runBench(append(args, "--tab-timeout", "1ms", tabWorkload))
	if err == nil || !strings.Contains(err.Error(), "--tab-timeout") {
		t.Errorf("err = %v", err)
	}
	if fakeTabExists(d.state, 1) {
		t.Error("the run's tab is still open")
	}
}

func TestBenchTabRefusesTheDesktopTier(t *testing.T) {
	_, args := tabDevice(t, tabEnds)
	err := runBench(append(args, "--local", tabWorkload))
	if err == nil || !strings.Contains(err.Error(), "--local") {
		t.Errorf("err = %v", err)
	}
}

func TestBenchKeepsTheRunsADirectoryHas(t *testing.T) {
	_, args := tabDevice(t, tabEnds)
	for range 2 {
		if err := runBench(append(args, tabWorkload)); err != nil {
			t.Fatal(err)
		}
	}
	files, _ := filepath.Glob(filepath.Join(args[2], "*.json"))
	if len(files) != 2 {
		t.Errorf("runs: %q", files)
	}
}

func tabRun(engine string) map[string]any {
	return map[string]any{
		"workload": tabWorkload,
		"terminal": map[string]any{
			"engine": engine, "seconds": 100.0, "bytesAppended": 200e6, "appends": 3000.0,
			"appendNs": 50e9, "draws": 1000.0, "drawNs": 2e9, "showingAtEnd": true,
		},
		"android": map[string]any{
			"cpu":    map[string]any{"main": 90.0, "RenderThread": 12.0},
			"before": map[string]any{"load1": 1.5},
			"anonKb": map[string]any{"before": 1024.0, "peak": 2048.0},
		},
	}
}

func TestReportMetricsPerMegabyteAndPerDraw(t *testing.T) {
	m := runMetrics(tabRun("ghostty"))
	for key, want := range map[string]float64{
		"tabMBs": 2, "appendMsMB": 250, "appendPct": 50, "drawsPerS": 10, "drawMs": 2, "drawPct": 2,
		"mainPct": 90, "renderPct": 12, "load": 1.5, "anon:before": 1, "anon:peak": 2,
	} {
		if math.Abs(m[key]-want) > 1e-9 {
			t.Errorf("%s = %v, want %v", key, m[key], want)
		}
	}
}

func writeRun(t *testing.T, dir string, r map[string]any) {
	t.Helper()
	b, _ := json.Marshal(r)
	putFile(filepath.Join(dir, "01-run-1.json"), string(b))
}

func TestReportPrintsBothEnginesTerminalCounters(t *testing.T) {
	a, b := t.TempDir(), t.TempDir()
	writeRun(t, a, tabRun("ghostty"))
	writeRun(t, b, tabRun("termux"))
	out, err := benchReport(a, b)
	if err != nil {
		t.Fatal(err)
	}
	for _, want := range []string{a, b, "ghostty", "termux", "append ms/MB", "ms/draw"} {
		if !strings.Contains(out, want) {
			t.Errorf("no %q in:\n%s", want, out)
		}
	}
	if strings.Contains(out, "compositor ms/f") {
		t.Errorf("GUI columns in a terminal report:\n%s", out)
	}
}

func TestReportNotesATabThatDidntDraw(t *testing.T) {
	r := tabRun("ghostty")
	r["terminal"].(map[string]any)["draws"] = 0.0
	dir := t.TempDir()
	writeRun(t, dir, r)
	runs, err := loadRuns(dir)
	if err != nil {
		t.Fatal(err)
	}
	if !runs[0].notes["no draws: it wasn't on screen"] {
		t.Errorf("notes %v", runs[0].notes)
	}
}

func TestSampleCountsTheMainThreadInItsOwnGroupToo(t *testing.T) {
	s, err := parseAndroidSample("U 10.0 20.0\nA 42 (pocketnix.debug) S 1 1 0 0 -1 0 0 0 0 0 3 4 0 0\nM 42 (pocketnix.debug) S 1 1 0 0 -1 0 0 0 0 0 3 4 0 0\nA 43 (RenderThread) S 1 1 0 0 -1 0 0 0 0 0 1 1 0 0\n")
	if err != nil {
		t.Fatal(err)
	}
	if s.groups["main"] != 7 || s.groups["app"] != 9 {
		t.Errorf("groups %v", s.groups)
	}
}
