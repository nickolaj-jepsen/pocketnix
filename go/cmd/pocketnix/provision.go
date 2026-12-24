package main

import (
	"bytes"
	"cmp"
	"compress/gzip"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"flag"
	"fmt"
	"io"
	"net/http"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"regexp"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"syscall"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/adb"
	"github.com/nickolaj-jepsen/pocketnix/go/internal/image"
	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

const provisionUsage = `usage: pocketnix provision [--image <file|installable>] [flags]

Installs the app, grants its AVF permissions, pushes a disk image into the
app's storage and starts the VM.

flags:
  --image <file|installable>  the disk image, or a Nix installable that builds it
                              (e.g. .#nixosConfigurations.phone: this machine's pocketnixImage.<system>);
                              without it, the release's base image, which the app then configures
  --apk <file>                APK to install (default: the release APK of this CLI's version)
  --debug                     target the debug build (dev.nickolaj.pocketnix.debug)
  --package <id>              target the app with this package id, in every command
                              (needs --apk; --debug can't disagree)
  --inject <guest>=<file|->   write a file into the image's root filesystem; repeatable
  --mode <octal>              mode of the preceding --inject (default 0600)
  --replace                   replace the phone's existing disk image, destroying the guest's disk
  --force                     provision despite a failing AVF verdict from pocketnix doctor
  --no-network                start the VM without networking
  --memory <MiB>              the VM's memory (the app's Settings otherwise)
  --cpus <one|all>            one vCPU, or one per host core
  --no-start                  don't start the VM
  --serial <serial>           adb device to use (default: adb's only device)
`

const (
	releasePackage = "dev.nickolaj.pocketnix"
	// chunkSize bounds one adb push: bulk USB transfers drop the device after ~100–200 MB.
	chunkSize   = 32 << 20
	deviceChunk = "/data/local/tmp/pocketnix.chunk"
)

// These mirror ControlActivity and its ACTION_START, ACTION_STOP and ACTION_LAUNCH.
const (
	activityClass = "dev.nickolaj.pocketnix.ControlActivity"
	actionStart   = "dev.nickolaj.pocketnix.action.START"
	actionStop    = "dev.nickolaj.pocketnix.action.STOP"
	actionLaunch  = "dev.nickolaj.pocketnix.action.DEBUG_LAUNCH"
)

// amStart sends action to pkg's ControlActivity, which keeps no history: a
// task's base intent gets replayed, so scripted actions never go to the main
// activity. Each of extras goes into the command line as it is, so a value that
// isn't this CLI's own goes through adb.ShellQuote first. It returns am's stdout.
func amStart(dev adb.Device, pkg, action string, extras ...string) (string, error) {
	cmd := append([]string{"am start -n", pkg + "/" + activityClass, "-a", action}, extras...)
	return dev.Shell(strings.Join(cmd, " "))
}

var avfPermissions = []string{
	"android.permission.MANAGE_VIRTUAL_MACHINE",
	"android.permission.USE_CUSTOM_VIRTUAL_MACHINE",
}

type provisionOpts struct {
	image, apk, serial, pkgID string
	debug, replace, noNetwork bool
	noStart, force            bool
	memoryMB                  int
	cpus                      string
	injects                   []image.Injection
	stdin                     io.Reader
	log                       io.Writer
	resolveInstallable        func(string) (string, error)
	downloadRelease           func(version, dst string) error
	downloadImage             func(version, dst string) error
	cleanups                  *cleanups
}

func parseProvision(args []string) (*provisionOpts, error) {
	o := &provisionOpts{stdin: os.Stdin, log: os.Stderr, resolveInstallable: nixBuild, downloadRelease: downloadRelease, downloadImage: downloadBaseImage}
	fs := flag.NewFlagSet("provision", flag.ContinueOnError)
	fs.Usage = func() { fmt.Fprint(os.Stderr, provisionUsage) }
	fs.StringVar(&o.image, "image", "", "")
	fs.StringVar(&o.apk, "apk", "", "")
	fs.StringVar(&o.serial, "serial", "", "")
	fs.BoolVar(&o.debug, "debug", false, "")
	fs.StringVar(&o.pkgID, "package", "", "")
	fs.BoolVar(&o.replace, "replace", false, "")
	fs.BoolVar(&o.noNetwork, "no-network", false, "")
	fs.BoolVar(&o.noStart, "no-start", false, "")
	fs.BoolVar(&o.force, "force", false, "")
	fs.IntVar(&o.memoryMB, "memory", 0, "")
	fs.StringVar(&o.cpus, "cpus", "", "")
	fs.Func("inject", "", func(v string) error {
		guest, src, ok := strings.Cut(v, "=")
		if !ok || guest == "" || src == "" {
			return fmt.Errorf("--inject %q: want <guest path>=<file|->", v)
		}
		o.injects = append(o.injects, image.Injection{Guest: guest, Source: src, Mode: 0o600})
		return nil
	})
	fs.Func("mode", "", func(v string) error {
		if len(o.injects) == 0 {
			return errors.New("--mode must follow an --inject")
		}
		m, err := strconv.ParseUint(v, 8, 32)
		if err != nil || m > 0o7777 {
			return fmt.Errorf("--mode %q: want an octal mode", v)
		}
		o.injects[len(o.injects)-1].Mode = os.FileMode(m)
		return nil
	})
	if err := fs.Parse(args); err != nil {
		return nil, err
	}
	if fs.NArg() > 0 {
		fs.Usage()
		return nil, errUsage
	}
	if _, err := targetPackage(o.debug, o.pkgID); err != nil {
		return nil, fmt.Errorf("provision: %w", err)
	}
	if o.pkg() != releasePackage && o.apk == "" {
		// Releases are of the release app; granting another one would fail after the install.
		return nil, errors.New("--debug and --package need --apk with that app's build")
	}
	if o.cpus != "" && o.cpus != "one" && o.cpus != "all" {
		return nil, fmt.Errorf("--cpus %q: want one or all", o.cpus)
	}
	if o.memoryMB != 0 && o.memoryMB < 512 {
		return nil, fmt.Errorf("--memory %d: at least 512", o.memoryMB)
	}
	stdinUses := 0
	for _, in := range o.injects {
		if in.Source == "-" {
			stdinUses++
		}
	}
	if stdinUses > 1 {
		return nil, errors.New("only one --inject can read stdin")
	}
	return o, nil
}

func (o *provisionOpts) pkg() string {
	pkg, _ := targetPackage(o.debug, o.pkgID)
	return pkg
}

func (o *provisionOpts) logf(format string, args ...any) {
	fmt.Fprintf(o.log, "provision: "+format+"\n", args...)
}

func runProvision(args []string) error {
	o, err := parseProvision(args)
	if err != nil {
		return err
	}
	return o.run()
}

// cleanups undoes what a provision left: temp files, among them injected
// secrets (a host key), and the phone's chunk. They run once, in reverse.
type cleanups struct {
	mu  sync.Mutex
	fns []func()
}

func (c *cleanups) add(f func()) {
	c.mu.Lock()
	c.fns = append(c.fns, f)
	c.mu.Unlock()
}

func (c *cleanups) run() {
	c.mu.Lock()
	fns := c.fns
	c.fns = nil
	c.mu.Unlock()
	for i := len(fns) - 1; i >= 0; i-- {
		fns[i]()
	}
}

func (o *provisionOpts) run() error {
	if o.apk != "" {
		if err := checkAPKPackage(o.apk, o.pkg()); err != nil {
			return err
		}
	}
	dev := adb.Device{Serial: o.serial}
	if state, err := dev.State(); err != nil || state != "device" {
		return fmt.Errorf("no usable adb device (state %q): %v", state, err)
	}
	if err := o.checkDevice(dev); err != nil {
		return err
	}

	o.cleanups = &cleanups{}
	defer o.cleanups.run()
	// Ctrl-C mustn't leave a secret behind, whenever it comes.
	sig := make(chan os.Signal, 1)
	signal.Notify(sig, os.Interrupt, syscall.SIGTERM)
	defer signal.Stop(sig)
	go func() {
		if _, ok := <-sig; ok {
			o.logf("interrupted; cleaning up")
			o.cleanups.run()
			os.Exit(130)
		}
	}()

	prov := provider{dev: dev, authority: o.pkg() + ".provision"}
	// Before any image work and the install: replacing the app kills its
	// process, and with it a running VM, which would then look stopped.
	// An app whose provider doesn't answer is left to the check after the install.
	if _, err := dev.Shell("pm path " + o.pkg()); err == nil {
		if st, err := prov.call("status", ""); err == nil {
			if err := o.refuse(st); err != nil {
				return err
			}
		}
	}

	img, err := o.prepareImage()
	if err != nil {
		return err
	}

	apk := o.apk
	if apk == "" {
		tmp, err := os.MkdirTemp("", "pocketnix-apk-")
		if err != nil {
			return err
		}
		o.cleanups.add(func() { os.RemoveAll(tmp) })
		apk = filepath.Join(tmp, "pocketnix.apk")
		o.logf("downloading the release APK for %s", version)
		if err := o.downloadRelease(version, apk); err != nil {
			return fmt.Errorf("%w (pass --apk to install a local build)", err)
		}
	}
	if o.apk != "" || !o.keepInstalled(dev, apk) {
		o.logf("installing %s", apk)
		if _, err := dev.Run("install", "-r", "-g", apk); err != nil {
			return fmt.Errorf("%w\n%s", err, signatureHint)
		}
	}
	for _, p := range avfPermissions {
		if _, err := dev.Shell("pm grant " + o.pkg() + " " + p); err != nil {
			return err
		}
	}
	o.logf("granted %s", strings.Join(avfPermissions, ", "))

	st, err := prov.call("status", "")
	if err != nil {
		return err
	}
	if err := o.refuse(st); err != nil {
		return err
	}
	// An app that predates checkpoints says nothing of one.
	if o.replace && st["checkpoint"] == "true" {
		o.logf("the phone keeps its checkpoint of the old disk, which goes on taking space; Discard changes under Checkpoint, behind the guest's row in ⋮, goes back to it, and Keep changes deletes it")
	}
	if err := o.upload(dev, prov, img); err != nil {
		return err
	}
	commitArg := ""
	if o.replace {
		commitArg = "replace"
	}
	// `content write` can exit 0 when the provider failed (a full /data): the
	// provider checks the whole image against this before it becomes the disk.
	sum, err := fileSHA256(img)
	if err != nil {
		return err
	}
	o.logf("verifying the image on the phone")
	if _, err := prov.call("commit", commitArg, "sha256:s:"+sum); err != nil {
		return err
	}
	o.logf("disk image in place")

	if o.noStart {
		return nil
	}
	_, err = amStart(dev, o.pkg(), actionStart, o.startExtras()...)
	if err == nil {
		o.logf("started the VM (network %t)", !o.noNetwork)
	}
	return err
}

// keepInstalled reports whether the installed app is at least as new as the
// release APK at apk, and says it keeps that one. A prerelease from main
// (Obtainium's, say) is newer, and Android refuses the release over it as a
// downgrade; the same build again would only make adb, not its updater, the
// installer. Anything unreadable leaves it to the install.
func (o *provisionOpts) keepInstalled(dev adb.Device, apk string) bool {
	m, err := readAPKManifest(apk)
	if err != nil || m.versionCode == nil {
		return false
	}
	installed, _ := installedBuild(dev, o.pkg())
	if installed == nil || *installed < *m.versionCode {
		return false
	}
	o.logf("keeping the installed app (version code %d), not older than the release's (%d)", *installed, *m.versionCode)
	return true
}

// checkDevice runs doctor's shell probe and logs its reasons. It refuses a
// fail verdict, which saves pushing an image the phone can't boot, unless --force.
func (o *provisionOpts) checkDevice(dev adb.Device) error {
	v := shellVerdict(probeDevice(dev), probeAVF(dev))
	if v.Level == levelFail && !o.force {
		return fmt.Errorf("this phone can't run the VM under AVF (%s); for emulation use setup in the app, or --force to continue provisioning", plainText(strings.Join(v.Reasons, "; ")))
	}
	for _, reason := range v.Reasons {
		o.logf("%s", plainText(reason))
	}
	return nil
}

// refuse turns a status answer that shows a running VM, which the app also
// reports while it works on the disk itself, or a disk without --replace, into
// an error.
func (o *provisionOpts) refuse(st map[string]string) error {
	if st["running"] == "true" {
		return errors.New("the VM is running, or the app is at work on its disk; stop it in the app or let that finish first (installing the app would kill it)")
	}
	if st["disk"] == "true" && !o.replace {
		return errors.New("the phone already has a disk image; --replace destroys it and everything in the guest")
	}
	return nil
}

// startExtras are the hardware flags to start the VM with.
func (o *provisionOpts) startExtras() []string {
	extras := []string{fmt.Sprintf("--ez network %t", !o.noNetwork)}
	if o.memoryMB != 0 {
		extras = append(extras, fmt.Sprintf("--ei memoryMb %d", o.memoryMB))
	}
	if o.cpus != "" {
		extras = append(extras, fmt.Sprintf("--ei cpus %d", map[string]int{"one": 1, "all": 0}[o.cpus]))
	}
	return extras
}

// prepareImage resolves the image and, with injections, makes an edited copy.
func (o *provisionOpts) prepareImage() (string, error) {
	img, err := o.resolveImage()
	if err != nil {
		return "", err
	}
	if len(o.injects) == 0 {
		return img, nil
	}
	tmp, err := os.MkdirTemp("", "pocketnix-image-")
	if err != nil {
		return "", err
	}
	// Inject stages its sources beside the copy, so this covers them too.
	o.cleanups.add(func() { os.RemoveAll(tmp) })
	cp := filepath.Join(tmp, "disk.img")
	o.logf("copying %s to inject %d file(s)", img, len(o.injects))
	if err := image.CopySparse(cp, img); err != nil {
		return "", err
	}
	if err := image.Inject(cp, o.injects, o.stdin); err != nil {
		return "", err
	}
	return cp, nil
}

var bareConfiguration = regexp.MustCompile(`#nixosConfigurations\.("[^"]+"|[^."]+)$`)

// imageInstallable turns `<flake>#nixosConfigurations.<host>` into that
// host's image as this machine assembles it: the guest system's own
// assembly fails under binfmt.
func imageInstallable(p string) string { return imageInstallableOn(p, runtime.GOOS, runtime.GOARCH) }

func imageInstallableOn(p, goos, goarch string) string {
	if !bareConfiguration.MatchString(p) {
		return p
	}
	arch := map[string]string{"amd64": "x86_64", "arm64": "aarch64"}[goarch]
	if arch == "" || (goos != "linux" && goos != "darwin") {
		return p
	}
	// The image is assembled on Linux only: a Mac's nix hands this to its
	// Linux builder of the same architecture.
	return p + ".config.system.build.pocketnixImage." + arch + "-linux"
}

// resolveImage accepts an image file, a directory holding one (a Nix build
// result), or an installable to build.
func (o *provisionOpts) resolveImage() (string, error) {
	p := o.image
	if p == "" {
		tmp, err := os.MkdirTemp("", "pocketnix-base-")
		if err != nil {
			return "", err
		}
		o.cleanups.add(func() { os.RemoveAll(tmp) })
		p = filepath.Join(tmp, "disk.img")
		o.logf("downloading the base image of release %s", version)
		return p, o.downloadImage(version, p)
	}
	if _, err := os.Stat(p); err != nil {
		p = imageInstallable(p)
		o.logf("building %s", p)
		if p, err = o.resolveInstallable(p); err != nil {
			return "", err
		}
	}
	fi, err := os.Stat(p)
	if err != nil {
		return "", err
	}
	if !fi.IsDir() {
		return p, nil
	}
	var found []string
	for _, pat := range []string{"*.raw", "*.img"} {
		m, _ := filepath.Glob(filepath.Join(p, pat))
		found = append(found, m...)
	}
	if len(found) != 1 {
		return "", fmt.Errorf("%s: want exactly one *.raw or *.img image, found %d", p, len(found))
	}
	return found[0], nil
}

func nixBuild(installable string) (string, error) {
	var out bytes.Buffer
	cmd := exec.Command("nix", "build", "--no-link", "--print-out-paths", installable)
	cmd.Stdout, cmd.Stderr = &out, os.Stderr
	if err := cmd.Run(); err != nil {
		return "", fmt.Errorf("nix build %s: %w", installable, err)
	}
	return strings.TrimSpace(out.String()), nil
}

// releaseURL is where release version publishes the asset that format names.
func releaseURL(format, version string) string {
	return fmt.Sprintf(protocol.ReleaseURLFormat, version) + fmt.Sprintf(format, version)
}

func downloadRelease(version, dst string) error {
	if version == "dev" || version == "0.0.0" {
		return fmt.Errorf("this CLI (%s) has no release APK", version)
	}
	url := releaseURL(protocol.ReleaseAPKFormat, version)
	resp, err := http.Get(url)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("GET %s: %s", url, resp.Status)
	}
	f, err := os.Create(dst)
	if err != nil {
		return err
	}
	if _, err := io.Copy(f, resp.Body); err != nil {
		f.Close()
		return err
	}
	if err := f.Close(); err != nil {
		return err
	}
	// On a fresh phone, adb would install anything; the pin is what makes it ours.
	if err := checkReleaseSigner(dst, releaseCertSHA256); err != nil {
		return fmt.Errorf("refusing %s: %w", url, err)
	}
	return nil
}

