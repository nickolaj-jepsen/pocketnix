package agent

import (
	"bytes"
	"errors"
	"io/fs"
	"os"
	"path/filepath"
	"strconv"
	"syscall"

	"golang.org/x/sys/unix"
)

// atPrompt reports whether the session's own shell waits for a command and
// nothing else runs in the session, so that ending it ends nobody's work.
// others is [sessionsWithOthers]'. When in doubt it says no.
func (s *session) atPrompt(others map[int]bool) bool {
	if s.shell == nil || others == nil {
		return false
	}
	pid := s.cmd.Process.Pid
	if others[pid] {
		return false
	}
	// `exec` puts another program in the shell's place.
	exe, err := os.Stat(filepath.Join("/proc", strconv.Itoa(pid), "exe"))
	if err != nil || !os.SameFile(exe, s.shell) || !editsLine(s.ptmx, pid) {
		return false
	}
	s.mu.Lock()
	out, from := s.ring.since(0)
	s.mu.Unlock()
	return commandEnded(out, from == 0)
}

// The OSC 133 marks a shell prints around its prompts and commands
// (nix/shell-integration): the start of a prompt, of a command, and its end.
var (
	promptMark = []byte("\x1b]133;A")
	startMark  = []byte("\x1b]133;C")
	endMark    = []byte("\x1b]133;D")
)

// commandEnded reports whether the shell that printed out runs no command, not
// one of its own functions either: such a one can read keys as the shell's
// prompt does, and fish marks a prompt for its `read`. A shell without marks,
// or without those of a start, may always run one. whole is whether out has all
// the shell ever printed. The marks don't say whose they are: a function that
// waits for a key after a marked shell in it ended passes for a prompt.
func commandEnded(out []byte, whole bool) bool {
	started, ended := bytes.LastIndex(out, startMark), bytes.LastIndex(out, endMark)
	if started < 0 {
		return whole && ended < 0 && bytes.Contains(out, promptMark)
	}
	return ended > started
}

// editsLine reports whether process group pgrp has the terminal of ptmx and
// reads keys from it itself, as a shell does at its prompt.
func editsLine(ptmx *os.File, pgrp int) bool {
	sc, err := ptmx.SyscallConn()
	if err != nil {
		return false
	}
	edits := false
	err = sc.Control(func(fd uintptr) {
		front, err := unix.IoctlGetInt(int(fd), unix.TIOCGPGRP)
		if err != nil || front != pgrp {
			return
		}
		mode, err := unix.IoctlGetTermios(int(fd), unix.TCGETS)
		edits = err == nil && mode.Lflag&unix.ICANON == 0
	})
	return err == nil && edits
}

// sessionsWithOthers is the kernel's sessions, by their leaders' pids, that
// have a process beside the leader; nil when /proc doesn't tell of them all.
func sessionsWithOthers() map[int]bool {
	// Mounted with hidepid, it keeps other users' from an agent that isn't root.
	if _, err := os.ReadFile("/proc/1/stat"); err != nil {
		return nil
	}
	dir, err := os.Open("/proc")
	if err != nil {
		return nil
	}
	defer dir.Close()
	names, err := dir.Readdirnames(-1)
	if err != nil {
		return nil
	}
	others := map[int]bool{}
	for _, name := range names {
		pid, err := strconv.Atoi(name)
		if err != nil {
			continue
		}
		stat, err := os.ReadFile(filepath.Join("/proc", name, "stat"))
		if errors.Is(err, fs.ErrNotExist) || errors.Is(err, syscall.ESRCH) {
			continue
		}
		if err != nil {
			return nil
		}
		if sid, ok := sessionOf(stat); ok && sid != pid {
			others[sid] = true
		}
	}
	return others
}

// sessionOf is the session in a /proc/<pid>/stat; false for a process that has
// ended and only waits to be reaped.
func sessionOf(stat []byte) (int, bool) {
	// The name, in parentheses, can have any of them itself.
	_, rest, ok := bytes.Cut(stat, []byte("("))
	i := bytes.LastIndexByte(rest, ')')
	if !ok || i < 0 {
		return 0, false
	}
	// state ppid pgrp session … num_threads, the 20th field of the line
	f := bytes.Fields(rest[i+1:])
	if len(f) < 18 {
		return 0, false
	}
	// The state is the first thread's, which can end before the others.
	if (f[0][0] == 'Z' || f[0][0] == 'X') && len(f[17]) == 1 && f[17][0] <= '1' {
		return 0, false
	}
	sid, err := strconv.Atoi(string(f[3]))
	return sid, err == nil
}
