package main

import (
	"fmt"
	"math"
	"sort"
	"strings"
	"text/tabwriter"
)

// videoEncodingKnob is the app's knob that turns per-window video on; a run's
// "knobs" records it when --knob set it.
const videoEncodingKnob = "gui.videoEncoding"

// videoColumns are the video table's columns after the workload, encoding and
// run count: a metric key, which is also its header.
var videoColumns = []string{
	"videoCommits", "videoFallbacks", "videoDropped", "videoPictures",
	"commitsVideo", "commitsVideoFull", "videoEncodeMs",
	"videoEntered", "videoLeft", "videoWaits", "videoFailures",
}

// videoMetrics adds r's per-window video counters to m: the app's from its
// stats and the compositor's from its source. The app creates a counter on its
// first add, so a run with the app's counters and the knob recorded reads an
// absent app counter as 0; without the knob, a counter r lacks stays unset (an
// older build) and shows as missing.
func videoMetrics(r map[string]any, m map[string]float64) {
	_, knob := dig(r, "knobs", videoEncodingKnob).(string)
	_, counters := dig(r, "app", "counters").(map[string]any)
	for key, name := range map[string]string{
		"videoCommits": "videoCommits", "videoFallbacks": "videoFallbacks",
		"videoDropped": "videoCommitsDropped", "videoPictures": "videoPictures",
	} {
		v := num(dig(r, "app", "counters", name))
		if math.IsNaN(v) && knob && counters {
			v = 0
		}
		m[key] = v
	}
	comp := func(name string) float64 { return num(dig(r, "client", "sources", "compositor", "counters", name)) }
	for _, name := range []string{"commitsVideo", "commitsVideoFull", "videoEntered", "videoLeft", "videoWaits", "videoFailures"} {
		m[name] = comp(name)
	}
	m["videoEncodeMs"] = per(comp("videoEncodeNs"), comp("commitsVideo")) / 1e6
}

// videoTable writes the video counters, if any run recorded the knob: the
// compositor's counters are present on every GUI run.
func videoTable(sb *strings.Builder, runs []*workloadRuns) {
	any := false
	for _, w := range runs {
		any = any || len(w.videoEncoding) > 0
	}
	if !any {
		return
	}
	fmt.Fprintf(sb, "\nper-window video: the app's counters, and the compositor's (videoEncodeMs is its encode time per video commit); totals over a run\n\n")
	t := tabwriter.NewWriter(sb, 0, 0, 2, ' ', tabwriter.AlignRight)
	fmt.Fprintf(t, "workload\tvideoEncoding\truns\t%s\t\n", strings.Join(videoColumns, "\t"))
	for _, w := range runs {
		var vals []string
		for v := range w.videoEncoding {
			vals = append(vals, v)
		}
		sort.Strings(vals)
		enc := "-"
		if len(vals) > 0 {
			enc = strings.Join(vals, "/")
		}
		fmt.Fprintf(t, "%s\t%s\t%d\t", w.name, enc, len(w.runs))
		for _, key := range videoColumns {
			fmt.Fprintf(t, "%s\t", f1(w.median(key)))
		}
		fmt.Fprintln(t)
	}
	t.Flush()
}
