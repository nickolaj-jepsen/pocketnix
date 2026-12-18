package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"log"
	"math"
	"net"
	"net/http"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"runtime"
	"slices"
	"strconv"
	"strings"
	"syscall"
	"time"

	"golang.org/x/sys/unix"
)

const (
	// innerPath is this program inside, where its own path may not be.
	innerPath    = "/run/pocketnix-sandbox"
	innerCommand = "inner"
	// exitNotStarted is the exit status when the command never ran.
	exitNotStarted = 125
)

// binding is a path of the real home and where the sandbox has it.
type binding struct{ src, dst string }

// mounts is what the sandbox sees.
type mounts struct {
	session *session
	uid     int
	home    string
	// This program, and what /run/current-system leads to.
	self, system       string
	readOnly, writable []binding
}

// bwrapArgs builds bwrap's arguments up to the command's. A later mount may sit inside an earlier
// one, so the project comes last. The command starts in start. No value from the environment may be
// here: anyone can read a command line.
func bwrapArgs(m mounts, start string, fds ...string) []string {
	s := m.session
	args := []string{
		"--unshare-user", "--unshare-pid", "--unshare-ipc", "--unshare-uts", "--unshare-net", "--unshare-cgroup-try",
		"--die-with-parent",
		"--ro-bind", "/nix/store", "/nix/store",
		"--ro-bind", "/etc", "/etc",
		"--ro-bind", "/bin", "/bin",
		"--ro-bind", "/usr", "/usr",
		"--ro-bind-try", "/lib", "/lib",
		"--ro-bind-try", "/lib64", "/lib64",
		"--proc", "/proc",
		"--dev", "/dev",
		"--perms", "0700", "--dir", runtimeDir(m.uid),
		"--ro-bind", m.self, innerPath,
	}
	if m.system != "" {
		args = append(args, "--symlink", m.system, "/run/current-system")
	}
	args = append(args, "--bind", s.path("tmp"), "/tmp", "--bind", s.path("home"), m.home)
	for _, b := range m.readOnly {
		args = append(args, "--ro-bind", b.src, b.dst)
	}
	for _, b := range m.writable {
		args = append(args, "--bind", b.src, b.dst)
	}
	if d := s.outsideGitDir(); d != "" {
		args = append(args, "--overlay-src", d, "--overlay", s.path("gitupper"), s.path("gitwork"), d)
	}
	args = append(args, "--overlay-src", s.Project, "--overlay", s.path("upper"), s.path("work"), s.Project, "--chdir", start)
	return append(append(args, fds...), "--")
}

func runtimeDir(uid int) string { return fmt.Sprintf("/run/user/%d", uid) }

// insideGit is git in the sandbox a session ran in, without its profile's network, environment and
// home.
func insideGit(cfg config, m mounts) gitFunc {
	m.readOnly, m.writable = nil, nil
	return func(args ...string) *exec.Cmd {
		f, err := filterFile()
		if err != nil {
			return &exec.Cmd{Err: err}
		}
		cmd := exec.Command(cfg.Bwrap, slices.Concat(bwrapArgs(m, m.session.Project, "--seccomp", "3"), []string{cfg.Git}, args)...)
		cmd.ExtraFiles = []*os.File{f}
		cmd.Env = append([]string{"HOME=" + m.home}, isolatedGit...)
		return cmd
	}
}

// keptVariables come through from the caller; one with a trailing * is a prefix.
var keptVariables = []string{
	"USER", "LOGNAME", "SHELL", "TERM", "COLORTERM", "LANG", "LC_*", "TZ", "TZDIR",
	"LOCALE_ARCHIVE", "SSL_CERT_FILE", "NIX_SSL_CERT_FILE", "EDITOR",
}

