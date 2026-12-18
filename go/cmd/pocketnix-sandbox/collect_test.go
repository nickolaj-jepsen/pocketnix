package main

import (
	"maps"
	"os"
	"path/filepath"
	"slices"
	"testing"

	"golang.org/x/sys/unix"
)

func notOpaque(string) bool { return false }

// upperOf reads an upper directory over a project that is as it was when the sandbox started.
func upperOf(t *testing.T, project files, dir string, opaque func(string) bool) (added, deleted, leftOut []string) {
	t.Helper()
	root := tempDir(t)
	project.write(t, root)
	before, err := takeManifest(root)
	must(t, err)
	u, err := upperChanges(dir, root, before, opaque)
	must(t, err)
	return slices.Sorted(maps.Keys(u.added)), slices.Sorted(maps.Keys(u.deleted)), u.leftOut
}

func wantPaths(t *testing.T, what string, got []string, want ...string) {
	t.Helper()
	if !slices.Equal(got, want) {
		t.Errorf("%s: got %q, want %q", what, got, want)
	}
}

func TestUpperChangesDeletion(t *testing.T) {
	dir := tempDir(t)
	whiteOutAt(t, filepath.Join(dir, "file"))
	whiteOutAt(t, filepath.Join(dir, "dir"))
	added, deleted, _ := upperOf(t, files{"file": "1", "dir/a": "2", "dir/b/c": "3", "dirt": "4"}, dir, notOpaque)
	wantPaths(t, "added", added)
	wantPaths(t, "deleted", deleted, "dir/a", "dir/b/c", "file")
}

func TestUpperChangesOpaqueDirectory(t *testing.T) {
	dir := tempDir(t)
	files{"dir/new": "n", "plain/new": "n"}.write(t, dir)
	added, deleted, _ := upperOf(t, files{"dir/old": "1", "plain/old": "2"}, dir, func(p string) bool { return filepath.Base(p) == "dir" })
	wantPaths(t, "added", added, "dir/new", "plain/new")
	wantPaths(t, "deleted", deleted, "dir/old")
}

func TestUpperChangesDirectoryOverFile(t *testing.T) {
	dir := tempDir(t)
	files{"thing/new": "n"}.write(t, dir)
	added, deleted, _ := upperOf(t, files{"thing": "1"}, dir, notOpaque)
	wantPaths(t, "added", added, "thing/new")
	wantPaths(t, "deleted", deleted, "thing")
}

func TestUpperChangesFileOverDirectory(t *testing.T) {
	dir := tempDir(t)
	files{"thing": "n"}.write(t, dir)
	added, deleted, _ := upperOf(t, files{"thing/a": "1"}, dir, notOpaque)
	wantPaths(t, "added", added, "thing")
	wantPaths(t, "deleted", deleted, "thing/a")
}

func TestUpperChangesSkipsGitDir(t *testing.T) {
	dir := tempDir(t)
	files{".git/config": "x", "sub/.git": "gitdir: elsewhere", "sub/file": "x"}.write(t, dir)
	whiteOutAt(t, filepath.Join(dir, "gone"))
	added, deleted, leftOut := upperOf(t, files{".git/config": "y", "gone/.git/config": "y", "gone/file": "y"}, dir, notOpaque)
	wantPaths(t, "added", added, "sub/file")
	wantPaths(t, "deleted", deleted, "gone/file")
	wantPaths(t, "left out", leftOut)
}

func TestUpperChangesSpecialFileIsLeftOut(t *testing.T) {
	dir := tempDir(t)
	files{"run/file": "x", "sub/.GIT/config": "x"}.write(t, dir)
	must(t, unix.Mkfifo(filepath.Join(dir, "run/fifo"), 0o600))
	added, _, leftOut := upperOf(t, files{}, dir, notOpaque)
	wantPaths(t, "added", added, "run/file")
	wantPaths(t, "left out", leftOut, "run/fifo", "sub/.GIT/config")
}

func TestManifestRoundTrip(t *testing.T) {
	dir := tempDir(t)
	files{"a b\nc\xff": "1", "dir/link": "-> nowhere"}.write(t, dir)
	m, err := takeManifest(dir)
	must(t, err)
	at := filepath.Join(tempDir(t), "manifest")
	must(t, m.write(at))
	got, err := readManifest(at)
	must(t, err)
	if len(m.records) != 2 || !maps.Equal(got.records, m.records) {
		t.Errorf("got %v, want %v", got.records, m.records)
	}
}

func TestIgnoredFilesAreCounted(t *testing.T) {
	dir := committed(t, files{".gitignore": "*.o\nbuild/\nrun/\n", "forced": "1"})
	s := startSession(t, dir)
	files{"a.o": "x", "build/out": "x", "source": "x"}.write(t, s.path("upper"))
	must(t, os.Mkdir(filepath.Join(s.path("upper"), "run"), 0o700))
	must(t, unix.Mkfifo(filepath.Join(s.path("upper"), "run/fifo"), 0o600))
	c := collected(t, s)
	if c.Ignored != 3 || len(c.LeftOut) != 0 {
		t.Errorf("got %d ignored and %q left out, want 3 and none", c.Ignored, c.LeftOut)
	}
	wantPaths(t, "changed", changedPaths(t, s, c), "source")
}

// git fails for every path asked about when one is in a submodule or beyond a symlink.
func TestIgnoredPastSubmoduleAndSymlink(t *testing.T) {
	lib := committed(t, files{".gitignore": "*.tmp\n", "lib.c": "1"})
	dir := committed(t, files{".gitignore": "*.o\n", "link": "-> elsewhere"})
	runGit(t, dir, "submodule", "--quiet", "add", lib, "lib")
	runGit(t, dir, "commit", "-q", "-m", "submodule")
	s := startSession(t, dir)
	files{"lib/new.c": "x", "lib/new.tmp": "x", "link/file": "x", "a.o": "x"}.write(t, s.path("upper"))
	c := collected(t, s)
	if c.Ignored != 2 {
		t.Errorf("got %d ignored, want a.o and lib/new.tmp", c.Ignored)
	}
	wantPaths(t, "changed", changedPaths(t, s, c), "lib/new.c", "link", "link/file")
}

func changedPaths(t *testing.T, s *session, c changes) []string {
	t.Helper()
	all, err := openScratch(gitExe(t), s).diff(c.Base, c.New)
	must(t, err)
	var paths []string
	for _, c := range all {
		paths = append(paths, c.path)
	}
	slices.Sort(paths)
	return paths
}
