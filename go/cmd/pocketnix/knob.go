package main

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net/url"
	"os"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/adb"
)

// knobInfo is one knob as the app's `knobs` method lists it; its field names
// and the spellings of Type, Scope and Visibility mirror the app's knobsJson.
// Values are their text, so the CLI handles every type alike.
type knobInfo struct {
	ID         string `json:"id"`
	Type       string `json:"type"`
	Scope      string `json:"scope"`
	Visibility string `json:"visibility"`
	PerGuest   bool   `json:"perGuest"`
	Default    string `json:"default"`
	Value      string `json:"value"`
	// Min and Max come together, from the knob's range.
	Min    *int     `json:"min"`
	Max    *int     `json:"max"`
	Values []string `json:"values"`
}

// knobBeforeBoot is the scope of a knob that takes effect at the VM's next start.
const knobBeforeBoot = "beforeBoot"

var (
	// errUnknownKnob is a knob id the app doesn't list: none of that name, or hidden in this build.
	errUnknownKnob = errors.New("no such knob")
	// errKnobValue is a value the knob doesn't take.
	errKnobValue = errors.New("invalid knob value")
)

// knobTimes bound the waits around a restart.
var knobTimes = struct{ stop, boot time.Duration }{stop: stopDeadline, boot: 3 * time.Minute}

// knobs lists the knobs this build shows.
func (c control) knobs() ([]knobInfo, error) {
	res, err := c.call("knobs", "")
	if err != nil {
		return nil, err
	}
	text, err := url.QueryUnescape(res["knobs"])
	if err != nil {
		return nil, fmt.Errorf("knobs: %w", err)
	}
	var list []knobInfo
	if err := json.Unmarshal([]byte(text), &list); err != nil {
		return nil, fmt.Errorf("knobs: %w", err)
	}
	return list, nil
}

// findKnob is id's entry in list, or an error wrapping errUnknownKnob.
func findKnob(list []knobInfo, id string) (knobInfo, error) {
	i := slices.IndexFunc(list, func(k knobInfo) bool { return k.ID == id })
	if i < 0 {
		ids := make([]string, len(list))
		for j, k := range list {
			ids[j] = k.ID
		}
		return knobInfo{}, fmt.Errorf("%w %q; this build has: %s", errUnknownKnob, id, strings.Join(ids, ", "))
	}
	return list[i], nil
}

// parse is value in the form the app reports it, or an error wrapping
// errKnobValue. The app checks again: this only refuses before anything changes.
func (k knobInfo) parse(value string) (string, error) {
	bad := func(want string) (string, error) {
		return "", fmt.Errorf("%w: %s takes %s, not %q", errKnobValue, k.ID, want, value)
	}
	switch k.Type {
	case "bool":
		if value != "true" && value != "false" {
			return bad("true or false")
		}
	case "int":
		n, err := strconv.Atoi(value)
		if err != nil {
			return bad("a number")
		}
		if k.Min != nil && k.Max != nil && (n < *k.Min || n > *k.Max) {
			return bad(fmt.Sprintf("%d..%d", *k.Min, *k.Max))
		}
		return strconv.Itoa(n), nil
	case "enum":
		if !slices.Contains(k.Values, value) {
			return bad(strings.Join(k.Values, ", "))
		}
	}
	return value, nil
}

// knobChange is a new value for a knob, whose Value is still the old one.
type knobChange struct {
	knob knobInfo
	to   string
}

func (ch knobChange) beforeBoot() bool { return ch.knob.Scope == knobBeforeBoot }

func knobNames(changes []knobChange) string {
	names := make([]string, len(changes))
	for i, ch := range changes {
		names[i] = ch.knob.ID
	}
	return strings.Join(names, ", ")
}

// setKnob stores one value through the provider, which leaves the VM alone.
func (c control) setKnob(id, value string) error {
	var extras []string
	// No extra is an empty value: `content` can't send one.
	if value != "" {
		extras = append(extras, "value:s:"+escapeExtra(value))
	}
	res, err := c.call("knob", id, extras...)
	if err != nil {
		return err
	}
	if got, err := url.QueryUnescape(res["value"]); err != nil || got != value {
		return fmt.Errorf("%s reads back as %q after setting %q", id, res["value"], value)
	}
	return nil
}

// vmStateField matches the dump's state (Vm.debugDump; the names are VmState's).
var vmStateField = regexp.MustCompile(`^state=(\w+)`)

// vmUp reports whether a dump shows the VM up or on its way up.
func vmUp(dump string) bool {
	m := vmStateField.FindStringSubmatch(dump)
	return m != nil && (m[1] == "Running" || m[1] == "Starting")
}

// firstLine is a dump's first line, the VM's state.
func firstLine(dump string) string {
	line, _, _ := strings.Cut(dump, "\n")
	return line
}

// vmIsUp reads whether the VM is up.
func (c control) vmIsUp() (bool, error) {
	dump, err := c.dump(-1, 1)
	if err != nil {
		return false, err
	}
	return vmUp(dump), nil
}

