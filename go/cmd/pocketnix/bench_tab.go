package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/adb"
)

// tabPrefix starts a workload that is a shell command to run in a terminal tab.
const tabPrefix = "tab:"

func isTabWorkload(w string) bool { return strings.HasPrefix(w, tabPrefix) }

// engineKnob chooses a new tab's engine; a run under it checks the tab got that one.
const engineKnob = "terminal.engine"

var (
	// tabReady is the output, not the command line, of the line that proves the shell
	// reads. A run's lines start with a space, which keeps them out of the shell's history.
	tabReadyLine = " sh -c 'echo pocketnix-bench-ready-$((40+2))'"
	tabReady     = regexp.MustCompile(`^pocketnix-bench-ready-42$`)
	// tabClean is the end of a session whose command succeeded (SessionRun.describe's words);
	// an older app's stop at Enter.
	tabClean = regexp.MustCompile(`\[Process completed - press Enter( to close)?\]`)
	// tabTimes are how often a run reads the app, which costs the phone a `content` process
	// each time, and how long a closed tab's memory gets to go. Tests shorten them.
	tabTimes = struct{ poll, settle, shown time.Duration }{2 * time.Second, 2 * time.Second, 10 * time.Second}
)

// errTabNotShown means a run's tab wouldn't draw, so its numbers wouldn't compare.
var errTabNotShown = errors.New("the terminal screen isn't showing the tab")

// tabCounters is one tab's entry in the app's stats (TerminalFeature.debugStats).
type tabCounters struct {
	Engine         string `json:"engine"`
	Running        bool   `json:"running"`
	BytesAppended  int64  `json:"bytesAppended"`
	Appends        int64  `json:"appends"`
	AppendNs       int64  `json:"appendNs"`
	LastAppendAtNs int64  `json:"lastAppendAtNs"`
	Draws          int64  `json:"draws"`
	DrawNs         int64  `json:"drawNs"`
}

type terminalStats struct {
	Shown          bool                   `json:"shown"`
	Selected       int                    `json:"selected"`
	SelectedWindow int                    `json:"selectedWindow"`
	NowNs          int64                  `json:"nowNs"`
	Tabs           map[string]tabCounters `json:"tabs"`
}

func (s terminalStats) tab(id int) (tabCounters, error) {
	c, ok := s.Tabs[strconv.Itoa(id)]
	if !ok {
		return c, fmt.Errorf("the app has no tab %d: did it restart?", id)
	}
	return c, nil
}

func (s terminalStats) showing(id int) bool {
	return s.Shown && s.Selected == id && s.SelectedWindow == 0
}

func (p *phone) terminalStats() (terminalStats, error) {
	out, err := p.ctl.stats()
	if err != nil {
		return terminalStats{}, err
	}
	var v struct {
		Terminal terminalStats `json:"terminal"`
	}
	if err := json.Unmarshal([]byte(out), &v); err != nil {
		return terminalStats{}, fmt.Errorf("the app's stats: %w", err)
	}
	return v.Terminal, nil
}

// anonKb is the app's anonymous memory: the Java heap and native allocations,
// without guest RAM, which it maps shared. It fails when the process is gone.
func (p *phone) anonKb() (int64, error) {
	out, err := p.dev.Shell("grep '^RssAnon:' /proc/$(pidof " + p.o.pkg + ")/status")
	if err != nil {
		return 0, fmt.Errorf("the app's memory: %w", err)
	}
	f := strings.Fields(out)
	if len(f) < 2 {
		return 0, fmt.Errorf("the app's memory: %q", out)
	}
	return strconv.ParseInt(f[1], 10, 64)
}

// collected asks the app to collect its heap, gives what that frees time to go
// (a Cleaner runs on its own thread), and reads what's left.
func (p *phone) collected() (int64, error) {
	if _, err := p.ctl.call("gc", ""); err != nil {
		return 0, err
	}
	time.Sleep(tabTimes.settle)
	return p.anonKb()
}

// waitTabShowing waits for the screen to show tab id, as a tab's draws need.
func (p *phone) waitTabShowing(id int) error {
	deadline := time.Now().Add(tabTimes.shown)
	for {
		s, err := p.terminalStats()
		if err != nil {
			return err
		}
		if s.showing(id) {
			return nil
		}
		if time.Now().After(deadline) {
			return fmt.Errorf("%w: shown=%t selected=%d window=%d, tab %d", errTabNotShown, s.Shown, s.Selected, s.SelectedWindow, id)
		}
		time.Sleep(tabTimes.poll)
	}
}

