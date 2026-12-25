package control

import (
	"fmt"
	"regexp"
	"strings"
)

// GUIUp matches a dump's connected and ready GUI line.
const GUIUp = "gui connected=true ready=true"

// Patterns over DebugDiagnostics.debugDump lines.
var (
	VMStateField = regexp.MustCompile(`^state=(\w+)`)
	DumpPhase    = regexp.MustCompile(`^state=\S+ phase=(\S+)`)
	DumpEngine   = regexp.MustCompile(`^engine gpu=(\S+) .*\bguestRam=(\S+)`)
	DumpGUI      = regexp.MustCompile(`^gui connected=true ready=true`)
	DumpApps     = regexp.MustCompile(`^gui apps=\[(.*?)\] recent=`)
	DumpReboots  = regexp.MustCompile(`^guest reboots=(\d+)$`)
	PhaseRunning = regexp.MustCompile(`^state=\S+ phase=Running\b`)
	GUIWindow    = regexp.MustCompile(`^gui window (\d+) '.*' app=(\S*) launch=`)
)

// VMUp reports whether a dump shows the VM up or on its way up.
func VMUp(dump string) bool {
	m := VMStateField.FindStringSubmatch(dump)
	return m != nil && (m[1] == "Running" || m[1] == "Starting")
}

// TabLine is the submatches of the last line of tab's transcript in dump that
// re matches, or nil.
func TabLine(dump string, tab int, re *regexp.Regexp) []string {
	prefix := fmt.Sprintf("|%d| ", tab)
	var m []string
	for _, l := range strings.Split(dump, "\n") {
		if t, ok := strings.CutPrefix(l, prefix); ok {
			if sm := re.FindStringSubmatch(t); sm != nil {
				m = sm
			}
		}
	}
	return m
}

// OwnLine is the submatches of the first of dump's own lines (the state,
// engine and gui lines, not a transcript's) that re matches, or nil.
func OwnLine(dump string, re *regexp.Regexp) []string {
	for _, l := range strings.Split(dump, "\n") {
		// Transcript lines are "|<tab>| …", and the updates log's "|log| …".
		if strings.HasPrefix(l, "|") {
			continue
		}
		if m := re.FindStringSubmatch(l); m != nil {
			return m
		}
	}
	return nil
}

// Windows returns the ids of dump's GUI windows of app.
func Windows(dump, app string) map[string]bool {
	ids := map[string]bool{}
	for _, l := range strings.Split(dump, "\n") {
		if m := GUIWindow.FindStringSubmatch(l); m != nil && m[2] == app {
			ids[m[1]] = true
		}
	}
	return ids
}
