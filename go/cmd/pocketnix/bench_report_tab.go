package main

import (
	"fmt"
	"sort"
	"strings"
	"text/tabwriter"
)

// splitRuns parts GUI workloads from terminal ones, whose figures differ.
func splitRuns(all []*workloadRuns) (gui, tabs []*workloadRuns) {
	for _, w := range all {
		if isTabWorkload(w.name) {
			tabs = append(tabs, w)
		} else {
			gui = append(gui, w)
		}
	}
	return gui, tabs
}

// terminalMetrics adds a tab: run's figures to m, if r is one.
func terminalMetrics(r map[string]any, m map[string]float64) {
	if _, ok := r["terminal"]; !ok {
		return
	}
	t := func(name string) float64 { return num(dig(r, "terminal", name)) }
	secs := t("seconds")
	mb := t("bytesAppended") / 1e6
	m["tabSeconds"] = secs
	m["tabMBs"] = per(mb, secs)
	m["appendMsMB"] = per(t("appendNs")/1e6, mb)
	m["appendPct"] = per(t("appendNs")/1e7, secs)
	m["drawsPerS"] = per(t("draws"), secs)
	m["drawMs"] = per(t("drawNs")/1e6, t("draws"))
	m["drawPct"] = per(t("drawNs")/1e7, secs)
	m["mainPct"] = num(dig(r, "android", "cpu", "main"))
	m["renderPct"] = num(dig(r, "android", "cpu", "RenderThread"))
	m["load"] = num(dig(r, "android", "before", "load1"))
	for _, k := range []string{"before", "peak", "end", "closed", "collected"} {
		m["anon:"+k] = num(dig(r, "android", "anonKb", k)) / 1024
	}
}

// noteTerminal records what a tab: run ran on, and what makes its draws not compare.
func noteTerminal(w *workloadRuns, r map[string]any) {
	if _, ok := r["terminal"]; !ok {
		return
	}
	if e, ok := dig(r, "terminal", "engine").(string); ok {
		w.engines[e] = true
	}
	if showing, ok := dig(r, "terminal", "showingAtEnd").(bool); ok && !showing {
		w.notes["hidden by its end: draws don't compare"] = true
	}
	if num(dig(r, "terminal", "draws")) == 0 {
		w.notes["no draws: it wasn't on screen"] = true
	}
}

func (w *workloadRuns) engineNames() string {
	var names []string
	for e := range w.engines {
		names = append(names, e)
	}
	sort.Strings(names)
	return strings.Join(names, "+")
}

// terminalTables writes the terminal workloads' figures: an append and a draw are
// TerminalCounters', and memory is the app's anonymous RSS.
func terminalTables(sb *strings.Builder, runs []*workloadRuns) {
	fmt.Fprintln(sb, "terminal: main thread's append and draw time, CPU as % of one core, load the phone's 1-minute before the run")
	fmt.Fprintln(sb)
	t := tabwriter.NewWriter(sb, 0, 0, 2, ' ', tabwriter.AlignRight)
	fmt.Fprintln(t, "workload\tengine\truns\ts (range)\tMB/s\tappend ms/MB\tappend %\tdraws/s\tms/draw\tdraw %\tmain %\trender %\tapp %\tvm %\tsf %\tphone %\tload\t")
	for _, w := range runs {
		lo, hi := w.spread("tabSeconds")
		fmt.Fprintf(t, "%s\t%s\t%d\t%s (%s–%s)\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t%s\t\n",
			w.name, w.engineNames(), len(w.runs), f1(w.median("tabSeconds")), f1(lo), f1(hi),
			f1(w.median("tabMBs")), f2(w.median("appendMsMB")), f1(w.median("appendPct")),
			f1(w.median("drawsPerS")), f2(w.median("drawMs")), f1(w.median("drawPct")),
			f1(w.median("mainPct")), f1(w.median("renderPct")), f1(w.median("appPct")),
			f1(w.median("vmPct")), f1(w.median("sfPct")), f1(w.median("phonePct")), f2(w.median("load")))
	}
	t.Flush()
	fmt.Fprintln(sb)
	fmt.Fprintln(sb, "the app's anonymous memory in MiB: before the run, its highest, at the session's end, with the tab closed, and after a GC")
	fmt.Fprintln(sb)
	t = tabwriter.NewWriter(sb, 0, 0, 2, ' ', tabwriter.AlignRight)
	fmt.Fprintln(t, "workload\tengine\tbefore\tpeak\tend\tclosed\tcollected\t")
	for _, w := range runs {
		fmt.Fprintf(t, "%s\t%s\t%s\t%s\t%s\t%s\t%s\t\n", w.name, w.engineNames(),
			f1(w.median("anon:before")), f1(w.median("anon:peak")), f1(w.median("anon:end")), f1(w.median("anon:closed")), f1(w.median("anon:collected")))
	}
	t.Flush()
}

// terminalAgainst writes the terminal workloads' change from base's.
func terminalAgainst(sb *strings.Builder, baseline string, runs, base []*workloadRuns) {
	fmt.Fprintf(sb, "\n\nterminal against %s (positive is more)\n\n", baseline)
	t := tabwriter.NewWriter(sb, 0, 0, 2, ' ', tabwriter.AlignRight)
	writeAgainst(t, []againstColumn{
		{"tabSeconds", "s"}, {"tabMBs", "MB/s"}, {"appendMsMB", "append ms/MB"}, {"drawsPerS", "draws/s"}, {"drawMs", "ms/draw"},
		{"mainPct", "main %"}, {"renderPct", "render %"}, {"anon:peak", "peak MiB"}, {"anon:collected", "collected MiB"},
	}, runs, base)
	t.Flush()
}