// sandboxEnv is the command's environment, less the proxy's variables, which runInner sets. files
// is the profile's fromFiles, read.
func sandboxEnv(caller []string, p profile, files map[string]string, home, path string, uid int) []string {
	env := map[string]string{}
	for _, kv := range caller {
		name, value, _ := strings.Cut(kv, "=")
		for _, k := range slices.Concat(keptVariables, p.Environment.Pass) {
			if prefix, ok := strings.CutSuffix(k, "*"); name == k || ok && strings.HasPrefix(name, prefix) {
				env[name] = value
			}
		}
	}
	for name, value := range map[string]string{
		"HOME":            home,
		"PATH":            path,
		"XDG_RUNTIME_DIR": runtimeDir(uid),
		// Without it NixOS's shell startup resets PATH and sets the module's session variables.
		"__NIXOS_SET_ENVIRONMENT_DONE": "1",
		"NO_PROXY":                     "localhost,127.0.0.1,::1",
		"no_proxy":                     "localhost,127.0.0.1,::1",
		"NODE_USE_ENV_PROXY":           "1",
	} {
		env[name] = value
	}
	for _, m := range []map[string]string{p.Environment.Set, files} {
		for name, value := range m {
			env[name] = value
		}
	}
	out := make([]string, 0, len(env))
	for name, value := range env {
		out = append(out, name+"="+value)
	}
	slices.Sort(out)
	return out
}

// sandboxPath is PATH with each entry resolved, so that a profile's programs are found without
// mounting the profile, and without the entries the sandbox doesn't have.
func sandboxPath(path string, visible []binding) string {
	var out []string
	for _, e := range filepath.SplitList(path) {
		real, err := filepath.EvalSymlinks(e)
		if err != nil || !filepath.IsAbs(real) {
			continue
		}
		for _, v := range visible {
			if within(v.src, real) {
				if at := v.dst + strings.TrimPrefix(real, v.src); !slices.Contains(out, at) {
					out = append(out, at)
				}
				break
			}
		}
	}
	return strings.Join(out, ":")
}

// opened is a profile with its files found.
type opened struct {
	env                []string
	readOnly, writable []binding
	copies             []binding
	allowed            allowlist
}

func openProfile(name string, p profile, proj project, home, state string, uid int) (opened, error) {
	var o opened
	var err error
	option := func(rest string) string { return optionName(name, rest) }
	if o.allowed, err = parseAllowlist(p.Network.AllowedHosts); err != nil {
		return o, fmt.Errorf("%s: %w", option("network.allowedHosts"), err)
	}
	for _, h := range []struct {
		option string
		paths  []string
		to     *[]binding
	}{
		{option("home.copy"), p.Home.Copy, &o.copies},
		{option("home.readOnly"), p.Home.ReadOnly, &o.readOnly},
		{option("home.writable"), p.Home.Writable, &o.writable},
	} {
		for _, rel := range h.paths {
			dst, err := homePath(home, h.option, rel)
			if err != nil {
				return o, err
			}
			src, err := filepath.EvalSymlinks(dst)
			if err != nil {
				return o, fmt.Errorf("%s: %w", h.option, err)
			}
			*h.to = append(*h.to, binding{src, dst})
		}
	}
	for _, w := range o.writable {
		if within(w.src, state) || within(w.src, home) {
			return o, fmt.Errorf("%s: %s holds the sandboxes' own directory", option("home.writable"), w.dst)
		}
	}
	files := map[string]string{}
	for variable, path := range p.Environment.FromFiles {
		if !filepath.IsAbs(path) {
			path = filepath.Join(home, path)
		}
		b, err := os.ReadFile(path)
		if err == nil && slices.Contains(b, 0) {
			err = fmt.Errorf("%s holds a NUL byte", path)
		}
		if err != nil {
			return o, fmt.Errorf("%s: %w", option("environment.fromFiles."+variable), err)
		}
		files[variable] = strings.TrimSuffix(string(b), "\n")
	}
	visible := slices.Concat([]binding{{"/nix/store", "/nix/store"}, {proj.root, proj.root}}, o.readOnly, o.writable)
	o.env = sandboxEnv(os.Environ(), p, files, home, sandboxPath(os.Getenv("PATH"), visible), uid)
	return o, nil
}

