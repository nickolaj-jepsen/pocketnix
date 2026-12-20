package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"slices"
	"strings"
	"testing"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/adb"
)

// doctorJSON runs doctor --json with args and decodes its report, and the
// same JSON untyped, to check its field names.
func doctorJSON(t *testing.T, args ...string) (doctorReport, map[string]any, error) {
	t.Helper()
	out, err := stdoutOf(t, func() error { return runDoctor(append([]string{"--json"}, args...)) })
	var r doctorReport
	var raw map[string]any
	if jerr := json.Unmarshal([]byte(out), &r); jerr != nil {
		t.Fatalf("doctor --json printed no report (%v; run: %v):\n%s", jerr, err, out)
	}
	json.Unmarshal([]byte(out), &raw)
	return r, raw, err
}

// field is the JSON value at a dotted path, nil if absent.
func field(raw map[string]any, path string) any {
	var v any = raw
	for _, k := range strings.Split(path, ".") {
		m, ok := v.(map[string]any)
		if !ok {
			return nil
		}
		v = m[k]
	}
	return v
}

// cannedPixel makes the fake device answer like the maintainer's Pixel 8 Pro
// on GrapheneOS, with its real answers.
func cannedPixel(d *fakeDevice) {
	for name, v := range map[string]string{
		"ro.build.fingerprint":                      "google/husky/husky:17/CP3A.261005.005/2026101601:user/release-keys",
		"ro.product.model":                          "Pixel 8 Pro",
		"ro.product.manufacturer":                   "Google",
		"ro.soc.manufacturer":                       "Google",
		"ro.soc.model":                              "Tensor G3",
		"ro.build.version.sdk":                      "37",
		"ro.build.version.release":                  "17",
		"ro.boot.hypervisor.vm.supported":           "1",
		"ro.boot.hypervisor.protected_vm.supported": "1",
		"ro.boot.hypervisor.version":                "kvm.arm-protected",
	} {
		d.setProp(name, v)
	}
	d.addPackages("app.grapheneos.apps")
	d.addFile("/apex/com.android.virt/etc/u-boot.bin", []byte("u-boot"))
	d.can(avfFeatureCommand, "true\n", 0)
	d.can("uname -r", "6.1.177-android14-11-ga001019bb34e\n", 0)
	d.can("/apex/com.android.virt/bin/vm info", `Both protected and non-protected VMs are supported.
Hypervisor version: kvm.arm-protected
/dev/kvm exists.
/dev/vfio/vfio does not exist.
VFIO-platform is not supported.
Assignable devices: []
Available OS list: ["microdroid"]
Debug policy: Ok(DebugPolicy { log: false, ramdump: false, adb: false })
Updatable VM is supported.
`, 0)
	d.can("pm list packages --apex-only --show-versioncode", `package:com.android.hardware.biometrics.fingerprint.virtual versionCode:1
package:com.android.virt versionCode:370399999
package:com.android.hardware.biometrics.face.virtual versionCode:2
`, 0)
}

func TestDoctorJSON(t *testing.T) {
	d := newFakeDevice(t)
	cannedPixel(d)
	_, raw, err := doctorJSON(t)
	if err != nil {
		t.Fatal(err)
	}
	for path, want := range map[string]any{
		"schema": float64(1), "device.model": "Pixel 8 Pro", "device.os": "grapheneos", "avf.vmSupported": true,
		"avf.protectedVmSupported": true, "verdict.level": "ok",
		"avf.apexVersion": "370399999", "device.soc": "Google Tensor G3", "avf.uboot": true,
	} {
		if got := field(raw, path); got != want {
			t.Errorf("%s = %v, want %v", path, got, want)
		}
	}
	if _, ok := field(raw, "verdict.reasons").([]any); !ok {
		t.Errorf("verdict.reasons isn't a list: %v", field(raw, "verdict.reasons"))
	}
}

// isNull reports whether the JSON has an explicit null at path.
func isNull(raw map[string]any, path string) bool {
	parent, key := path, path
	var m map[string]any = raw
	if i := strings.LastIndex(path, "."); i >= 0 {
		parent, key = path[:i], path[i+1:]
		m, _ = field(raw, parent).(map[string]any)
	}
	v, ok := m[key]
	return ok && v == nil
}

