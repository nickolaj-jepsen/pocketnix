package main

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"net/url"
	"os"
	"os/signal"
	"reflect"
	"regexp"
	"slices"
	"sort"
	"strconv"
	"strings"
	"syscall"
	"time"
	"unicode"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/adb"
)

var doctorUsage = `usage: pocketnix doctor [--serial <s>] [--debug | --package <id>] [--json] [--smoke] [--steps <name>,<name>] [--gpu-apps <id>,<id>] [--record <dir>]

Probes a phone for what pocketnix needs (AVF, its kernel, u-boot, the app,
Android's memory limit) and prints a verdict: ok, warn or fail. Without --smoke it exits 1 only on
fail. The verdict is for AVF; it doesn't say whether the guest can boot under QEMU.

flags:
  --json             print the report as JSON, for a device report
  --debug            look at the debug build (dev.nickolaj.pocketnix.debug)
  --package <id>     look at the app with this package id instead, in every command
                     (a scratch build beside the owner's; --debug can't disagree)
  --smoke            also run the end-to-end checks against the app's running VM
                     (the debug build, unless --package names another; never the
                     release build, dev.nickolaj.pocketnix; the phone unlocked, pocketnix in
                     front). They open tabs, a forward, a notification, an
                     inhibitor and apps, end them all, and reboot the guest last.
                     A failing check also exits 1, and so does a run where none
                     could start (the app missing or silent, its VM not running);
                     a single check that doesn't apply is reported and exits 0
  --steps <names>    with --smoke, run only these steps, in smoke's own order, and
                     report the rest as not selected. The steps are
                     ` + strings.Join(smokeSteps, ", ") + `.
                     cleanup always runs, and reboot only when named, so the guest
                     stays up otherwise. gpu and pages share one launch, which either runs
  --gpu-apps <ids>   two app ids from pocketnix control dump's apps=, for the GPU step
  --record <dir>     record the run into a new bundle under dir: the screen (with
                     scrcpy, if it's on PATH), logcat, every command and the report.
                     It can hold personal data: review it before sharing it
  --serial <serial>  adb device to use (default: adb's only device)
`

const (
	// ubootPath mirrors AvfEngine.UBOOT: the bootloader the app boots the image with.
	ubootPath = "/apex/com.android.virt/etc/u-boot.bin"
	vmTool    = "/apex/com.android.virt/bin/vm"
	// avfFeature is the system feature an AVF device declares.
	avfFeature = "android.software.virtualization_framework"
	// avfFeatureCommand prints true or false, exiting 0 or 1.
	avfFeatureCommand = "pm has-feature " + avfFeature
	// grapheneOSPackage is GrapheneOS's App Store, present on every GrapheneOS install.
	grapheneOSPackage = "app.grapheneos.apps"
	// testedKernel is the kernel branch pocketnix has booted on.
	testedKernel = "6.1"
)

type doctorOpts struct {
	serial, record, pkgID string
	debug, json, smoke    bool
	gpuApps               []string
	// steps are the smoke steps --steps named; nil without the flag, never empty with it.
	steps []string
}

func parseDoctor(args []string) (*doctorOpts, error) {
	o := &doctorOpts{}
	fs := flag.NewFlagSet("doctor", flag.ContinueOnError)
	fs.Usage = func() { fmt.Fprint(os.Stderr, doctorUsage) }
	fs.StringVar(&o.serial, "serial", "", "")
	fs.BoolVar(&o.debug, "debug", false, "")
	fs.StringVar(&o.pkgID, "package", "", "")
	fs.BoolVar(&o.json, "json", false, "")
	fs.BoolVar(&o.smoke, "smoke", false, "")
	fs.StringVar(&o.record, "record", "", "")
	fs.Func("gpu-apps", "", func(v string) error {
		for _, id := range strings.Split(v, ",") {
			if id = strings.TrimSpace(id); id != "" {
				o.gpuApps = append(o.gpuApps, id)
			}
		}
		return nil
	})
	fs.Func("steps", "", func(v string) error {
		names, err := parseSmokeSteps(v)
		o.steps = append(o.steps, names...)
		return err
	})
	if err := fs.Parse(args); err != nil {
		// flag has printed the error, or the usage for -h.
		return nil, errUsage
	}
	if fs.NArg() > 0 {
		fs.Usage()
		return nil, errUsage
	}
	if o.steps != nil && !o.smoke {
		fmt.Fprintln(os.Stderr, "doctor: --steps needs --smoke")
		fs.Usage()
		return nil, errUsage
	}
	if o.smoke && o.pkgID == "" {
		o.debug = true
	}
	if _, err := targetPackage(o.debug, o.pkgID); err != nil {
		return nil, fmt.Errorf("doctor: %w", err)
	}
	if o.smoke && o.pkg() == releasePackage {
		return nil, fmt.Errorf("doctor: --smoke would reboot the guest of %s, the release build: use --debug or another --package", releasePackage)
	}
	return o, nil
}

// parseSmokeSteps reads --steps' comma-separated names. It refuses a name that
// isn't in smokeSteps, and a value naming none, as a run without a filter reboots the guest.
func parseSmokeSteps(v string) ([]string, error) {
	var names []string
	for _, name := range strings.Split(v, ",") {
		if name = strings.TrimSpace(name); name == "" {
			continue
		}
		if !slices.Contains(smokeSteps, name) {
			return nil, fmt.Errorf("unknown step %q: the steps are %s", name, strings.Join(smokeSteps, ", "))
		}
		names = append(names, name)
	}
	if names == nil {
		return nil, errors.New("it names no step")
	}
	return names, nil
}

func (o *doctorOpts) pkg() string {
	pkg, _ := targetPackage(o.debug, o.pkgID)
	return pkg
}

// runDoctor prints the report, and returns exitStatus(1) on a fail verdict, a
// failed smoke step or a smoke run that couldn't start, so that main adds
// nothing to it.
func runDoctor(args []string) error {
	o, err := parseDoctor(args)
	if err != nil {
		return err
	}
	dev := adb.Device{Serial: o.serial, QuietErrors: true}
	var rec *recording
	if o.record != "" {
		if rec, err = startRecording(o.record, dev, o.smoke); err != nil {
			return err
		}
		dev = rec.dev
		defer func() {
			rec.stop()
			fmt.Fprintln(os.Stderr, "doctor: recorded in", rec.dir)
		}()
	} else if err := usableDevice(dev); err != nil {
		return err
	}
	secrets := []string{o.serial, os.Getenv("ANDROID_SERIAL")}
	if out, err := dev.Run("get-serialno"); err == nil {
		secrets = append(secrets, strings.TrimSpace(out))
	}
	if rec != nil {
		secrets = append(secrets, rec.secrets...)
	}
	r := probe(dev, o.pkg())
	smokeRan := true
	if o.smoke {
		if rec != nil {
			r.Smoke, smokeRan = runSmoke(rec.ctx, dev, o.pkg(), o.gpuApps, o.steps, rec.smokeProgress())
		} else {
			ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM, syscall.SIGHUP)
			// After the first interrupt smoke cleans up; a second one kills it as usual.
			context.AfterFunc(ctx, stop)
			r.Smoke, smokeRan = runSmoke(ctx, dev, o.pkg(), o.gpuApps, o.steps, os.Stderr)
			stop()
		}
	}
	// adb's errors, which the report quotes, name the device.
	redactStrings(reflect.ValueOf(&r), newRedactor(secrets))
	if rec != nil {
		rec.writeReport(r)
	}
	if o.json {
		b, err := json.MarshalIndent(r, "", "  ")
		if err != nil {
			return err
		}
		fmt.Printf("%s\n", b)
	} else {
		printDoctor(os.Stdout, r)
	}
	if r.Verdict.Level == levelFail || !smokeRan {
		return exitStatus(1)
	}
	for _, st := range r.Smoke {
		if st.OK != nil && !*st.OK {
			return exitStatus(1)
		}
	}
	return nil
}