// downloadBaseImage fetches release version's base image (gzipped, as
// .github/workflows/release.yml publishes it) into dst, checking it against
// its published sha256 and leaving zero blocks as holes.
func downloadBaseImage(version, dst string) error {
	if version == "dev" || version == "0.0.0" {
		return fmt.Errorf("this CLI (%s) has no release image; pass --image", version)
	}
	base := releaseURL(protocol.ReleaseBaseImageFormat, version)
	sum, err := httpText(base + protocol.ReleaseSumSuffix)
	if err != nil {
		return err
	}
	want, _, _ := strings.Cut(strings.TrimSpace(sum), " ")
	resp, err := http.Get(base)
	if err != nil {
		return err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return fmt.Errorf("GET %s: %s", base, resp.Status)
	}
	h := sha256.New()
	if err := gunzipSparse(dst, io.TeeReader(resp.Body, h)); err != nil {
		return err
	}
	if got := hex.EncodeToString(h.Sum(nil)); got != strings.ToLower(want) {
		return fmt.Errorf("%s doesn't match its checksum", base)
	}
	return nil
}

func httpText(url string) (string, error) {
	resp, err := http.Get(url)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return "", fmt.Errorf("GET %s: %s", url, resp.Status)
	}
	b, err := io.ReadAll(io.LimitReader(resp.Body, 4096))
	return string(b), err
}