// vmAction sends the VM's ControlActivity action, with no knob extras.
func (c control) vmAction(action string, args ...string) error {
	pkg := strings.TrimSuffix(c.authority, ".control")
	out, err := c.dev.Shell(strings.Join(append([]string{"am start -n", adb.ShellQuote(pkg + "/" + activityClass), "-a", action}, args...), " "))
	if err != nil {
		return err
	}
	// am reports a missing activity or package on stdout, exiting 0.
	if strings.Contains(out, "Error") {
		return errors.New(strings.TrimSpace(out))
	}
	return nil
}

// stopVM stops the VM and waits until it's down: the action returns before that.
func (c control) stopVM(ctx context.Context) error {
	fmt.Fprintln(os.Stderr, "knob: stopping the VM")
	if err := c.vmAction(actionStop); err != nil {
		return err
	}
	_, err := c.until(ctx, -1, 1, knobTimes.stop, func(dump string) bool { return !vmUp(dump) })
	return err
}

// vmPhaseRunning matches a dump whose agent is up (Vm.debugDump's phase).
var vmPhaseRunning = regexp.MustCompile(`^state=\S+ phase=Running`)

// startVM starts the VM and waits for its agent. The start stays out of the
// way of what the phone shows, and carries no knob extras.
func (c control) startVM(ctx context.Context) error {
	fmt.Fprintln(os.Stderr, "knob: starting the VM")
	before, err := c.dump(-1, 1)
	if err != nil {
		return err
	}
	// The extra mirrors ControlActivity.EXTRA_OPEN.
	if err := c.vmAction(actionStart, "--ez open false"); err != nil {
		return err
	}
	// A Failed state from before this start says nothing about it.
	failed := func(dump string) bool {
		return strings.HasPrefix(dump, "state=Failed") && firstLine(dump) != firstLine(before)
	}
	dump, err := c.until(ctx, -1, 1, knobTimes.boot, func(dump string) bool { return vmPhaseRunning.MatchString(dump) || failed(dump) })
	if err != nil {
		return fmt.Errorf("%w; it shows %s", err, firstLine(dump))
	}
	if failed(dump) {
		return errors.New(firstLine(dump))
	}
	return nil
}

// changeKnobs stores changes and leaves the VM up if wantUp, down otherwise;
// up is whether it is up now. A running VM restarts only for a before-boot
// change, and only stops or starts when the outcome needs it: stop, set and
// start, in that order, so a boot never sees an old value.
//
// The error says what it left behind. A failed stop sets nothing. A value the
// app refuses puts back the ones already set, and restarts the VM it stopped.
// A failed start keeps the values, with the VM down.
func (c control) changeKnobs(ctx context.Context, changes []knobChange, up, wantUp bool) error {
	stop := up && (!wantUp || slices.ContainsFunc(changes, knobChange.beforeBoot))
	if stop {
		if err := c.stopVM(ctx); err != nil {
			return fmt.Errorf("the VM didn't stop, so %s stay as they were; it may yet go down: %w", knobNames(changes), err)
		}
	}
	for i, ch := range changes {
		if err := c.setKnob(ch.knob.ID, ch.to); err != nil {
			err = fmt.Errorf("setting %s: %w", ch.knob.ID, err)
			for _, done := range changes[:i] {
				err = errors.Join(err, c.setKnob(done.knob.ID, done.knob.Value))
			}
			if stop && wantUp {
				if serr := c.startVM(ctx); serr != nil {
					return errors.Join(err, fmt.Errorf("and the VM it stopped didn't start again: %w", serr))
				}
			}
			return err
		}
	}
	if wantUp && (stop || !up) {
		if err := c.startVM(ctx); err != nil {
			return fmt.Errorf("%s changed, but the VM is down: it didn't start (pocketnix control logcat may say why): %w", knobNames(changes), err)
		}
	}
	return nil
}

// runControlKnob is `control knob`: no argument lists the knobs, an id prints
// its value, and an id and value set it, leaving a stopped VM stopped.
func (c control) runControlKnob(args []string) error {
	list, err := c.knobs()
	if err != nil {
		return err
	}
	if len(args) == 0 {
		for _, k := range list {
			fmt.Printf("%s=%s\t%s %s %s\n", k.ID, k.Value, k.Type, k.Scope, k.Visibility)
		}
		return nil
	}
	k, err := findKnob(list, args[0])
	if err != nil {
		return err
	}
	if len(args) == 1 {
		fmt.Println(k.Value)
		return nil
	}
	to, err := k.parse(args[1])
	if err != nil {
		return err
	}
	if to == k.Value {
		fmt.Fprintf(os.Stderr, "knob: %s is already %s\n", k.ID, to)
		fmt.Println(to)
		return nil
	}
	up, err := c.vmIsUp()
	if err != nil {
		return err
	}
	if err := c.changeKnobs(context.Background(), []knobChange{{k, to}}, up, up); err != nil {
		return err
	}
	fmt.Println(to)
	return nil
}