func TestDoctorVerdicts(t *testing.T) {
	for _, tc := range []struct {
		name  string
		setup func(d *fakeDevice)
		level string
		// token is in some reason.
		token string
		// nulls are fields that read as null.
		nulls []string
	}{
		{name: "pixel-grapheneos", setup: cannedPixel, level: levelOK},
		{name: "protected-only", level: levelFail, token: "protected", setup: func(d *fakeDevice) {
			cannedPixel(d)
			d.setProp("ro.boot.hypervisor.vm.supported", "0")
			d.can("/apex/com.android.virt/bin/vm info", "Only protected VMs are supported.\nHypervisor version: kvm.arm-protected\n", 0)
		}},
		// The props alone are definite too.
		{name: "protected-only-props", level: levelFail, token: "vm.supported", setup: func(d *fakeDevice) {
			cannedPixel(d)
			d.setProp("ro.boot.hypervisor.vm.supported", "false")
			d.setProp("ro.boot.hypervisor.protected_vm.supported", "true")
			d.can("/apex/com.android.virt/bin/vm info", "", 127)
		}},
		{name: "no-feature", level: levelFail, token: "virtualization_framework", setup: func(d *fakeDevice) {
			cannedPixel(d)
			d.denyAVF()
		}},
		{name: "empty-props", level: levelWarn, token: "vm.supported", setup: func(d *fakeDevice) {
			cannedPixel(d)
			for _, p := range []string{"ro.product.model", "ro.boot.hypervisor.vm.supported", "ro.boot.hypervisor.protected_vm.supported", "ro.boot.hypervisor.version"} {
				d.setProp(p, "")
			}
		}, nulls: []string{"device.model", "avf.vmSupported", "avf.protectedVmSupported", "avf.hypervisorVersion"}},
		{name: "kernel-6.6", level: levelWarn, token: "6.6", setup: func(d *fakeDevice) {
			cannedPixel(d)
			d.can("uname -r", "6.6.50-android15-8-gabcdef012345\n", 0)
		}},
		// vm info's sysprop lines, then virtmgr couldn't be spawned.
		{name: "no-virtmgr", level: levelWarn, token: "virtmgr", setup: func(d *fakeDevice) {
			cannedPixel(d)
			d.can("/apex/com.android.virt/bin/vm info", `Both protected and non-protected VMs are supported.
Hypervisor version: kvm.arm-protected
/dev/kvm exists.
/dev/vfio/vfio does not exist.
VFIO-platform is not supported.
`, 1)
		}},
		{name: "no-uboot", level: levelWarn, token: "u-boot", setup: func(d *fakeDevice) {
			cannedPixel(d)
			d.can("ls /apex/com.android.virt/etc/u-boot.bin", "ls: /apex/com.android.virt/etc/u-boot.bin: No such file or directory\n", 1)
		}},
		// Every command unknown to the shell: nothing is definite.
		{name: "unreadable", setup: func(*fakeDevice) {}, level: levelWarn,
			nulls: []string{"avf.feature", "avf.vmSupported", "device.kernel", "avf.apexVersion"}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			d := newFakeDevice(t)
			tc.setup(d)
			r, raw, err := doctorJSON(t)
			if r.Verdict.Level != tc.level {
				t.Errorf("verdict = %+v, want %s", r.Verdict, tc.level)
			}
			var status exitStatus
			if tc.level == levelFail {
				if !errors.As(err, &status) || status != 1 {
					t.Errorf("a fail returned %v, want exit status 1", err)
				}
			} else if err != nil {
				t.Errorf("a %s returned %v", tc.level, err)
			}
			if tc.token != "" && !strings.Contains(strings.Join(r.Verdict.Reasons, "\n"), tc.token) {
				t.Errorf("no reason names %q: %q", tc.token, r.Verdict.Reasons)
			}
			for _, p := range tc.nulls {
				if !isNull(raw, p) {
					t.Errorf("%s = %v, want null", p, field(raw, p))
				}
			}
		})
	}
}

