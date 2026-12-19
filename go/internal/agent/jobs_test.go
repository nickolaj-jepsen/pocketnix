//go:build !remote

package agent_test

import (
	"bufio"
	"errors"
	"fmt"
	"io"
	"net"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"
	"unicode/utf8"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/client"
	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// fakeUnits is a systemd of one unit at a time, which runs until finish or Stop.
type fakeUnits struct {
	// started gets each started unit.
	started chan string
	journal []string
	// beforeStart and beforeStop, when set, hold up a Run before its unit
	// starts and a Stop before it stops anything.
	beforeStart, beforeStop func()

	mu      sync.Mutex
	end     chan error // the running unit's, or nil
	starts  int
	stops   int
	startAt time.Time
	// logOf and logSince are what the journal was last asked for.
	logOf    string
	logSince time.Time
}

func newFakeUnits() *fakeUnits { return &fakeUnits{started: make(chan string, 1000)} }

func (f *fakeUnits) Run(unit string) error {
	if f.beforeStart != nil {
		f.beforeStart()
	}
	end := make(chan error, 1)
	f.mu.Lock()
	f.end = end
	f.starts++
	f.startAt = time.Now()
	f.mu.Unlock()
	f.started <- unit
	return <-end
}

func (f *fakeUnits) Stop(string) error {
	if f.beforeStop != nil {
		f.beforeStop()
	}
	f.mu.Lock()
	f.stops++
	f.mu.Unlock()
	f.finish(errors.New("canceled"))
	return nil
}

func (f *fakeUnits) Log(unit string, since time.Time, _ int) []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.logOf, f.logSince = unit, since
	return f.journal
}

// finish ends the running unit with err.
func (f *fakeUnits) finish(err error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.end != nil {
		f.end <- err
		f.end = nil
	}
}

// awaitStart is the next unit that started.
func (f *fakeUnits) awaitStart(t *testing.T) string {
	t.Helper()
	select {
	case unit := <-f.started:
		return unit
	case <-time.After(10 * time.Second):
		t.Fatal("no unit started within 10s")
	}
	panic("unreachable")
}

func (f *fakeUnits) counts() (starts, stops int) {
	f.mu.Lock()
	defer f.mu.Unlock()
	return f.starts, f.stops
}

func jobConfig(name string, over map[string]any) map[string]any {
	j := map[string]any{"name": name, "unit": name + "-unit.service", "conditions": []string{"charging", "unmetered"}, "minInterval": "24h", "maxRuntime": "1h"}
	for k, v := range over {
		j[k] = v
	}
	return j
}

func configWithJobs(jobs ...map[string]any) map[string]any {
	cfg := baseConfig()
	cfg["jobs"] = jobs
	return cfg
}

// startJobs serves the jobs on fake units, with an app connected.
func startJobs(t *testing.T, jobs ...map[string]any) (*harness, *fakeUnits, *client.Control) {
	t.Helper()
	h := start(t, configWithJobs(jobs...), unixAddr)
	units := newFakeUnits()
	h.srv.Units = units
	return h, units, connectApp(t, h)
}

// final is run ref's final state, once it's pushed.
func final(t *testing.T, ctl *client.Control, ref string) protocol.JobState {
	t.Helper()
	timeout := time.After(10 * time.Second)
	for {
		select {
		case st, ok := <-ctl.JobStates():
			if !ok {
				t.Fatal("control stream closed")
			}
			if st.Ref == ref && st.Phase != protocol.JobRunning {
				return st
			}
		case <-timeout:
			t.Fatalf("run %s has no final state within 10s", ref)
		}
	}
}

// nextState is the next job-state push.
func nextState(t *testing.T, ctl *client.Control) protocol.JobState {
	t.Helper()
	select {
	case st := <-ctl.JobStates():
		return st
	case <-time.After(5 * time.Second):
		t.Fatal("no job-state within 5s")
	}
	panic("unreachable")
}

func TestJobRunReportsDone(t *testing.T) {
	_, units, ctl := startJobs(t, jobConfig("backup", nil))
	must(t, ctl.JobRun("backup", "r1"))
	if unit := units.awaitStart(t); unit != "backup-unit.service" {
		t.Errorf("started %q", unit)
	}
	if st := nextState(t, ctl); st.Job != "backup" || st.Ref != "r1" || st.Phase != protocol.JobRunning {
		t.Errorf("state = %+v, want running", st)
	}
	units.finish(nil)
	if st := final(t, ctl, "r1"); st.Phase != protocol.JobDone || st.Log != nil {
		t.Errorf("state = %+v, want done without a log", st)
	}
}

