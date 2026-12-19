//go:build !remote

package agent

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"log"
	"os/exec"
	"slices"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/godbus/dbus/v5"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// jobsBuilt says this build can run jobs, so serves the jobs feature.
const jobsBuilt = true

// SystemdUnits are the system manager's units.
type SystemdUnits struct {
	Systemctl, Journalctl string
	// Hold, when set, keeps the system manager from unloading a unit, and
	// forgetting how it ended, until release.
	Hold func(unit string) (release func(), err error)
}

// HostUnits are this machine's.
func HostUnits() Units {
	return SystemdUnits{Systemctl: "systemctl", Journalctl: "journalctl", Hold: holdUnit}
}

const (
	// unitPoll is how often a unit that outlived its start is looked at.
	unitPoll = time.Second
	// unitQueryTimeout bounds what only asks systemd or the journal something.
	unitQueryTimeout = 30 * time.Second
)

// Run goes by the unit's end, not by systemctl's: `start --wait` fails at
// once when the unit is stopped, which it then still has to do, and at the first
// failure of a unit that Restart= starts again. And it succeeds for a unit whose
// own conditions skipped it.
func (s SystemdUnits) Run(unit string) error {
	if s.Hold != nil {
		release, err := s.Hold(unit)
		if err != nil {
			log.Printf("holding %s: %v", unit, err)
		} else {
			defer release()
		}
	}
	err := s.systemctl(context.Background(), "start", "--wait", "--", unit)
	// restarted is whether it went on after a failed start.
	restarted := false
	for failed := 0; ; {
		st, serr := s.state(unit)
		switch {
		case serr != nil:
			// The manager may be executing itself anew.
			if failed++; failed == 5 {
				return errors.Join(err, serr)
			}
		case st.active == "failed" || st.active == "inactive":
			if err != nil && !restarted {
				return err
			}
			return st.outcome(unit)
		default:
			failed = 0
			restarted = restarted || st.active != "deactivating"
		}
		time.Sleep(unitPoll)
	}
}

func (s SystemdUnits) Stop(unit string) error {
	// A unit may take its time (TimeoutStopSec=), but a hung systemctl mustn't keep the run.
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Minute)
	defer cancel()
	return s.systemctl(ctx, "stop", "--", unit)
}

// systemctl runs a verb; its error says what systemctl printed.
func (s SystemdUnits) systemctl(ctx context.Context, args ...string) error {
	cmd := exec.CommandContext(ctx, s.Systemctl, append([]string{"--no-ask-password"}, args...)...)
	cmd.WaitDelay = 5 * time.Second
	out, err := cmd.CombinedOutput()
	if text := strings.TrimSpace(string(out)); err != nil && text != "" {
		return errors.New(text)
	}
	return err
}

// unitState is how a unit is: its ActiveState, its Result, and whether its
// conditions had it skipped the last time it was started.
type unitState struct {
	active, result string
	skipped        bool
}

// outcome is what an ended unit's state says of its run: nil when it succeeded.
func (st unitState) outcome(unit string) error {
	if st.skipped {
		return fmt.Errorf("%s didn't run: a condition of its own isn't met", unit)
	}
	if st.active == "failed" || st.result != "success" {
		return fmt.Errorf("%s failed: %s", unit, st.result)
	}
	return nil
}

func (s SystemdUnits) state(unit string) (unitState, error) {
	ctx, cancel := context.WithTimeout(context.Background(), unitQueryTimeout)
	defer cancel()
	out, err := exec.CommandContext(ctx, s.Systemctl, "show", "--property=ActiveState,Result,ConditionResult,ConditionTimestampMonotonic", "--", unit).Output()
	if err != nil {
		return unitState{}, fmt.Errorf("systemctl show %s: %w", unit, err)
	}
	props := map[string]string{}
	for l := range strings.Lines(string(out)) {
		k, v, _ := strings.Cut(strings.TrimSpace(l), "=")
		props[k] = v
	}
	if props["ActiveState"] == "" {
		return unitState{}, fmt.Errorf("systemctl show %s: no ActiveState", unit)
	}
	return unitState{
		active: props["ActiveState"], result: props["Result"],
		// A unit loaded anew hasn't had its conditions looked at: no result, and no time of one.
		skipped: props["ConditionResult"] == "no" && props["ConditionTimestampMonotonic"] != "0",
	}, nil
}

func (s SystemdUnits) Log(unit string, since time.Time, lines int) []string {
	ctx, cancel := context.WithTimeout(context.Background(), unitQueryTimeout)
	defer cancel()
	// The last lines may still be on their way.
	if out, err := exec.CommandContext(ctx, s.Journalctl, "--sync").CombinedOutput(); err != nil {
		log.Printf("journalctl --sync: %v: %s", err, strings.TrimSpace(string(out)))
	}
	// --quiet: without it, no entries are a line that says so.
	cmd := exec.CommandContext(ctx, s.Journalctl, "--quiet", "--no-pager", "--output=cat",
		"--unit="+unit, fmt.Sprintf("--since=@%d.%06d", since.Unix(), since.Nanosecond()/1000), fmt.Sprintf("--lines=%d", lines))
	cmd.WaitDelay = 5 * time.Second
	out, err := cmd.StdoutPipe()
	if err == nil {
		err = cmd.Start()
	}
	if err != nil {
		log.Printf("journal of %s: %v", unit, err)
		return nil
	}
	tail := lastLines(out, lines)
	if err := cmd.Wait(); err != nil {
		log.Printf("journal of %s: %v", unit, err)
	}
	return tail
}

// lastLines is the last n lines of r that aren't empty, each cut to a little more than
// [protocol.JobLogLineBytes]: a journal entry may hold many lines, and megabytes.
func lastLines(r io.Reader, n int) []string {
	br := bufio.NewReader(r)
	var tail []string
	for {
		var line []byte
		for {
			chunk, more, err := br.ReadLine()
			if err != nil {
				return tail
			}
			line = append(line, chunk[:min(len(chunk), protocol.JobLogLineBytes+utf8.UTFMax-len(line))]...)
			if !more {
				break
			}
		}
		if len(line) == 0 {
			continue
		}
		if len(tail) == n {
			tail = slices.Delete(tail, 0, 1)
		}
		tail = append(tail, string(line))
	}
}

// holdUnit has the system manager load unit and keep it. The reference goes with the connection.
func holdUnit(unit string) (release func(), err error) {
	conn, err := dbus.ConnectSystemBus()
	if err != nil {
		return nil, err
	}
	ctx, cancel := context.WithTimeout(context.Background(), unitQueryTimeout)
	defer cancel()
	if err := conn.Object("org.freedesktop.systemd1", "/org/freedesktop/systemd1").
		CallWithContext(ctx, "org.freedesktop.systemd1.Manager.RefUnit", 0, unit).Err; err != nil {
		conn.Close()
		return nil, err
	}
	return func() { conn.Close() }, nil
}
