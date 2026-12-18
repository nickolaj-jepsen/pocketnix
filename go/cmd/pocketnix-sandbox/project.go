package main

import (
	"bytes"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"unicode/utf8"

	"golang.org/x/sys/unix"
)

// project is what a sandbox puts under review.
type project struct {
	root string
	// Where the command starts, in root.
	start string
	// The repository's common directory, "" when root isn't a git work tree.
	gitDir string
}

// within tells whether p is dir or below it; both are clean and absolute.
func within(dir, p string) bool {
	return p == dir || strings.HasPrefix(p, strings.TrimSuffix(dir, "/")+"/")
}

// outside is p, or "" when dir holds it.
func outside(dir, p string) string {
	if p != "" && within(dir, p) {
		return ""
	}
	return p
}

// findProject is the git work tree holding dir, else dir itself: also when the work tree is one no
// sandbox can take, as a home kept under git. home and state are resolved paths.
func findProject(dir, home, state string) (project, error) {
	start, err := realDir(dir)
	if err != nil {
		return project{}, err
	}
	top, gitDir, err := workTree(start)
	if err != nil {
		return project{}, err
	}
	if top == "" || refusePath(top, home, state) != nil {
		top, gitDir = start, ""
	}
	if err := refusePath(top, home, state); err != nil {
		return project{}, err
	}
	return project{root: top, start: start, gitDir: gitDir}, nil
}

func realDir(dir string) (string, error) {
	abs, err := filepath.Abs(dir)
	if err != nil {
		return "", err
	}
	real, err := filepath.EvalSymlinks(abs)
	if err != nil {
		return "", err
	}
	if fi, err := os.Stat(real); err != nil {
		return "", err
	} else if !fi.IsDir() {
		return "", fmt.Errorf("%s isn't a directory", dir)
	}
	return real, nil
}

// workTree finds the git work tree holding dir and its repository's common directory, or nothing.
func workTree(dir string) (top, common string, err error) {
	for d := dir; ; d = filepath.Dir(d) {
		dotGit := filepath.Join(d, ".git")
		fi, err := os.Stat(dotGit)
		if err == nil {
			common, err := commonDir(dotGit, fi.IsDir())
			if err != nil {
				return "", "", fmt.Errorf("%s names no repository: %w", dotGit, err)
			}
			if common != "" {
				return d, common, nil
			}
		}
		if d == "/" {
			return "", "", nil
		}
	}
}

// commonDir resolves a work tree's .git, which a linked work tree and a submodule have as a file.
// "" is a directory of that name that holds no repository.
func commonDir(dotGit string, isDir bool) (string, error) {
	gitDir := dotGit
	if !isDir {
		b, err := os.ReadFile(dotGit)
		if err != nil {
			return "", err
		}
		p, ok := strings.CutPrefix(strings.TrimRight(string(b), "\r\n"), "gitdir: ")
		if !ok {
			return "", errors.New("no gitdir line")
		}
		gitDir = absFrom(filepath.Dir(dotGit), p)
	}
	if b, err := os.ReadFile(filepath.Join(gitDir, "commondir")); err == nil {
		gitDir = absFrom(gitDir, strings.TrimRight(string(b), "\r\n"))
	}
	if _, err := os.Lstat(filepath.Join(gitDir, "HEAD")); err != nil {
		if isDir && errors.Is(err, fs.ErrNotExist) {
			return "", nil
		}
		return "", err
	}
	return filepath.EvalSymlinks(gitDir)
}

func absFrom(base, p string) string {
	if filepath.IsAbs(p) {
		return filepath.Clean(p)
	}
	return filepath.Join(base, p)
}

// refusePath fails for a directory whose overlay would hide, or hand over, what the sandbox keeps apart.
func refusePath(root, home, state string) error {
	switch {
	case root == "/":
		return errors.New("/ can't be a project")
	case within(root, home):
		return fmt.Errorf("%s is your home or holds it: run in a project's directory", root)
	case within(root, state):
		return fmt.Errorf("%s holds the sandboxes' own directory, %s", root, state)
	case !utf8.ValidString(root):
		return fmt.Errorf("%q isn't UTF-8", root)
	}
	for _, d := range []string{"/nix", "/run", "/proc", "/sys", "/dev"} {
		if within(d, root) {
			return fmt.Errorf("%s is under %s, which a sandbox doesn't take", root, d)
		}
	}
	return nil
}

// refuseMounts fails for a project an overlay can't show whole, given /proc/self/mountinfo's text.
func refuseMounts(root, mountinfo string) error {
	for line := range strings.Lines(mountinfo) {
		fields := strings.Fields(line)
		if len(fields) < 5 {
			continue
		}
		if at := unescapeMount(fields[4]); at != root && within(root, at) {
			return fmt.Errorf("%s is mounted inside the project, and a sandbox can't see into it: unmount it, or run below another directory", at)
		}
	}
	return nil
}

// unescapeMount undoes mountinfo's octal escapes.
func unescapeMount(s string) string {
	var b strings.Builder
	for i := 0; i < len(s); i++ {
		if s[i] == '\\' && i+3 < len(s) {
			if n, err := strconv.ParseUint(s[i+1:i+4], 8, 8); err == nil {
				b.WriteByte(byte(n))
				i += 3
				continue
			}
		}
		b.WriteByte(s[i])
	}
	return b.String()
}

