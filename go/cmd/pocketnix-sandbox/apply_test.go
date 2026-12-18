package main

import (
	"errors"
	"io/fs"
	"maps"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
)

func TestPatchRoundTrip(t *testing.T) {
	for _, c := range []struct {
		name          string
		before, upper files
		want          files
	}{
		{"text", files{"a": "1\n", "b": "2\n"}, files{"a": "3\n", "dir/new": "4"}, files{"a": "3\n", "b": "2\n", "dir/new": "4"}},
		{"binary", files{"a": "\x00\x01\xff"}, files{"a": "\x00\x02\xfe", "b": "\x00"}, files{"a": "\x00\x02\xfe", "b": "\x00"}},
		{"mode", files{"on": "x", "off": "!x"}, files{"on": "!x", "off": "x"}, files{"on": "!x", "off": "x"}},
		{"symlink", files{"a": "x", "l": "-> a"}, files{"l": "-> b", "a": "-> l", "dangling": "-> /nix/store/none"}, files{"l": "-> b", "a": "-> l", "dangling": "-> /nix/store/none"}},
		{"symlink to file", files{"l": "-> a"}, files{"l": "text"}, files{"l": "text"}},
		{"CRLF", files{".gitattributes": "* text=auto eol=lf\n", "a": "1\r\n"}, files{"a": "1\r\n2\r\n", "b": "3\r\n"}, files{".gitattributes": "* text=auto eol=lf\n", "a": "1\r\n2\r\n", "b": "3\r\n"}},
		{"odd names", files{"a b": "1"}, files{"a b": "2", "tab\tnew\nline": "3", "-n": "4", "\xff\"\\": "5", "git~1": "6"}, files{"a b": "2", "tab\tnew\nline": "3", "-n": "4", "\xff\"\\": "5", "git~1": "6"}},
		{"file to directory", files{"a": "1"}, files{"a/b/c": "2"}, files{"a/b/c": "2"}},
		{"symlink to directory", files{"a": "-> b", "b/c": "1"}, files{"a/c": "2"}, files{"a/c": "2", "b/c": "1"}},
		{"directory to file", files{"a/b/c": "1", "a/d": "2", "a/empty/nested": "/"}, files{"a": "3"}, files{"a": "3"}},
		{"no newline at the end", files{"a": "1"}, files{"a": "1\n"}, files{"a": "1\n"}},
		{"empty", files{}, files{"a": ""}, files{"a": ""}},
	} {
		t.Run(c.name, func(t *testing.T) {
			dir := committed(t, c.before)
			s := startSession(t, dir)
			c.upper.write(t, s.path("upper"))
			_, err := apply(s, gitExe(t), collected(t, s))
			must(t, err)
			if got := readFiles(t, dir); !maps.Equal(got, c.want) {
				t.Errorf("got %q, want %q", got, c.want)
			}
		})
	}
}

func TestApplyDeletes(t *testing.T) {
	dir := tempDir(t)
	files{"a": "1", "dir/b": "2", "c": "3"}.write(t, dir)
	s := startSession(t, dir)
	whiteOut(t, s, "a")
	whiteOut(t, s, "dir")
	n, err := apply(s, gitExe(t), collected(t, s))
	must(t, err)
	if got := readFiles(t, dir); n != 2 || !maps.Equal(got, files{"c": "3"}) {
		t.Errorf("%d changes left %q", n, got)
	}
}

func TestApplyInRepositorySubdirectory(t *testing.T) {
	outer := committed(t, files{"outer": "1", "app/a": "1"})
	dir := filepath.Join(outer, "app")
	home := outer
	proj, err := findProject(dir, home, tempDir(t))
	must(t, err)
	if proj.root != dir || proj.gitDir != "" {
		t.Fatalf("got the project %+v, want %s alone", proj, dir)
	}
	s, err := createSession(tempDir(t), sessionInfo{Project: proj.root, StartDir: proj.start})
	must(t, err)
	defer s.lock.Close()
	must(t, s.recordProject())
	files{"a": "2", "b": "3"}.write(t, s.path("upper"))
	_, err = apply(s, gitExe(t), collected(t, s))
	must(t, err)
	if got := readFiles(t, outer); !maps.Equal(got, files{"outer": "1", "app/a": "2", "app/b": "3"}) {
		t.Errorf("got %q", got)
	}
}