func TestFailedJobCarriesTheLastJournalLines(t *testing.T) {
	_, units, ctl := startJobs(t, jobConfig("backup", nil))
	for i := range 30 {
		units.journal = append(units.journal, fmt.Sprintf("line %d", i))
	}
	units.journal = append(units.journal, "", "\x1b[31mred\x1b[0m\x07\u009b", "bad\xff\xfebytes", "x"+strings.Repeat("é", protocol.JobLogLineBytes))
	must(t, ctl.JobRun("backup", "r1"))
	units.awaitStart(t)
	units.finish(errors.New("exit-code"))
	st := final(t, ctl, "r1")
	if st.Phase != protocol.JobFailed || len(st.Log) != 20 {
		t.Fatalf("state = %+v, want failed with 20 lines", st)
	}
	if got := st.Log[:17]; got[0] != "line 13" || got[16] != "line 29" {
		t.Errorf("log starts with %q", got)
	}
	if st.Log[17] != "red" || st.Log[18] != "bad\uFFFDbytes" {
		t.Errorf("log = %q, want its control characters and broken bytes gone", st.Log[17:19])
	}
	// 500 bytes would end inside a character.
	if long := st.Log[19]; len(long) != 499 || !utf8.ValidString(long) {
		t.Errorf("the long line has %d bytes, valid: %v", len(long), utf8.ValidString(long))
	}
}

// TestFailedJobsLogIsItsOwn: not another unit's, nor an earlier run's of the same unit.
func TestFailedJobsLogIsItsOwn(t *testing.T) {
	_, units, ctl := startJobs(t, jobConfig("backup", nil))
	for _, ref := range []string{"r1", "r2"} {
		asked := time.Now()
		must(t, ctl.JobRun("backup", ref))
		units.awaitStart(t)
		units.finish(errors.New("exit-code"))
		final(t, ctl, ref)
		units.mu.Lock()
		if units.logOf != "backup-unit.service" || units.logSince.Before(asked) || units.logSince.After(units.startAt) {
			t.Errorf("run %s took %s's log since %v; it was asked for at %v and started at %v", ref, units.logOf, units.logSince, asked, units.startAt)
		}
		units.mu.Unlock()
	}
}

func TestFailedJobWithoutAJournalSaysWhatSystemdSaid(t *testing.T) {
	_, units, ctl := startJobs(t, jobConfig("backup", nil))
	must(t, ctl.JobRun("backup", "r1"))
	units.awaitStart(t)
	units.finish(errors.New("Unit backup-unit.service not found.\nSee the logs."))
	if st := final(t, ctl, "r1"); !slices.Equal(st.Log, []string{"Unit backup-unit.service not found.", "See the logs."}) {
		t.Errorf("log = %q", st.Log)
	}
}

func TestJobStopsAtItsLimit(t *testing.T) {
	_, units, ctl := startJobs(t, jobConfig("backup", map[string]any{"maxRuntime": "1s"}))
	units.journal = []string{"still copying"}
	must(t, ctl.JobRun("backup", "r1"))
	if st := final(t, ctl, "r1"); st.Phase != protocol.JobOverrun || !slices.Equal(st.Log, units.journal) {
		t.Errorf("state = %+v, want overrun with the log", st)
	}
	if _, stops := units.counts(); stops != 1 {
		t.Errorf("stopped the unit %d times", stops)
	}
}

// TestTheFirstReasonToStopStands: a job-stop of a run that is past its limit changes nothing.
func TestTheFirstReasonToStopStands(t *testing.T) {
	_, units, ctl := startJobs(t, jobConfig("backup", map[string]any{"maxRuntime": "1s"}))
	stopping, reaches := make(chan struct{}, 10), make(chan struct{})
	units.beforeStop = func() { stopping <- struct{}{}; <-reaches }
	must(t, ctl.JobRun("backup", "r1"))
	<-stopping
	must(t, ctl.JobStop("r1"))
	close(reaches)
	if st := final(t, ctl, "r1"); st.Phase != protocol.JobOverrun {
		t.Errorf("state = %+v, want overrun", st)
	}
}