// probe reads every fact doctor reports from dev's shell, the app's about
// pkg, and judges them. It reads named props only.
func probe(dev adb.Device, pkg string) doctorReport {
	r := doctorReport{
		Schema: doctorSchema,
		Device: probeDevice(dev),
		AVF:    probeAVF(dev),
		App:    probeApp(dev, pkg),
		Memory: probeMemory(dev, pkg),
	}
	r.Verdict = shellVerdict(r.Device, r.AVF)
	appVerdict(&r.Verdict, r.App)
	memoryVerdict(&r.Verdict, r.Memory, r.App)
	return r
}

// shellOK is a command's trimmed output, nil unless it exited 0 printing some.
func shellOK(dev adb.Device, cmdline string) *string {
	out, status, err := dev.ShellStatus(cmdline)
	if out = strings.TrimSpace(out); err != nil || status != 0 || out == "" {
		return nil
	}
	return &out
}

// getprop is a system property, nil when it reads empty: getprop can't tell
// an unset prop from one it may not read.
func getprop(dev adb.Device, name string) *string { return shellOK(dev, "getprop "+name) }

// propBool reads a boolean as Android's GetBoolProperty does; nil for
// anything else.
func propBool(v *string) *bool {
	if v == nil {
		return nil
	}
	var b bool
	switch *v {
	case "1", "true", "y", "yes", "on":
		b = true
	case "0", "false", "n", "no", "off":
		b = false
	default:
		return nil
	}
	return &b
}

func probeDevice(dev adb.Device) doctorDevice {
	d := doctorDevice{
		Fingerprint:  getprop(dev, "ro.build.fingerprint"),
		Model:        getprop(dev, "ro.product.model"),
		Manufacturer: getprop(dev, "ro.product.manufacturer"),
		SDK:          getprop(dev, "ro.build.version.sdk"),
		Release:      getprop(dev, "ro.build.version.release"),
		Kernel:       shellOK(dev, "uname -r"),
		OS:           osUnknown,
	}
	var soc []string
	for _, p := range []string{"ro.soc.manufacturer", "ro.soc.model"} {
		if v := getprop(dev, p); v != nil {
			soc = append(soc, *v)
		}
	}
	if len(soc) > 0 {
		s := strings.Join(soc, " ")
		d.SoC = &s
	}
	// pm path exits 1, printing nothing, for a package that isn't installed.
	switch out, status, err := dev.ShellStatus("pm path " + grapheneOSPackage); {
	case err != nil:
	case status == 0:
		d.OS = osGrapheneOS
	case status == 1 && strings.TrimSpace(out) == "":
		d.OS = osStock
	}
	return d
}

var apexVersion = regexp.MustCompile(`(?m)^package:com\.(?:google\.)?android\.virt versionCode:(\d+)\s*$`)

func probeAVF(dev adb.Device) doctorAVF {
	a := doctorAVF{
		VMSupported:          propBool(getprop(dev, "ro.boot.hypervisor.vm.supported")),
		ProtectedVMSupported: propBool(getprop(dev, "ro.boot.hypervisor.protected_vm.supported")),
		HypervisorVersion:    getprop(dev, "ro.boot.hypervisor.version"),
		VMInfo:               []string{},
	}
	if out, status, err := dev.ShellStatus(avfFeatureCommand); err == nil && (status == 0 || status == 1) {
		a.Feature = propBool(ptr(strings.TrimSpace(out)))
	}
	if out := shellOK(dev, "pm list packages --apex-only --show-versioncode"); out != nil {
		if m := apexVersion.FindStringSubmatch(*out); m != nil {
			a.ApexVersion = &m[1]
		}
	}
	_, status, err := dev.ShellStatus("ls " + ubootPath)
	a.UBoot = err == nil && status == 0
	// vm info exits non-zero after its sysprop lines when it can't reach
	// virtmgr; those lines still count. 126 and 127 are the shell's own.
	if out, status, err := dev.ShellStatus(vmTool + " info"); err == nil && status != 126 && status != 127 {
		for _, line := range strings.Split(out, "\n") {
			if line = strings.TrimSpace(line); line != "" {
				a.VMInfo = append(a.VMInfo, line)
			}
		}
	}
	return a
}

var versionName = regexp.MustCompile(`(?m)^\s*versionName=(\S+)`)

func probeApp(dev adb.Device, pkg string) doctorApp {
	a := doctorApp{Package: pkg}
	if _, status, err := dev.ShellStatus("pm path " + pkg); err != nil || status != 0 {
		a.CapsError = "the app isn't installed"
		return a
	}
	a.Installed = true
	if out := shellOK(dev, "dumpsys package "+pkg); out != nil {
		if m := versionName.FindStringSubmatch(*out); m != nil {
			a.VersionName = &m[1]
		}
	}
	caps, err := provider{dev: dev, authority: pkg + ".provision"}.call("caps", "")
	if err != nil {
		a.CapsError = strings.Join(strings.Fields(err.Error()), " ")
		return a
	}
	delete(caps, "ok")
	// ProvisionProvider's capsAnswer URL-encodes these.
	for _, k := range []string{"engine", "appVersion"} {
		if v, err := url.QueryUnescape(caps[k]); err == nil && caps[k] != "" {
			caps[k] = v
		}
	}
	a.Caps = caps
	return a
}

// capNonProtectedVM mirrors AvfEngine.CAPABILITY_NON_PROTECTED_VM.
const capNonProtectedVM = 2

// appVerdict adds the app's caps answer to v: it can only warn, as the
// app's view is never definite.
func appVerdict(v *doctorVerdict, a doctorApp) {
	if !a.Installed {
		return
	}
	if a.Caps == nil {
		v.warn("the app answered no caps (a build older than doctor?): %s", a.CapsError)
		return
	}
	switch n, err := strconv.Atoi(a.Caps["capabilities"]); {
	case err != nil:
		v.warn("the app's caps has no capabilities number: %q", a.Caps["capabilities"])
	case n == 0:
		v.warn("the app read capabilities 0: AVF offers no VMs, or the app couldn't ask")
	case n&capNonProtectedVM == 0:
		v.warn("the app read capabilities %d, without non-protected VMs: the guest can't start under AVF", n)
	}
}

func ptr[T any](v T) *T { return &v }

var kernelBranch = regexp.MustCompile(`^(\d+\.\d+)[.-]`)

// shellVerdict judges the shell facts: fail only on a definite "can't run
// the VM", warn on anything uncertain. Each reason starts with its level.
func shellVerdict(d doctorDevice, a doctorAVF) doctorVerdict {
	v := doctorVerdict{Level: levelOK, Reasons: []string{}}
	fail, warn := v.fail, v.warn

	switch {
	case a.Feature == nil:
		warn("couldn't read the %s feature", avfFeature)
	case !*a.Feature:
		fail("the phone lacks the %s feature", avfFeature)
	}

	switch {
	case a.VMSupported == nil:
		warn("ro.boot.hypervisor.vm.supported is empty or unreadable")
	case !*a.VMSupported && a.ProtectedVMSupported != nil && *a.ProtectedVMSupported:
		fail("the hypervisor runs only protected VMs (ro.boot.hypervisor.vm.supported is false), and pocketnix's VM isn't one")
	case !*a.VMSupported:
		warn("ro.boot.hypervisor.vm.supported is false")
	}
	if a.ProtectedVMSupported == nil {
		warn("ro.boot.hypervisor.protected_vm.supported is empty or unreadable")
	}

	reachedVirtmgr := false
	for _, line := range a.VMInfo {
		switch {
		case strings.HasPrefix(line, "VMs are not supported."), strings.HasPrefix(line, "Only protected VMs are supported."):
			fail("vm info: %s", line)
		// vm info prints these only after spawning virtmgr.
		case strings.HasPrefix(line, "Assignable devices:"), strings.HasPrefix(line, "Available OS list:"):
			reachedVirtmgr = true
		}
	}
	switch {
	case len(a.VMInfo) == 0:
		warn("couldn't run %s info", vmTool)
	case !reachedVirtmgr:
		warn("vm info stopped before asking virtmgr: the shell couldn't reach it")
	}

	switch m := kernelBranch.FindStringSubmatch(deref(d.Kernel)); {
	case d.Kernel == nil:
		warn("couldn't read the kernel release")
	case m == nil:
		warn("kernel %s is on an unknown branch; pocketnix is tested on %s", *d.Kernel, testedKernel)
	case m[1] != testedKernel:
		warn("kernel %s is on the %s branch; pocketnix is tested on %s", *d.Kernel, m[1], testedKernel)
	}

	if !a.UBoot {
		warn("no %s: the app has no bootloader for the image", ubootPath)
	}
	return v
}

