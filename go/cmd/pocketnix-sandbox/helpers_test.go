package main

import (
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"golang.org/x/sys/unix"
)

// files maps a path to its content: "-> x" is a symlink to x, "!x" an executable, "/" a directory.
type files map[string]string

func (f files) write(t *testing.T, dir string) {
	t.Helper()
	for p, content := range f {
		at := filepath.Join(dir, p)
		must(t, os.MkdirAll(filepath.Dir(at), 0o755))
		if target, ok := strings.CutPrefix(content, "-> "); ok {
			must(t, os.Symlink(target, at))
		} else if content == "/" {
			must(t, os.MkdirAll(at, 0o755))
		} else if script, ok := strings.CutPrefix(content, "!"); ok {
			must(t, os.WriteFile(at, []byte(script), 0o755))
		} else {
			must(t, os.WriteFile(at, []byte(content), 0o644))
		}
	}
}

// readFiles is what dir holds outside .git, as `files` writes it, less its directories.
func readFiles(t *testing.T, dir string) files {
	t.Helper()
	got := files{}
	must(t, walkFiles(dir, "", func(p string, r record) {
		if r.symlink() {
			target, err := os.Readlink(filepath.Join(dir, p))
			must(t, err)
			got[p] = "-> " + target
			return
		}
		b, err := os.ReadFile(filepath.Join(dir, p))
		must(t, err)
		got[p] = string(b)
		if r.mode&0o100 != 0 {
			got[p] = "!" + got[p]
		}
	}))
	return got
}

func must(t *testing.T, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
}

func gitExe(t *testing.T) string {
	t.Helper()
	exe, err := exec.LookPath("git")
	must(t, err)
	return exe
}

// runGit runs git in dir without the machine's configuration.
func runGit(t *testing.T, dir string, args ...string) string {
	t.Helper()
	cmd := exec.Command(gitExe(t), append([]string{"-c", "user.name=t", "-c", "user.email=t@example.org", "-c", "protocol.file.allow=always"}, args...)...)
	cmd.Dir = dir
	cmd.Env = append(withoutGit(os.Environ()), isolatedGit...)
	out, err := cmd.CombinedOutput()
	if err != nil {
		t.Fatalf("git %v: %v\n%s", args, err, out)
	}
	return string(out)
}

// tempDir is a directory named as it resolves.
func tempDir(t *testing.T) string {
	t.Helper()
	dir, err := filepath.EvalSymlinks(t.TempDir())
	must(t, err)
	return dir
}

// startSession is a session of the project as `run` leaves it to bwrap.
func startSession(t *testing.T, dir string) *session {
	t.Helper()
	home := tempDir(t)
	proj, err := findProject(dir, home, home)
	must(t, err)
	s, err := createSession(home, sessionInfo{Project: proj.root, StartDir: proj.start, GitDir: proj.gitDir, Started: time.Now()})
	must(t, err)
	t.Cleanup(func() { s.lock.Close() })
	must(t, s.recordProject())
	return s
}

// project is a directory with the files, which a git repository has committed.
func committed(t *testing.T, f files) string {
	t.Helper()
	dir := tempDir(t)
	f.write(t, dir)
	runGit(t, dir, "init", "-q")
	runGit(t, dir, "add", "-A")
	runGit(t, dir, "commit", "-q", "--allow-empty", "-m", "first")
	return dir
}

// whiteOut marks a path deleted as overlayfs does.
func whiteOut(t *testing.T, s *session, p string) {
	t.Helper()
	whiteOutAt(t, filepath.Join(s.path("upper"), p))
}

func whiteOutAt(t *testing.T, at string) {
	t.Helper()
	must(t, os.MkdirAll(filepath.Dir(at), 0o755))
	err := unix.Mknod(at, unix.S_IFCHR, 0)
	if errors.Is(err, unix.EPERM) {
		t.Skip("no mknod 0:0 here")
	}
	must(t, err)
}

func collected(t *testing.T, s *session) changes {
	t.Helper()
	c, err := collect(s, gitExe(t), nil)
	must(t, err)
	return c
}