func TestJobStopReportsStopped(t *testing.T) {
	_, units, ctl := startJobs(t, jobConfig("backup", nil))
	must(t, ctl.JobRun("backup", "r1"))
	units.awaitStart(t)
	must(t, ctl.JobStop("another"))
	if _, stops := units.counts(); stops != 0 {
		t.Error("another ref's stop stopped the unit")
	}
	must(t, ctl.JobStop("r1"))
	if st := final(t, ctl, "r1"); st.Phase != protocol.JobStopped || st.Log != nil {
		t.Errorf("state = %+v, want stopped without a log", st)
	}
	// Too late to matter.
	must(t, ctl.JobStop("r1"))
	must(t, ctl.JobRun("backup", "r1"))
	if st := final(t, ctl, "r1"); st.Phase != protocol.JobStopped {
		t.Errorf("state = %+v after another stop", st)
	}
	if _, stops := units.counts(); stops != 1 {
		t.Errorf("stopped the unit %d times", stops)
	}
	wantCode(t, ctl.JobStop(""), protocol.CodeInvalid)
}

func TestSameRefStartsTheUnitOnce(t *testing.T) {
	h, units, ctl := startJobs(t, jobConfig("backup", nil), jobConfig("sync", nil))
	must(t, ctl.JobRun("backup", "r1"))
	units.awaitStart(t)
	nextState(t, ctl)
	must(t, ctl.JobRun("backup", "r1"))
	if st := nextState(t, ctl); st.Ref != "r1" || st.Phase != protocol.JobRunning {
		t.Errorf("asked again while it runs: %+v", st)
	}
	wantCode(t, ctl.JobRun("sync", "r1"), protocol.CodeInvalid)
	units.finish(nil)
	final(t, ctl, "r1")

	// A new link, after a reload that took the job away.
	ctl.Close()
	h.write(baseConfig())
	must(t, h.srv.Reload())
	ctl = connectApp(t, h)
	must(t, ctl.JobRun("backup", "r1"))
	if st := final(t, ctl, "r1"); st.Phase != protocol.JobDone {
		t.Errorf("asked again after its end: %+v", st)
	}
	if starts, _ := units.counts(); starts != 1 {
		t.Errorf("the unit started %d times", starts)
	}
}

func TestSecondJobIsBusy(t *testing.T) {
	_, units, ctl := startJobs(t, jobConfig("backup", nil), jobConfig("sync", nil))
	must(t, ctl.JobRun("backup", "r1"))
	units.awaitStart(t)
	wantCode(t, ctl.JobRun("sync", "r2"), protocol.CodeBusy)
	wantCode(t, ctl.JobRun("backup", "r3"), protocol.CodeBusy)
	units.finish(nil)
	final(t, ctl, "r1")
	must(t, ctl.JobRun("sync", "r2"))
	if unit := units.awaitStart(t); unit != "sync-unit.service" {
		t.Errorf("started %q", unit)
	}
	units.finish(nil)
	final(t, ctl, "r2")
}

func TestUnknownJobIsNotFound(t *testing.T) {
	_, units, ctl := startJobs(t, jobConfig("backup", nil))
	// A unit's name isn't a job's: nothing but the config names a unit.
	for _, name := range []string{"restore", "", "backup-unit.service"} {
		wantCode(t, ctl.JobRun(name, "r1"), protocol.CodeNotFound)
	}
	wantCode(t, ctl.JobRun("backup", ""), protocol.CodeInvalid)
	if starts, _ := units.counts(); starts != 0 {
		t.Errorf("%d units started", starts)
	}
}

func TestNoUnitsRefusesJobs(t *testing.T) {
	h := start(t, configWithJobs(jobConfig("backup", nil)), unixAddr)
	wantCode(t, connectApp(t, h).JobRun("backup", "r1"), protocol.CodeDisabled)
}

// inhibitors counts the ones held.
type inhibitors struct {
	mu   sync.Mutex
	why  []string
	held int
}

func (i *inhibitors) take(why string) (io.Closer, error) {
	i.mu.Lock()
	defer i.mu.Unlock()
	i.held++
	i.why = append(i.why, why)
	return i, nil
}

func (i *inhibitors) Close() error {
	i.mu.Lock()
	defer i.mu.Unlock()
	i.held--
	return nil
}

func (i *inhibitors) count() int {
	i.mu.Lock()
	defer i.mu.Unlock()
	return i.held
}

