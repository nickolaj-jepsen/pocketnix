package agent

import (
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"time"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// File is the agent's config file, written by the NixOS module: the
// app-facing protocol.Config plus settings only the agent reads.
type File struct {
	protocol.Config
	// User runs PTY sessions; empty means the agent's own user.
	User string `json:"user,omitempty"`
	// Shell overrides the user's login shell from the passwd database.
	Shell string `json:"shell,omitempty"`
	// History overrides the shell history file the command palette reads;
	// empty picks the login shell's default.
	History string `json:"history,omitempty"`
	// DetachedTimeout is a Go duration after which a session nobody has
	// reattached is ended; empty or zero keeps it until its tab is closed.
	DetachedTimeout string `json:"detachedTimeout,omitempty"`
	detachedTimeout time.Duration
	Updates         UpdatesConfig `json:"updates"`
	// Share is where Android's share sheet delivers to.
	Share ShareConfig `json:"share"`
	// FilesRoot is the directory the app's file provider exposes; empty is
	// the session user's home.
	FilesRoot string `json:"filesRoot,omitempty"`

	Power PowerConfig `json:"power"`
	Host  HostConfig  `json:"host"`
	// HostFolders is where Android folders the app shares are mounted.
	HostFolders HostFoldersConfig `json:"hostFolders"`
	// GUISocket is the compositor's GUI socket: absolute, or relative to the
	// session user's runtime directory; empty is [protocol.GUISocket].
	GUISocket string `json:"guiSocket,omitempty"`
	// VideoSocket is the video bridge's handover socket, the same way; empty
	// is [protocol.VideoSocket].
	VideoSocket string `json:"videoSocket,omitempty"`
	// ForwardOffers is absent, and so off, in a config the module didn't write.
	ForwardOffers ForwardOffersConfig `json:"forwardOffers"`
	// Managed makes the guest rebuild its own flake (pocketnix.guest.managed).
	Managed *ManagedConfig `json:"managed,omitempty"`
	// AudioPipe is the FIFO the guest's sound is written to, in
	// [protocol.StreamAudio]'s format; empty refuses audio streams.
	AudioPipe string `json:"audioPipe,omitempty"`
	// Jobs are the units the app may start the VM for (pocketnix.guest.jobs).
	Jobs []JobConfig `json:"jobs,omitempty"`
}

// ForwardOffersConfig pushes the session user's TCP listeners to the app
// ([protocol.PortListeners]), which offers to forward them.
type ForwardOffersConfig struct {
	Enable bool `json:"enable"`
	// LAN has the app bind an allowed forward on 0.0.0.0, not 127.0.0.1.
	LAN bool `json:"lan"`
}

// ManagedConfig is a managed guest's: the flake it rebuilds and how.
type ManagedConfig struct {
	// Flake is the flake's directory, and Attr its nixosConfigurations entry.
	Flake string `json:"flake"`
	Attr  string `json:"attr"`
	// CPUQuota caps evaluation (systemd's CPUQuota=).
	CPUQuota string `json:"cpuQuota,omitempty"`
	// AdhocProfile is the profile run requests install into, relative to
	// the session user's home.
	AdhocProfile string `json:"adhocProfile"`
}

// JobConfig is one of the module's jobs (pocketnix.guest.jobs): the app gets
// it as a [protocol.Job], the unit stays here.
type JobConfig struct {
	Name       string   `json:"name"`
	Unit       string   `json:"unit"`
	Conditions []string `json:"conditions"`
	// MinInterval and MaxRuntime are Go durations.
	MinInterval string `json:"minInterval"`
	MaxRuntime  string `json:"maxRuntime"`

	limit time.Duration
}

// PowerConfig is how the guest keeps the phone awake.
type PowerConfig struct {
	WakeLocks WakeLocksConfig `json:"wakeLocks"`
}

// WakeLocksConfig turns the guest's logind sleep and idle inhibitors into
// the app's wake lock, except those whose who is in Ignore.
type WakeLocksConfig struct {
	Enable bool     `json:"enable"`
	Ignore []string `json:"ignore,omitempty"`
}

// HostConfig is what the guest takes from the phone's state.
type HostConfig struct {
	// TimeZone sets the guest's timezone to the phone's.
	TimeZone bool `json:"timeZone,omitempty"`
}

// HostFoldersConfig places the app's shared folders: each at
// <MountPoint>/<name>, MountPoint absolute or relative to the session
// user's home; empty is "Android".
type HostFoldersConfig struct {
	MountPoint string `json:"mountPoint,omitempty"`
}

// ShareConfig delivers shared text and files: into Directory, then (when
// set) running Command as the session user with the delivered file as its
// argument.
type ShareConfig struct {
	// Directory is absolute, or relative to the session user's home; empty is "Inbox".
	Directory string `json:"directory,omitempty"`
	Command   string `json:"command,omitempty"`
}

// UpdatesConfig names where updated systems come from (docs/updates.md). A check tries BuildHost, then Published.
type UpdatesConfig struct {
	BuildHost *BuildHost `json:"buildHost,omitempty"`
	Published *Published `json:"published,omitempty"`
	// CheckInterval is a Go duration between background checks; empty or
	// zero checks only when the app asks.
	CheckInterval string `json:"checkInterval,omitempty"`
	// KeepGenerations is how many generations besides the running, the booted
	// and the profile's own survive a prune; nil never prunes.
	KeepGenerations *int `json:"keepGenerations,omitempty"`
	// Disabled refuses everything that would change this machine's system or
	// store, with [protocol.CodeDisabled]: what a remote's agent sets, where
	// the machine isn't the phone's to update. Absent, they run as configured.
	Disabled bool `json:"disabled,omitempty"`

	interval time.Duration
	// hostname names the toplevel a source may answer (nixos-system-<hostname>-…).
	hostname string
	managed  *ManagedConfig
	// user owns the packages and the ad-hoc profile.
	user string
}

// BuildHost evaluates and builds the guest's system over ssh.
type BuildHost struct {
	// Host is the ssh destination ([user@]host); ssh_config supplies the rest.
	Host string `json:"host"`
	// Installable is what the build host builds: the toplevel of the guest's
	// nixosConfiguration.
	Installable string `json:"installable"`
	// SSHKey is the identity file ssh uses; empty leaves it to ssh.
	SSHKey string `json:"sshKey,omitempty"`
}

// Published is a URL whose body is a toplevel store path, which the guest
// substitutes from its binary caches.
type Published struct {
	URL string `json:"url"`
}

func (u *UpdatesConfig) sources() []string {
	var s []string
	if u.BuildHost != nil {
		s = append(s, protocol.SourceBuildHost)
	}
	if u.Published != nil {
		s = append(s, protocol.SourcePublished)
	}
	if u.managed != nil {
		s = append(s, protocol.SourceLocal)
	}
	return s
}

func (u *UpdatesConfig) normalize() error {
	if b := u.BuildHost; b != nil && (b.Host == "" || b.Installable == "") {
		return errors.New("updates.buildHost needs host and installable")
	}
	if p := u.Published; p != nil {
		// Whoever can change the answer picks the system the guest switches to.
		if !strings.HasPrefix(p.URL, "https://") {
			return fmt.Errorf("updates.published.url %q is not an https URL", p.URL)
		}
	}
	u.interval = 0
	if u.CheckInterval != "" {
		d, err := time.ParseDuration(u.CheckInterval)
		if err != nil || d < 0 {
			return fmt.Errorf("updates.checkInterval %q: want a duration such as 6h", u.CheckInterval)
		}
		u.interval = d
	}
	return nil
}

// LoadFile reads and validates a config file, filling Theme.FontSHA256 from
// the font file's contents.
func LoadFile(path string) (*File, error) {
	b, err := os.ReadFile(path)
	if err != nil {
		return nil, err
	}
	var f File
	if err := json.Unmarshal(b, &f); err != nil {
		return nil, fmt.Errorf("%s: %w", path, err)
	}
	if err := f.normalize(); err != nil {
		return nil, fmt.Errorf("%s: %w", path, err)
	}
	return &f, nil
}

func (f *File) normalize() error {
	f.Type = ""
	if f.Forwards == nil {
		f.Forwards = []protocol.Forward{}
	}
	for i, fw := range f.Forwards {
		if fw.GuestPort < 1 || fw.GuestPort > 65535 {
			return fmt.Errorf("forward %q: guest port %d out of range", fw.Name, fw.GuestPort)
		}
		if fw.HostPort == 0 {
			f.Forwards[i].HostPort = fw.GuestPort
		} else if fw.HostPort < 1 || fw.HostPort > 65535 {
			return fmt.Errorf("forward %q: host port %d out of range", fw.Name, fw.HostPort)
		}
		switch fw.Protocol {
		case "":
			f.Forwards[i].Protocol = protocol.ProtocolTCP
		case protocol.ProtocolTCP, protocol.ProtocolUDP:
		default:
			return fmt.Errorf("forward %q: protocol %q is neither tcp nor udp", fw.Name, fw.Protocol)
		}
	}
	f.detachedTimeout = 0
	if f.DetachedTimeout != "" {
		d, err := time.ParseDuration(f.DetachedTimeout)
		if err != nil || d < 0 {
			return fmt.Errorf("detachedTimeout %q: want a duration such as 12h", f.DetachedTimeout)
		}
		f.detachedTimeout = d
	}
	t := &f.Terminal
	if len(t.Profiles) == 0 {
		t.Profiles = []protocol.Profile{{Name: "shell"}}
	}
	if t.DefaultProfile == "" {
		t.DefaultProfile = t.Profiles[0].Name
	}
	if !slices.ContainsFunc(t.Profiles, func(p protocol.Profile) bool { return p.Name == t.DefaultProfile }) {
		return fmt.Errorf("default profile %q is not a profile", t.DefaultProfile)
	}
	if t.ExtraKeys == nil {
		t.ExtraKeys = [][]protocol.ExtraKey{}
	}
	if t.Theme.Colors == nil {
		t.Theme.Colors = map[string]string{}
	}
	t.Theme.FontSHA256 = ""
	if t.Theme.Font != "" {
		sum, err := fileSHA256(userHome(f.User), t.Theme.Font)
		if err != nil {
			return fmt.Errorf("font: %w", err)
		}
		t.Theme.FontSHA256 = sum
	}
	if t.Snippets == nil {
		t.Snippets = []protocol.Snippet{}
	}
	if err := checkGUI(f.GUI); err != nil {
		return fmt.Errorf("gui: %w", err)
	}
	f.Updates.hostname = f.Hostname
	f.Updates.user = f.User
	if m := f.Managed; m != nil {
		if !filepath.IsAbs(m.Flake) || m.Attr == "" || m.AdhocProfile == "" || filepath.IsAbs(m.AdhocProfile) {
			return errors.New("managed needs an absolute flake, an attr and a relative adhocProfile")
		}
		f.Config.Managed = &protocol.Managed{Flake: m.Flake, User: f.User}
		f.Updates.managed = m
	}
	f.normalizeJobs()
	if k := f.Updates.KeepGenerations; k != nil && *k < 0 {
		return fmt.Errorf("updates.keepGenerations %d is negative", *k)
	}
	return f.Updates.normalize()
}

var (
	jobName = regexp.MustCompile("^" + protocol.JobNamePattern + "$")
	jobUnit = regexp.MustCompile("^" + protocol.JobUnitPattern + "$")
)

// job is the config's job name.
func (f *File) job(name string) (JobConfig, bool) {
	i := slices.IndexFunc(f.Jobs, func(c JobConfig) bool { return c.Name == name })
	if i < 0 {
		return JobConfig{}, false
	}
	return f.Jobs[i], true
}

// normalizeJobs fills the app's jobs from the file's. One it can't run as it
// was meant is left out and logged: refusing the file would leave a booting
// guest without an agent.
func (f *File) normalizeJobs() {
	f.Config.Jobs = nil
	f.Jobs = slices.DeleteFunc(f.Jobs, func(c JobConfig) bool {
		job, err := c.parse()
		if err != nil {
			log.Printf("leaving out job %q: %v", c.Name, err)
			return true
		}
		f.Config.Jobs = append(f.Config.Jobs, job)
		return false
	})
	for i := range f.Jobs {
		f.Jobs[i].limit = time.Duration(f.Config.Jobs[i].LimitSeconds) * time.Second
	}
}

// parse is c as the app gets it.
func (c JobConfig) parse() (protocol.Job, error) {
	none := protocol.Job{}
	if !jobName.MatchString(c.Name) {
		return none, errors.New("the name has other characters than letters, digits, _ and -")
	}
	if !jobUnit.MatchString(c.Unit) {
		return none, fmt.Errorf("unit %q is not the name of a service", c.Unit)
	}
	for _, cond := range c.Conditions {
		if cond != protocol.JobCharging && cond != protocol.JobUnmetered {
			return none, fmt.Errorf("unknown condition %q", cond)
		}
	}
	interval, err := time.ParseDuration(c.MinInterval)
	if err != nil {
		return none, fmt.Errorf("minInterval: %w", err)
	}
	limit, err := time.ParseDuration(c.MaxRuntime)
	if err != nil {
		return none, fmt.Errorf("maxRuntime: %w", err)
	}
	if limit <= 0 {
		return none, fmt.Errorf("maxRuntime %q leaves it no time", c.MaxRuntime)
	}
	job := protocol.Job{
		Name: c.Name, Conditions: append([]string{}, c.Conditions...),
		IntervalSeconds: seconds(interval), LimitSeconds: seconds(limit),
	}
	if job.IntervalSeconds < protocol.MinJobIntervalSeconds {
		log.Printf("job %s: minInterval %s counts as %v", c.Name, c.MinInterval, protocol.MinJobIntervalSeconds*time.Second)
		job.IntervalSeconds = protocol.MinJobIntervalSeconds
	}
	return job, nil
}

// seconds is d in seconds, rounded up.
func seconds(d time.Duration) int64 {
	s := int64(d / time.Second)
	if d%time.Second > 0 {
		s++
	}
	return s
}

func (f *File) profile(name string) (protocol.Profile, bool) {
	if name == "" {
		name = f.Terminal.DefaultProfile
	}
	i := slices.IndexFunc(f.Terminal.Profiles, func(p protocol.Profile) bool { return p.Name == name })
	if i < 0 {
		return protocol.Profile{}, false
	}
	return f.Terminal.Profiles[i], true
}

func fileSHA256(home, path string) (string, error) {
	fh, err := configuredFile(home, path)
	if err != nil {
		return "", err
	}
	defer fh.Close()
	h := sha256.New()
	if _, err := io.Copy(h, fh); err != nil {
		return "", err
	}
	return hex.EncodeToString(h.Sum(nil)), nil
}

func checkGUI(g *protocol.GUI) error {
	if g == nil {
		return nil
	}
	for _, b := range g.Backends {
		if b != protocol.BackendWayland && b != protocol.BackendVideo {
			return fmt.Errorf("gui: unknown backend %q", b)
		}
	}
	check := func(what string, a protocol.AppSettings) error {
		switch a.Size {
		case "", protocol.SizePhone, protocol.SizeCompact, protocol.SizeDesktop:
		default:
			return fmt.Errorf("%s: unknown size %q", what, a.Size)
		}
		switch a.Input {
		case "", protocol.InputTouch, protocol.InputPointer, protocol.InputTrackpad:
		default:
			return fmt.Errorf("%s: unknown input %q", what, a.Input)
		}
		return nil
	}
	if err := check("defaults", g.Defaults); err != nil {
		return err
	}
	for id, a := range g.AppDefaults {
		if err := check("appDefaults."+id, a); err != nil {
			return err
		}
	}
	return nil
}
