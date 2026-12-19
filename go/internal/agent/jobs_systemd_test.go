//go:build !remote

package agent_test

import (
	"fmt"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"syscall"
	"testing"
	"time"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/agent"
)

// shown is what `systemctl show` says of a unit.
func shown(active, result, condition, conditionAt string) string {
	return fmt.Sprintf("ActiveState=%s\nResult=%s\nConditionResult=%s\nConditionTimestampMonotonic=%s\n", active, result, condition, conditionAt)
}

// writeScript writes a program to run. A process that another test starts while the file is
// open for writing inherits it until its exec, and the kernel won't run such a file.
func writeScript(t *testing.T, path string, script []byte) {
	t.Helper()
	syscall.ForkLock.RLock()
	defer syscall.ForkLock.RUnlock()
	must(t, os.WriteFile(path, script, 0o755))
}

// fakeSystemctl makes a systemctl whose start prints message and exits with
// status, and whose show prints states in turn, the last one for good; an empty one fails.
// Calls are logged to the file calls.
func fakeSystemctl(t *testing.T, status int, message string, states ...string) (path, calls string) {
	t.Helper()
	dir := t.TempDir()
	for i, s := range states {
		must(t, os.WriteFile(filepath.Join(dir, fmt.Sprint("state", i)), []byte(s), 0o644))
	}
	must(t, os.WriteFile(filepath.Join(dir, "message"), []byte(message), 0o644))
	path = filepath.Join(dir, "systemctl")
	writeScript(t, path, fmt.Appendf(nil, `#!/bin/sh
cd %[1]s
echo "$*" >> calls
case "$*" in
*start*) cat message >&2; exit %[2]d ;;
show*)
  n=0; [ -e n ] && read n < n
  echo $((n + 1)) > n
  [ $n -lt %[3]d ] || n=$((%[3]d - 1))
  [ -s state$n ] || exit 1
  cat state$n ;;
esac
`, dir, status, len(states)))
	return path, filepath.Join(dir, "calls")
}

// TestUnitRunGoesByTheUnitsEnd: systemctl's status alone says too little, or too soon.
func TestUnitRunGoesByTheUnitsEnd(t *testing.T) {
	done, failed := shown("inactive", "success", "yes", "5"), shown("failed", "exit-code", "yes", "5")
	for _, tc := range []struct {
		name    string
		status  int
		message string
		states  []string
		// shows is how often the unit is looked at; want is in the error, "" for none.
		shows int
		want  string
	}{
		{"succeeded", 0, "", []string{done}, 1, ""},
		{"succeeded and unloaded", 0, "", []string{shown("inactive", "success", "no", "0")}, 1, ""},
		{"failed", 1, "Job failed, code 3", []string{failed}, 1, "code 3"},
		{"a daemon failed later", 1, "", []string{failed}, 1, "exit status 1"},
		{"doesn't exist", 5, "Unit not found.", []string{shown("inactive", "success", "no", "0")}, 1, "not found"},
		{"its condition isn't met", 0, "", []string{shown("inactive", "success", "no", "5")}, 1, "condition"},
		{"ExecCondition skipped it", 0, "", []string{shown("inactive", "exec-condition", "no", "5")}, 1, "condition"},
		{"stopped by someone", 1, "Job canceled.", []string{shown("deactivating", "success", "yes", "5"), done}, 2, "canceled"},
		{"retried, then succeeded", 1, "Job failed", []string{shown("activating", "exit-code", "yes", "5"), done}, 2, ""},
		{"retried, then failed", 1, "Job failed", []string{shown("activating", "exit-code", "yes", "5"), failed}, 2, "exit-code"},
		{"stopped between retries", 1, "Job failed", []string{shown("activating", "exit-code", "yes", "5"), shown("inactive", "exit-code", "yes", "5")}, 2, "exit-code"},
		{"systemd didn't answer at first", 0, "", []string{"", done}, 2, ""},
	} {
		t.Run(tc.name, func(t *testing.T) {
			t.Parallel()
			systemctl, calls := fakeSystemctl(t, tc.status, tc.message, tc.states...)
			held := 0
			err := agent.SystemdUnits{Systemctl: systemctl, Hold: func(unit string) (func(), error) {
				held++
				return func() { held-- }, nil
			}}.Run("backup.service")
			if (err == nil) != (tc.want == "") || err != nil && !strings.Contains(err.Error(), tc.want) {
				t.Errorf("Run = %v, want %q", err, tc.want)
			}
			b, err := os.ReadFile(calls)
			must(t, err)
			if shows := strings.Count(string(b), "show "); shows != tc.shows {
				t.Errorf("looked %d times, want %d:\n%s", shows, tc.shows, b)
			}
			if held != 0 {
				t.Errorf("the unit is still held")
			}
		})
	}
}

func TestUnitRunGivesUpOnASilentSystemd(t *testing.T) {
	t.Parallel()
	systemctl, _ := fakeSystemctl(t, 1, "no bus", "")
	if err := (agent.SystemdUnits{Systemctl: systemctl}).Run("backup.service"); err == nil || !strings.Contains(err.Error(), "no bus") {
		t.Errorf("Run = %v, want what systemctl said", err)
	}
}

// fakeJournalctl prints journal, and for an empty one what journalctl does. Its calls are
// logged to the file calls beside it.
func fakeJournalctl(t *testing.T, journal string) agent.SystemdUnits {
	t.Helper()
	dir := t.TempDir()
	must(t, os.WriteFile(filepath.Join(dir, "journal"), []byte(journal), 0o644))
	path := filepath.Join(dir, "journalctl")
	writeScript(t, path, fmt.Appendf(nil, `#!/bin/sh
cd %s
echo "$*" >> calls
case " $* " in
*" --sync "*) exit ;;
*" --quiet "*) ;;
*) [ -s journal ] || echo "-- No entries --" ;;
esac
cat journal
`, dir))
	return agent.SystemdUnits{Journalctl: path}
}

func TestUnitLogKeepsTheLastLines(t *testing.T) {
	if got := fakeJournalctl(t, "one\ntwo\n\nthree\nfour").Log("backup.service", time.Now(), 3); !slices.Equal(got, []string{"two", "three", "four"}) {
		t.Errorf("log = %q", got)
	}
	// An entry of megabytes isn't kept whole.
	got := fakeJournalctl(t, strings.Repeat("x", 4<<20)+"\nend\n").Log("backup.service", time.Now(), 3)
	if len(got) != 2 || len(got[0]) > 1000 || got[1] != "end" {
		t.Errorf("log of a long entry: %d lines, the first of %d bytes", len(got), len(got[0]))
	}
}

func TestUnitLogOfNoEntriesIsEmpty(t *testing.T) {
	if got := fakeJournalctl(t, "").Log("backup.service", time.Now(), 3); len(got) != 0 {
		t.Errorf("log = %q", got)
	}
}

// TestUnitLogIsOfOneUnitSinceThen: to the microsecond, as a run may follow another at once.
func TestUnitLogIsOfOneUnitSinceThen(t *testing.T) {
	units := fakeJournalctl(t, "one\n")
	units.Log("backup.service", time.Unix(1700000000, 5_000), 3)
	calls, err := os.ReadFile(filepath.Join(filepath.Dir(units.Journalctl), "calls"))
	must(t, err)
	asked := strings.Fields(string(calls))
	for _, arg := range []string{"--sync", "--unit=backup.service", "--since=@1700000000.000005"} {
		if !slices.Contains(asked, arg) {
			t.Errorf("asked the journal %q, want %s", asked, arg)
		}
	}
}