func TestJobHoldsTheInhibitorWhileItRuns(t *testing.T) {
	h, units, ctl := startJobs(t, jobConfig("backup", nil))
	inh := &inhibitors{}
	h.srv.JobInhibit = inh.take
	must(t, ctl.JobRun("backup", "r1"))
	units.awaitStart(t)
	if inh.count() != 1 || inh.why[0] != "job backup" {
		t.Errorf("%d inhibitors held, for %q", inh.count(), inh.why)
	}
	units.finish(nil)
	eventually(t, "release of the inhibitor", func() bool { return inh.count() == 0 })
}

// TestJobHoldsTheInhibitorUntilItsEndIsTold: the phone may sleep once it's released.
func TestJobHoldsTheInhibitorUntilItsEndIsTold(t *testing.T) {
	h, units, ctl := startJobs(t, jobConfig("backup", nil))
	inh := &inhibitors{}
	h.srv.JobInhibit = inh.take
	stuck := stuckApp(t, h)
	must(t, ctl.JobRun("backup", "r1"))
	units.awaitStart(t)
	units.finish(nil)
	eventually(t, "room for the next run", func() bool { return ctl.JobRun("backup", "r2") == nil })
	units.awaitStart(t)
	if held := inh.count(); held != 2 {
		t.Errorf("%d inhibitors held, want the next run's and that of the one whose end isn't told yet", held)
	}
	stuck.Close()
	units.finish(nil)
	eventually(t, "release of the inhibitors", func() bool { return inh.count() == 0 })
}

func TestJobRunsWithoutAnInhibitor(t *testing.T) {
	h, units, ctl := startJobs(t, jobConfig("backup", nil))
	h.srv.JobInhibit = func(string) (io.Closer, error) { return nil, errors.New("no logind") }
	must(t, ctl.JobRun("backup", "r1"))
	units.awaitStart(t)
	units.finish(nil)
	if st := final(t, ctl, "r1"); st.Phase != protocol.JobDone {
		t.Errorf("state = %+v", st)
	}
}

// TestAStopBeforeTheUnitKeepsItFromStarting: stopped while it still takes the inhibitor,
// a run never starts its unit.
func TestAStopBeforeTheUnitKeepsItFromStarting(t *testing.T) {
	h, units, ctl := startJobs(t, jobConfig("backup", nil))
	inhibiting, stopped := make(chan struct{}), make(chan struct{})
	h.srv.JobInhibit = func(string) (io.Closer, error) {
		close(inhibiting)
		<-stopped
		return io.NopCloser(nil), nil
	}
	must(t, ctl.JobRun("backup", "r1"))
	<-inhibiting
	must(t, ctl.JobStop("r1"))
	close(stopped)
	if st := final(t, ctl, "r1"); st.Phase != protocol.JobStopped {
		t.Errorf("state = %+v", st)
	}
	if starts, _ := units.counts(); starts != 0 {
		t.Error("the unit started")
	}
}

// TestAStopThatOvertakesTheStart: a stop that systemd gets before the start
// stops nothing, so another follows.
func TestAStopThatOvertakesTheStart(t *testing.T) {
	_, units, ctl := startJobs(t, jobConfig("backup", nil))
	starting := make(chan struct{})
	units.beforeStart = func() {
		close(starting)
		for _, stops := units.counts(); stops == 0; _, stops = units.counts() {
			time.Sleep(time.Millisecond)
		}
	}
	must(t, ctl.JobRun("backup", "r1"))
	<-starting
	must(t, ctl.JobStop("r1"))
	if st := final(t, ctl, "r1"); st.Phase != protocol.JobStopped {
		t.Errorf("state = %+v", st)
	}
}

// TestAStopUnderWayIsWaitedFor: while one is on its way to systemd, the next
// run of the unit, which it would stop, can't begin.
func TestAStopUnderWayIsWaitedFor(t *testing.T) {
	_, units, ctl := startJobs(t, jobConfig("backup", nil))
	stopping, reaches := make(chan struct{}), make(chan struct{})
	units.beforeStop = func() { close(stopping); <-reaches }
	must(t, ctl.JobRun("backup", "r1"))
	units.awaitStart(t)
	must(t, ctl.JobStop("r1"))
	<-stopping
	units.finish(nil)
	// Long enough for a run that doesn't wait to end.
	for range 50 {
		wantCode(t, ctl.JobRun("backup", "r2"), protocol.CodeBusy)
		time.Sleep(time.Millisecond)
	}
	close(reaches)
	if st := final(t, ctl, "r1"); st.Phase != protocol.JobStopped {
		t.Errorf("state = %+v", st)
	}
	units.beforeStop = nil
	must(t, ctl.JobRun("backup", "r2"))
	units.awaitStart(t)
	units.finish(nil)
	if st := final(t, ctl, "r2"); st.Phase != protocol.JobDone {
		t.Errorf("the next run: %+v", st)
	}
}