// fail makes v a fail, for a reason.
func (v *doctorVerdict) fail(format string, args ...any) {
	v.Level = levelFail
	v.Reasons = append(v.Reasons, "fail: "+fmt.Sprintf(format, args...))
}

// warn makes an ok v a warn, for a reason.
func (v *doctorVerdict) warn(format string, args ...any) {
	if v.Level == levelOK {
		v.Level = levelWarn
	}
	v.Reasons = append(v.Reasons, "warn: "+fmt.Sprintf(format, args...))
}

func deref(s *string) string {
	if s == nil {
		return ""
	}
	return *s
}

// plainText is s without control characters, but for newlines and tabs: a
// device or guest picks its strings, and a terminal acts on an escape sequence.
func plainText(s string) string {
	return strings.Map(func(r rune) rune {
		if unicode.IsControl(r) && r != '\n' && r != '\t' {
			return -1
		}
		return r
	}, s)
}

// plainWriter writes through plainText.
type plainWriter struct{ w io.Writer }

func (p plainWriter) Write(b []byte) (int, error) {
	if _, err := io.WriteString(p.w, plainText(string(b))); err != nil {
		return 0, err
	}
	return len(b), nil
}

// printDoctor writes r for a person; an unreadable fact prints as "?".
func printDoctor(w io.Writer, r doctorReport) {
	w = plainWriter{w}
	str := func(s *string) string {
		if s == nil {
			return "?"
		}
		return *s
	}
	yes := func(b *bool) string {
		switch {
		case b == nil:
			return "?"
		case *b:
			return "yes"
		}
		return "no"
	}
	d, a := r.Device, r.AVF
	fmt.Fprintf(w, "device       %s %s (%s), Android %s (SDK %s), %s\n", str(d.Manufacturer), str(d.Model), str(d.SoC), str(d.Release), str(d.SDK), d.OS)
	fmt.Fprintf(w, "fingerprint  %s\n", str(d.Fingerprint))
	fmt.Fprintf(w, "kernel       %s\n", str(d.Kernel))
	fmt.Fprintf(w, "avf          feature %s, VMs %s, protected VMs %s, hypervisor %s, virt APEX %s, u-boot %s\n",
		yes(a.Feature), yes(a.VMSupported), yes(a.ProtectedVMSupported), str(a.HypervisorVersion), str(a.ApexVersion), yes(&a.UBoot))
	for i, line := range a.VMInfo {
		label := ""
		if i == 0 {
			label = "vm info"
		}
		fmt.Fprintf(w, "%-12s %s\n", label, line)
	}
	app := "not installed"
	if r.App.Installed {
		app = "installed, version " + str(r.App.VersionName)
	}
	fmt.Fprintf(w, "app          %s: %s\n", r.App.Package, app)
	if r.App.Installed {
		caps := r.App.CapsError
		if r.App.Caps != nil {
			var pairs []string
			for k, v := range r.App.Caps {
				pairs = append(pairs, k+"="+v)
			}
			sort.Strings(pairs)
			caps = strings.Join(pairs, " ")
		}
		fmt.Fprintf(w, "caps         %s\n", caps)
	}
	printMemory(w, r.Memory)
	fmt.Fprintf(w, "verdict      %s\n", r.Verdict.Level)
	for _, reason := range r.Verdict.Reasons {
		fmt.Fprintf(w, "  %s\n", reason)
	}
	printSmoke(w, r.Smoke)
}

// printSmoke writes smoke's results for a person, nothing when none ran.
func printSmoke(w io.Writer, steps []smokeStep) {
	w = plainWriter{w}
	if steps != nil {
		fmt.Fprintf(w, "smoke\n")
	}
	for _, st := range steps {
		result := "skip"
		switch {
		case st.OK == nil:
		case *st.OK:
			result = "ok"
		default:
			result = "FAIL"
		}
		fmt.Fprintf(w, "  %-13s %-5s %s\n", st.Name, result, st.Detail)
	}
}

// smokeWaits bounds smoke's waits.
type smokeWaits struct {
	// cmd is a short guest command's output, and a tab's agent.
	cmd time.Duration
	// pty is the big output's end marker: a Pixel 8 Pro's debug build, in front,
	// takes 210 s; ptyPoll is how often the step looks for it, since a dump runs
	// on the main thread that drains the output.
	pty, ptyPoll time.Duration
	// offer is the agent offering the listener.
	offer time.Duration
	// notify and wake are Android showing the guest's notification and wake lock.
	notify, wake time.Duration
	// window, frames and gone are a launched app's window opening, drawing and going.
	window, frames, gone time.Duration
	// exit is a tab's shell ending after exit.
	exit time.Duration
	// forward is an allowed forward ending once its listener is gone:
	// ForwardOffers.GRACE_MS, and some.
	forward time.Duration
	// reboot is the VM going down after systemctl reboot, and boot its agent answering again.
	reboot, boot time.Duration
}

// smokeTimes are smoke's waits; tests shorten them.
var smokeTimes = smokeWaits{
	cmd: 60 * time.Second, pty: 6 * time.Minute, ptyPoll: 20 * time.Second, offer: 20 * time.Second,
	notify: 20 * time.Second, wake: 20 * time.Second,
	window: 60 * time.Second, frames: 20 * time.Second, gone: 20 * time.Second,
	exit: 5 * time.Second, forward: 45 * time.Second,
	reboot: 2 * time.Minute, boot: 5 * time.Minute,
}

const (
	// smokePTYBytes is how much base64 the PTY step prints.
	smokePTYBytes = 64 << 20
	// smokePTYHead is how much random data makes that: base64 makes 4 bytes of 3.
	smokePTYHead = smokePTYBytes / 4 * 3
	// smokeForwardPort is the guest port the forward step listens on: unprivileged, and rarely taken.
	smokeForwardPort = 47613
	// smokeListenSecs caps the forward step's listener, in case nothing connects.
	smokeListenSecs = 120
	// smokeTailBytes is how much of a tab's last lines a PTY failure quotes.
	smokeTailBytes = 200
	// smokePTYFile is where the PTY step's guest command keeps its times, apart
	// from the transcript it's measuring.
	smokePTYFile = "/tmp/pocketnix-smoke-pty"
	// smokeToken is what the listener answers.
	smokeToken = "pocketnix-smoke-forward"
	// wakeLockTag mirrors VmService's wake lock tag.
	wakeLockTag = "pocketnix:guest"
	// wakeLockCommand's grep exits 1 when no line matches.
	wakeLockCommand = "dumpsys power | grep -F " + wakeLockTag
	// guestNotificationTag mirrors GuestNotifications.tag: a remote's adds ":<id>".
	guestNotificationTag = "guest"
	// gpuFailure is crosvm's line when a GPU context after the first can't map its blob (engine-avf/AGENTS.md).
	gpuFailure = "ResourceUnmapBlob: ErrUnspec"
)

// smokePrelude lets a tab's commands reach the user's systemd and session
// bus, which a tab without a login session may have no address for.
const smokePrelude = `export XDG_RUNTIME_DIR=${XDG_RUNTIME_DIR:-/run/user/$(id -u)}; export DBUS_SESSION_BUS_ADDRESS=${DBUS_SESSION_BUS_ADDRESS:-unix:path=$XDG_RUNTIME_DIR/bus}; `