// runTab runs command in a new tab until the tab's session ends, and returns the
// tab's counters over that time, the phone's CPU and the app's memory. The app's
// clock times it, so reading the app every tabTimes.poll doesn't blur the figure.
func (p *phone) runTab(command string) (map[string]any, error) {
	if locked, err := p.locked(); err != nil {
		return nil, err
	} else if locked {
		return nil, errors.New("the phone locked")
	}
	if _, err := amStart(p.dev, p.o.pkg, actionStart); err != nil {
		return nil, err
	}
	// The boot's time: START also starts a stopped VM.
	opened, err := p.ctl.call("tab", "", "timeoutMs:l:"+strconv.FormatInt(knobTimes.boot.Milliseconds(), 10))
	if err != nil {
		return nil, err
	}
	id, err := strconv.Atoi(opened["tab"])
	if err != nil {
		return nil, fmt.Errorf("the app's tab: %q", opened["tab"])
	}
	closed := false
	closeTab := func() error {
		closed = true
		return p.ctl.close(id)
	}
	defer func() {
		if !closed {
			p.ctl.close(id)
		}
	}()

	if _, err := p.ctl.call("type", strconv.Itoa(id), inputExtras(tabReadyLine, true)...); err != nil {
		return nil, err
	}
	if _, err := p.ctl.wait(p.o.ctx, id, 5, tabReady, knobTimes.boot); err != nil {
		return nil, fmt.Errorf("the tab's shell: %w", err)
	}
	if err := p.waitTabShowing(id); err != nil {
		return nil, err
	}
	before := p.conditions()
	anonBefore, err := p.collected()
	if err != nil {
		return nil, err
	}
	s0, err := p.sample()
	if err != nil {
		return nil, fmt.Errorf("sampling the phone: %w", err)
	}
	t0, err := p.terminalStats()
	if err != nil {
		return nil, err
	}
	c0, err := t0.tab(id)
	if err != nil {
		return nil, err
	}
	if want, ok := knobValue(p.o.knobs, engineKnob); ok && c0.Engine != want {
		return nil, fmt.Errorf("%s=%s, and the tab runs %s: this build can't run that engine", engineKnob, want, c0.Engine)
	}

	// exec: the session's end is the command's, and its status is the session's.
	if _, err := p.ctl.call("type", strconv.Itoa(id), inputExtras(" exec sh -c "+adb.ShellQuote(command), true)...); err != nil {
		return nil, err
	}
	deadline := time.Now().Add(p.o.tabTimeout)
	peak := anonBefore
	var t1 terminalStats
	var c1 tabCounters
	for {
		select {
		case <-p.o.ctx.Done():
			return nil, p.o.ctx.Err()
		case <-time.After(tabTimes.poll):
		}
		anon, err := p.anonKb()
		if err != nil {
			return nil, err
		}
		peak = max(peak, anon)
		if t1, err = p.terminalStats(); err != nil {
			return nil, err
		}
		if c1, err = t1.tab(id); err != nil {
			return nil, err
		}
		if !c1.Running {
			break
		}
		if time.Now().After(deadline) {
			return nil, fmt.Errorf("tab %d still ran after %s (--tab-timeout), with %d bytes appended", id, p.o.tabTimeout, c1.BytesAppended-c0.BytesAppended)
		}
	}
	s1, err := p.sample()
	if err != nil {
		return nil, fmt.Errorf("sampling the phone: %w", err)
	}
	anonEnd, err := p.anonKb()
	if err != nil {
		return nil, err
	}
	end, err := p.ctl.dump(id, 3)
	if err != nil {
		return nil, err
	}
	if !tabClean.MatchString(end) {
		return nil, fmt.Errorf("the command didn't end cleanly:\n%s", end)
	}
	if err := closeTab(); err != nil {
		return nil, err
	}
	time.Sleep(tabTimes.settle)
	anonClosed, err := p.anonKb()
	if err != nil {
		return nil, err
	}
	anonCollected, err := p.collected()
	if err != nil {
		return nil, err
	}
	if !t1.showing(id) {
		fmt.Fprintf(os.Stderr, "  the tab wasn't showing at its end (shown=%t selected=%d window=%d): its draws don't compare\n", t1.Shown, t1.Selected, t1.SelectedWindow)
	}
	return map[string]any{
		"target": "phone",
		"terminal": map[string]any{
			"engine":        c1.Engine,
			"seconds":       float64(c1.LastAppendAtNs-t0.NowNs) / 1e9,
			"bytesAppended": c1.BytesAppended - c0.BytesAppended,
			"appends":       c1.Appends - c0.Appends,
			"appendNs":      c1.AppendNs - c0.AppendNs,
			"draws":         c1.Draws - c0.Draws,
			"drawNs":        c1.DrawNs - c0.DrawNs,
			"showingAtEnd":  t1.showing(id),
		},
		"android": map[string]any{
			"cpu":    androidCPU(s0, s1),
			"before": before,
			"after":  p.conditions(),
			"anonKb": map[string]any{
				"before": anonBefore, "peak": peak, "end": anonEnd,
				"closed": anonClosed, "collected": anonCollected,
			},
		},
	}, nil
}

func knobValue(knobs knobArgs, id string) (string, bool) {
	for _, k := range knobs {
		if k.id == id {
			return k.value, true
		}
	}
	return "", false
}