func TestApplyRunsNoProjectFilter(t *testing.T) {
	dir := committed(t, files{"a.txt": "1"})
	ran := filepath.Join(tempDir(t), "ran")
	files{".gitattributes": "*.txt filter=probe diff=probe\n"}.write(t, dir)
	runGit(t, dir, "config", "filter.probe.smudge", "touch "+ran+"; cat")
	runGit(t, dir, "config", "filter.probe.clean", "touch "+ran+"; cat")
	runGit(t, dir, "config", "diff.probe.command", "touch "+ran)
	s := startSession(t, dir)
	files{"a.txt": "2"}.write(t, s.path("upper"))
	_, err := apply(s, gitExe(t), collected(t, s))
	must(t, err)
	if _, err := os.Stat(ran); !errors.Is(err, fs.ErrNotExist) {
		t.Errorf("the project's filter ran (%v)", err)
	}
}

func TestApplyFinishesACutShortOne(t *testing.T) {
	dir := tempDir(t)
	files{"done": "1", "open": "1", "going": "1", "dir/going": "1"}.write(t, dir)
	s := startSession(t, dir)
	files{"done": "2", "open": "2", "new": "2", "dir": "2"}.write(t, s.path("upper"))
	whiteOut(t, s, "going")
	c := collected(t, s)
	must(t, os.Remove(filepath.Join(dir, "going")))
	must(t, os.RemoveAll(filepath.Join(dir, "dir")))
	files{"done": "2"}.write(t, dir)
	files{"open": "half"}.write(t, s.staging())
	_, err := apply(s, gitExe(t), c)
	must(t, err)
	want := files{"done": "2", "open": "2", "new": "2", "dir": "2"}
	if got := readFiles(t, dir); !maps.Equal(got, want) {
		t.Errorf("got %q, want %q", got, want)
	}
	if n, err := apply(s, gitExe(t), c); err != nil || n == 0 {
		t.Errorf("applying it again: %d, %v", n, err)
	}
}

// fullDisk is git that can't write a file past a few kilobytes.
func fullDisk(t *testing.T) string {
	t.Helper()
	at := filepath.Join(tempDir(t), "git")
	must(t, os.WriteFile(at, []byte("#!/bin/sh\ntrap '' XFSZ\nulimit -f 64\nexec "+gitExe(t)+" \"$@\"\n"), 0o755))
	return at
}

// A guest's disk fills up and its power goes: what a discard would then delete must not be the only copy.
func TestApplyOnFullDiskTouchesNothing(t *testing.T) {
	dir := tempDir(t)
	before := files{"a": "1", "big": "1", "z": "1", "dir/b": "1"}
	before.write(t, dir)
	s := startSession(t, dir)
	want := files{"a": "2", "big": strings.Repeat("\x00", 1<<20), "z": "2", "dir/b": "2", "new": "2"}
	want.write(t, s.path("upper"))
	c := collected(t, s)
	if _, err := apply(s, fullDisk(t), c); err == nil {
		t.Fatal("applied on a full disk")
	}
	if got := readFiles(t, dir); !maps.Equal(got, before) {
		t.Errorf("left %d of %d files, or changed some", len(got), len(before))
	}
	_, err := apply(s, gitExe(t), c)
	must(t, err)
	if got := readFiles(t, dir); !maps.Equal(got, want) {
		t.Error("applying it again didn't finish it")
	}
}

func TestApplyThatFailsHalfwayKeepsEveryFile(t *testing.T) {
	dir := tempDir(t)
	before := files{"a": "1", "locked/b": "1", "z": "1"}
	before.write(t, dir)
	s := startSession(t, dir)
	want := files{"a": "2", "locked/b": "2", "z": "2"}
	want.write(t, s.path("upper"))
	c := collected(t, s)
	locked := filepath.Join(dir, "locked")
	must(t, os.Chmod(locked, 0o555))
	t.Cleanup(func() { os.Chmod(locked, 0o755) })
	if _, err := apply(s, gitExe(t), c); err == nil {
		t.Skip("nothing is unwritable to this user")
	}
	got := readFiles(t, dir)
	for p := range before {
		if got[p] != before[p] && got[p] != want[p] {
			t.Errorf("%s is %q, neither as it was nor as it should be", p, got[p])
		}
	}
	must(t, os.Chmod(locked, 0o755))
	_, err := apply(s, gitExe(t), c)
	must(t, err)
	if got := readFiles(t, dir); !maps.Equal(got, want) {
		t.Errorf("applying it again left %q", got)
	}
}

func TestApplyKeepsPermissions(t *testing.T) {
	dir := tempDir(t)
	files{"private": "1"}.write(t, dir)
	must(t, os.Chmod(filepath.Join(dir, "private"), 0o600))
	s := startSession(t, dir)
	files{"private": "!2"}.write(t, s.path("upper"))
	_, err := apply(s, gitExe(t), collected(t, s))
	must(t, err)
	fi, err := os.Stat(filepath.Join(dir, "private"))
	must(t, err)
	if fi.Mode() != 0o700 {
		t.Errorf("got mode %v, want it private and executable", fi.Mode())
	}
}