// The guest scripts, run by sh with "@" replaced by a marker. Each prints
// "@-<key>=<value>" lines for smoke to read, the last one "@-exit=<status>".
const (
	// $1 is the port, $2 the answer and $3 the listener's lifetime in seconds; it serves one connection.
	listenScript = `if command -v socat >/dev/null; then echo @-tool=socat; echo "$2" | timeout $3 socat - TCP-LISTEN:$1,reuseaddr; ` +
		`elif command -v python3 >/dev/null; then echo @-tool=python3; timeout $3 python3 -c "import socket,sys; s=socket.create_server((str(),int(sys.argv[1]))); c=s.accept()[0]; c.sendall(sys.argv[2].encode()); c.close()" "$1" "$2"; ` +
		`elif command -v nc >/dev/null; then echo @-tool=nc; echo "$2" | timeout $3 nc -l "$1"; ` +
		`else echo @-tool=none; fi; echo @-exit=$?`
	// $1 is the title and $2 the body; -p prints the id, which libnotify before 0.7.9 lacks.
	notifyScript = `command -v notify-send >/dev/null || { echo @-tool=none; echo @-exit=0; exit; }; ` +
		`id=$(notify-send -p "$1" "$2" 2>/dev/null || notify-send "$1" "$2"); s=$?; echo @-id=$id; echo @-exit=$s`
	// $1 is the notification's id.
	unnotifyScript = `busctl --user call org.freedesktop.Notifications /org/freedesktop/Notifications org.freedesktop.Notifications CloseNotification u "$1"; echo @-exit=$?`
	inhibitScript  = `command -v systemd-inhibit >/dev/null || { echo @-tool=none; echo @-exit=0; exit; }; ` +
		`systemd-inhibit --what=sleep --who=pocketnix-smoke --why=smoke sleep 600 >/dev/null 2>&1 & p=$!; sleep 1; ` +
		`if kill -0 $p 2>/dev/null; then echo @-pid=$p; else echo @-pid=gone; fi; echo @-exit=0`
	// $1 is systemd-inhibit's pid; its sleep goes first, while it's still the parent.
	uninhibitScript = `pkill -P "$1"; kill "$1"; echo @-exit=$?`
	// $1 is the app id. The scope name is the compositor's launch::spawn unit; a
	// case pattern, unlike systemctl's glob, takes systemd-escape's backslashes literally.
	killAppScript = `e=$(systemd-escape -- "$1"); n=0; ` +
		`for u in $(systemctl --user list-units --plain --no-legend --type=scope "app-pocketnix-*" | cut -d" " -f1); do ` +
		`case "$u" in "app-pocketnix-$e-"*) pkill --cgroup "$(systemctl --user show -P ControlGroup "$u")" && n=$((n+1));; esac; done; ` +
		`echo @-killed=$n; echo @-exit=0`
	rebootScript = `systemctl reboot || sudo -n systemctl reboot; echo @-exit=$?`
	// See ptyScript for the file's lines.
	ptyTimeScript  = `set -- $(cat ` + smokePTYFile + ` 2>/dev/null); echo @-start=$1; echo @-end=$3; echo @-now=$(date +%s); echo @-exit=0`
	ptyCleanScript = `rm -f ` + smokePTYFile + `; echo @-exit=$?`
)

