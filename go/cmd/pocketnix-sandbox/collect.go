package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"maps"
	"os"
	"path/filepath"
	"slices"
	"strings"

	"golang.org/x/sys/unix"
)

// changes is changes.json: what a session changed, as two trees of its scratch repository holding
// the changed paths alone.
type changes struct {
	Base string `json:"base"`
	New  string `json:"new"`
	// Paths whose original is lost, as the project changed since the sandbox started. Bytes, as
	// names needn't be UTF-8.
	Stale   [][]byte `json:"stale"`
	Ignored int      `json:"ignored"`
	// Changes git can't carry.
	LeftOut [][]byte `json:"leftOut"`
}

func (c changes) empty() bool { return c.Base == c.New && c.Ignored == 0 && len(c.LeftOut) == 0 }

// upper is what an overlay's upper directory changes.
type upper struct {
	// Regular files and symlinks with new content.
	added map[string]record
	// The project's files and symlinks that went, some of them for an added one.
	deleted map[string]bool
	leftOut []string
}

// isOpaque tells whether an upper directory hides the one under it.
func isOpaque(dir string) bool {
	var v [1]byte
	n, err := unix.Lgetxattr(dir, "user.overlay.opaque", v[:])
	return err == nil && n == 1 && v[0] == 'y'
}

// upperChanges reads an upper directory, outside every .git. What the project has under a deletion
// is what it had when the sandbox started and what it has now: the second may be somebody's since.
func upperChanges(dir, project string, before manifest, opaque func(string) bool) (upper, error) {
	u := upper{added: map[string]record{}, deleted: map[string]bool{}}
	remove := func(p string, r record) {
		if r.carried() {
			u.deleted[p] = true
		} else {
			u.leftOut = append(u.leftOut, p)
		}
	}
	hide := func(p string) error {
		if r, ok := before.records[p]; ok {
			remove(p, r)
		}
		for _, f := range before.below(p) {
			remove(f, before.records[f])
		}
		return walkFiles(project, p, remove)
	}
	err := filepath.WalkDir(dir, func(path string, d fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if path == dir {
			return nil
		}
		if d.Name() == ".git" {
			if d.IsDir() {
				return fs.SkipDir
			}
			return nil
		}
		p, err := filepath.Rel(dir, path)
		if err != nil {
			return err
		}
		var st unix.Stat_t
		if err := unix.Lstat(path, &st); err != nil {
			return &fs.PathError{Op: "lstat", Path: path, Err: err}
		}
		whiteout := st.Mode&unix.S_IFMT == unix.S_IFCHR && st.Rdev == 0
		switch {
		case !d.IsDir():
			if err := hide(p); err != nil {
				return err
			}
			r, err := lstatRecord(path)
			switch {
			case err != nil:
				return err
			case whiteout:
			case r.carried() && !gitName(p):
				u.added[p] = r
			default:
				u.leftOut = append(u.leftOut, p)
			}
		case opaque(path) || hasFile(project, p, before):
			return hide(p)
		}
		return nil
	})
	slices.Sort(u.leftOut)
	u.leftOut = slices.Compact(u.leftOut)
	return u, err
}

func hasFile(project, p string, before manifest) bool {
	if _, ok := before.records[p]; ok {
		return true
	}
	r, err := recordIn(project, p)
	return err == nil && !r.dir()
}

// gitName tells whether git refuses the path, as it refuses .git in any case.
func gitName(p string) bool {
	return slices.ContainsFunc(strings.Split(p, "/"), func(c string) bool { return strings.EqualFold(c, ".git") })
}

// collect works out what an ended session changed, once. inside runs git in the sandbox, which
// alone may read a repository the sandbox wrote: its configuration can name programs.
func collect(s *session, exe string, inside gitFunc) (changes, error) {
	var c changes
	b, err := os.ReadFile(s.path("changes.json"))
	if err == nil {
		return c, json.Unmarshal(b, &c)
	}
	if !errors.Is(err, fs.ErrNotExist) {
		return c, err
	}
	before, err := readManifest(s.path("manifest"))
	if err != nil {
		return c, err
	}
	openDirs(s.path("upper"))
	u, err := upperChanges(s.path("upper"), s.Project, before, isOpaque)
	if err != nil {
		return c, err
	}
	paths := maps.Clone(u.deleted)
	for p := range u.added {
		paths[p] = true
	}
	for p := range findIgnored(s, exe, inside, u, slices.Concat(slices.Sorted(maps.Keys(paths)), u.leftOut)) {
		c.Ignored++
		delete(paths, p)
		u.leftOut = slices.DeleteFunc(u.leftOut, func(l string) bool { return l == p })
	}

	r := openScratch(exe, s)
	if err := r.make(exe); err != nil {
		return c, err
	}
	old, added := map[string]string{}, map[string]string{}
	for p := range paths {
		now, err := recordIn(s.Project, p)
		if was, ok := before.records[p]; ok != (err == nil && !now.dir()) || ok && was != now {
			c.Stale = append(c.Stale, []byte(p))
		}
		if err == nil && now.carried() {
			old[p] = s.inProject(p)
		}
		if a, ok := u.added[p]; ok {
			added[p] = filepath.Join(s.path("upper"), p)
			if a.regular() && a.mode&0o400 == 0 {
				os.Chmod(added[p], fs.FileMode(a.mode&0o777|0o400))
			}
		}
	}
	base, err := r.sides(old, true)
	if err != nil {
		return c, err
	}
	// An original that can't be read can't be in a patch.
	for p := range old {
		if _, ok := base[p]; !ok {
			delete(added, p)
			u.leftOut = append(u.leftOut, p)
		}
	}
	changed, err := r.sides(added, true)
	if err != nil {
		return c, err
	}
	// Missing from one side only, it would read as a deletion.
	for p := range added {
		if _, ok := changed[p]; !ok {
			delete(base, p)
			u.leftOut = append(u.leftOut, p)
		}
	}
	// The trees hold the changed paths alone; overlayfs copies a file that is only touched.
	for p, b := range base {
		if b == changed[p] {
			delete(base, p)
			delete(changed, p)
		}
	}
	if c.Base, err = r.tree(base); err != nil {
		return c, err
	}
	if c.New, err = r.tree(changed); err != nil {
		return c, err
	}
	slices.Sort(u.leftOut)
	for _, p := range slices.Compact(u.leftOut) {
		c.LeftOut = append(c.LeftOut, []byte(p))
	}
	return c, writeJSON(s.path("changes.json"), c)
}

// findIgnored is those of the paths that either the project's or the sandbox's ignore files name.
func findIgnored(s *session, exe string, inside gitFunc, u upper, paths []string) map[string]bool {
	found := map[string]bool{}
	if s.GitDir != "" {
		links := map[string]bool{}
		out, err := ignored(projectGit(exe, s.Project), paths, func(d string) bool {
			is, ok := links[d]
			if !ok {
				r, err := lstatRecord(s.inProject(d))
				is = err == nil && r.symlink()
				links[d] = is
			}
			return is
		})
		if err != nil {
			fmt.Fprintf(os.Stderr, "pocketnix-sandbox: can't tell which files the project ignores: %v\n", err)
		}
		maps.Copy(found, out)
	}
	if inside != nil {
		// Fails without a repository in there, where nothing is ignored.
		out, _ := ignored(inside, paths, func(d string) bool { return u.added[d].symlink() })
		maps.Copy(found, out)
	}
	return found
}