// refuseFilesystem fails for a project on FUSE: overlayfs reads the lower side as if nobody else
// wrote it, and a shared Android folder has neither symlinks nor permissions.
func refuseFilesystem(root string) error {
	var st unix.Statfs_t
	if err := unix.Statfs(root, &st); err != nil {
		return &fs.PathError{Op: "statfs", Path: root, Err: err}
	}
	if st.Type == unix.FUSE_SUPER_MAGIC {
		return fmt.Errorf("%s is on a shared folder (FUSE): copy it into the guest first", root)
	}
	return nil
}

// record is what a file was when the sandbox started. Overlayfs keeps no copy of an original, so
// only this tells one that is still there from one that changed.
type record struct {
	mode         uint32
	size         int64
	mtime, ctime int64
	ino          uint64
}

func lstatRecord(path string) (record, error) {
	var st unix.Stat_t
	if err := unix.Lstat(path, &st); err != nil {
		return record{}, &fs.PathError{Op: "lstat", Path: path, Err: err}
	}
	return record{mode: st.Mode, size: st.Size, mtime: st.Mtim.Nano(), ctime: st.Ctim.Nano(), ino: st.Ino}, nil
}

// recordIn is lstatRecord of root's own path p: what is beyond a symlink isn't there.
func recordIn(root, p string) (record, error) {
	for i, c := range p {
		if c != '/' {
			continue
		}
		if r, err := lstatRecord(filepath.Join(root, p[:i])); err != nil {
			return r, err
		} else if !r.dir() {
			return record{}, &fs.PathError{Op: "lstat", Path: filepath.Join(root, p), Err: unix.ENOTDIR}
		}
	}
	return lstatRecord(filepath.Join(root, p))
}

func (r record) regular() bool { return r.mode&unix.S_IFMT == unix.S_IFREG }
func (r record) symlink() bool { return r.mode&unix.S_IFMT == unix.S_IFLNK }
func (r record) dir() bool     { return r.mode&unix.S_IFMT == unix.S_IFDIR }

// carried tells whether git has such a thing.
func (r record) carried() bool { return r.regular() || r.symlink() }

// manifest has a record of each regular file and symlink outside .git, by its path in the project.
type manifest struct {
	records map[string]record
	paths   []string
}

func newManifest(records map[string]record) manifest {
	m := manifest{records: records, paths: make([]string, 0, len(records))}
	for p := range records {
		m.paths = append(m.paths, p)
	}
	slices.Sort(m.paths)
	return m
}

// below is the records' paths below dir.
func (m manifest) below(dir string) []string {
	from, _ := slices.BinarySearch(m.paths, dir+"/")
	to := from
	for to < len(m.paths) && strings.HasPrefix(m.paths[to], dir+"/") {
		to++
	}
	return m.paths[from:to]
}

// walkFiles calls fn for everything but directories at or below p in root, skipping each .git. What
// may not be read, or goes meanwhile, is passed over.
func walkFiles(root, p string, fn func(rel string, r record)) error {
	top := filepath.Join(root, p)
	if _, err := recordIn(root, p); err != nil {
		return nil
	}
	return filepath.WalkDir(top, func(path string, d fs.DirEntry, err error) error {
		if err != nil {
			if errors.Is(err, fs.ErrPermission) || errors.Is(err, fs.ErrNotExist) || errors.Is(err, unix.ENOTDIR) {
				return nil
			}
			return err
		}
		if d.Name() == ".git" && path != root {
			if d.IsDir() {
				return fs.SkipDir
			}
			return nil
		}
		if d.IsDir() {
			return nil
		}
		r, err := lstatRecord(path)
		if err != nil {
			return nil
		}
		rel, err := filepath.Rel(root, path)
		if err == nil {
			fn(rel, r)
		}
		return err
	})
}

func takeManifest(root string) (manifest, error) {
	records := map[string]record{}
	err := walkFiles(root, "", func(p string, r record) {
		if r.carried() {
			records[p] = r
		}
	})
	return newManifest(records), err
}

// The file is NUL-ended records, as a path may hold any other byte.
func (m manifest) write(path string) error {
	var b bytes.Buffer
	for _, p := range m.paths {
		r := m.records[p]
		fmt.Fprintf(&b, "%o %d %d %d %d %s\x00", r.mode, r.size, r.mtime, r.ctime, int64(r.ino), p)
	}
	return os.WriteFile(path, b.Bytes(), 0o600)
}

func readManifest(path string) (manifest, error) {
	b, err := os.ReadFile(path)
	if err != nil {
		return manifest{}, err
	}
	records := map[string]record{}
	for len(b) > 0 {
		one, rest, ended := bytes.Cut(b, []byte{0})
		b = rest
		head := bytes.SplitN(one, []byte(" "), 6)
		if !ended || len(head) != 6 {
			return manifest{}, fmt.Errorf("%s is cut short", path)
		}
		mode, err := strconv.ParseUint(string(head[0]), 8, 32)
		var n [4]int64
		for i := range n {
			if err == nil {
				n[i], err = strconv.ParseInt(string(head[i+1]), 10, 64)
			}
		}
		if err != nil {
			return manifest{}, fmt.Errorf("%s: %w", path, err)
		}
		r := record{mode: uint32(mode), size: n[0], mtime: n[1], ctime: n[2], ino: uint64(n[3])}
		records[string(head[5])] = r
	}
	return newManifest(records), nil
}
