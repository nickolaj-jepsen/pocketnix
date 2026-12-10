package main

import (
	"errors"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
)

// scratchPackage is an app id beside the owner's, as a scratch build of the app has.
const scratchPackage = releasePackage + ".scratch"

// namesOnlyScratch fails unless every adb invocation that names an app names the
// scratch one, and some do: the namespace's class and action names are the same in
// every build, so they're taken out first.
func namesOnlyScratch(t *testing.T, d *fakeDevice, want ...string) {
	t.Helper()
	namespace := strings.NewReplacer(scratchPackage, "", activityClass, "", actionStart, "", actionStop, "", actionLaunch, "")
	seen := 0
	for _, line := range d.argv() {
		if strings.Contains(line, scratchPackage) {
			seen++
		}
		if rest := namespace.Replace(line); strings.Contains(rest, releasePackage) {
			t.Errorf("an invocation names an app that isn't the scratch one: %s", line)
		}
	}
	if seen == 0 {
		t.Fatalf("no invocation names %s:\n%s", scratchPackage, strings.Join(d.argv(), "\n"))
	}
	all := strings.Join(d.argv(), "\n")
	for _, w := range want {
		if !strings.Contains(all, w) {
			t.Errorf("no invocation holds %q:\n%s", w, all)
		}
	}
}

func TestDoctorPackageNamesOnlyThatApp(t *testing.T) {
	d := newFakeDevice(t)
	cannedPixel(d)
	d.installAPKAs(scratchPackage, []byte("apk"))
	doctorJSON(t, "--package", scratchPackage)
	namesOnlyScratch(t, d, "pm path "+scratchPackage, "content://"+scratchPackage+".provision")
}

func TestDoctorSmokePackageNamesOnlyThatApp(t *testing.T) {
	d := smokeDevice(t, everyTool...)
	d.installAPKAs(scratchPackage, []byte("apk"))
	doctorJSON(t, "--smoke", "--steps", "cleanup", "--package", scratchPackage)
	namesOnlyScratch(t, d, "content://"+scratchPackage+".control")
}

func TestDoctorSmokeRefusesTheReleaseApp(t *testing.T) {
	d := newFakeDevice(t)
	for _, args := range [][]string{{"--smoke", "--package", releasePackage}} {
		if _, err := parseDoctor(args); err == nil || errors.Is(err, errUsage) {
			t.Errorf("doctor %v: no error", args)
		}
	}
	if d.adbCalled() {
		t.Error("the refusal reached the phone")
	}
	// --smoke alone still means the debug build.
	o, err := parseDoctor([]string{"--smoke"})
	if err != nil || o.pkg() != debugPackage {
		t.Errorf("--smoke alone: %v, %v", o, err)
	}
}

func TestPackageAndDebugThatDisagreeAreAnError(t *testing.T) {
	if _, err := parseDoctor([]string{"--debug", "--package", scratchPackage}); err == nil {
		t.Error("doctor: no error")
	}
	if _, err := parseInstall([]string{"--debug", "--package", scratchPackage, "x.apk"}); err == nil {
		t.Error("install: no error")
	}
	if _, err := parseProvision([]string{"--debug", "--package", scratchPackage, "--apk", "x.apk"}); err == nil {
		t.Error("provision: no error")
	}
	// Agreeing is no conflict.
	if o, err := parseInstall([]string{"--debug", "--package", debugPackage, "x.apk"}); err != nil || o.pkg() != debugPackage {
		t.Errorf("install: %v, %v", o, err)
	}
}

func TestInstallPackageNamesOnlyThatApp(t *testing.T) {
	d := newFakeDevice(t)
	d.installAPKAs(scratchPackage, []byte("the scratch build"))
	d.setRunning(true)
	apk := filepath.Join(t.TempDir(), "scratch.apk")
	if err := os.WriteFile(apk, fakeAPK(scratchPackage, "a new scratch build"), 0o644); err != nil {
		t.Fatal(err)
	}
	if err := runInstall([]string{"--package", scratchPackage, apk}); err != nil {
		t.Fatal(err)
	}
	namesOnlyScratch(t, d,
		"pm path "+scratchPackage,
		"pm grant "+scratchPackage+" android.permission.MANAGE_VIRTUAL_MACHINE",
		"am start -n "+scratchPackage+"/"+activityClass+" -a "+actionStart)
}

// A scratch install's backup is its own file: it neither replaces the owner's
// backup, nor does --restore read it.
func TestInstallPackageBacksUpUnderItsOwnKey(t *testing.T) {
	d := newFakeDevice(t)
	d.installAPKAs(debugPackage, []byte("the owner's debug build"))
	if err := runInstall([]string{"--debug", fakeAPKFile(t, "app-debug.apk", "a dev build")}); err != nil {
		t.Fatal(err)
	}
	owners := d.backups()
	if len(owners) != 1 || filepath.Base(owners[0]) != debugPackage+".apk" {
		t.Fatalf("the owner's backups: %v", owners)
	}
	before, _ := os.ReadFile(owners[0])

	d.installAPKAs(scratchPackage, []byte("the scratch build"))
	apk := filepath.Join(t.TempDir(), "scratch.apk")
	os.WriteFile(apk, fakeAPK(scratchPackage, "a new scratch build"), 0o644)
	if err := runInstall([]string{"--package", scratchPackage, apk}); err != nil {
		t.Fatal(err)
	}
	var names []string
	for _, b := range d.backups() {
		names = append(names, filepath.Base(b))
	}
	if len(names) != 2 || !slices.Contains(names, debugPackage+".apk") || !slices.Contains(names, scratchPackage+".apk") {
		t.Errorf("backups: %v", names)
	}
	if after, _ := os.ReadFile(owners[0]); string(after) != string(before) {
		t.Error("the scratch install changed the owner's backup")
	}

	if err := runInstall([]string{"--package", scratchPackage, "--restore"}); err != nil {
		t.Fatal(err)
	}
	if got := d.backups(); len(got) != 1 || filepath.Base(got[0]) != debugPackage+".apk" {
		t.Errorf("after the scratch restore: %v", got)
	}
}

func TestProvisionPackageNamesOnlyThatApp(t *testing.T) {
	d := newFakeDevice(t)
	img, _ := testImage(t)
	apk := filepath.Join(t.TempDir(), "scratch.apk")
	os.WriteFile(apk, fakeAPK(scratchPackage, "a scratch build"), 0o644)
	if err := provisionFor(t, "--image", img, "--apk", apk, "--package", scratchPackage); err != nil {
		t.Fatal(err)
	}
	namesOnlyScratch(t, d,
		"pm grant "+scratchPackage+" android.permission.USE_CUSTOM_VIRTUAL_MACHINE",
		"content://"+scratchPackage+".provision")
}

// --package without an APK has nothing to install: a release can't be that app.
func TestProvisionPackageNeedsAnAPK(t *testing.T) {
	if _, err := parseProvision([]string{"--package", scratchPackage}); err == nil || errors.Is(err, errUsage) {
		t.Error("no error")
	}
}