// TestEndsThatMeetAgreeOnOne: whatever of the unit's own end, a stop and the
// same ref again come at once, a run has one start, one end and no inhibitor left.
func TestEndsThatMeetAgreeOnOne(t *testing.T) {
	h, units, ctl := startJobs(t, jobConfig("backup", nil))
	inh := &inhibitors{}
	h.srv.JobInhibit = inh.take
	second := connectApp(t, h)
	const runs = 200
	for i := range runs {
		ref := fmt.Sprint("r", i)
		must(t, ctl.JobRun("backup", ref))
		units.awaitStart(t)
		var wg sync.WaitGroup
		wg.Go(func() { units.finish(nil) })
		wg.Go(func() { second.JobStop(ref) })
		wg.Go(func() { second.JobRun("backup", ref) })
		st := final(t, ctl, ref)
		wg.Wait()
		if st.Phase != protocol.JobDone && st.Phase != protocol.JobStopped {
			t.Fatalf("run %s: %+v", ref, st)
		}
		must(t, ctl.JobRun("backup", ref))
		if again := final(t, ctl, ref); again.Phase != st.Phase {
			t.Fatalf("run %s ended as %s, then as %s", ref, st.Phase, again.Phase)
		}
	}
	if starts, _ := units.counts(); starts != runs {
		t.Errorf("%d starts for %d runs", starts, runs)
	}
	eventually(t, "release of every inhibitor", func() bool { return inh.count() == 0 })
}

// stuckApp opens a control stream whose agent gets nothing written past the Hello
// until the returned end is read: a pipe buffers nothing.
func stuckApp(t *testing.T, h *harness) net.Conn {
	t.Helper()
	c, stuck := net.Pipe()
	t.Cleanup(func() { stuck.Close() })
	l := oneConn{make(chan net.Conn, 1)}
	l.conn <- c
	close(l.conn)
	go h.srv.Serve(l)
	must(t, protocol.WriteJSON(stuck, protocol.Hello{Type: protocol.TypeHello, Version: protocol.Version, Stream: protocol.StreamControl}))
	_, err := protocol.ReadHello(stuck)
	must(t, err)
	return stuck
}

// TestASlowAppHearsOfARunsEnd: even when the next run has begun by the time it reads.
func TestASlowAppHearsOfARunsEnd(t *testing.T) {
	h, units, ctl := startJobs(t, jobConfig("backup", nil))
	slow := stuckApp(t, h)
	must(t, ctl.JobRun("backup", "r1"))
	units.awaitStart(t)
	units.finish(nil)
	eventually(t, "room for the next run", func() bool { return ctl.JobRun("backup", "r2") == nil })
	units.awaitStart(t)

	r := bufio.NewReader(slow)
	for {
		var st protocol.JobState
		readJSON(t, slow, r, &st)
		if st.Type == protocol.TypeJobState && st.Ref == "r1" && st.Phase == protocol.JobDone {
			break
		}
	}
	units.finish(nil)
}

// TestAStuckAppDoesNotHoldUpAJob: an app that stopped reading keeps neither the
// unit from starting nor another app from asking.
func TestAStuckAppDoesNotHoldUpAJob(t *testing.T) {
	h, units, ctl := startJobs(t, jobConfig("backup", nil))
	stuck := stuckApp(t, h)

	began := time.Now()
	must(t, ctl.JobRun("backup", "r1"))
	units.awaitStart(t)
	must(t, ctl.JobRun("backup", "r1"))
	// The agent gives up on a stuck write after 10 s.
	if took := time.Since(began); took > 5*time.Second {
		t.Errorf("it took %v", took)
	}
	stuck.Close()
	units.finish(nil)
	final(t, ctl, "r1")
}

// TestAWatcherHasNothingToDoWithJobs: it can neither run one nor hear of one.
func TestAWatcherHasNothingToDoWithJobs(t *testing.T) {
	h, units, ctl := startJobs(t, jobConfig("backup", nil))
	watcher := connectWatcher(t, h)
	wantCode(t, watcher.JobRun("backup", "w"), protocol.CodeUnknownRequest)
	wantCode(t, watcher.JobStop("w"), protocol.CodeUnknownRequest)
	must(t, ctl.JobRun("backup", "r1"))
	units.awaitStart(t)
	units.finish(nil)
	final(t, ctl, "r1")
	must(t, watcher.Ping())
	select {
	case st := <-watcher.JobStates():
		t.Errorf("the watcher got %+v", st)
	default:
	}
}

