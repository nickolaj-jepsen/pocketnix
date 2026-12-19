package main

import (
	"bytes"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// testImage is larger than the fake's push limit and mostly zeros.
func testImage(t *testing.T) (string, []byte) {
	t.Helper()
	img := make([]byte, 3*chunkSize+4096)
	copy(img, "header")
	copy(img[2*chunkSize+100:], "data in the third chunk")
	copy(img[len(img)-4:], "tail")
	p := filepath.Join(t.TempDir(), "disk.raw")
	os.WriteFile(p, img, 0o644)
	return p, img
}

func TestReleaseURL(t *testing.T) {
	for format, want := range map[string]string{
		protocol.ReleaseAPKFormat:       "https://github.com/nickolaj-jepsen/pocketnix/releases/download/v0.4.0/pocketnix-0.4.0.apk",
		protocol.ReleaseBaseImageFormat: "https://github.com/nickolaj-jepsen/pocketnix/releases/download/v0.4.0/pocketnix-base-0.4.0.img.gz",
	} {
		if got := releaseURL(format, "0.4.0"); got != want {
			t.Errorf("releaseURL(%q) = %q, want %q", format, got, want)
		}
	}
}

func provisionFor(t *testing.T, args ...string) error {
	t.Helper()
	o, err := parseProvision(args)
	if err != nil {
		return err
	}
	o.log = io.Discard
	o.downloadRelease = func(string, string) error { return fmt.Errorf("no network in tests") }
	return o.run()
}

// provision shares install's word on what getting past a signature mismatch costs.
func TestProvisionFailedInstallSaysWhatAnUninstallCosts(t *testing.T) {
	d := newFakeDevice(t)
	d.failInstalls("Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE: signatures do not match]")
	img, _ := testImage(t)
	err := provisionFor(t, "--image", img, "--apk", fakeAPKFile(t, "app-debug.apk", "apk"), "--debug")
	if err == nil || !strings.Contains(err.Error(), uninstallCost) {
		t.Errorf("got %v, want it to say what an uninstall costs", err)
	}
}

func TestProvision(t *testing.T) {
	d := newFakeDevice(t)
	img, want := testImage(t)
	apk := fakeAPKFile(t, "app-debug.apk", "apk")

	err := provisionFor(t, "--image", img, "--apk", apk, "--debug", "--no-network", "--memory", "1024", "--cpus", "one")
	if err != nil {
		t.Fatal(err)
	}
	if !bytes.Equal(d.disk(), want) {
		t.Error("the phone's disk image differs from the pushed one")
	}
	ev := d.events()
	if !d.runtimePermissionsGranted() {
		t.Error("the install left the app's runtime permissions ungranted")
	}
	for _, line := range []string{
		"grant dev.nickolaj.pocketnix.debug android.permission.MANAGE_VIRTUAL_MACHINE",
		"grant dev.nickolaj.pocketnix.debug android.permission.USE_CUSTOM_VIRTUAL_MACHINE",
	} {
		if !strings.Contains(ev, line+"\n") {
			t.Errorf("device never saw %q; events:\n%s", line, ev)
		}
	}
	extras := map[string]string{}
	for _, line := range strings.Split(ev, "\n") {
		rest, ok := strings.CutPrefix(line, "am start -n dev.nickolaj.pocketnix.debug/dev.nickolaj.pocketnix.ControlActivity -a dev.nickolaj.pocketnix.action.START ")
		if !ok {
			continue
		}
		f := strings.Fields(rest)
		if len(f)%3 != 0 {
			t.Fatalf("start extras aren't flag, name, value: %q", rest)
		}
		for i := 0; i < len(f); i += 3 {
			extras[f[i+1]] = f[i] + " " + f[i+2]
		}
	}
	for name, want := range map[string]string{
		"network": "--ez false", "memoryMb": "--ei 1024", "cpus": "--ei 1",
	} {
		if extras[name] != want {
			t.Errorf("start extra %s = %q, want %q; events:\n%s", name, extras[name], want, ev)
		}
	}
	if _, err := os.Stat(filepath.Join(d.state, "device", deviceChunk)); err == nil {
		t.Error("chunk left behind on the device")
	}
}

func TestProvisionKeepsExistingDisk(t *testing.T) {
	d := newFakeDevice(t)
	img, want := testImage(t)
	apk := fakeAPKFile(t, "app.apk", "apk")
	if err := provisionFor(t, "--image", img, "--apk", apk, "--no-start"); err != nil {
		t.Fatal(err)
	}

	other := filepath.Join(t.TempDir(), "other.raw")
	os.WriteFile(other, []byte("a different image"), 0o644)
	before := len(d.events())
	if err := provisionFor(t, "--image", other, "--apk", apk, "--no-start"); err == nil {
		t.Error("provision replaced an existing disk without --replace")
	}
	if !bytes.Equal(d.disk(), want) {
		t.Error("the existing disk changed")
	}
	refused := d.events()[before:]
	t.Run("refused before installing", func(t *testing.T) {
		if hasEvent(refused, "install ") {
			t.Errorf("the refused run installed the app; its events:\n%s", refused)
		}
	})
	if err := provisionFor(t, "--image", other, "--apk", apk, "--no-start", "--replace"); err != nil {
		t.Fatal(err)
	}
	if string(d.disk()) != "a different image" {
		t.Error("--replace didn't replace the disk")
	}
}

// The app can be there already, without a disk, and provision installs over it.
func TestProvisionInstallsOverTheApp(t *testing.T) {
	d := newFakeDevice(t)
	d.installAPK([]byte("the owner's build"))
	img, _ := testImage(t)
	if err := provisionFor(t, "--image", img, "--apk", fakeAPKFile(t, "app.apk", "a new build"), "--no-start"); err != nil {
		t.Fatal(err)
	}
	if got := string(d.installedAPK()); got != "a new build" {
		t.Errorf("installed APK = %q", got)
	}
}

// Unlike install, provision never takes an older build, even over a debuggable one.
func TestProvisionWontDowngradeTheApp(t *testing.T) {
	d := newFakeDevice(t)
	d.installAPKAs(debugPackage, fakeVersionedAPK(debugPackage, "version 2", 20000, true))
	img, _ := testImage(t)
	older := versionedAPKFile(t, debugPackage, "version 1", 10000, true)
	if err := provisionFor(t, "--image", img, "--apk", older, "--debug", "--no-start"); err == nil || !strings.Contains(err.Error(), "INSTALL_FAILED_VERSION_DOWNGRADE") {
		t.Errorf("got %v, want Android's refusal", err)
	}
	if got := string(d.installedAPK()); got != "version 2" {
		t.Errorf("installed APK = %q", got)
	}
}

// provisionWithRelease provisions with the release download giving the APK at release.
func provisionWithRelease(t *testing.T, release string, args ...string) error {
	t.Helper()
	o, err := parseProvision(args)
	if err != nil {
		return err
	}
	o.log = io.Discard
	o.downloadRelease = func(_, dst string) error {
		b, err := os.ReadFile(release)
		if err != nil {
			return err
		}
		return os.WriteFile(dst, b, 0o644)
	}
	return o.run()
}

// A prerelease from main is newer than the CLI's release: provision keeps it, and grants.
func TestProvisionKeepsANewerInstalledApp(t *testing.T) {
	d := newFakeDevice(t)
	d.installAPKAs(releasePackage, fakeVersionedAPK(releasePackage, "prerelease", 100037, false))
	img, _ := testImage(t)
	release := versionedAPKFile(t, releasePackage, "release", 100000, false)
	before := len(d.events())
	if err := provisionWithRelease(t, release, "--image", img, "--no-start"); err != nil {
		t.Fatal(err)
	}
	if got := string(d.installedAPK()); got != "prerelease" {
		t.Errorf("installed APK = %q, want the prerelease kept", got)
	}
	ev := d.events()[before:]
	if hasEvent(ev, "install ") {
		t.Errorf("provision installed over a newer app; events:\n%s", ev)
	}
	if !strings.Contains(ev, "grant "+releasePackage+" android.permission.MANAGE_VIRTUAL_MACHINE\n") {
		t.Errorf("provision didn't grant the kept app; events:\n%s", ev)
	}
}

// An older installed release is replaced by the CLI's.
func TestProvisionUpdatesAnOlderInstalledApp(t *testing.T) {
	d := newFakeDevice(t)
	d.installAPKAs(releasePackage, fakeVersionedAPK(releasePackage, "old release", 100, false))
	img, _ := testImage(t)
	release := versionedAPKFile(t, releasePackage, "release", 100000, false)
	if err := provisionWithRelease(t, release, "--image", img, "--no-start"); err != nil {
		t.Fatal(err)
	}
	if got := string(d.installedAPK()); got != "release" {
		t.Errorf("installed APK = %q, want the release", got)
	}
}

// --apk is an explicit choice: it installs whatever is there.
func TestProvisionInstallsAnExplicitAPKOverANewerApp(t *testing.T) {
	d := newFakeDevice(t)
	d.installAPKAs(releasePackage, fakeVersionedAPK(releasePackage, "prerelease", 100037, false))
	img, _ := testImage(t)
	before := len(d.events())
	apk := versionedAPKFile(t, releasePackage, "release", 100037, false)
	if err := provisionFor(t, "--image", img, "--apk", apk, "--no-start"); err != nil {
		t.Fatal(err)
	}
	if ev := d.events()[before:]; !hasEvent(ev, "install ") {
		t.Errorf("--apk wasn't installed; events:\n%s", ev)
	}
}

func TestProvisionRefusesWhileRunning(t *testing.T) {
	d := newFakeDevice(t)
	t.Setenv("FAKE_ADB_RUNNING", "1")
	img, _ := testImage(t)
	apk := fakeAPKFile(t, "app.apk", "apk")
	if err := provisionFor(t, "--image", img, "--apk", apk, "--replace"); err == nil {
		t.Error("provision pushed while the VM runs")
	}
	if d.disk() != nil {
		t.Error("disk written while the VM runs")
	}
	// Installing would have killed it.
	if strings.Contains(d.events(), "install ") {
		t.Errorf("installed the app over a running VM; events:\n%s", d.events())
	}
}

// The phone's refusals come before building an image, so a refused run
// costs no build.
func TestProvisionChecksThePhoneFirst(t *testing.T) {
	for _, tc := range []struct {
		name, token string
		setup       func(d *fakeDevice)
	}{
		{"running", "running", func(d *fakeDevice) { d.setRunning(true) }},
		{"disk", "--replace", func(d *fakeDevice) { d.setDisk([]byte("the guest")) }},
	} {
		t.Run(tc.name, func(t *testing.T) {
			d := newFakeDevice(t)
			d.installAPK([]byte("apk"))
			tc.setup(d)
			o, err := parseProvision([]string{"--image", ".#nixosConfigurations.phone", "--apk", fakeAPKFile(t, "app.apk", "apk")})
			if err != nil {
				t.Fatal(err)
			}
			o.log = io.Discard
			o.resolveInstallable = func(string) (string, error) { return "", fmt.Errorf("built the image") }
			if err := o.run(); err == nil || !strings.Contains(err.Error(), tc.token) {
				t.Errorf("got %v, want a refusal naming %s", err, tc.token)
			}
			if hasEvent(d.events(), "install ") {
				t.Errorf("installed; events:\n%s", d.events())
			}
		})
	}
}

// The new disk goes in beside a checkpoint of the old one, which the user may not expect to still take space.
func TestProvisionReplaceTellsOfACheckpoint(t *testing.T) {
	for _, tc := range []struct {
		name       string
		checkpoint bool
	}{{"with one", true}, {"without", false}} {
		t.Run(tc.name, func(t *testing.T) {
			d := newFakeDevice(t)
			d.installAPK([]byte("apk"))
			d.setDisk([]byte("the guest"))
			if tc.checkpoint {
				d.write(fakeCheckpointFile, []byte("the guest before"))
			}
			img, want := testImage(t)
			o, err := parseProvision([]string{"--image", img, "--apk", fakeAPKFile(t, "app.apk", "apk"), "--no-start", "--replace"})
			if err != nil {
				t.Fatal(err)
			}
			var log bytes.Buffer
			o.log = &log
			if err := o.run(); err != nil {
				t.Fatal(err)
			}
			if !bytes.Equal(d.disk(), want) {
				t.Error("the disk wasn't replaced")
			}
			if got := strings.Contains(log.String(), "checkpoint"); got != tc.checkpoint {
				t.Errorf("told of a checkpoint: %t, want %t; log:\n%s", got, tc.checkpoint, &log)
			}
		})
	}
}

func TestProvisionRefusesTheOtherPackage(t *testing.T) {
	d := newFakeDevice(t)
	d.installAPKAs(debugPackage, []byte("the owner's build"))
	d.setRunning(true)
	img, _ := testImage(t)
	err := provisionFor(t, "--image", img, "--apk", fakeAPKFile(t, "app-debug.apk", "a dev build"), "--replace")
	if err == nil || !strings.Contains(err.Error(), "--debug") {
		t.Errorf("got %v, want a refusal naming --debug", err)
	}
	if ev := d.events(); hasEvent(ev, "install ") || hasEvent(ev, "vm killed") {
		t.Errorf("acted on the device; events:\n%s", ev)
	}
}

// A device that definitely can't run a VM stops provision before the
// install, unless --force.
func TestProvisionRefusesFailingDevice(t *testing.T) {
	d := newFakeDevice(t)
	d.denyAVF()
	img, _ := testImage(t)
	apk := fakeAPKFile(t, "app.apk", "apk")
	if err := provisionFor(t, "--image", img, "--apk", apk, "--no-start"); err == nil || !strings.Contains(err.Error(), "--force") {
		t.Errorf("got %v, want a refusal naming --force", err)
	}
	if hasEvent(d.events(), "install ") {
		t.Errorf("installed onto a failing device; events:\n%s", d.events())
	}
	if err := provisionFor(t, "--image", img, "--apk", apk, "--no-start", "--force"); err != nil {
		t.Errorf("--force: %v", err)
	}
	if d.disk() == nil {
		t.Error("--force didn't push the image")
	}
}

func TestProvisionNeedsAnAPKWithoutARelease(t *testing.T) {
	newFakeDevice(t)
	img, _ := testImage(t)
	if err := provisionFor(t, "--image", img); err == nil || !strings.Contains(err.Error(), "--apk") {
		t.Errorf("got %v, want a hint to pass --apk", err)
	}
	// A release is never the debug app.
	if err := provisionFor(t, "--image", img, "--debug"); err == nil || !strings.Contains(err.Error(), "--apk") {
		t.Errorf("--debug without --apk: %v", err)
	}
}

// A failed push leaves nothing behind, here or on the phone.
func TestProvisionCleansUpAfterAFailure(t *testing.T) {
	d := newFakeDevice(t)
	img, _ := testImage(t)
	apk := fakeAPKFile(t, "app.apk", "apk")
	tmp := t.TempDir()
	t.Setenv("TMPDIR", tmp)
	t.Setenv("FAKE_ADB_FULL", "1")
	if err := provisionFor(t, "--image", img, "--apk", apk); err == nil {
		t.Fatal("provision succeeded onto a full phone")
	}
	if left, _ := os.ReadDir(tmp); len(left) != 0 {
		t.Errorf("left in TMPDIR: %v", left)
	}
	if _, err := os.Stat(filepath.Join(d.state, "device", deviceChunk)); err == nil {
		t.Error("chunk left behind on the device")
	}
}

func TestParseProvisionModes(t *testing.T) {
	o, err := parseProvision([]string{"--image", "x", "--inject", "/a=f", "--mode", "0644", "--inject", "/b=-"})
	if err != nil {
		t.Fatal(err)
	}
	if o.injects[0].Mode != 0o644 || o.injects[1].Mode != 0o600 {
		t.Errorf("modes = %o, %o", o.injects[0].Mode, o.injects[1].Mode)
	}
	for _, args := range [][]string{
		{"--image", "x", "--mode", "0644"},
		{"--image", "x", "--inject", "/a"},
		{"--image", "x", "--inject", "/a=-", "--inject", "/b=-"},
	} {
		if _, err := parseProvision(args); err == nil {
			t.Errorf("parseProvision(%q) accepted", args)
		}
	}
}