// conflict applies a session that edits `mine` and `yours` after change changed the project, and
// wants it refused over the paths alone, with nothing written.
func conflict(t *testing.T, before, upper files, collectFirst bool, change func(dir string), want ...string) {
	t.Helper()
	dir := tempDir(t)
	before.write(t, dir)
	s := startSession(t, dir)
	upper.write(t, s.path("upper"))
	if collectFirst {
		collected(t, s)
	}
	change(dir)
	left := readFiles(t, dir)
	_, err := apply(s, gitExe(t), collected(t, s))
	c := (*conflictError)(nil)
	if !errors.As(err, &c) {
		t.Fatalf("got %v, want a conflict", err)
	}
	if !slices.Equal(c.paths, want) {
		t.Errorf("got conflicts at %q, want %q", c.paths, want)
	}
	if got := readFiles(t, dir); !maps.Equal(got, left) {
		t.Errorf("the project is %q, was %q", got, left)
	}
}

func TestConflictChangedOutside(t *testing.T) {
	conflict(t, files{"mine": "1", "yours": "1"}, files{"mine": "2", "yours": "2"}, true, func(dir string) {
		files{"yours": "3"}.write(t, dir)
	}, "yours")
}

func TestConflictModeChangedOutside(t *testing.T) {
	conflict(t, files{"mine": "1", "yours": "1"}, files{"mine": "2", "yours": "2"}, true, func(dir string) {
		must(t, os.Chmod(filepath.Join(dir, "yours"), 0o755))
	}, "yours")
}

func TestConflictCreatedOutside(t *testing.T) {
	for _, first := range []bool{true, false} {
		conflict(t, files{"mine": "1"}, files{"mine": "2", "yours": "2", "dir/new": "2"}, first, func(dir string) {
			files{"yours": "3", "dir": "a file"}.write(t, dir)
		}, map[bool][]string{true: {"dir/new", "yours"}, false: {"dir", "yours"}}[first]...)
	}
}

func TestConflictDirectoryBecameLinkOutside(t *testing.T) {
	elsewhere := tempDir(t)
	conflict(t, files{"mine": "1", "dir/old": "1"}, files{"mine": "2", "dir/new": "2"}, true, func(dir string) {
		must(t, os.RemoveAll(filepath.Join(dir, "dir")))
		must(t, os.Symlink(elsewhere, filepath.Join(dir, "dir")))
	}, "dir/new")
	if got := readFiles(t, elsewhere); len(got) > 0 {
		t.Errorf("wrote %q outside the project", got)
	}
}

func TestConflictDeletedOutside(t *testing.T) {
	for _, first := range []bool{true, false} {
		conflict(t, files{"mine": "1", "yours": "1"}, files{"mine": "2", "yours": "2"}, first, func(dir string) {
			must(t, os.Remove(filepath.Join(dir, "yours")))
		}, "yours")
	}
}

func TestConflictStaleBase(t *testing.T) {
	conflict(t, files{"mine": "1", "yours": "1"}, files{"mine": "2", "yours": "2"}, false, func(dir string) {
		files{"yours": "3"}.write(t, dir)
	}, "yours")
}

// What is in a directory's place, and what git wouldn't see before it has written half a patch.
func TestConflictInReplacedDirectory(t *testing.T) {
	conflict(t, files{"mine": "1", "dir/a": "1", "dir/.git/config": "1"}, files{"mine": "2", "dir": "2"}, true, func(dir string) {
		files{"dir/since": "3"}.write(t, dir)
	}, "dir/.git/config", "dir/since")
}

func TestSameChangeOutsideIsNoConflict(t *testing.T) {
	dir := tempDir(t)
	files{"a": "1", "b": "1"}.write(t, dir)
	s := startSession(t, dir)
	files{"a": "2", "b": "2"}.write(t, s.path("upper"))
	files{"a": "2"}.write(t, dir)
	_, err := apply(s, gitExe(t), collected(t, s))
	must(t, err)
	if got := readFiles(t, dir); !maps.Equal(got, files{"a": "2", "b": "2"}) {
		t.Errorf("got %q", got)
	}
}

func TestRemoveUnwritableTree(t *testing.T) {
	dir := tempDir(t)
	s := startSession(t, dir)
	files{"work/a/b": "1"}.write(t, s.dir)
	must(t, os.Chmod(filepath.Join(s.path("work"), "a"), 0o500))
	must(t, os.Chmod(s.path("work"), 0))
	at := s.dir
	must(t, s.remove())
	left, err := os.ReadDir(filepath.Dir(at))
	must(t, err)
	if len(left) > 0 {
		t.Errorf("left %v", left)
	}
}