// The serial reaches neither the report nor the text.
func TestDoctorLeavesOutTheSerial(t *testing.T) {
	const serial = "TESTSERIAL123"
	d := newFakeDevice(t)
	cannedPixel(d)
	d.setProp("ro.serialno", serial)
	d.setProp("ro.boot.serialno", serial)
	for _, args := range [][]string{{"--json", "--serial", serial}, {"--serial", serial}} {
		out, err := stdoutOf(t, func() error { return runDoctor(args) })
		if err != nil {
			t.Fatal(err)
		}
		if out == "" || strings.Contains(out, serial) {
			t.Errorf("doctor %v printed the serial, or nothing:\n%s", args, out)
		}
	}

	// A phone that drops mid-run has adb name it in the errors the report quotes.
	for _, tc := range []struct {
		name, serial, env string
		args              []string
		// match is the command adb fails.
		match string
	}{
		{name: "flag", serial: serial, args: []string{"--serial", serial}, match: "--method caps"},
		{name: "env", serial: serial, env: serial, match: "--method caps"},
		{name: "transport", serial: fakeSerial, match: "--method caps"},
		{name: "smoke", serial: serial, args: []string{"--serial", serial, "--smoke"}, match: "--method tab"},
	} {
		for _, mode := range [][]string{{"--json"}, nil} {
			t.Run(fmt.Sprintf("%s %v", tc.name, mode), func(t *testing.T) {
				d := smokeDevice(t, everyTool...)
				d.installAPK([]byte("apk"))
				d.setCaps(pixelCaps)
				t.Setenv("ANDROID_SERIAL", tc.env)
				d.drop(tc.match, "", "adb: device '"+tc.serial+"' not found\n")
				out, _ := stdoutOf(t, func() error { return runDoctor(append(slices.Clone(mode), tc.args...)) })
				if !strings.Contains(out, "not found") {
					t.Errorf("the report lost adb's complaint:\n%s", out)
				}
				if strings.Contains(out, tc.serial) {
					t.Errorf("the report holds the serial:\n%s", out)
				}
			})
		}
	}

	t.Run("record", func(t *testing.T) {
		d := recordDevice(t)
		d.installAPK([]byte("apk"))
		d.drop("--method caps", "", "adb: device '"+recordSerial+"' not found\n")
		dir := t.TempDir()
		out, _ := stdoutOf(t, func() error { return runDoctor([]string{"--json", "--serial", recordSerial, "--record", dir}) })
		if !strings.Contains(out, "not found") || strings.Contains(out, recordSerial) {
			t.Errorf("stdout under --record:\n%s", out)
		}
		assertNoSerial(t, onlyBundle(t, dir))
	})
}

func TestDoctorApp(t *testing.T) {
	d := newFakeDevice(t)
	cannedPixel(d)
	r, raw, _ := doctorJSON(t)
	if r.App.Package != releasePackage || r.App.Installed || !isNull(raw, "app.versionName") {
		t.Errorf("no app: %+v", r.App)
	}

	d.installAPKAs(debugPackage, []byte("apk"))
	d.can("dumpsys package dev.nickolaj.pocketnix.debug", "Packages:\n  Package [dev.nickolaj.pocketnix.debug] (1a2b3c):\n    versionCode=42 minSdk=34 targetSdk=36\n    versionName=0.4.0-dev\n", 0)
	r, _, _ = doctorJSON(t, "--debug")
	if r.App.Package != debugPackage || !r.App.Installed || r.App.VersionName == nil || *r.App.VersionName != "0.4.0-dev" {
		t.Errorf("the debug app: %+v", r.App)
	}
}

func TestDoctorText(t *testing.T) {
	d := newFakeDevice(t)
	cannedPixel(d)
	d.denyAVF()
	out, err := stdoutOf(t, func() error { return runDoctor(nil) })
	var status exitStatus
	if !errors.As(err, &status) || status != 1 {
		t.Errorf("a fail returned %v, want exit status 1", err)
	}
	for _, token := range []string{"Pixel 8 Pro", levelFail, "virtualization_framework"} {
		if !strings.Contains(out, token) {
			t.Errorf("the text lacks %q:\n%s", token, out)
		}
	}
}

// pixelCaps is a caps answer as the app on the maintainer's Pixel should
// give it in a cold process (GrapheneOS 17's GpuConfig takes boxed Booleans).
const pixelCaps = "capabilities=3, manager=true, gpuConfig=boxed, rawConfigBinder=true, autoMemoryBalloon=true, engine=engine+launched%3Dnone, appVersion=0.4.0-debug"

func TestDoctorCaps(t *testing.T) {
	t.Run("answered", func(t *testing.T) {
		d := newFakeDevice(t)
		cannedPixel(d)
		d.installAPK([]byte("apk"))
		d.setCaps(pixelCaps)
		r, _, err := doctorJSON(t)
		if err != nil {
			t.Fatal(err)
		}
		for k, want := range map[string]string{"capabilities": "3", "gpuConfig": "boxed", "rawConfigBinder": "true", "engine": "engine launched=none", "appVersion": "0.4.0-debug"} {
			if got := r.App.Caps[k]; got != want {
				t.Errorf("app.caps.%s = %q, want %q", k, got, want)
			}
		}
		if _, ok := r.App.Caps["ok"]; ok || r.App.CapsError != "" {
			t.Errorf("app.caps = %v, capsError %q", r.App.Caps, r.App.CapsError)
		}
		if r.Verdict.Level != levelOK {
			t.Errorf("verdict = %+v", r.Verdict)
		}
		out, err := stdoutOf(t, func() error { return runDoctor(nil) })
		if err != nil || !strings.Contains(out, "gpuConfig=boxed") {
			t.Errorf("the text lacks the caps (%v):\n%s", err, out)
		}
	})

	for _, tc := range []struct {
		name string
		// caps is the answer; empty for an app from before caps.
		caps string
		// token is in some reason.
		token string
	}{
		{name: "before-caps", token: "unknown method caps"},
		// 0 is also what a failed getCapabilities gives.
		{name: "capabilities-0", caps: strings.Replace(pixelCaps, "capabilities=3", "capabilities=0", 1), token: "capabilities 0"},
		{name: "protected-only", caps: strings.Replace(pixelCaps, "capabilities=3", "capabilities=1", 1), token: "non-protected"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			d := newFakeDevice(t)
			cannedPixel(d)
			d.installAPK([]byte("apk"))
			if tc.caps != "" {
				d.setCaps(tc.caps)
			}
			r, _, err := doctorJSON(t)
			if err != nil {
				t.Errorf("a warn returned %v, want exit status 0", err)
			}
			if r.Verdict.Level != levelWarn {
				t.Errorf("verdict = %+v, want warn", r.Verdict)
			}
			if !strings.Contains(strings.Join(r.Verdict.Reasons, "\n"), tc.token) {
				t.Errorf("no reason names %q: %q", tc.token, r.Verdict.Reasons)
			}
			if tc.caps == "" && (r.App.Caps != nil || !strings.Contains(r.App.CapsError, "unknown method caps")) {
				t.Errorf("an app without caps: caps %v, capsError %q", r.App.Caps, r.App.CapsError)
			}
		})
	}
}