// gunzipSparse writes the gzip stream r to dst, seeking over zero blocks.
func gunzipSparse(dst string, r io.Reader) error {
	zr, err := gzip.NewReader(r)
	if err != nil {
		return err
	}
	f, err := os.Create(dst)
	if err != nil {
		return err
	}
	buf := make([]byte, 1<<20)
	var at int64
	for {
		n, err := io.ReadFull(zr, buf)
		if n > 0 {
			if bytes.Count(buf[:n], []byte{0}) == n {
				_, werr := f.Seek(int64(n), io.SeekCurrent)
				err = cmp.Or(werr, err)
			} else if _, werr := f.Write(buf[:n]); werr != nil {
				err = werr
			}
			at += int64(n)
		}
		if err == io.EOF || err == io.ErrUnexpectedEOF {
			break
		}
		if err != nil {
			f.Close()
			return err
		}
	}
	// A zero tail is only a length.
	if err := f.Truncate(at); err != nil {
		f.Close()
		return err
	}
	return f.Close()
}

// upload sends the image in chunks, skipping all-zero ones: the app sizes
// the file sparse first, and most of an image is empty ESP and free space.
func (o *provisionOpts) upload(dev adb.Device, prov provider, img string) error {
	f, err := os.Open(img)
	if err != nil {
		return err
	}
	defer f.Close()
	fi, err := f.Stat()
	if err != nil {
		return err
	}
	if _, err := prov.call("begin", strconv.FormatInt(fi.Size(), 10)); err != nil {
		return err
	}
	tmp, err := os.CreateTemp("", "pocketnix-chunk-")
	if err != nil {
		return err
	}
	o.cleanups.add(func() { os.Remove(tmp.Name()) })
	tmp.Close()
	o.cleanups.add(func() { dev.Shell("rm -f " + deviceChunk) })

	buf := make([]byte, chunkSize)
	zero := make([]byte, chunkSize)
	var sent int64
	for off := int64(0); off < fi.Size(); off += chunkSize {
		n, err := f.ReadAt(buf, off)
		if err != nil && err != io.EOF {
			return err
		}
		if bytes.Equal(buf[:n], zero[:n]) {
			continue
		}
		if err := os.WriteFile(tmp.Name(), buf[:n], 0o600); err != nil {
			return err
		}
		// Images compress about 4x; zstd costs the least CPU on both ends.
		if _, err := dev.Run("push", "-z", "zstd", tmp.Name(), deviceChunk); err != nil {
			return err
		}
		uri := fmt.Sprintf("content://%s/disk?offset=%d", prov.authority, off)
		if _, err := dev.Shell("content write --uri " + adb.ShellQuote(uri) + " < " + deviceChunk); err != nil {
			return err
		}
		sent += int64(n)
		o.logf("pushed %d/%d MiB", (off+int64(n))>>20, fi.Size()>>20)
	}
	o.logf("pushed %d MiB of data (the rest is zeros)", sent>>20)
	return nil
}

