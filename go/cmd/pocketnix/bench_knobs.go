package main

import (
	"context"
	"errors"
	"fmt"
	"os"
	"slices"
	"strings"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/adb"
	ctl "github.com/nickolaj-jepsen/pocketnix/go/internal/control"
)

// knobArgs is --knob's values, in order.
type knobArgs []knobArg

type knobArg struct{ id, value string }

// add takes one `<id>=<value>`.
func (a *knobArgs) add(s string) error {
	id, value, ok := strings.Cut(s, "=")
	if !ok || id == "" {
		return errors.New("want <id>=<value>")
	}
	if slices.ContainsFunc(*a, func(k knobArg) bool { return k.id == id }) {
		return fmt.Errorf("%s given twice", id)
	}
	*a = append(*a, knobArg{id, value})
	return nil
}

// benchKnobs is what a run changed, so that restore can put it back: a
// benchmark that left a knob changed would quietly alter the owner's phone.
type benchKnobs struct {
	ctl     control
	o       benchOpts
	changes []knobChange
	wasUp   bool
	// started is set once the run may have changed something.
	started bool
	// values holds every knob asked for, changed or not, for the run's JSON.
	values map[string]string
}

// guiUp matches a dump's GUI connection, what startPhone needs.
const guiUp = ctl.GUIUp

// startBenchKnobs refuses a bad --knob before anything changes, then applies
// them and boots the VM if it was down, since a run needs it. Call restore
// whatever the error: what failed may have happened after a change.
func startBenchKnobs(o benchOpts) (*benchKnobs, error) {
	dev := adb.Device{Serial: o.serial}
	k := &benchKnobs{ctl: control{provider{dev: dev, authority: o.pkg + ".control"}}, o: o, values: map[string]string{}}
	list, err := k.ctl.knobs()
	if err != nil {
		return k, fmt.Errorf("--knob: %w", err)
	}
	for _, a := range o.knobs {
		info, err := findKnob(list, a.id)
		if err != nil {
			return k, fmt.Errorf("--knob: %w", err)
		}
		to, err := info.parse(a.value)
		if err != nil {
			return k, fmt.Errorf("--knob: %w", err)
		}
		k.values[a.id] = to
		if to != info.Value {
			k.changes = append(k.changes, knobChange{info, to})
		}
	}
	// A run on a locked phone is refused anyway; don't restart the VM for one.
	if locked, err := (&phone{dev: dev}).locked(); err != nil {
		return k, err
	} else if locked {
		return k, errPhoneLocked
	}
	if k.wasUp, err = k.ctl.vmIsUp(); err != nil {
		return k, err
	}
	for _, ch := range k.changes {
		fmt.Fprintf(os.Stderr, "bench: %s %s -> %s for this run; if it's cut short: %s\n", ch.knob.ID, ch.knob.Value, ch.to, k.undoCommand(ch))
	}
	k.started = true
	if err := k.ctl.changeKnobs(o.ctx, k.changes, k.wasUp, true); err != nil {
		return k, err
	}
	if !o.needsClient() {
		return k, nil
	}
	// A video guest is ready only once its Desktop is open, whether or not the VM restarted.
	if k.values[backendKnob] == backendVideo {
		return k, k.ctl.openDesktop(o.ctx, knobTimes.boot)
	}
	if k.wasUp && !slices.ContainsFunc(k.changes, knobChange.beforeBoot) {
		return k, nil
	}
	// A VM that just booted connects its GUI a moment after the agent; startPhone says if it never does.
	if _, err := k.ctl.until(o.ctx, -1, 1, knobTimes.boot, func(dump string) bool { return strings.Contains(dump, guiUp) }); err != nil && !errors.Is(err, errNotYet) {
		return k, err
	}
	return k, nil
}

// undoCommand is the command that puts ch's knob back by hand.
func (k *benchKnobs) undoCommand(ch knobChange) string {
	cmd := []string{"pocketnix control"}
	if k.o.serial != "" {
		cmd = append(cmd, "--serial", k.o.serial)
	}
	if k.o.pkg != debugPackage {
		cmd = append(cmd, "--package", k.o.pkg)
	}
	return strings.Join(append(cmd, "knob", ch.knob.ID, adb.ShellQuote(ch.knob.Value)), " ")
}

// restore puts back what the phone holds now that differs from what the run
// found, and the VM's state, restarting it only if a value needs that. It
// runs after an interrupt too, so it takes no context.
func (k *benchKnobs) restore() error {
	if !k.started {
		return nil
	}
	err := func() error {
		list, err := k.ctl.knobs()
		if err != nil {
			return err
		}
		var back []knobChange
		for _, ch := range k.changes {
			now, err := findKnob(list, ch.knob.ID)
			if err != nil {
				return err
			}
			if now.Value != ch.knob.Value {
				back = append(back, knobChange{now, ch.knob.Value})
			}
		}
		up, err := k.ctl.vmIsUp()
		if err != nil {
			return err
		}
		if len(back) == 0 && up == k.wasUp {
			return nil
		}
		if err := k.ctl.changeKnobs(context.Background(), back, up, k.wasUp); err != nil {
			return err
		}
		if len(back) > 0 {
			fmt.Fprintf(os.Stderr, "bench: restored %s\n", knobNames(back))
		}
		return nil
	}()
	if err != nil {
		err = fmt.Errorf("the phone wasn't left as found: %w", err)
		for _, ch := range k.changes {
			err = fmt.Errorf("%w; to put %s back: %s", err, ch.knob.ID, k.undoCommand(ch))
		}
		return err
	}
	return nil
}
