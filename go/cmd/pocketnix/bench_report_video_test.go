package main

import (
	"strings"
	"testing"
)

// videoRun is a run that recorded knobs and, when counters >= 0, the counters
// as the app emits them: a counter exists only once added to, so 0 omits the
// video ones.
func videoRun(knobs map[string]any, counters float64) map[string]any {
	r := map[string]any{
		"workload": "noise",
		"client":   map[string]any{"fps": 30.0, "seconds": 10.0, "sources": map[string]any{"compositor": map[string]any{"counters": map[string]any{"groupsSent": 10.0}}}},
	}
	if knobs != nil {
		r["knobs"] = knobs
	}
	if counters >= 0 {
		k := counters
		app := map[string]any{"groups": 10.0}
		if k > 0 {
			app["videoCommits"], app["videoFallbacks"], app["videoCommitsDropped"], app["videoPictures"] = 120*k, k, 2*k, 118*k
		}
		r["app"] = map[string]any{"counters": app}
		r["client"].(map[string]any)["sources"].(map[string]any)["compositor"].(map[string]any)["counters"] = map[string]any{
			"groupsSent": 10.0, "commitsVideo": 120 * k, "commitsVideoFull": 3 * k, "videoEncodeNs": 600e6 * k,
			"videoEntered": k, "videoLeft": 0.0, "videoWaits": 4 * k, "videoFailures": 0.0,
		}
	}
	return r
}

// column is the cell under header in the report's row for workload.
func column(t *testing.T, out, header, workload string) string {
	t.Helper()
	var heads []string
	for _, line := range strings.Split(out, "\n") {
		f := strings.Fields(line)
		if len(f) == 0 {
			continue
		}
		if f[0] == "workload" && strings.Contains(line, header) {
			heads = f
			continue
		}
		if heads != nil && f[0] == workload && len(f) == len(heads) {
			for i, h := range heads {
				if h == header {
					return f[i]
				}
			}
		}
	}
	t.Fatalf("no %q column for %s in:\n%s", header, workload, out)
	return ""
}

func TestReportPrintsVideoCommitsWithAndWithoutVideoEncoding(t *testing.T) {
	on, off, noApp, old := t.TempDir(), t.TempDir(), t.TempDir(), t.TempDir()
	writeRun(t, on, videoRun(map[string]any{"gui.videoEncoding": "true"}, 1))
	writeRun(t, off, videoRun(map[string]any{"gui.videoEncoding": "false", "gui.backend": "pixels"}, 0))
	writeRun(t, noApp, videoRun(map[string]any{"gui.videoEncoding": "true"}, -1))
	writeRun(t, old, videoRun(nil, -1))
	noKnob := t.TempDir()
	writeRun(t, noKnob, videoRun(map[string]any{"gui.backend": "video"}, 1))
	for header, want := range map[string]string{
		"videoEncoding": "true", "videoCommits": "120.0", "videoFallbacks": "1.0", "videoDropped": "2.0",
		"videoPictures": "118.0", "commitsVideo": "120.0", "commitsVideoFull": "3.0", "videoEncodeMs": "5.0",
		"videoEntered": "1.0", "videoLeft": "0.0", "videoWaits": "4.0", "videoFailures": "0.0",
	} {
		if got := column(t, mustReport(t, on), header, "noise"); got != want {
			t.Errorf("on: %s = %s, want %s", header, got, want)
		}
	}
	for header, want := range map[string]string{"videoEncoding": "false", "videoCommits": "0.0", "commitsVideo": "0.0", "videoEncodeMs": "-"} {
		if got := column(t, mustReport(t, off), header, "noise"); got != want {
			t.Errorf("off: %s = %s, want %s", header, got, want)
		}
	}
	// A build that records no app counters (an older one) shows each as missing.
	for header, want := range map[string]string{"videoEncoding": "true", "videoCommits": "-", "commitsVideo": "-"} {
		if got := column(t, mustReport(t, noApp), header, "noise"); got != want {
			t.Errorf("noApp: %s = %s, want %s", header, got, want)
		}
	}
	// A run without the knob prints no video table, though the compositor's counters are there.
	if out := mustReport(t, noKnob); strings.Contains(out, "per-window video") {
		t.Errorf("video table for a run without the knob:\n%s", out)
	}
	// An older run file has no video table and still reports.
	if out := mustReport(t, old); strings.Contains(out, "videoCommits") {
		t.Errorf("video table for a run without video fields:\n%s", out)
	}
}

func mustReport(t *testing.T, dir string) string {
	t.Helper()
	out, err := benchReport(dir, "")
	if err != nil {
		t.Fatal(err)
	}
	return out
}
