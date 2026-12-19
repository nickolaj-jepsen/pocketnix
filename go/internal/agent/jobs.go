package agent

import (
	"io"
	"log"
	"regexp"
	"strings"
	"sync"
	"time"
	"unicode"
	"unicode/utf8"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// Units runs the jobs' systemd units.
type Units interface {
	// Run starts unit, or joins it where it runs already, and returns once it
	// has ended: nil only if it ran and succeeded.
	Run(unit string) error
	// Stop returns once unit is stopped; one that isn't running is no error.
	Stop(unit string) error
	// Log is at most the last lines lines that unit logged since then, oldest first.
	Log(unit string, since time.Time, lines int) []string
}

// JobsConfig tunes the jobs feature.
type JobsConfig struct {
	// Units runs the jobs; nil refuses them.
	Units Units
	// JobInhibit, when set, keeps the guest (and so the phone) awake until the
	// returned closer is closed; a run holds it.
	JobInhibit func(why string) (io.Closer, error)
}

// stopRetry is how long after a stop the unit gets to end before the next: a
// stop that reaches systemd before the run's start does stops nothing.
const stopRetry = time.Second

// jobs is the jobs feature's runs, one at a time, of which it keeps the last.
type jobs struct {
	core agentCore
	// tune is [Server.JobsConfig], which is set after New.
	tune *JobsConfig

	mu   sync.Mutex
	last *jobRun
}

// A jobRun is one run of a job. [jobs]'s mu guards state, why and ended.
type jobRun struct {
	ref string
	job JobConfig
	// state is what the app gets.
	state protocol.JobState
	// why is the final phase of a run that is being stopped. The first reason stands.
	why string
	// ended is set once the unit has ended; why no longer changes then.
	ended bool
	// done is closed with ended, and stopper is the goroutine that stops the unit.
	done    chan struct{}
	stopper sync.WaitGroup
}

// start serves a job-run.
func (j *jobs) start(req protocol.Request) error {
	if req.Ref == "" {
		return protocol.Errorf(protocol.CodeInvalid, "a job-run without a ref")
	}
	if j.tune.Units == nil {
		return protocol.Errorf(protocol.CodeDisabled, "jobs are disabled on this agent")
	}
	job, known := j.core.config().job(req.Job)
	j.mu.Lock()
	defer j.mu.Unlock()
	if r := j.last; r != nil && r.ref == req.Ref {
		// Asked again by an app that lost the link: even if a reload took the job away.
		if r.job.Name != req.Job {
			return protocol.Errorf(protocol.CodeInvalid, "run %q is of job %q", req.Ref, r.job.Name)
		}
		go j.push(r)
		return nil
	}
	if !known {
		return protocol.Errorf(protocol.CodeNotFound, "no job %q", req.Job)
	}
	if r := j.last; r != nil && r.state.Phase == protocol.JobRunning {
		return protocol.Errorf(protocol.CodeBusy, "job %q is running", r.job.Name)
	}
	r := &jobRun{ref: req.Ref, job: job, done: make(chan struct{}), state: protocol.JobState{
		Type: protocol.TypeJobState, Job: job.Name, Ref: req.Ref, Phase: protocol.JobRunning,
	}}
	j.last = r
	go j.run(r)
	// Not waited for: a stream that stopped reading mustn't hold up the job.
	go j.push(r)
	return nil
}

// stop serves a job-stop.
func (j *jobs) stop(req protocol.Request) error {
	if req.Ref == "" {
		return protocol.Errorf(protocol.CodeInvalid, "a job-stop without a ref")
	}
	j.mu.Lock()
	r := j.last
	j.mu.Unlock()
	if r != nil && r.ref == req.Ref {
		j.end(r, protocol.JobStopped)
	}
	return nil
}

// run runs r's unit and reports how it ended.
func (j *jobs) run(r *jobRun) {
	log.Printf("job %s: running %s", r.job.Name, r.job.Unit)
	// Held until the app has been told, or the phone may sleep on the news.
	defer j.inhibit(r.job.Name)()
	since := time.Now()
	limit := time.AfterFunc(r.job.limit, func() { j.end(r, protocol.JobOverrun) })
	var err error
	if !j.ending(r) {
		err = j.tune.Units.Run(r.job.Unit)
	}
	limit.Stop()
	phase := j.ended(r, err)
	// A stop on its way to systemd would hit the next run of the unit.
	r.stopper.Wait()

	var lines []string
	if phase == protocol.JobFailed || phase == protocol.JobOverrun {
		lines = jobLog(j.tune.Units.Log(r.job.Unit, since, protocol.JobLogLines))
		if len(lines) == 0 && err != nil {
			lines = jobLog(strings.Split(err.Error(), "\n"))
		}
	}
	log.Printf("job %s: %s", r.job.Name, phase)
	j.mu.Lock()
	r.state.Phase, r.state.Log = phase, lines
	j.mu.Unlock()
	j.push(r)
}

// end stops r's unit, after which r ends as phase, unless it has ended or is
// being stopped already. It doesn't wait for that.
func (j *jobs) end(r *jobRun, phase string) {
	j.mu.Lock()
	defer j.mu.Unlock()
	if r.ended || r.why != "" {
		return
	}
	r.why = phase
	r.stopper.Go(func() { j.stopUnit(r) })
}

// stopUnit stops r's unit until it has ended.
func (j *jobs) stopUnit(r *jobRun) {
	for said := false; ; {
		if err := j.tune.Units.Stop(r.job.Unit); err != nil && !said {
			log.Printf("job %s: stopping %s: %v (retrying)", r.job.Name, r.job.Unit, err)
			said = true
		}
		select {
		case <-r.done:
			return
		case <-time.After(stopRetry):
		}
		// Both may have been ready.
		select {
		case <-r.done:
			return
		default:
		}
	}
}

// ending reports whether r is being stopped.
func (j *jobs) ending(r *jobRun) bool {
	j.mu.Lock()
	defer j.mu.Unlock()
	return r.why != ""
}

// ended marks r's unit as ended with err, and returns r's final phase.
func (j *jobs) ended(r *jobRun, err error) string {
	j.mu.Lock()
	defer j.mu.Unlock()
	r.ended = true
	close(r.done)
	switch {
	case r.why != "":
		// Even without an error: systemd calls a stopped daemon a success.
		return r.why
	case err != nil:
		return protocol.JobFailed
	default:
		return protocol.JobDone
	}
}

// push sends every control stream r's state. Called without j.mu: the message
// takes it while a stream's writer is held. It's r's even if another run has
// begun, so a slow stream misses no run's end.
func (j *jobs) push(r *jobRun) {
	j.core.pushLatest(func() any {
		j.mu.Lock()
		defer j.mu.Unlock()
		return r.state
	})
}

// inhibit takes JobInhibit's lock for job name and returns its release.
// Without one the job runs anyway: a phone that may sleep beats no job.
func (j *jobs) inhibit(name string) func() {
	if j.tune.JobInhibit == nil {
		return func() {}
	}
	c, err := j.tune.JobInhibit("job " + name)
	if err != nil {
		log.Printf("job %s: can't keep the phone awake: %v", name, err)
		return func() {}
	}
	return func() { c.Close() }
}

// terminalCodes are the colours and cursor moves a program writes for a terminal.
var terminalCodes = regexp.MustCompile(`\x1b\[[0-?]*[ -/]*[@-~]`)

// jobLog makes lines fit for [protocol.JobState.Log]: the last ones with
// something in them, as UTF-8 without control characters.
func jobLog(lines []string) []string {
	var out []string
	for _, l := range lines {
		l = terminalCodes.ReplaceAllString(strings.ToValidUTF8(l, "\uFFFD"), "")
		l = strings.Map(func(r rune) rune {
			if unicode.IsControl(r) && r != '\t' {
				return -1
			}
			return r
		}, l)
		l = cut(strings.TrimRightFunc(l, unicode.IsSpace), protocol.JobLogLineBytes)
		if l != "" {
			out = append(out, l)
		}
	}
	return out[max(0, len(out)-protocol.JobLogLines):]
}

// cut is the valid UTF-8 s in at most n bytes, between characters.
func cut(s string, n int) string {
	if len(s) <= n {
		return s
	}
	for n > 0 && !utf8.RuneStart(s[n]) {
		n--
	}
	return s[:n]
}