// copyTree copies files, directories and symlinks, each left writable by its owner: home-manager's
// files are read-only ones of the store.
func copyTree(src, dst string) error {
	if err := os.MkdirAll(filepath.Dir(dst), 0o700); err != nil {
		return err
	}
	return filepath.WalkDir(src, func(path string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		to := dst + strings.TrimPrefix(path, src)
		fi, err := d.Info()
		if err != nil {
			return err
		}
		switch {
		case d.IsDir():
			if err := os.MkdirAll(to, 0o700); err != nil {
				return err
			}
			return os.Chmod(to, fi.Mode().Perm()|0o700)
		case fi.Mode()&fs.ModeSymlink != 0:
			target, err := os.Readlink(path)
			if err != nil {
				return err
			}
			return os.Symlink(target, to)
		case fi.Mode().IsRegular():
			return copyFile(path, to, fi.Mode().Perm()|0o600)
		}
		return nil
	})
}

func copyFile(src, dst string, mode fs.FileMode) error {
	in, err := os.Open(src)
	if err != nil {
		return err
	}
	defer in.Close()
	out, err := os.OpenFile(dst, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, mode)
	if err != nil {
		return err
	}
	_, err = io.Copy(out, in)
	return errors.Join(err, out.Close())
}

// environment is what `run` needs to know of the caller.
type environment struct {
	cfg         config
	home, state string
	uid         int
}

func (e environment) mounts(s *session) (mounts, error) {
	self, err := os.Executable()
	if err != nil {
		return mounts{}, err
	}
	if self, err = filepath.EvalSymlinks(self); err != nil {
		return mounts{}, err
	}
	// Absent off NixOS.
	system, _ := filepath.EvalSymlinks("/run/current-system")
	return mounts{session: s, uid: e.uid, home: e.home, self: self, system: system}, nil
}

// run runs a command in a new sandbox and then asks what to do with its changes. The status is the
// command's; an error is a sandbox that didn't start.
func (e environment) run(profileName, dir string, command []string) (int, error) {
	if e.uid == 0 {
		return 0, errors.New("not as root: run it as the user whose project it is")
	}
	// bwrap passes on whatever descriptors it has, and one of a directory leads out of the sandbox.
	if err := unix.CloseRange(3, math.MaxInt32, unix.CLOSE_RANGE_CLOEXEC); err != nil {
		return 0, os.NewSyscallError("close_range", err)
	}
	prof, err := e.cfg.profile(profileName)
	if err != nil {
		return 0, err
	}
	proj, err := findProject(dir, e.home, e.state)
	if err != nil {
		return 0, err
	}
	if err := refuseFilesystem(proj.root); err != nil {
		return 0, err
	}
	mountinfo, err := os.ReadFile("/proc/self/mountinfo")
	if err != nil {
		return 0, err
	}
	if err := refuseMounts(proj.root, string(mountinfo)); err != nil {
		return 0, err
	}
	o, err := openProfile(profileName, prof, proj, e.home, e.state, e.uid)
	if err != nil {
		return 0, err
	}
	if len(command) == 0 {
		command = []string{"/bin/sh"}
		if sh := os.Getenv("SHELL"); sh != "" {
			command = []string{sh}
		}
	}

	s, err := createSession(e.state, sessionInfo{
		Project: proj.root, StartDir: proj.start, GitDir: proj.gitDir,
		Profile: profileName, Command: command, Started: time.Now(),
	})
	if err != nil {
		return 0, err
	}
	m, err := e.mounts(s)
	if err == nil {
		m.readOnly, m.writable = o.readOnly, o.writable
		err = s.recordProject()
	}
	for _, c := range o.copies {
		if err == nil {
			err = copyTree(c.src, s.path("home")+strings.TrimPrefix(c.dst, e.home))
		}
	}
	if err != nil {
		return 0, errors.Join(err, s.remove())
	}

	tty := openTerminal()
	out := newProxy(o.allowed, optionName(profileName, "network.allowedHosts"))
	status, err := runBwrap(e.cfg.Bwrap, m, o.env, command, out)
	if hup := (*hungUp)(nil); errors.As(err, &hup) {
		fmt.Fprintf(os.Stderr, "pocketnix-sandbox: kept as %s\n", s.id())
		return 128 + int(hup.signal), nil
	}
	if err != nil {
		return 0, errors.Join(err, s.remove())
	}
	asks := tty.takeBack()
	e.finish(s, m, out.report(), asks)
	return status, nil
}