func TestJobsReachTheAppsConfig(t *testing.T) {
	h := start(t, configWithJobs(
		jobConfig("backup", map[string]any{"maxRuntime": "1h30m"}),
		jobConfig("sync", map[string]any{"conditions": []string{}, "minInterval": "30m", "maxRuntime": "500ms"}),
	), unixAddr)
	ctl, err := h.client.Control()
	must(t, err)
	defer ctl.Close()
	want := []protocol.Job{
		{Name: "backup", Conditions: []string{"charging", "unmetered"}, IntervalSeconds: 86400, LimitSeconds: 5400},
		{Name: "sync", Conditions: []string{}, IntervalSeconds: 1800, LimitSeconds: 1},
	}
	if got := recvConfig(t, ctl).Jobs; !equalJSON(got, want) {
		t.Errorf("jobs = %+v, want %+v", got, want)
	}
}

func TestShortJobIntervalIsRaised(t *testing.T) {
	for _, interval := range []string{"0", "1m", "-3h"} {
		h := start(t, configWithJobs(jobConfig("backup", map[string]any{"minInterval": interval})), unixAddr)
		ctl, err := h.client.Control()
		must(t, err)
		defer ctl.Close()
		if jobs := recvConfig(t, ctl).Jobs; len(jobs) != 1 || jobs[0].IntervalSeconds != 900 {
			t.Errorf("minInterval %s: jobs = %+v, want one every 900 s", interval, jobs)
		}
	}
}

// TestABadJobIsLeftOut: a job the agent can't run as meant costs the guest
// neither its agent nor its other jobs, and no request runs it.
func TestABadJobIsLeftOut(t *testing.T) {
	for name, over := range map[string]map[string]any{
		"unknown condition":    {"conditions": []string{"charging", "idle"}},
		"interval in days":     {"minInterval": "1d"},
		"no interval":          {"minInterval": ""},
		"interval too long":    {"minInterval": "99999999999h"},
		"no time":              {"maxRuntime": "0"},
		"unit is an option":    {"unit": "--force"},
		"unit is a glob":       {"unit": "*.service"},
		"unit is a path":       {"unit": "/etc/passwd.service"},
		"unit is two":          {"unit": "a.service b.service"},
		"unit has a newline":   {"unit": "a.service\n"},
		"unit isn't a service": {"unit": "poweroff.target"},
		"name has a space":     {"name": "bad one"},
		"name has a newline":   {"name": "bad\n"},
		"no name":              {"name": ""},
	} {
		t.Run(name, func(t *testing.T) {
			bad := jobConfig("bad", over)
			h, _, ctl := startJobs(t, bad, jobConfig("good", nil))
			if jobs := recvConfig(t, ctl).Jobs; len(jobs) != 1 || jobs[0].Name != "good" {
				t.Errorf("jobs = %+v, want good alone", jobs)
			}
			wantCode(t, ctl.JobRun(bad["name"].(string), "r1"), protocol.CodeNotFound)
			h.write(configWithJobs(bad))
			must(t, h.srv.Reload())
		})
	}
}

// TestJobNames: the agent judges names and units as the module does, whose check
// `wire-patterns` has the same ones.
func TestJobNames(t *testing.T) {
	taken := func(t *testing.T, over map[string]any) bool {
		t.Helper()
		h := start(t, configWithJobs(jobConfig("backup", over)), unixAddr)
		ctl, err := h.client.Control()
		must(t, err)
		defer ctl.Close()
		return len(recvConfig(t, ctl).Jobs) == 1
	}
	for key, names := range map[string]map[string]bool{
		"name": {
			"backup": true, "Back-up_2": true, "-x": true,
			"": false, "a b": false, "a.b": false, "backup\n": false, "bäckup": false,
		},
		"unit": {
			"backup.service": true, "backup@home.service": true, `a:b_c-d.e\x2d1.service`: true,
			"": false, ".service": false, "--force": false, "*.service": false, "a?.service": false, "/a.service": false, "a b.service": false,
			"a.service b.service": false, "backup.service\n": false, "backup.timer": false, "backup": false,
		},
	} {
		for name, want := range names {
			if got := taken(t, map[string]any{key: name}); got != want {
				t.Errorf("%s %q taken: %v, want %v", key, name, got, want)
			}
		}
	}
}
