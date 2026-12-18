// Command pocketnix-sandbox runs a command on a project inside bubblewrap. The project is an
// overlay: what the command changes reaches the real files only as a patch the user applies.
package main

import (
	"errors"
	"flag"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"text/tabwriter"
	"time"
)

const usage = `usage: pocketnix-sandbox <command> [args]

  run [--profile <name>] [--dir <dir>] [-- <command>…]
                   run a command ($SHELL without one) on the project holding
                   the current directory, and review what it changed
  list             the sessions kept or running
  diff    [<id>]   print what a kept session changed, as a patch
  apply   [<id>]   write it to the project, and delete the session
  discard [<id>]   delete the session

Without an id, the current project's only session.

It guards against mistakes: a command that deletes the home, pushes, or installs
things. It is no boundary against hostile code, which shares this machine's
kernel and user, can read the whole project (.env too) and the logins its
profile gives it, and can send both to any host the profile allows.

Profiles are pocketnix.guest.sandbox.profiles. --config <file> reads another
configuration than ` + configPath + `.
`

var errUsage = errors.New("usage")

func main() {
	if len(os.Args) > 1 && os.Args[1] == innerCommand {
		os.Exit(runInner(os.Args[2:]))
	}
	status, err := cli(os.Args[1:])
	if errors.Is(err, errUsage) {
		fmt.Fprint(os.Stderr, usage)
	} else if err != nil {
		fmt.Fprintln(os.Stderr, "pocketnix-sandbox:", err)
	}
	os.Exit(status)
}

func cli(args []string) (int, error) {
	if len(args) == 0 {
		return 2, errUsage
	}
	if args[0] == "help" || args[0] == "--help" || args[0] == "-h" {
		fmt.Print(usage)
		return 0, nil
	}
	flags := flag.NewFlagSet(args[0], flag.ContinueOnError)
	flags.SetOutput(io.Discard)
	configFile := flags.String("config", configPath, "")
	profileName, dir := defaultProfile, "."
	if args[0] == "run" {
		flags.StringVar(&profileName, "profile", defaultProfile, "")
		flags.StringVar(&dir, "dir", ".", "")
	}
	if err := flags.Parse(args[1:]); err != nil {
		if errors.Is(err, flag.ErrHelp) {
			fmt.Print(usage)
			return 0, nil
		}
		fmt.Fprintln(os.Stderr, "pocketnix-sandbox:", err)
		return 2, errUsage
	}
	e, err := newEnvironment(*configFile)
	switch args[0] {
	case "run":
		status := 0
		if err == nil {
			status, err = e.run(profileName, dir, flags.Args())
		}
		if err != nil {
			return exitNotStarted, err
		}
		return status, nil
	case "list":
		if flags.NArg() > 0 {
			return 2, errUsage
		}
		if err == nil {
			err = e.list(os.Stdout)
		}
	case "diff", "apply", "discard":
		if flags.NArg() > 1 {
			return 2, errUsage
		}
		if err == nil {
			err = e.settle(args[0], flags.Arg(0))
		}
	default:
		return 2, errUsage
	}
	if err != nil {
		return 1, err
	}
	return 0, nil
}

func newEnvironment(configFile string) (environment, error) {
	cfg, err := loadConfig(configFile)
	if err != nil {
		return environment{}, err
	}
	home, err := os.UserHomeDir()
	if err == nil {
		home, err = filepath.EvalSymlinks(home)
	}
	if err != nil {
		return environment{}, err
	}
	state, err := stateDir(home)
	return environment{cfg: cfg, home: home, state: state, uid: os.Getuid()}, err
}

func (e environment) list(w io.Writer) error {
	all, err := listSessions(e.state)
	if err != nil || len(all) == 0 {
		return err
	}
	t := tabwriter.NewWriter(w, 0, 0, 2, ' ', 0)
	fmt.Fprintln(t, "ID\tSTATE\tPROJECT\tAGE\tDIRECTORY")
	for _, s := range all {
		state := "kept"
		if s.running() {
			state = "running"
		}
		fmt.Fprintf(t, "%s\t%s\t%s\t%s\t%s\n", s.id(), state, printable(e.short(s.Project)), age(time.Since(s.Started)), printable(e.short(s.dir)))
	}
	return t.Flush()
}

// age is a duration in its largest unit.
func age(d time.Duration) string {
	switch {
	case d < time.Hour:
		return fmt.Sprintf("%dm", int(d.Minutes()))
	case d < 48*time.Hour:
		return fmt.Sprintf("%dh", int(d.Hours()))
	}
	return fmt.Sprintf("%dd", int(d.Hours()/24))
}

// settle does one of `diff`, `apply` and `discard` to the session named, or the current project's.
func (e environment) settle(what, id string) error {
	dir, err := realDir(".")
	if err != nil && id == "" {
		return err
	}
	s, err := findSession(e.state, id, dir)
	if err != nil {
		return err
	}
	if err := s.tryLock(); errors.Is(err, errRunning) {
		return fmt.Errorf("%s is still running", s.id())
	} else if err != nil {
		return err
	}
	if what == "discard" {
		return s.remove()
	}
	m, err := e.mounts(s)
	if err != nil {
		return err
	}
	c, err := collect(s, e.cfg.Git, insideGit(e.cfg, m))
	if err != nil {
		return err
	}
	if what == "diff" {
		return e.view(s, c)
	}
	return e.apply(s, c)
}
