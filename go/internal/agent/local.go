package agent

import (
	"bufio"
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"math/rand/v2"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strconv"
	"strings"
	"time"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// A managed guest rebuilds its own flake (pocketnix.guest.managed): the app
// writes its pocketnix.json and may pin its pocketnix release, a check
// evaluates it and plans the build, and an apply builds and switches.

// selectionsFile is the app's part of a managed guest's flake.
const selectionsFile = "pocketnix.json"

// evalTimeout bounds one evaluation of the guest's system.
const evalTimeout = 30 * time.Minute

var (
	semver   = regexp.MustCompile(`^[0-9]+\.[0-9]+\.[0-9]+$`)
	userName = regexp.MustCompile("^" + protocol.UserNamePattern + "$")
	// pinLine is the seeded flake.nix's pocketnix input; a flake.nix without
	// it isn't pinned by the app. The other side is nix/managed/flake.nix.
	pinLine = regexp.MustCompile(`(inputs\.pocketnix\.url\s*=\s*"` + regexp.QuoteMeta(protocol.ReleaseFlakePrefix) + `)([^"]*)(")`)
)

// Options are an update-check's or update-apply's.
type Options struct {
	// Pin is the pocketnix release a managed guest's flake moves to.
	Pin string
	// AllowBuilds lets an apply build what its plan lists.
	AllowBuilds bool
}

// localCheck is what a check of the guest's own flake found, kept for the
// apply that follows it while the flake doesn't change.
type localCheck struct {
	pin, stamp string
	drv, out   string
	plan       protocol.Plan
}

// selections writes the request's selections, if any, and answers with the
// ones in force.
func (u *Updater) selections(req protocol.Request) (any, error) {
	changed := false
	if req.Selections != nil {
		var err error
		if changed, err = u.WriteSelections(*req.Selections); err != nil {
			return nil, err
		}
	}
	sel, err := u.ReadSelections()
	sel.Changed = changed
	return sel, err
}

// WriteSelections writes a managed guest's pocketnix.json, for its next
// rebuild. It reports whether the file changed.
func (u *Updater) WriteSelections(s protocol.Selections) (bool, error) {
	u.mu.Lock()
	m := u.cfg.managed
	u.mu.Unlock()
	if m == nil {
		return false, protocol.Errorf(protocol.CodeDisabled, "this guest isn't managed by the phone")
	}
	if s.User != "" && !userName.MatchString(s.User) {
		return false, protocol.Errorf(protocol.CodeInvalid, "user %q is not a valid user name", s.User)
	}
	services := map[string]bool{}
	for name, on := range s.Services {
		if !slices.Contains(protocol.Services, name) {
			return false, protocol.Errorf(protocol.CodeInvalid, "unknown service %q", name)
		}
		if on {
			services[name] = true
		}
	}
	if s.KeepGenerations < 0 {
		return false, protocol.Errorf(protocol.CodeInvalid, "keepGenerations %d is negative", s.KeepGenerations)
	}
	b, err := json.MarshalIndent(protocol.Selections{User: s.User, Services: services, KeepGenerations: s.KeepGenerations}, "", "  ")
	if err != nil {
		return false, err
	}
	b = append(b, '\n')
	path := filepath.Join(m.Flake, selectionsFile)
	if old, err := os.ReadFile(path); err == nil && bytes.Equal(old, b) {
		return false, nil
	}
	tmp := path + ".tmp"
	if err := os.WriteFile(tmp, b, 0o644); err != nil {
		return false, err
	}
	return true, os.Rename(tmp, path)
}

// ReadSelections returns a managed guest's pocketnix.json.
func (u *Updater) ReadSelections() (protocol.Selections, error) {
	u.mu.Lock()
	m := u.cfg.managed
	u.mu.Unlock()
	s := protocol.Selections{Type: protocol.TypeSelections, Services: map[string]bool{}}
	if m == nil {
		return s, protocol.Errorf(protocol.CodeDisabled, "this guest isn't managed by the phone")
	}
	b, err := os.ReadFile(filepath.Join(m.Flake, selectionsFile))
	if err != nil {
		return s, err
	}
	if err := json.Unmarshal(b, &s); err != nil {
		return s, fmt.Errorf("%s: %w", selectionsFile, err)
	}
	s.Type = protocol.TypeSelections
	if s.Services == nil {
		s.Services = map[string]bool{}
	}
	return s, nil
}

// localTarget evaluates the guest's flake, pinned to o.Pin when set, and
// plans realising it. It returns the system's store path.
func (u *Updater) localTarget(c UpdatesConfig, o Options) (string, error) {
	m := c.managed
	if o.Pin != "" && !semver.MatchString(o.Pin) {
		return "", protocol.Errorf(protocol.CodeInvalid, "pin %q is not a release version", o.Pin)
	}
	override, err := pinOverride(m.Flake, o.Pin)
	if err != nil {
		return "", err
	}
	if o.Pin != "" && override == nil {
		u.logf("flake.nix doesn't pin a pocketnix release: not moving it to %s", o.Pin)
		o.Pin = ""
	}
	stamp, err := flakeStamp(m.Flake)
	if err != nil {
		return "", err
	}
	u.logf("evaluating %s", m.Flake)
	args := append([]string{"eval", "--raw", "--no-write-lock-file",
		fmt.Sprintf("path:%s#nixosConfigurations.%s.config.system.build.toplevel.drvPath", m.Flake, m.Attr)}, override...)
	var out strings.Builder
	if err := u.runArgv(evalTimeout, &out, u.throttled(m, "", u.Nix, nixArgs(args...)...)); err != nil {
		return "", err
	}
	drv := strings.TrimSpace(out.String())
	if !strings.HasSuffix(drv, ".drv") || !strings.HasPrefix(drv, u.StoreDir+"/") {
		return "", fmt.Errorf("evaluated to %q, not a derivation", drv)
	}
	drvs, err := u.showDerivations(drv)
	if err != nil {
		return "", err
	}
	path := drvs[drv].out
	if path == "" {
		return "", fmt.Errorf("%s has no out", drv)
	}
	plan := protocol.Plan{Builds: []string{}}
	if path != resolve(u.Current) {
		if plan, err = u.plan(m, "", drv+"^*"); err != nil {
			return "", err
		}
	}
	u.mu.Lock()
	u.local = &localCheck{pin: o.Pin, stamp: stamp, drv: drv, out: path, plan: plan}
	u.mu.Unlock()
	return path, nil
}

// localFetch builds the system the last check planned, after checking it
// again when the flake changed since.
func (u *Updater) localFetch(c UpdatesConfig, o Options, path string) error {
	u.mu.Lock()
	lc := u.local
	u.mu.Unlock()
	stamp, err := flakeStamp(c.managed.Flake)
	if err != nil {
		return err
	}
	if lc == nil || lc.out != path || lc.stamp != stamp || lc.pin != o.Pin {
		return errors.New("the flake changed since the check: check again")
	}
	if len(lc.plan.Builds) > 0 && !o.AllowBuilds {
		u.block(lc.plan)
		return protocol.Errorf(protocol.CodeNeedsBuilds, "would build on the phone: %s", strings.Join(lc.plan.Builds, ", "))
	}
	u.logf("building %s", lc.drv)
	return u.runArgv(fetchTimeout, nil, u.throttled(c.managed, "", u.NixStore, "--realise", lc.drv))
}

// moveFlake moves the flake to what the last check evaluated: its release in
// flake.nix, and the lock file. A failure is only logged: the next check that
// finds the system up to date tries again (followPin).
func (u *Updater) moveFlake(c UpdatesConfig) {
	u.mu.Lock()
	lc := u.local
	u.mu.Unlock()
	if lc != nil && lc.pin != "" {
		if err := writePin(c.managed.Flake, lc.pin); err != nil {
			u.logf("flake.nix wasn't moved to %s: %v", lc.pin, err)
			return
		}
	}
	u.lockFlake(c.managed)
}

// followPin brings a flake left behind the running system, which is release
// pin's, up to it. The lock file too, which root owns: a nixos-rebuild run as
// the user can't. It leaves a flake alone that names no release or a newer one.
func (u *Updater) followPin(m *ManagedConfig, pin string) {
	b, err := os.ReadFile(filepath.Join(m.Flake, "flake.nix"))
	if err != nil {
		u.logf("%v", err)
		return
	}
	l := pinLine.FindSubmatch(b)
	if l == nil || !semver.MatchString(pin) || !semver.Match(l[2]) {
		return
	}
	switch old := string(l[2]); compareReleases(old, pin) {
	case 1:
		return
	case -1:
		if err := writePin(m.Flake, pin); err != nil {
			u.logf("flake.nix wasn't moved to %s: %v", pin, err)
			return
		}
		u.logf("moved flake.nix from %s to %s, the running system's release", old, pin)
	}
	u.lockFlake(m)
}

func (u *Updater) lockFlake(m *ManagedConfig) {
	if err := u.runArgv(evalTimeout, nil, u.throttled(m, "", u.Nix, nixArgs("flake", "lock", "path:"+m.Flake)...)); err != nil {
		u.logf("the flake's lock wasn't updated: %v", err)
	}
}

// compareReleases orders two versions that semver matches.
func compareReleases(a, b string) int {
	parts := func(v string) (n []int) {
		for p := range strings.SplitSeq(v, ".") {
			i, _ := strconv.Atoi(p)
			n = append(n, i)
		}
		return n
	}
	return slices.Compare(parts(a), parts(b))
}

// writePin sets the release flake.nix pins, if it pins one.
func writePin(flake, pin string) error {
	p := filepath.Join(flake, "flake.nix")
	b, err := os.ReadFile(p)
	if err != nil {
		return err
	}
	b = pinLine.ReplaceAll(b, []byte("${1}"+pin+"${3}"))
	if err := os.WriteFile(p+".tmp", b, 0o644); err != nil {
		return err
	}
	return os.Rename(p+".tmp", p)
}

// pinOverride returns the --override-input that evaluates the flake at
// release pin, nil when it already is or doesn't pin one.
func pinOverride(flake, pin string) ([]string, error) {
	if pin == "" {
		return nil, nil
	}
	b, err := os.ReadFile(filepath.Join(flake, "flake.nix"))
	if err != nil {
		return nil, err
	}
	m := pinLine.FindSubmatch(b)
	if m == nil {
		return nil, nil
	}
	if string(m[2]) == pin {
		return []string{}, nil
	}
	return []string{"--override-input", "pocketnix", protocol.ReleaseFlakePrefix + pin}, nil
}

// flakeStamp fingerprints the flake's files, so an apply can tell that the
// flake is still what its check evaluated.
func flakeStamp(dir string) (string, error) {
	h := sha256.New()
	err := filepath.WalkDir(dir, func(p string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if d.IsDir() && d.Name() == ".git" {
			return filepath.SkipDir
		}
		if fi, err := d.Info(); err == nil && !d.IsDir() {
			fmt.Fprintf(h, "%s %d %d\n", p, fi.Size(), fi.ModTime().UnixNano())
		}
		return nil
	})
	return hex.EncodeToString(h.Sum(nil)), err
}

// plan dry-runs realising installables, as user (empty: root).
func (u *Updater) plan(m *ManagedConfig, user string, installables ...string) (protocol.Plan, error) {
	plan := protocol.Plan{Builds: []string{}}
	args := nixArgs(append([]string{"build", "--dry-run", "--no-link"}, installables...)...)
	_, report, err := u.capture(evalTimeout, u.throttled(m, user, u.Nix, args...))
	if err != nil {
		return plan, err
	}
	toBuild, download := parseDryRun(report)
	plan.Download = download
	if len(toBuild) == 0 {
		return plan, nil
	}
	drvs, err := u.showDerivations(toBuild...)
	if err != nil {
		return plan, err
	}
	for _, d := range toBuild {
		if drvs[d].compiles {
			plan.Builds = append(plan.Builds, drvName(d))
		}
	}
	slices.Sort(plan.Builds)
	return plan, nil
}

var (
	dryRunBuilt   = regexp.MustCompile(`^(this derivation|these \d+ derivations) will be built:$`)
	dryRunFetched = regexp.MustCompile(`^(this path|these \d+ paths) will be fetched \(([\d.]+) ([KMGT]?i?B) download`)
)

// parseDryRun reads `nix build --dry-run`'s report: the derivations it
// would build, and the bytes it would download.
func parseDryRun(out string) (drvs []string, download int64) {
	inBuilt := false
	sc := bufio.NewScanner(strings.NewReader(out))
	for sc.Scan() {
		line := sc.Text()
		if strings.HasPrefix(line, "  ") {
			if p := strings.TrimSpace(line); inBuilt && strings.HasSuffix(p, ".drv") {
				drvs = append(drvs, p)
			}
			continue
		}
		inBuilt = dryRunBuilt.MatchString(line)
		if m := dryRunFetched.FindStringSubmatch(line); m != nil {
			download = parseSize(m[2], m[3])
		}
	}
	return drvs, download
}

func parseSize(n, unit string) int64 {
	f, _ := strconv.ParseFloat(n, 64)
	shift := map[string]uint{"B": 0, "KiB": 10, "MiB": 20, "GiB": 30, "TiB": 40}[unit]
	return int64(f * float64(int64(1)<<shift))
}

// drvName is a derivation's name: its store path without hash and ".drv".
func drvName(drv string) string {
	base := strings.TrimSuffix(filepath.Base(drv), ".drv")
	if _, name, ok := strings.Cut(base, "-"); ok {
		return name
	}
	return base
}

type drvInfo struct {
	out string
	// compiles is a derivation that builds a package from source, not
	// configuration (writeText, runCommand and their kin).
	compiles bool
}

// showDerivations reads derivations' out paths and what they build.
func (u *Updater) showDerivations(drvs ...string) (map[string]drvInfo, error) {
	info := map[string]drvInfo{}
	for chunk := range slices.Chunk(drvs, 200) {
		out, _, err := u.capture(envTimeout, opCmd{argv: append([]string{u.Nix}, nixArgs(append([]string{"derivation", "show"}, chunk...)...)...)})
		if err != nil {
			return nil, err
		}
		var shown struct {
			Derivations map[string]json.RawMessage `json:"derivations"`
		}
		all := map[string]json.RawMessage{}
		// Nix 2.33 wraps the map and drops the store directory from its keys.
		if err := json.Unmarshal([]byte(out), &shown); err == nil && shown.Derivations != nil {
			all = shown.Derivations
		} else if err := json.Unmarshal([]byte(out), &all); err != nil {
			return nil, fmt.Errorf("nix derivation show: %w", err)
		}
		for k, raw := range all {
			var d struct {
				Env     map[string]string `json:"env"`
				Outputs map[string]struct {
					Path string `json:"path"`
				} `json:"outputs"`
			}
			if err := json.Unmarshal(raw, &d); err != nil {
				return nil, fmt.Errorf("nix derivation show %s: %w", k, err)
			}
			info[u.storePathOf(k)] = drvInfo{out: u.storePathOf(d.Outputs["out"].Path), compiles: compiles(d.Env)}
		}
	}
	return info, nil
}

func (u *Updater) storePathOf(p string) string {
	if p == "" || filepath.IsAbs(p) {
		return p
	}
	return filepath.Join(u.StoreDir, p)
}

// compiles tells a package built from source from a derivation that only
// writes configuration: those have no source, or say they're cheap.
func compiles(env map[string]string) bool {
	attrs := env
	if j, ok := env["__json"]; ok {
		var structured map[string]any
		if json.Unmarshal([]byte(j), &structured) == nil {
			attrs = map[string]string{}
			for k, v := range structured {
				if b, ok := v.(bool); ok {
					attrs[k] = map[bool]string{true: "1", false: ""}[b]
				} else if v != nil {
					attrs[k] = fmt.Sprint(v)
				}
			}
		}
	}
	if attrs["preferLocalBuild"] == "1" {
		return false
	}
	if v, ok := attrs["allowSubstitutes"]; ok && v == "" {
		return false
	}
	return attrs["src"] != "" || attrs["srcs"] != ""
}

func nixArgs(args ...string) []string {
	return append([]string{"--extra-experimental-features", "nix-command flakes"}, args...)
}

// opCmd is a command line and the transient unit it runs in, if any.
type opCmd struct {
	argv []string
	unit string
}

// throttled is the command running name under the managed guest's CPU
// quota, as user when set; without systemd-run (tests) it's name itself.
func (u *Updater) throttled(m *ManagedConfig, user, name string, args ...string) opCmd {
	if u.SystemdRun == "" {
		return opCmd{argv: append([]string{name}, args...)}
	}
	unit := fmt.Sprintf("pocketnix-op-%x", rand.Uint64())
	run := []string{u.SystemdRun, "--unit=" + unit, "--pipe", "--wait", "--collect", "--quiet", "--service-type=exec", "-p", "Nice=19", "-p", "IOSchedulingClass=idle"}
	if m != nil && m.CPUQuota != "" {
		run = append(run, "-p", "CPUQuota="+m.CPUQuota)
	}
	if user != "" {
		run = append(run, "--uid="+user)
	} else {
		run = append(run, "-E", "HOME=/root")
	}
	return opCmd{argv: append(append(run, "--", name), args...), unit: unit}
}

// capture runs a command and returns its stdout and stderr, logging stderr
// only when it fails.
func (u *Updater) capture(timeout time.Duration, c opCmd) (stdout, stderr string, err error) {
	ctx, cancel := context.WithTimeout(u.opContext(), timeout)
	defer cancel()
	argv := c.argv
	cmd := u.command(ctx, c.unit, argv[0], argv[1:]...)
	var out, errb bytes.Buffer
	cmd.Stdout, cmd.Stderr = &out, &errb
	if err := cmd.Run(); err != nil {
		lines := strings.Split(strings.TrimSpace(errb.String()), "\n")
		for _, l := range lines[max(0, len(lines)-10):] {
			u.logf("%s", l)
		}
		return "", "", fmt.Errorf("%s: %w", filepath.Base(argv[0]), err)
	}
	return out.String(), errb.String(), nil
}

// runArgv is runCmd for an opCmd.
func (u *Updater) runArgv(timeout time.Duration, out io.Writer, c opCmd) error {
	return u.runIn(timeout, out, nil, c.unit, c.argv[0], c.argv[1:]...)
}

// block records what an operation stopped short of building.
func (u *Updater) block(p protocol.Plan) {
	u.mu.Lock()
	u.blocked = &p
	u.mu.Unlock()
}