// hungUp is a sandbox ended by a signal to this program.
type hungUp struct{ signal syscall.Signal }

func (h *hungUp) Error() string { return "ended by " + h.signal.String() }

// runBwrap runs the command, and returns when nothing of the sandbox is left running.
func runBwrap(exe string, m mounts, env, command []string, out *proxy) (int, error) {
	ours, theirs, err := socketPair()
	if err != nil {
		return 0, err
	}
	defer ours.Close()
	defer theirs.Close()
	seccomp, err := filterFile()
	if err != nil {
		return 0, err
	}
	defer seccomp.Close()
	infoRead, infoWrite, err := os.Pipe()
	if err != nil {
		return 0, err
	}
	defer infoRead.Close()
	defer infoWrite.Close()

	cmd := exec.Command(exe, slices.Concat(
		bwrapArgs(m, m.session.StartDir, "--seccomp", "4", "--info-fd", "5"),
		[]string{innerPath, innerCommand, "3", "--"}, command)...)
	cmd.Stdin, cmd.Stdout, cmd.Stderr = os.Stdin, os.Stdout, os.Stderr
	cmd.ExtraFiles = []*os.File{theirs, seccomp, infoWrite}
	cmd.Env = env

	// Ctrl-C is the command's. bwrap inherits that it's ignored, and would else die of it under a
	// command that handles it; runInner undoes it.
	signal.Ignore(unix.SIGINT, unix.SIGQUIT)
	defer signal.Reset(unix.SIGINT, unix.SIGQUIT)
	ending := make(chan os.Signal, 1)
	signal.Notify(ending, unix.SIGHUP, unix.SIGTERM)
	defer signal.Stop(ending)

	// --die-with-parent is about the thread that starts bwrap.
	runtime.LockOSThread()
	defer runtime.UnlockOSThread()
	if err := cmd.Start(); err != nil {
		return 0, err
	}
	theirs.Close()
	infoWrite.Close()
	var hup *hungUp
	ended, watched := make(chan struct{}), make(chan struct{})
	go func() {
		defer close(watched)
		select {
		case sig := <-ending:
			hup = &hungUp{sig.(syscall.Signal)}
			cmd.Process.Kill()
		case <-ended:
		}
	}()

	inside, startErr := sandboxInit(infoRead)
	if startErr == nil {
		defer unix.Close(inside)
		startErr = serveInner(ours, out)
	}
	if startErr != nil {
		cmd.Process.Kill()
	}
	// Its status says more than its error.
	cmd.Wait()
	close(ended)
	<-watched
	if inside >= 0 {
		waitExit(inside)
	}
	if startErr != nil {
		return 0, fmt.Errorf("the sandbox didn't start: %w", startErr)
	}
	if hup != nil {
		return 0, hup
	}
	if cmd.ProcessState == nil {
		return 1, nil
	}
	if status, ok := cmd.ProcessState.Sys().(syscall.WaitStatus); ok && status.Signaled() {
		return 128 + int(status.Signal()), nil
	}
	return cmd.ProcessState.ExitCode(), nil
}

// sandboxInit returns a pidfd of the sandbox's first process, or -1 and an error. bwrap ends with
// the command, but what the command left running goes only with that process.
func sandboxInit(info io.Reader) (int, error) {
	var v struct {
		Pid int `json:"child-pid"`
	}
	if err := json.NewDecoder(info).Decode(&v); err != nil {
		return -1, errors.New("bwrap failed")
	}
	fd, err := unix.PidfdOpen(v.Pid, 0)
	if err != nil {
		return -1, os.NewSyscallError("pidfd_open", err)
	}
	return fd, nil
}

func waitExit(pidfd int) {
	for {
		if _, err := unix.Poll([]unix.PollFd{{Fd: int32(pidfd), Events: unix.POLLIN}}, -1); !errors.Is(err, unix.EINTR) {
			return
		}
	}
}

