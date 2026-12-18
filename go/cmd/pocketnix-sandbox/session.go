package main

import (
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"time"

	"golang.org/x/sys/unix"
)

// sessionInfo is session.json.
type sessionInfo struct {
	Project  string `json:"project"`
	StartDir string `json:"startDir"`
	// The repository's common directory, "" when the project isn't a git work tree.
	GitDir  string    `json:"gitDir"`
	Profile string    `json:"profile"`
	Command []string  `json:"command"`
	Started time.Time `json:"started"`
}

// session is a sandbox's directory: the overlay of the project, the home and /tmp it ran with, and
// what was collected from them. Whoever holds its lock may change it.
type session struct {
	sessionInfo
	dir  string
	lock *os.File
}

func (s *session) id() string                { return filepath.Base(s.dir) }
func (s *session) path(name string) string   { return filepath.Join(s.dir, name) }
func (s *session) outsideGitDir() string     { return outside(s.Project, s.GitDir) }
func (s *session) inProject(p string) string { return filepath.Join(s.Project, p) }

// staging is where apply writes new files, in the project so that a rename brings them in place.
func (s *session) staging() string { return s.inProject(".pocketnix-sandbox-" + s.id()) }

var errRunning = errors.New("still running")

// stateDir makes the directory of the sessions, on disk: a phone's RAM is scarcer than its storage.
func stateDir(home string) (string, error) {
	base := os.Getenv("XDG_STATE_HOME")
	if !filepath.IsAbs(base) {
		base = filepath.Join(home, ".local/state")
	}
	dir := filepath.Join(base, "pocketnix-sandbox")
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return "", err
	}
	return filepath.EvalSymlinks(dir)
}

// createSession makes a locked session in state.
func createSession(state string, info sessionInfo) (*session, error) {
	removeLeftovers(state)
	var tail [3]byte
	rand.Read(tail[:])
	s := &session{sessionInfo: info, dir: filepath.Join(state, sessionName(info.Project)+"-"+hex.EncodeToString(tail[:]))}
	if err := os.Mkdir(s.dir, 0o700); err != nil {
		return nil, err
	}
	err := s.tryLock()
	if err == nil {
		err = writeJSON(s.path("session.json"), info)
	}
	for _, d := range []string{"upper", "work", "gitupper", "gitwork", "home", "tmp"} {
		if err == nil {
			err = os.Mkdir(s.path(d), 0o700)
		}
	}
	if err != nil {
		s.remove()
		return nil, err
	}
	return s, nil
}

// recordProject takes the manifest, before anything can change the project.
func (s *session) recordProject() error {
	m, err := takeManifest(s.Project)
	if err != nil {
		return err
	}
	return m.write(s.path("manifest"))
}

// sessionName is the project's name as a word safe in a shell and as an argument.
func sessionName(project string) string {
	name := strings.TrimLeft(strings.Map(func(r rune) rune {
		if r >= 'a' && r <= 'z' || r >= 'A' && r <= 'Z' || r >= '0' && r <= '9' || strings.ContainsRune("._-", r) {
			return r
		}
		return '_'
	}, filepath.Base(project)), ".-")
	if name == "" {
		return "project"
	}
	return name[:min(len(name), 64)]
}

// tryLock takes the session's lock, or fails with errRunning. The lock ends with the process.
func (s *session) tryLock() error {
	f, err := os.OpenFile(s.path("lock"), os.O_CREATE|os.O_RDWR, 0o600)
	if err != nil {
		return err
	}
	if err := unix.Flock(int(f.Fd()), unix.LOCK_EX|unix.LOCK_NB); err != nil {
		f.Close()
		if errors.Is(err, unix.EWOULDBLOCK) {
			return errRunning
		}
		return err
	}
	s.lock = f
	return nil
}

// running tells whether another process holds the lock.
func (s *session) running() bool {
	f, err := os.Open(s.path("lock"))
	if err != nil {
		return false
	}
	defer f.Close()
	return errors.Is(unix.Flock(int(f.Fd()), unix.LOCK_SH|unix.LOCK_NB), unix.EWOULDBLOCK)
}

// remove deletes the session. Its directory is renamed first, so that a removal cut short leaves
// no session with part of its files.
func (s *session) remove() error {
	// An apply that was cut short leaves it.
	if err := removeTree(s.staging()); err != nil {
		return err
	}
	gone := filepath.Join(filepath.Dir(s.dir), "."+s.id())
	if err := os.Rename(s.dir, gone); err != nil {
		return err
	}
	s.dir = gone
	return removeTree(gone)
}

func removeLeftovers(state string) {
	dirs, _ := filepath.Glob(filepath.Join(state, ".*-*"))
	for _, d := range dirs {
		removeTree(d)
	}
}

// removeTree is os.RemoveAll for trees with directories their owner can't write: overlayfs leaves
// its work directory without any mode, and Go's module cache is read-only.
func removeTree(dir string) error {
	openDirs(dir)
	return os.RemoveAll(dir)
}

// openDirs gives the owner full access to dir and every directory below it.
func openDirs(dir string) {
	filepath.WalkDir(dir, func(p string, d fs.DirEntry, err error) error {
		if err == nil && d.IsDir() {
			if fi, err := d.Info(); err == nil && fi.Mode()&0o700 != 0o700 {
				os.Chmod(p, fi.Mode().Perm()|0o700)
			}
		}
		return nil
	})
}

func listSessions(state string) ([]*session, error) {
	dirs, err := os.ReadDir(state)
	if errors.Is(err, fs.ErrNotExist) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	var out []*session
	for _, d := range dirs {
		if strings.HasPrefix(d.Name(), ".") {
			continue
		}
		s := &session{dir: filepath.Join(state, d.Name())}
		b, err := os.ReadFile(s.path("session.json"))
		// Just being made, or just removed.
		if errors.Is(err, fs.ErrNotExist) {
			continue
		}
		if err == nil {
			err = json.Unmarshal(b, &s.sessionInfo)
		}
		if err != nil {
			return nil, fmt.Errorf("session %s: %w", d.Name(), err)
		}
		out = append(out, s)
	}
	slices.SortFunc(out, func(a, b *session) int { return a.Started.Compare(b.Started) })
	return out, nil
}

// findSession is the session named, or without a name the only one whose project holds dir.
func findSession(state, id, dir string) (*session, error) {
	all, err := listSessions(state)
	if err != nil {
		return nil, err
	}
	if id != "" {
		for _, s := range all {
			if s.id() == id {
				return s, nil
			}
		}
		return nil, fmt.Errorf("no session %q (pocketnix-sandbox list)", id)
	}
	var found []*session
	var ids []string
	for _, s := range all {
		if within(s.Project, dir) {
			found = append(found, s)
			ids = append(ids, s.id())
		}
	}
	switch len(found) {
	case 0:
		return nil, errors.New("no session of this project (pocketnix-sandbox list)")
	case 1:
		return found[0], nil
	}
	return nil, fmt.Errorf("this project has several sessions, name one: %s", strings.Join(ids, " "))
}

// writeJSON replaces path in one step.
func writeJSON(path string, v any) error {
	b, err := json.MarshalIndent(v, "", "  ")
	if err != nil {
		return err
	}
	if err := os.WriteFile(path+".new", append(b, '\n'), 0o600); err != nil {
		return err
	}
	return os.Rename(path+".new", path)
}