// A device's strings can hold escape sequences, which reach a terminal only as text.
func TestDoctorTextHasNoControlCharacters(t *testing.T) {
	const hostile = "Pixel\x1b]52;c;aGk=\x07\x1b[2J\r\u009b8"
	d := newFakeDevice(t)
	cannedPixel(d)
	d.setProp("ro.product.model", hostile)
	d.can("/apex/com.android.virt/bin/vm info", "Only protected VMs are supported."+hostile+"\n", 0)
	out, _ := stdoutOf(t, func() error { return runDoctor(nil) })
	if strings.ContainsAny(out, "\x1b\x07\r\u009b") {
		t.Errorf("the text holds control characters: %q", out)
	}
	if !strings.Contains(out, "Pixel]52;c;aGk=[2J8") {
		t.Errorf("the text lost the model: %q", out)
	}
	r, _, _ := doctorJSON(t)
	if r.Device.Model == nil || *r.Device.Model != hostile {
		t.Errorf("the JSON changed the model: %v", r.Device.Model)
	}

	var smoke strings.Builder
	printSmoke(&smoke, []smokeStep{{Name: "pty", Detail: "a\x1b[2Jb"}})
	if strings.Contains(smoke.String(), "\x1b") || !strings.Contains(smoke.String(), "a[2Jb") {
		t.Errorf("smoke's text: %q", smoke.String())
	}

	var log strings.Builder
	o, err := parseProvision([]string{"--image", "x"})
	if err != nil {
		t.Fatal(err)
	}
	o.log = &log
	err = o.checkDevice(adb.Device{})
	if err == nil || strings.ContainsAny(err.Error(), "\x1b\x07") {
		t.Errorf("the refusal: %q", err)
	}
	o.force = true
	if err := o.checkDevice(adb.Device{}); err != nil {
		t.Fatal(err)
	}
	if strings.ContainsAny(log.String(), "\x1b\x07") || !strings.Contains(log.String(), "protected") {
		t.Errorf("provision's log: %q", log.String())
	}
}

// What a command printed before failing stays out of the report, unlike adb's complaint.
func TestDoctorLeavesStdoutOutOfItsReport(t *testing.T) {
	const private = "export TOKEN=hunter2"
	row := "|1| alice@phone:~$ " + private + "\n"
	dump := "content read --uri content://dev.nickolaj.pocketnix.debug.control/dump?tab=1"
	for name, setup := range map[string]func(d *fakeDevice){
		"adb-fails": func(d *fakeDevice) { d.drop("dump?tab=1", row, "error: closed\n") },
		"command-fails": func(d *fakeDevice) {
			d.can(dump, row, 1)
		},
		"notification": func(d *fakeDevice) {
			d.drop("dumpsys notification", "        android.text=String ("+private+")\n", "error: closed\n")
		},
	} {
		for _, mode := range [][]string{{"--json"}, nil} {
			t.Run(fmt.Sprintf("%s %v", name, mode), func(t *testing.T) {
				d := smokeDevice(t, everyTool...)
				setup(d)
				out, err := stdoutOf(t, func() error { return runDoctor(append(slices.Clone(mode), "--smoke")) })
				var status exitStatus
				if !errors.As(err, &status) || status != 1 {
					t.Errorf("run: %v, want a failed step's exit status 1", err)
				}
				if strings.Contains(out, private) {
					t.Errorf("the report quotes the command's stdout:\n%s", out)
				}
			})
		}
	}
}
