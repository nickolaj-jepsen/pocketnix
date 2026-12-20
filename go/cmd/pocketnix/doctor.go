package main

import (
	"context"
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