func socketPair() (ours *net.UnixConn, theirs *os.File, err error) {
	fds, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_STREAM|unix.SOCK_CLOEXEC, 0)
	if err != nil {
		return nil, nil, os.NewSyscallError("socketpair", err)
	}
	theirs = os.NewFile(uintptr(fds[1]), "sandbox")
	if ours, err = unixConn(fds[0]); err != nil {
		theirs.Close()
	}
	return ours, theirs, err
}

// unixConn takes over a descriptor.
func unixConn(fd int) (*net.UnixConn, error) {
	f := os.NewFile(uintptr(fd), "socket")
	defer f.Close()
	c, err := net.FileConn(f)
	if err != nil {
		return nil, err
	}
	u, ok := c.(*net.UnixConn)
	if !ok {
		c.Close()
		return nil, errors.New("not a unix socket")
	}
	return u, nil
}

// serveInner takes the listener runInner made in the sandbox's network, serves the proxy on it, and
// lets the command start.
func serveInner(conn *net.UnixConn, out *proxy) error {
	rights := make([]byte, unix.CmsgSpace(4))
	_, n, _, _, err := conn.ReadMsgUnix(make([]byte, 1), rights)
	if err != nil {
		return err
	}
	messages, err := unix.ParseSocketControlMessage(rights[:n])
	if err != nil || len(messages) != 1 {
		return errors.New("it ended before its command")
	}
	fds, err := unix.ParseUnixRights(&messages[0])
	if err != nil || len(fds) != 1 {
		return errors.New("no listener from it")
	}
	f := os.NewFile(uintptr(fds[0]), "listener")
	defer f.Close()
	l, err := net.FileListener(f)
	if err != nil {
		return err
	}
	// The command may own the screen.
	go (&http.Server{Handler: out, ErrorLog: log.New(io.Discard, "", 0)}).Serve(l)
	_, err = conn.Write([]byte{1})
	return err
}

// runInner is this program inside the sandbox, with args `<fd> -- <command>…`: it hands a listener
// out, waits until the proxy serves it, and becomes the command.
func runInner(args []string) int {
	fail := func(status int, err error) int {
		fmt.Fprintln(os.Stderr, "pocketnix-sandbox:", err)
		return status
	}
	if len(args) < 3 || args[1] != "--" {
		return fail(exitNotStarted, errors.New("inner is the sandbox's own command"))
	}
	fd, err := strconv.Atoi(args[0])
	if err != nil {
		return fail(exitNotStarted, err)
	}
	port, err := handOut(fd)
	if err != nil {
		return fail(exitNotStarted, err)
	}
	for _, name := range []string{"HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY"} {
		os.Setenv(name, fmt.Sprintf("http://127.0.0.1:%d", port))
		os.Setenv(strings.ToLower(name), fmt.Sprintf("http://127.0.0.1:%d", port))
	}
	command := args[2:]
	exe, err := exec.LookPath(command[0])
	if err != nil {
		return fail(127, err)
	}
	// Caught rather than ignored, which exec turns into the default.
	signal.Notify(make(chan os.Signal, 1), unix.SIGINT, unix.SIGQUIT)
	return fail(126, &os.PathError{Op: "exec", Path: exe, Err: unix.Exec(exe, command, os.Environ())})
}

func handOut(fd int) (port int, err error) {
	conn, err := unixConn(fd)
	if err != nil {
		return 0, err
	}
	defer conn.Close()
	l, err := net.ListenTCP("tcp4", &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		return 0, err
	}
	defer l.Close()
	f, err := l.File()
	if err != nil {
		return 0, err
	}
	defer f.Close()
	if _, _, err := conn.WriteMsgUnix([]byte{1}, unix.UnixRights(int(f.Fd())), nil); err != nil {
		return 0, err
	}
	if _, err := io.ReadFull(conn, make([]byte, 1)); err != nil {
		return 0, errors.New("pocketnix-sandbox outside is gone")
	}
	return l.Addr().(*net.TCPAddr).Port, nil
}
