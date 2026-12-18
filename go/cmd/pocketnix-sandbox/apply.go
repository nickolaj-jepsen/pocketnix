package main

import (
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"slices"
	"strings"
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
		// git finds these only when half the patch is written.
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
// returns how many paths there were.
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
	paths, done, err := conflicts(s, r, all, stale)
	if err != nil {
		return 0, err
	}
	if len(paths) > 0 {
		return 0, &conflictError{paths}
	}
	if len(done) == len(all) {
		return len(all), nil
	}

	base := map[string]side{}
	modes := map[string]fs.FileMode{}
	for _, c := range all {
		base[c.path] = c.old
		if done[c.path] {
			base[c.path] = c.new
			continue
		}
		rec, err := recordIn(s.Project, c.path)
		switch {
		case err != nil || c.new == (side{}):
		case rec.dir():
			removeEmptyDirs(s.inProject(c.path))
		case rec.regular() && !c.new.link():
			modes[c.path] = withExecutable(fs.FileMode(rec.mode&0o777), c.new.mode == "100755")
		}
	}
	from, err := r.tree(base)
	if err != nil {
		return 0, err
	}
	// Whole before git reads it: the start of a patch is a valid patch.
	patch := s.path("patch")
	defer os.Remove(patch)
	if err := writePatch(r, patch, from, c.New); err != nil {
		return 0, err
	}
	if _, err := r.git.run(nil, "apply", "--whitespace=nowarn", patch); err != nil {
		return 0, err
	}
	// git writes a file anew, with the umask's mode: a private one stays private.
	for p, mode := range modes {
		if err := os.Chmod(s.inProject(p), mode); err != nil {
			return 0, err
		}
	}
	return len(all), nil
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

func writePatch(r scratch, path, from, to string) error {
	f, err := os.OpenFile(path, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o600)
	if err != nil {
		return err
	}
	cmd := r.git(patchArgs(from, to)...)
	var said strings.Builder
	cmd.Stdout, cmd.Stderr = f, &said
	if err := cmd.Run(); err != nil {
		err = &gitError{cmd.Args[1:], err, said.String()}
		return errors.Join(err, f.Close())
	}
	return f.Close()
}

// removeEmptyDirs removes the empty directories below dir, deepest first: git clears the place of a
// new file only of what its patch deletes.
func removeEmptyDirs(dir string) {
	var dirs []string
	filepath.WalkDir(dir, func(path string, d fs.DirEntry, err error) error {
		if err == nil && d.IsDir() && path != dir {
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
