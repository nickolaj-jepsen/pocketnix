package agent

import (
	"encoding/json"
	"log"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"slices"
	"sync"

	"github.com/godbus/dbus/v5"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// HostStateConfig is where the host feature puts the phone's state.
type HostStateConfig struct {
	// HostFile is where the phone's state goes as JSON; empty writes none.
	HostFile string
	// Systemctl drives the module's pocketnix-*.target units from the
	// phone's state; empty leaves them alone.
	Systemctl string
	// Balloon is a path on the ext4 filesystem whose free space the phone's
	// [protocol.HostState.StorageAvailable] caps; empty caps none.
	Balloon string
}

// A hostTarget is a systemd unit that is active while on holds.
type hostTarget struct {
	unit string
	on   func(protocol.HostState) bool
}

// moduleTargets are the module's targets.
func moduleTargets() []hostTarget {
	return []hostTarget{
		{"pocketnix-online.target", func(h protocol.HostState) bool { return h.Online }},
		{"pocketnix-unmetered.target", func(h protocol.HostState) bool { return h.Online && !h.Metered }},
		{"pocketnix-charging.target", func(h protocol.HostState) bool { return h.Charging }},
		{"pocketnix-power-save.target", func(h protocol.HostState) bool { return h.PowerSave }},
	}
}

// hostTracker is the host feature's phone state, as the app last sent it,
// and what follows from it.
type hostTracker struct {
	core agentCore
	// tune is [Server.HostStateConfig], which is set after New.
	tune    *HostStateConfig
	targets []hostTarget

	mu    sync.Mutex
	state protocol.HostState
	// owner is the control stream that sent state; its end makes the state unknown.
	owner *lockedWriter
	// kick wakes the applier, which works on the latest state.
	kick chan struct{}
	once sync.Once

	// The applier's own: the targets it last set (nil: unknown) and the zone.
	active map[string]bool
	zone   string
}

// setHostState takes the phone's state from the control stream w.
func (h *hostTracker) setHostState(w *lockedWriter, st *protocol.HostState) error {
	if st == nil {
		return protocol.Errorf(protocol.CodeInvalid, "host-state without a host")
	}
	h.mu.Lock()
	h.owner = w
	h.state = *st
	h.state.Connected = true
	h.mu.Unlock()
	h.hostChanged()
	return nil
}

// hostLost forgets what w said about the phone, if it said the latest:
// with no app, the guest is offline and on battery as far as it knows. The
// timezone and power saving stay as they were.
func (h *hostTracker) hostLost(w *lockedWriter) {
	h.mu.Lock()
	if h.owner != w || w == nil {
		h.mu.Unlock()
		return
	}
	h.owner = nil
	h.state.Connected, h.state.Online, h.state.Charging = false, false, false
	h.mu.Unlock()
	h.hostChanged()
}

// hostState is the phone's state as the agent knows it.
func (h *hostTracker) hostState() protocol.HostState {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.state
}

// guestHost answers with the phone's state as JSON.
func (h *hostTracker) guestHost(protocol.GuestRequest) (string, error) {
	b, err := json.Marshal(h.hostState())
	return string(b), err
}

// knownOffline is true only when the app said the phone is offline.
func (h *hostTracker) knownOffline() bool {
	st := h.hostState()
	return st.Connected && !st.Online
}

// hostChanged has the applier catch up with the latest state. Applying runs
// systemctl and D-Bus calls, which a control request mustn't wait for.
func (h *hostTracker) hostChanged() {
	h.once.Do(func() {
		h.kick = make(chan struct{}, 1)
		go h.applyHost()
	})
	select {
	case h.kick <- struct{}{}:
	default:
	}
}

func (h *hostTracker) applyHost() {
	for range h.kick {
		st := h.hostState()
		if h.tune.HostFile != "" {
			if err := writeHostFile(h.tune.HostFile, st); err != nil {
				log.Printf("host state: %v", err)
			}
		}
		if h.tune.Systemctl != "" {
			h.applyTargets(st)
		}
		// Without an app the balloon stays as it was: the phone's space isn't known.
		if h.tune.Balloon != "" && st.StorageAvailable != nil {
			if err := applyBalloon(h.tune.Balloon, *st.StorageAvailable); err != nil {
				log.Printf("storage balloon: %v", err)
			}
		}
		if h.core.config().Host.TimeZone && st.TimeZone != "" && st.TimeZone != h.zone {
			if err := setTimeZone(st.TimeZone); err != nil {
				log.Printf("timezone %s: %v", st.TimeZone, err)
			} else {
				log.Printf("timezone set to %s", st.TimeZone)
				h.zone = st.TimeZone
			}
		}
	}
}

// applyTargets starts and stops the module's targets to match st.
func (h *hostTracker) applyTargets(st protocol.HostState) {
	var start, stop []string
	want := map[string]bool{}
	for _, t := range h.targets {
		on := t.on(st)
		want[t.unit] = on
		if cur, known := h.active[t.unit]; known && cur == on {
			continue
		}
		if on {
			start = append(start, t.unit)
		} else {
			stop = append(stop, t.unit)
		}
	}
	h.active = want
	for _, c := range []struct {
		verb  string
		units []string
	}{{"stop", stop}, {"start", start}} {
		if len(c.units) == 0 {
			continue
		}
		// --no-block: a target's wanted units may take their time.
		out, err := exec.Command(h.tune.Systemctl, append([]string{"--no-block", "--no-ask-password", c.verb}, c.units...)...).CombinedOutput()
		if err != nil {
			log.Printf("systemctl %s %v: %v: %s", c.verb, c.units, err, out)
			h.active = nil // try them all again next time
		}
	}
}

// writeHostFile replaces path with st's JSON, readable by everyone.
func writeHostFile(path string, st protocol.HostState) error {
	b, err := json.Marshal(st)
	if err != nil {
		return err
	}
	tmp, err := os.CreateTemp(filepath.Dir(path), ".host-*.json")
	if err != nil {
		return err
	}
	defer os.Remove(tmp.Name())
	_, err = tmp.Write(append(b, '\n'))
	if err == nil {
		err = tmp.Chmod(0o644)
	}
	if cerr := tmp.Close(); err == nil {
		err = cerr
	}
	if err != nil {
		return err
	}
	return os.Rename(tmp.Name(), path)
}

var zoneName = regexp.MustCompile(`^[A-Za-z0-9_+-]+(/[A-Za-z0-9_+-]+)*$`)

// tzdirs are where the guest's tz database may be, $TZDIR first.
func tzdirs() []string {
	return slices.DeleteFunc([]string{os.Getenv("TZDIR"), "/etc/zoneinfo", "/usr/share/zoneinfo"}, func(d string) bool { return d == "" })
}

// validZone checks that id names a zone file under one of dirs.
func validZone(id string, dirs []string) error {
	if !zoneName.MatchString(id) {
		return protocol.Errorf(protocol.CodeInvalid, "%q is not a tz database id", id)
	}
	for _, d := range dirs {
		if fi, err := os.Stat(filepath.Join(d, id)); err == nil && fi.Mode().IsRegular() {
			return nil
		}
	}
	return protocol.Errorf(protocol.CodeNotFound, "no zone %q in %v", id, dirs)
}

// setTimeZone sets the system timezone through timedated, as timedatectl does.
func setTimeZone(id string) error {
	if err := validZone(id, tzdirs()); err != nil {
		return err
	}
	conn, err := dbus.ConnectSystemBus()
	if err != nil {
		return err
	}
	defer conn.Close()
	return conn.Object("org.freedesktop.timedate1", "/org/freedesktop/timedate1").
		Call("org.freedesktop.timedate1.SetTimezone", 0, id, false).Err
}