// provider is one of the app's ContentProviders that only the adb shell user
// may call.
type provider struct {
	dev       adb.Device
	authority string
}

var bundleField = regexp.MustCompile(`(\w+)=([^,}]*)`)

// call runs a provider method and returns its result bundle; a bundle with
// an "error" key is returned as an error. Each extra is `content`'s
// <key>:<type>:<value>, e.g. "input:s:ls".
func (p provider) call(method, arg string, extras ...string) (map[string]string, error) {
	cmd := fmt.Sprintf("content call --uri content://%s --method %s", p.authority, method)
	if arg != "" {
		cmd += " --arg " + adb.ShellQuote(arg)
	}
	for _, e := range extras {
		cmd += " --extra " + adb.ShellQuote(e)
	}
	out, err := p.dev.Shell(cmd)
	if err != nil {
		return nil, err
	}
	i := strings.Index(out, "Bundle[")
	if i < 0 {
		return nil, fmt.Errorf("provider %s: unexpected output %q", method, out)
	}
	bundle := out[i:]
	// An error message may hold commas; it runs to the bundle's end.
	if j := strings.Index(bundle, "error="); j >= 0 {
		msg := bundle[j+len("error="):]
		if k := strings.LastIndex(msg, "}]"); k >= 0 {
			msg = msg[:k]
		}
		return nil, fmt.Errorf("provider %s: %s", method, strings.TrimSpace(msg))
	}
	res := map[string]string{}
	for _, m := range bundleField.FindAllStringSubmatch(bundle, -1) {
		res[m[1]] = strings.TrimSpace(m[2])
	}
	return res, nil
}