// shLine is the command line that runs script with args under sh in a
// tab, whatever the user's shell. fish reads \' and \\ even inside single
// quotes, so neither may hold a quote or a backslash. Its leading space
// keeps it out of fish's history.
func shLine(script string, args ...string) (string, error) {
	line := " sh -c '" + script + "' sh"
	for _, a := range append([]string{script}, args...) {
		if strings.ContainsAny(a, `'\`) {
			return "", fmt.Errorf("%q holds a quote or a backslash, which a tab's shell may read otherwise", a)
		}
	}
	for _, a := range args {
		line += " '" + a + "'"
	}
	return line, nil
}

// smoker is one --smoke run against the debug app's running VM, and what
// it made that its cleanup must end. Its adb calls run one at a time: a
// burst of concurrent adb shells has hung a phone.
type smoker struct {
	ctx     context.Context
	dev     adb.Device
	pkg     string
	ctl     control
	gpuApps []string
	n       int
	// tabs are the tabs smoke opened and hasn't closed; util is the one for
	// short commands, -1 until opened.
	tabs []int
	util int
	// ptyTab is the PTY step's tab, -1 until opened.
	ptyTab int
	// launched are the apps smoke launched and hasn't killed.
	launched []string
	// forwarded is set once smoke tried to allow its forward.
	forwarded bool
	// inhibitor is systemd-inhibit's pid; wakeOurs that the wake lock came from it.
	inhibitor string
	wakeOurs  bool
	// notification is the guest notification's id, when notify-send printed one.
	notification string
}

func stepResult(name string, ok *bool, format string, args ...any) smokeStep {
	return smokeStep{Name: name, OK: ok, Detail: fmt.Sprintf(format, args...)}
}

func stepOK(name, format string, args ...any) smokeStep {
	return stepResult(name, ptr(true), format, args...)
}

func stepFail(name, format string, args ...any) smokeStep {
	return stepResult(name, ptr(false), format, args...)
}

// stepSkip is a step that didn't apply, and why.
func stepSkip(name, format string, args ...any) smokeStep {
	return stepResult(name, nil, format, args...)
}

// smokeSteps are runSmoke's step names, in its order.
var smokeSteps = []string{"forward", "pty", "notification", "inhibitor", "gpu", "pages", "cleanup", "reboot"}

// stepNotSelected is the reason of a step --steps left out.
const stepNotSelected = "not selected by --steps"

// runSmoke runs the end-to-end checks against pkg's running VM, printing
// progress to progress. Only the steps in only run, or all of them when it's
// nil, always in smokeSteps' order; the rest are reported as skipped. Cleanup
// runs whatever only holds, even once ctx is done (an interrupt), and the guest
// reboot comes last. It returns every step, and false when the app or its VM
// wasn't there to run any of them on.
func runSmoke(ctx context.Context, dev adb.Device, pkg string, gpuApps, only []string, progress io.Writer) ([]smokeStep, bool) {
	s := &smoker{ctx: ctx, dev: dev, pkg: pkg, ctl: control{provider{dev: dev, authority: pkg + ".control"}}, gpuApps: gpuApps, util: -1, ptyTab: -1}
	selected := func(name string) bool {
		return only == nil || name == "cleanup" || slices.Contains(only, name)
	}
	skipAll := func(format string, args ...any) ([]smokeStep, bool) {
		var steps []smokeStep
		for _, name := range smokeSteps {
			if selected(name) {
				steps = append(steps, stepSkip(name, format, args...))
			} else {
				steps = append(steps, stepSkip(name, stepNotSelected))
			}
		}
		return steps, false
	}
	dump, err := s.ctl.dump(-1, 1)
	if err != nil {
		return skipAll("the debug app didn't answer: %v", err)
	}
	if vm := parseVM(dump); !vm.running() {
		return skipAll("the debug app's VM isn't running (phase=%s): start it first", vm.phase)
	}
	var steps []smokeStep
	run := func(names []string, f func() []smokeStep) {
		running := slices.DeleteFunc(slices.Clone(names), func(name string) bool { return !selected(name) })
		if len(running) == 0 || s.ctx.Err() != nil {
			for _, name := range names {
				if selected(name) {
					steps = append(steps, stepSkip(name, "interrupted"))
				} else {
					steps = append(steps, stepSkip(name, stepNotSelected))
				}
			}
			return
		}
		fmt.Fprintf(progress, "smoke: %s\n", strings.Join(running, ", "))
		for _, st := range f() {
			if s.ctx.Err() != nil && st.OK != nil && !*st.OK {
				st.Detail = "interrupted: " + st.Detail
			}
			if !selected(st.Name) {
				// It shares a run with a selected step, and may hold why that one has no result.
				st = stepSkip(st.Name, "%s; the run it shares said: %s", stepNotSelected, st.Detail)
			}
			steps = append(steps, st)
		}
	}
	one := func(f func() smokeStep) func() []smokeStep { return func() []smokeStep { return []smokeStep{f()} } }
	run([]string{"forward"}, one(s.forward))
	run([]string{"pty"}, one(s.pty))
	run([]string{"notification"}, one(s.notify))
	run([]string{"inhibitor"}, one(s.inhibit))
	run([]string{"gpu", "pages"}, s.gpu)
	fmt.Fprintf(progress, "smoke: cleanup\n")
	s.uninterrupted(func() { steps = append(steps, s.cleanup()) })
	run([]string{"reboot"}, one(s.reboot))
	return steps, true
}

// uninterrupted runs f with s's waits outlasting an interrupt.
func (s *smoker) uninterrupted(f func()) {
	ctx := s.ctx
	defer func() { s.ctx = ctx }()
	s.ctx = context.Background()
	f()
}

// smokeVM is what a dump says about the VM.
type smokeVM struct {
	phase, gpu    string
	gui, guestRam bool
	apps          []string
	// reboots is the guest reboots the app counted, nil from an app that predates the count.
	reboots *int
}

var (
	dumpPhase  = regexp.MustCompile(`^state=\S+ phase=(\S+)`)
	dumpEngine = regexp.MustCompile(`^engine gpu=(\S+) .*\bguestRam=(\S+)`)
	dumpGUI    = regexp.MustCompile(`^gui connected=true ready=true`)
	dumpApps   = regexp.MustCompile(`^gui apps=\[(.*?)\] recent=`)
	// dumpReboots matches the line Vm.debugDump adds for VmEngine.guestReboots.
	dumpReboots = regexp.MustCompile(`^guest reboots=(\d+)$`)
	// phaseRunning matches the state line once the agent answered (VmPhase.Running).
	phaseRunning = regexp.MustCompile(`^state=\S+ phase=Running\b`)
)

func parseVM(dump string) smokeVM {
	v := smokeVM{phase: "?"}
	if m := ownLine(dump, dumpPhase); m != nil {
		v.phase = m[1]
	}
	if m := ownLine(dump, dumpEngine); m != nil {
		v.gpu, v.guestRam = m[1], m[2] == "true"
	}
	v.gui = ownLine(dump, dumpGUI) != nil
	if m := ownLine(dump, dumpApps); m != nil && m[1] != "" {
		v.apps = strings.Split(m[1], ", ")
	}
	if m := ownLine(dump, dumpReboots); m != nil {
		if n, err := strconv.Atoi(m[1]); err == nil {
			v.reboots = &n
		}
	}
	return v
}

func (v smokeVM) running() bool { return strings.HasPrefix(v.phase, "Running") }

var tabHeader = regexp.MustCompile(`^tab (\d+) .* running=(true|false)$`)

// tabRunning is whether dump lists tab, and whether its session runs.
func tabRunning(dump string, tab int) (listed, running bool) {
	for _, l := range strings.Split(dump, "\n") {
		if m := tabHeader.FindStringSubmatch(l); m != nil && m[1] == strconv.Itoa(tab) {
			return true, m[2] == "true"
		}
	}
	return false, false
}

// pollUntil calls f every controlPoll until it's done or fails; past
// timeout, it returns an error wrapping errNotYet.
func pollUntil(ctx context.Context, timeout time.Duration, f func() (bool, error)) error {
	deadline := time.Now().Add(timeout)
	for {
		done, err := f()
		if err != nil || done {
			return err
		}
		if time.Now().After(deadline) {
			return fmt.Errorf("%w (%s)", errNotYet, timeout)
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(controlPoll):
		}
	}
}

func (s *smoker) marker() string {
	s.n++
	return fmt.Sprintf("smoke-%d", s.n)
}

// open opens a tab and types line into it, once the agent is up.
func (s *smoker) open(line string) (int, error) {
	extras := append([]string{"timeoutMs:l:" + strconv.FormatInt(smokeTimes.cmd.Milliseconds(), 10)}, inputExtras(line, true)...)
	res, err := s.ctl.call("tab", "", extras...)
	if err != nil {
		return -1, err
	}
	id, err := strconv.Atoi(res["tab"])
	if err != nil {
		return -1, fmt.Errorf("tab: the app answered %q", res["tab"])
	}
	s.tabs = append(s.tabs, id)
	return id, nil
}

// start runs script (with p for "@") and args in a new tab.
func (s *smoker) start(p, script string, args ...string) (int, error) {
	line, err := shLine(strings.ReplaceAll(script, "@", p), args...)
	if err != nil {
		return -1, err
	}
	return s.open(line)
}

// markerLine is a line a script printed. A wrapped command line can start a row at
// the same text, but what follows there holds a `$`, a `;`, a `'` or more words,
// which no value does.
var markerLine = regexp.MustCompile(`^(smoke-\d+)-(\w+)=([^\s;'$]*)\s*$`)

// await waits until tab shows p's line for key, and returns every value
// p's lines gave so far.
func (s *smoker) await(tab int, p, key string, timeout time.Duration) (map[string]string, error) {
	vals := map[string]string{}
	_, err := s.ctl.until(s.ctx, tab, 0, timeout, func(dump string) bool {
		prefix := fmt.Sprintf("|%d| ", tab)
		for _, l := range strings.Split(dump, "\n") {
			t, ok := strings.CutPrefix(l, prefix)
			if !ok {
				continue
			}
			if m := markerLine.FindStringSubmatch(t); m != nil && m[1] == p {
				vals[m[2]] = m[3]
			}
		}
		_, ok := vals[key]
		return ok
	})
	if errors.Is(err, errNotYet) {
		err = fmt.Errorf("tab %d printed no %s-%s line within %s", tab, p, key, timeout)
	}
	return vals, err
}

// guest runs script (after smokePrelude) with args in smoke's tab for
// short commands, and returns its values once it exited.
func (s *smoker) guest(script string, args ...string) (map[string]string, error) {
	p := s.marker()
	line, err := shLine(strings.ReplaceAll(smokePrelude+script, "@", p), args...)
	if err != nil {
		return nil, err
	}
	if s.util < 0 {
		if s.util, err = s.open(line); err != nil {
			return nil, err
		}
	} else if _, err := s.ctl.call("type", strconv.Itoa(s.util), inputExtras(line, true)...); err != nil {
		return nil, err
	}
	vals, err := s.await(s.util, p, "exit", smokeTimes.cmd)
	if err != nil {
		// Its shell may still run the command: the next one gets a tab of its own.
		s.util = -1
	}
	return vals, err
}

// guestToEnd is guest for a script that starts something only its output lets
// cleanup end: an interrupt waits for that output, which comes within seconds.
func (s *smoker) guestToEnd(script string, args ...string) (vals map[string]string, err error) {
	s.uninterrupted(func() { vals, err = s.guest(script, args...) })
	return vals, err
}

var offerLine = regexp.MustCompile(`(?m)^port=(\d+) state=(\w+) phone=(\S+)$`)

// offer is guest port's offer state and phone port, "" when it isn't offered.
func (s *smoker) offer(port int) (state, phone string, err error) {
	out, err := s.ctl.offers()
	if err != nil {
		return "", "", err
	}
	for _, m := range offerLine.FindAllStringSubmatch(out, -1) {
		if m[1] == strconv.Itoa(port) {
			return m[2], m[3], nil
		}
	}
	return "", "", nil
}

// forward has a guest listener offered, allows it, and reaches it from the phone.
func (s *smoker) forward() smokeStep {
	const name = "forward"
	port := strconv.Itoa(smokeForwardPort)
	if state, _, err := s.offer(smokeForwardPort); err != nil {
		return stepFail(name, "offers: %v", err)
	} else if state != "" {
		return stepSkip(name, "guest port %s is offered already (%s): something else listens there", port, state)
	}
	p := s.marker()
	tab, err := s.start(p, listenScript, port, smokeToken, strconv.Itoa(smokeListenSecs))
	if err != nil {
		return stepFail(name, "starting a listener: %v", err)
	}
	vals, err := s.await(tab, p, "tool", smokeTimes.cmd)
	switch {
	case err != nil:
		return stepFail(name, "starting a listener: %v", err)
	case vals["tool"] == "none":
		return stepSkip(name, "the guest has none of nc, socat or python3 to listen with")
	}
	tool := vals["tool"]
	err = pollUntil(s.ctx, smokeTimes.offer, func() (bool, error) {
		state, _, err := s.offer(smokeForwardPort)
		return state != "", err
	})
	if err != nil {
		return stepFail(name, "%s listens on guest port %s, but it wasn't offered: %v (is pocketnix.guest.forwardOffers.enable on?)", tool, port, err)
	}
	// Before the call: the app can act on an allow whose answer never arrives.
	s.forwarded = true
	if _, err := s.ctl.call("offer", port, "answer:s:allow"); err != nil {
		return stepFail(name, "allowing guest port %s: %v", port, err)
	}
	_, phone, err := s.offer(smokeForwardPort)
	if err != nil {
		return stepFail(name, "offers: %v", err)
	}
	if _, err := strconv.Atoi(phone); err != nil {
		return stepFail(name, "guest port %s is allowed, without a phone port (phone=%s)", port, phone)
	}
	out, _, err := s.dev.ShellStatus("timeout 10 nc 127.0.0.1 " + phone + " </dev/null")
	if err != nil {
		return stepFail(name, "connecting to phone port %s: %v", phone, err)
	}
	if !strings.Contains(out, smokeToken) {
		return stepFail(name, "phone port %s answered %q, not the guest listener's %q", phone, strings.TrimSpace(out), smokeToken)
	}
	return stepOK(name, "%s on guest port %s answered on phone port %s", tool, port, phone)
}

// ptyScript is the guest command that prints n bytes of random data as base64.
// file gets its start time, head's status and its end time, one per line.
// base64 alone exits 0 on the empty pipe a failing head leaves it.
func ptyScript(file string, n int) string {
	return fmt.Sprintf(`date +%%s > %[1]s; { head -c %[2]d /dev/urandom; echo $? >> %[1]s; } | base64; s=$?; set -- $(cat %[1]s); [ "$2" = 0 ] || s=1; date +%%s >> %[1]s; echo @-exit=$s`, file, n)
}

// pty has a tab print smokePTYBytes of base64.
func (s *smoker) pty() smokeStep {
	const name = "pty"
	p := s.marker()
	start := time.Now()
	// Random lines differ, so outputState can see them move.
	tab, err := s.start(p, ptyScript(smokePTYFile, smokePTYHead))
	if err != nil {
		return stepFail(name, "opening a tab: %v", err)
	}
	s.ptyTab = tab
	// Unanchored: once the transcript's ring has wrapped, the terminal can join
	// the marker to the row before or after it. The typed line has `$s` here, never digits.
	exit := regexp.MustCompile(`^(.*?)` + regexp.QuoteMeta(p) + `-exit=(\d+)(.*)$`)
	var status []string
	_, err = s.ctl.untilEvery(s.ctx, tab, 0, smokeTimes.pty, smokeTimes.ptyPoll, func(dump string) bool {
		status = tabLine(dump, tab, exit)
		return status != nil
	})
	took := time.Since(start).Round(time.Second)
	if err != nil {
		return stepFail(name, "no %s-exit line after %s: %v; %s; %s", p, took, err, s.ptyGuest(), s.outputState(tab))
	}
	guest := s.ptyGuest()
	if status[2] != "0" {
		return stepFail(name, "the output ended with status %s; %s", status[2], guest)
	}
	dump, err := s.ctl.dump(tab, 1)
	if err != nil {
		return stepFail(name, "after the output: %v", err)
	}
	if vm := parseVM(dump); !vm.running() {
		return stepFail(name, "the VM is %s after the output", vm.phase)
	}
	if _, running := tabRunning(dump, tab); !running {
		return stepFail(name, "tab %d's session ended with the output", tab)
	}
	rate := float64(smokePTYBytes>>10) / max(took.Seconds(), 1)
	return stepOK(name, "%d MiB of base64 seen in %s (%.0f KiB/s, read every %s); %s; the marker was %s", smokePTYBytes>>20, took, rate, smokeTimes.ptyPoll, guest, markerPlace(status[1], status[3]))
}

// markerPlace says where a marker sat in its transcript line, given what came
// before and after it there: a row joined to its neighbour shows up as text around it.
func markerPlace(before, after string) string {
	place := "on its own row"
	switch b, a := strings.TrimSpace(before) != "", strings.TrimSpace(after) != ""; {
	case b && a:
		place = "joined to the rows before and after"
	case b:
		place = "joined to the row before"
	case a:
		place = "joined to the row after"
	}
	return fmt.Sprintf("%s, at offset %d in its line, with %d characters after it", place, len(before), len(strings.TrimRight(after, " ")))
}

// ptyGuest says how long the PTY command's base64 ran by the guest's clock.
// It exits about when its last bytes are through the guest's buffers, ahead
// of the app showing them, so the gap to the marker is the app's lag.
func (s *smoker) ptyGuest() string {
	vals, err := s.guest(ptyTimeScript)
	if err != nil {
		return "no timing from the guest: " + err.Error()
	}
	start, err := strconv.Atoi(vals["start"])
	if err != nil {
		return "no timing file in the guest"
	}
	if end, err := strconv.Atoi(vals["end"]); err == nil {
		return fmt.Sprintf("base64 exited after %ds in the guest", end-start)
	}
	if now, err := strconv.Atoi(vals["now"]); err == nil {
		return fmt.Sprintf("base64 was still running %ds after it started in the guest", now-start)
	}
	return "no timing from the guest"
}

// outputState says whether tab's last lines still change, which tells output
// that's slow from output that's stuck.
func (s *smoker) outputState(tab int) string {
	tail := func(dump string) string {
		var rows []string
		prefix := fmt.Sprintf("|%d| ", tab)
		for _, l := range strings.Split(dump, "\n") {
			if strings.HasPrefix(l, prefix) {
				rows = append(rows, l)
			}
		}
		return strings.Join(rows, "\n")
	}
	first, err := s.ctl.dump(tab, 3)
	if err != nil {
		return "couldn't read the tab: " + err.Error()
	}
	select {
	case <-s.ctx.Done():
		return "interrupted before the output could be compared"
	case <-time.After(smokeTimes.exit):
	}
	second, err := s.ctl.dump(tab, 3)
	switch {
	case err != nil:
		return "couldn't read the tab: " + err.Error()
	case tail(first) != tail(second):
		return "the output was still moving: slow, not stuck"
	}
	end := tail(second)
	if len(end) > smokeTailBytes {
		end = end[len(end)-smokeTailBytes:]
	}
	return fmt.Sprintf("the output had stopped moving, at %q", end)
}

// notificationPosted is whether dumpsys notification's lines show a
// notification of pkg's, under a guest's tag, holding text.
func notificationPosted(out, pkg, text string) bool {
	record := ""
	for _, l := range strings.Split(out, "\n") {
		if strings.Contains(l, "NotificationRecord(") {
			record = l
		}
		if strings.Contains(l, text) && strings.Contains(record, "pkg="+pkg+" ") &&
			(strings.Contains(record, " tag="+guestNotificationTag+" ") || strings.Contains(record, " tag="+guestNotificationTag+":")) {
			return true
		}
	}
	return false
}

// notify posts a guest notification and finds it on the phone.
func (s *smoker) notify() smokeStep {
	const name = "notification"
	b := make([]byte, 4)
	rand.Read(b)
	text := "smoke-" + hex.EncodeToString(b)
	vals, err := s.guestToEnd(notifyScript, "pocketnix smoke", text)
	s.notification = vals["id"]
	switch {
	case err != nil:
		return stepFail(name, "%v", err)
	case vals["tool"] == "none":
		return stepSkip(name, "the guest has no notify-send")
	case vals["exit"] != "0":
		return stepFail(name, "notify-send exited %s", vals["exit"])
	}
	// Selects only this app's records and the token: other apps' text mustn't leave the phone.
	cmdline := "dumpsys notification --noredact | grep -e " + adb.ShellQuote("NotificationRecord.*pkg="+s.pkg+" ") + " -e " + text
	err = pollUntil(s.ctx, smokeTimes.notify, func() (bool, error) {
		out, _, err := s.dev.ShellStatus(cmdline)
		return err == nil && notificationPosted(out, s.pkg, text), err
	})
	if err != nil {
		return stepFail(name, "notify-send ran, but no notification of %s under tag %s holds %q: %v", s.pkg, guestNotificationTag, text, err)
	}
	return stepOK(name, "notify-send's notification shows under tag %s", guestNotificationTag)
}

// wakeLock is whether the app with uids (appUID's) holds its wake lock.
func (s *smoker) wakeLock(uids string) (bool, error) {
	out, status, err := s.dev.ShellStatus(wakeLockCommand)
	if err != nil || status > 1 {
		return false, fmt.Errorf("dumpsys power: %v (status %d)", err, status)
	}
	owner := regexp.MustCompile(`\buid=(` + strings.ReplaceAll(uids, ",", "|") + `)\b`)
	for _, l := range strings.Split(out, "\n") {
		if strings.Contains(l, "WAKE_LOCK") && owner.MatchString(l) {
			return true, nil
		}
	}
	return false, nil
}

// inhibit takes a sleep inhibitor in the guest and finds the app's wake lock.
func (s *smoker) inhibit() smokeStep {
	const name = "inhibitor"
	uid, err := appUID(s.dev, s.pkg)
	if err != nil {
		return stepFail(name, "%v", err)
	}
	if held, err := s.wakeLock(uid); err != nil {
		return stepFail(name, "%v", err)
	} else if held {
		return stepSkip(name, "the app holds its %s wake lock already, for an inhibitor of the guest's own", wakeLockTag)
	}
	vals, err := s.guestToEnd(inhibitScript)
	if vals["pid"] != "gone" {
		s.inhibitor = vals["pid"]
	}
	switch {
	case err != nil:
		return stepFail(name, "%v", err)
	case vals["tool"] == "none":
		return stepSkip(name, "the guest has no systemd-inhibit")
	case vals["pid"] == "gone":
		return stepFail(name, "systemd-inhibit exited at once: may the guest's user take inhibitors (pocketnix.guest.power.wakeLocks.enable)?")
	}
	err = pollUntil(s.ctx, smokeTimes.wake, func() (bool, error) { return s.wakeLock(uid) })
	if err != nil {
		return stepFail(name, "the guest holds a sleep inhibitor, but the app took no %s wake lock: %v (wake locks off in the guest, or refused in the app's settings?)", wakeLockTag, err)
	}
	s.wakeOurs = true
	return stepOK(name, "a guest sleep inhibitor holds the app's %s wake lock", wakeLockTag)
}

// counters reads the app's GUI counters.
func (s *smoker) counters() (map[string]float64, error) {
	out, err := s.ctl.stats()
	if err != nil {
		return nil, err
	}
	var st struct {
		Counters map[string]float64 `json:"counters"`
	}
	if err := json.Unmarshal([]byte(out), &st); err != nil {
		return nil, fmt.Errorf("stats: %w", err)
	}
	return st.Counters, nil
}

// front brings the app's main screen forward: a window opens as its own
// task only while a pocketnix window shows.
func (s *smoker) front() error {
	// START leaves a running VM as it is.
	_, err := amStart(s.dev, s.pkg, actionStart)
	return err
}

// kill ends app's launch scopes from a tab, and waits for its windows to
// go. Unless running, finding no scope is no error: the launch never started.
func (s *smoker) kill(app string, running bool) error {
	vals, err := s.guest(killAppScript, app)
	if err != nil {
		return err
	}
	if vals["killed"] == "0" && running {
		return fmt.Errorf("pkill found no launch scope of %s", app)
	}
	_, err = s.ctl.until(s.ctx, -1, 1, smokeTimes.gone, func(dump string) bool { return len(windows(dump, app)) == 0 })
	if errors.Is(err, errNotYet) {
		err = fmt.Errorf("%s's window stayed %s after pkill", app, smokeTimes.gone)
	}
	if err == nil {
		s.launched = slices.DeleteFunc(s.launched, func(a string) bool { return a == app })
	}
	return err
}

// gpu launches two GPU apps in a row, ending the first with pkill, and
// checks crosvm's log for the second context's failure. The PAGES step
// reads the frames they drew.
func (s *smoker) gpu() []smokeStep {
	skip := func(format string, args ...any) []smokeStep {
		return []smokeStep{stepSkip("gpu", format, args...), stepSkip("pages", format, args...)}
	}
	if len(s.gpuApps) < 2 {
		return skip("needs --gpu-apps <id>,<id>: two app ids from pocketnix control dump's apps=")
	}
	apps := s.gpuApps[:2]
	dump, err := s.ctl.dump(-1, 1)
	if err != nil {
		return skip("the debug app didn't answer: %v", err)
	}
	vm := parseVM(dump)
	switch {
	case !vm.gui:
		return skip("the app has no GUI connection: is GUI on in the guest?")
	}
	for _, app := range apps {
		switch {
		case !slices.Contains(vm.apps, app):
			return skip("%s isn't in the guest's app list (pocketnix control dump's apps=)", app)
		case len(windows(dump, app)) > 0:
			return skip("%s has a window already: close it first, as smoke kills the app it launches", app)
		case strings.ContainsAny(app, `'\`):
			return skip("%s holds a quote or a backslash", app)
		}
	}
	if locked, err := (&phone{dev: s.dev}).locked(); err != nil {
		return skip("%v", err)
	} else if locked {
		return skip("the phone is locked or its screen is off: unlock it, with pocketnix in front (windows open only on a shown display)")
	}
	since, err := s.dev.Shell("date +%s")
	if err != nil {
		return skip("reading the phone's clock: %v", err)
	}
	before, err := s.counters()
	if err != nil {
		return skip("%v", err)
	}
	problem, drew := s.launchBoth(apps)
	var log strings.Builder
	logErr := logcatSince(s.dev, s.pkg, strings.TrimSpace(since), &log)
	after, err := s.counters()
	if err != nil && problem == "" {
		problem = err.Error()
	}

	var gpu smokeStep
	switch {
	case vm.gpu == "gfxstream" && strings.Contains(log.String(), gpuFailure):
		gpu = stepFail("gpu", "crosvm logged %s: a GPU context after the first failed (engine-avf/AGENTS.md, gfxstream)", gpuFailure)
		if problem != "" {
			gpu.Detail += "; " + problem
		}
	case problem != "":
		gpu = stepFail("gpu", "%s", problem)
	case vm.gpu != "gfxstream":
		gpu = stepSkip("gpu", "the VM has no GPU (engine gpu=%s), so no GPU context was tested; %s, then %s after pkill, drew frames in software", vm.gpu, apps[0], apps[1])
	case logErr != nil:
		gpu = stepFail("gpu", "both drew, but crosvm's log couldn't be read: %v", logErr)
	default:
		gpu = stepOK("gpu", "%s, then %s after pkill, drew frames on gfxstream; crosvm logged no %s", apps[0], apps[1], gpuFailure)
	}
	var pages smokeStep
	pagesN, commits := after["pagesCommits"]-before["pagesCommits"], 0.0
	for _, c := range []string{"rawCommits", "zstdCommits", "pagesCommits"} {
		commits += after[c] - before[c]
	}
	switch {
	case !vm.guestRam:
		pages = stepSkip("pages", "guest RAM is off (engine guestRam=false): frames go over the stream")
	case !drew:
		pages = stepSkip("pages", "no window drew a frame")
	case pagesN > 0:
		pages = stepOK("pages", "%.0f of %.0f commits with pixels were PAGES", pagesN, commits)
	default:
		pages = stepFail("pages", "none of %.0f commits with pixels was PAGES, with guest RAM on (an app without the pagesCommits counter reads 0 too)", commits)
	}
	return []smokeStep{gpu, pages}
}

// launchBoth launches apps in turn, each drawing before the first is
// killed; problem is what went wrong, drew whether any window drew.
func (s *smoker) launchBoth(apps []string) (problem string, drew bool) {
	for i, app := range apps {
		if err := s.front(); err != nil {
			return err.Error(), drew
		}
		s.launched = append(s.launched, app)
		line, err := s.ctl.launch(s.ctx, app, smokeTimes.window)
		if err != nil {
			return err.Error(), drew
		}
		id := guiWindow.FindStringSubmatch(line)[1]
		_, err = s.ctl.until(s.ctx, -1, 1, smokeTimes.frames, func(dump string) bool {
			for _, l := range strings.Split(dump, "\n") {
				if m := guiWindow.FindStringSubmatch(l); m != nil && m[1] == id && windowDrew(l) {
					return true
				}
			}
			return false
		})
		if err != nil {
			return fmt.Sprintf("%s's window %s drew no frame: %v", app, id, err), drew
		}
		drew = true
		if i == 0 {
			if err := s.kill(app, true); err != nil {
				return err.Error(), drew
			}
		}
	}
	return "", drew
}

var windowSurface = regexp.MustCompile(`\d+:\w+:(\d+)x(\d+)`)

// windowDrew is whether a dump's window line shows a surface with content:
// its size comes from the buffers the window committed.
func windowDrew(line string) bool {
	_, surfaces, _ := strings.Cut(line, " surfaces=[")
	for _, m := range windowSurface.FindAllStringSubmatch(surfaces, -1) {
		if m[1] != "0" && m[2] != "0" {
			return true
		}
	}
	return false
}

// cleanup ends what smoke made: its apps, inhibitor, notification, tabs
// and forward. It fails naming what it couldn't end.
func (s *smoker) cleanup() smokeStep {
	var left, ended []string
	for _, app := range slices.Clone(s.launched) {
		if err := s.kill(app, false); err != nil {
			left = append(left, fmt.Sprintf("app %s: %v", app, err))
		} else {
			ended = append(ended, "app "+app)
		}
	}
	if s.inhibitor != "" {
		if _, err := s.guest(uninhibitScript, s.inhibitor); err != nil {
			left = append(left, fmt.Sprintf("inhibitor %s: %v", s.inhibitor, err))
		} else {
			ended = append(ended, "the inhibitor")
		}
		if s.wakeOurs {
			uid, err := appUID(s.dev, s.pkg)
			if err == nil {
				err = pollUntil(s.ctx, smokeTimes.wake, func() (bool, error) {
					held, err := s.wakeLock(uid)
					return !held, err
				})
			}
			if err != nil {
				left = append(left, fmt.Sprintf("the %s wake lock: %v", wakeLockTag, err))
			}
		}
	}
	if s.notification != "" {
		if vals, err := s.guest(unnotifyScript, s.notification); err != nil || vals["exit"] != "0" {
			left = append(left, fmt.Sprintf("notification %s: busctl exited %s: %v", s.notification, vals["exit"], err))
		} else {
			ended = append(ended, "the notification")
		}
	}
	tabs := len(s.tabs)
	if s.ptyTab >= 0 {
		// Hung up first: base64's end would write the file again.
		if err := s.closeTab(s.ptyTab); err != nil {
			left = append(left, fmt.Sprintf("tab %d: %v", s.ptyTab, err))
		}
		if vals, err := s.guest(ptyCleanScript); err != nil || vals["exit"] != "0" {
			left = append(left, fmt.Sprintf("%s: rm exited %s: %v", smokePTYFile, vals["exit"], err))
		} else {
			ended = append(ended, "the PTY timing file")
		}
	}
	for _, tab := range slices.Clone(s.tabs) {
		if err := s.closeTab(tab); err != nil {
			left = append(left, fmt.Sprintf("tab %d: %v", tab, err))
		}
	}
	if n := tabs - len(s.tabs); n > 0 {
		ended = append(ended, fmt.Sprintf("%d tabs", n))
	}
	if s.forwarded {
		err := pollUntil(s.ctx, smokeTimes.forward, func() (bool, error) {
			state, _, err := s.offer(smokeForwardPort)
			return state != "allowed", err
		})
		if err != nil {
			left = append(left, fmt.Sprintf("the forward of guest port %d: %v", smokeForwardPort, err))
		} else {
			ended = append(ended, "the forward")
		}
	}
	if len(left) > 0 {
		return stepFail("cleanup", "left %s", strings.Join(left, "; "))
	}
	if len(ended) == 0 {
		return stepOK("cleanup", "nothing to end")
	}
	return stepOK("cleanup", "ended %s", strings.Join(ended, ", "))
}

// closeTab types exit into tab, gives its shell a moment to end, and
// closes it, which hangs up whatever still runs there. A tab that's gone
// already counts as closed.
func (s *smoker) closeTab(tab int) error {
	if tab == s.util {
		s.util = -1
	}
	dump, err := s.ctl.dump(tab, 1)
	if err != nil && strings.Contains(err.Error(), fmt.Sprintf("no tab %d", tab)) {
		s.tabs = slices.DeleteFunc(s.tabs, func(t int) bool { return t == tab })
		return nil
	}
	if err != nil {
		return err
	}
	if _, running := tabRunning(dump, tab); running {
		if _, err := s.ctl.call("type", strconv.Itoa(tab), inputExtras(" exit", true)...); err != nil {
			return err
		}
		s.ctl.until(s.ctx, tab, 1, smokeTimes.exit, func(dump string) bool {
			_, running := tabRunning(dump, tab)
			return !running
		})
	}
	if err := s.ctl.close(tab); err != nil {
		return err
	}
	s.tabs = slices.DeleteFunc(s.tabs, func(t int) bool { return t == tab })
	return nil
}

// reboot reboots the guest from a tab, and waits for the app to boot it
// again and its agent to answer.
func (s *smoker) reboot() smokeStep {
	const name = "reboot"
	dump, err := s.ctl.dump(-1, 1)
	if err != nil {
		return stepFail(name, "reading the app's reboot count: %v", err)
	}
	before := parseVM(dump).reboots
	if before == nil {
		return stepSkip(name, "the app's dump has no guest reboot count (a build older than this CLI?), so a reboot couldn't be told from a VM stop; the guest wasn't rebooted")
	}
	// Past here the guest goes down.
	if s.ctx.Err() != nil {
		return stepSkip(name, "interrupted")
	}
	p := s.marker()
	start := time.Now()
	tab, err := s.start(p, rebootScript)
	if err != nil {
		return stepFail(name, "opening a tab: %v", err)
	}
	// Cleanup has already run, so a failure here closes the tab itself.
	fail := func(format string, args ...any) smokeStep {
		st := stepFail(name, format, args...)
		s.uninterrupted(func() {
			if err := s.closeTab(tab); err != nil {
				st.Detail += fmt.Sprintf("; its tab %d didn't close: %v", tab, err)
			}
		})
		return st
	}
	failed := regexp.MustCompile("^" + regexp.QuoteMeta(p) + `-exit=([1-9]\d*)\s*$`)
	var status []string
	// The agent goes before the VM stops, and the phase with it; small dumps
	// keep the polling light.
	err = pollUntil(s.ctx, smokeTimes.reboot, func() (bool, error) {
		dump, err := s.ctl.dump(-1, 1)
		if err != nil || !parseVM(dump).running() {
			return err == nil, err
		}
		if dump, err = s.ctl.dump(tab, 0); err != nil {
			return false, err
		}
		status = tabLine(dump, tab, failed)
		return status != nil, nil
	})
	switch {
	case status != nil:
		return fail("systemctl reboot exited %s (and sudo -n)", status[1])
	case err != nil:
		return fail("the VM stayed Running after systemctl reboot: %v", err)
	}
	_, dump, err = s.ctl.waitDump(s.ctx, phaseRunning, smokeTimes.boot)
	if err != nil {
		return fail("the guest went down, but its agent didn't answer again: %v", err)
	}
	took := time.Since(start).Round(time.Second)
	if after := parseVM(dump).reboots; after == nil || *after <= *before {
		return fail("the agent answered again in %s, but the app counted no guest reboot: the VM stopped and started some other way", took)
	}
	if err := s.closeTab(tab); err != nil {
		return stepFail(name, "rebooted, Running again in %s, but its ended tab %d didn't close: %v", took, tab, err)
	}
	return stepOK(name, "rebooted, and Running again in %s", took)
}
