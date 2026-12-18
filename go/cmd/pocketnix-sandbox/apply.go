package main

import (
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"slices"
	"strings"

	"golang.org/x/sys/unix"
)

// conflictError names the paths that changed in the project since the sandbox started.
type conflictError struct{ paths []string }

func (e *conflictError) Error() string {
	var b strings.Builder
	b.WriteString("nothing applied: changed in the project since the sandbox started:")
	for _, p := range e.paths {
		b.WriteString("\n  " + printable(p))
	}
	return b.String()
}

// conflicts checks the project against both sides of the changes. done is the paths that already
// are as the new side has them, as after an apply that was cut short.
func conflicts(s *session, r scratch, all []change, stale map[string]bool) (paths []string, done map[string]bool, err error) {
	done = map[string]bool{}
	files := map[string]string{}
	records := map[string]record{}
	going := map[string]bool{}
	for _, c := range all {
		if r, err := recordIn(s.Project, c.path); err == nil {
			records[c.path] = r
			if !r.dir() {
				files[c.path] = s.inProject(c.path)
			}
		}
		if c.new == (side{}) {
			going[c.path] = true
		}
	}
	found, err := r.sides(files, false)
	if err != nil {
		return nil, nil, err
	}
	bad := map[string]bool{}
	for _, c := range all {
		now, ok := found[c.path]
		rec, there := records[c.path]
		if !ok && there && !rec.dir() {
			now = other
		}
		switch {
		case now == c.new:
			done[c.path] = true
			continue
		case stale[c.path] || now != c.old:
			bad[c.path] = true
			continue
		}
		if c.new == (side{}) {
			continue
		}
		// Nothing may be found in the way once the first file is written.
		for d := filepath.Dir(c.path); d != "."; d = filepath.Dir(d) {
			if r, err := lstatRecord(s.inProject(d)); err == nil && !r.dir() && !going[d] {
				bad[c.path] = true
			}
		}
		if there && rec.dir() {
			err := walkAll(s.inProject(c.path), func(path string) {
				p := strings.TrimPrefix(path, s.Project+"/")
				if !going[p] {
					bad[p] = true
				}
			})
			if err != nil {
				return nil, nil, err
			}
		}
	}
	for p := range bad {
		paths = append(paths, p)
	}
	slices.Sort(paths)
	return paths, done, nil
}

// walkAll calls fn for everything but directories below dir, .git included.
func walkAll(dir string, fn func(path string)) error {
	return filepath.WalkDir(dir, func(path string, d fs.DirEntry, err error) error {
		if err == nil && !d.IsDir() {
			fn(path)
		}
		return err
	})
}

// apply writes the changes to the project, or fails with a conflictError and writes nothing. It
// returns how many paths there were. Not by `git apply`, which deletes every file it changes before
// it writes the first: cut short at any point, this leaves each file as it was or as it should be,
// and applying again finishes it.
func apply(s *session, exe string, c changes) (int, error) {
	r := openScratch(exe, s)
	all, err := r.diff(c.Base, c.New)
	if err != nil {
		return 0, err
	}
	stale := map[string]bool{}
	for _, p := range c.Stale {
		stale[string(p)] = true
	}
	check := func() (map[string]bool, error) {
		paths, done, err := conflicts(s, r, all, stale)
		if err == nil && len(paths) > 0 {
			err = &conflictError{paths}
		}
		return done, err
	}
	done, err := check()
	if err != nil || len(done) == len(all) {
		return len(all), err
	}

	if err := removeTree(s.staging()); err != nil {
		return 0, err
	}
	defer removeTree(s.staging())
	if err := os.Mkdir(s.staging(), 0o700); err != nil {
		return 0, err
	}
	if err := r.checkOut(c.New, s.staging()); err != nil {
		return 0, err
	}
	// A rename may reach the disk before what the file holds, and a guest can lose its power any time.
	if err := syncDisk(s.staging()); err != nil {
		return 0, err
	}
	// The project may have changed while the files were written.
	if done, err = check(); err != nil {
		return 0, err
	}
	if err := moveIn(s, all, done); err != nil {
		return 0, err
	}
	return len(all), syncDisk(s.Project)
}

// moveIn brings the changes that aren't done from the staging directory into the project.
func moveIn(s *session, all []change, done map[string]bool) error {
	root, err := os.OpenRoot(s.Project)
	if err != nil {
		return err
	}
	defer root.Close()
	var deleted []string
	written, holds := map[string]bool{}, map[string]bool{}
	for _, c := range all {
		if c.new == (side{}) {
			deleted = append(deleted, c.path)
			continue
		}
		written[c.path] = true
		for d := filepath.Dir(c.path); d != "."; d = filepath.Dir(d) {
			holds[d] = true
		}
	}
	inTheWay := func(p string) bool {
		for d := filepath.Dir(p); d != "."; d = filepath.Dir(d) {
			if written[d] {
				return true
			}
		}
		return holds[p]
	}
	// The others go last: one may be the old name of a file that isn't there yet.
	remove := func(now bool) error {
		for _, p := range deleted {
			if !done[p] && inTheWay(p) == now {
				if err := root.Remove(p); err != nil {
					return err
				}
			}
		}
		return nil
	}
	if err := remove(true); err != nil {
		return err
	}
	for _, c := range all {
		if !written[c.path] || done[c.path] {
			continue
		}
		staged := filepath.Join(filepath.Base(s.staging()), c.path)
		switch rec, err := recordIn(s.Project, c.path); {
		case err != nil:
			if err := root.MkdirAll(filepath.Dir(c.path), 0o777); err != nil {
				return err
			}
		case rec.dir():
			removeEmptyDirs(s.inProject(c.path))
		case rec.regular() && !c.new.link():
			// A private file stays private.
			if err := root.Chmod(staged, withExecutable(fs.FileMode(rec.mode&0o777), c.new.mode == "100755")); err != nil {
				return err
			}
		}
		if err := root.Rename(staged, c.path); err != nil {
			return err
		}
	}
	if err := remove(false); err != nil {
		return err
	}
	// git has no empty directories. Also for what an apply that was cut short deleted.
	for _, p := range deleted {
		for d := filepath.Dir(p); d != "."; d = filepath.Dir(d) {
			if fi, err := root.Lstat(d); err != nil || !fi.IsDir() || root.Remove(d) != nil {
				break
			}
		}
	}
	return nil
}

// syncDisk writes out the filesystem that holds dir.
func syncDisk(dir string) error {
	f, err := os.Open(dir)
	if err != nil {
		return err
	}
	defer f.Close()
	return os.NewSyscallError("syncfs", unix.Syncfs(int(f.Fd())))
}

// withExecutable sets or clears the executable bits beside a mode's read bits.
func withExecutable(mode fs.FileMode, on bool) fs.FileMode {
	if !on {
		return mode &^ 0o111
	}
	if mode&0o100 != 0 {
		return mode
	}
	return mode | mode&0o444>>2
}

// removeEmptyDirs removes dir and the directories below it, as far as they are empty.
func removeEmptyDirs(dir string) {
	var dirs []string
	filepath.WalkDir(dir, func(path string, d fs.DirEntry, err error) error {
		if err == nil && d.IsDir() {
			dirs = append(dirs, path)
		}
		return nil
	})
	for _, d := range slices.Backward(dirs) {
		os.Remove(d)
	}
}

// printable quotes a name that would do something to a terminal.
func printable(s string) string {
	for i := 0; i < len(s); i++ {
		if s[i] < ' ' || s[i] > '~' {
			return fmt.Sprintf("%+q", s)
		}
	}
	return s
}
