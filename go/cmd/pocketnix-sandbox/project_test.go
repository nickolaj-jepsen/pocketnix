package main

import (
	"path/filepath"
	"strings"
	"testing"
)

func TestProjectRefusals(t *testing.T) {
	root := tempDir(t)
	files{"home/app/a": "1", "home/state/x": "1"}.write(t, root)
	home, state := filepath.Join(root, "home"), filepath.Join(root, "home/state")
	for _, dir := range []string{"/", root, home, state, "/nix/store", "/proc", filepath.Join(root, "missing"), filepath.Join(home, "app/a")} {
		if p, err := findProject(dir, home, filepath.Join(state, "x")); err == nil {
			t.Errorf("%s was taken as %+v", dir, p)
		}
	}
	app := filepath.Join(home, "app")
	if p, err := findProject(app, home, state); err != nil || p.root != app {
		t.Errorf("got %+v, %v, want %s", p, err, app)
	}
}

func TestProjectRefusesMount(t *testing.T) {
	info := "30 1 0:1 / / rw - ext4 /dev/vda rw\n31 30 0:2 / /home/a/app rw - ext4 /dev/vdb rw\n32 30 0:3 / /home/a/application rw - tmpfs none rw\n"
	must(t, refuseMounts("/home/a/app", info))
	err := refuseMounts("/home/a/app", info+`33 31 0:4 / /home/a/app/a\040b rw - tmpfs none rw`+"\n")
	if err == nil || !strings.Contains(err.Error(), "/home/a/app/a b") {
		t.Errorf("got %v, want it to name the mount", err)
	}
}

func TestFindProject(t *testing.T) {
	dir := committed(t, files{"sub/deep/a": "1"})
	home := tempDir(t)
	p, err := findProject(filepath.Join(dir, "sub/deep"), home, home)
	must(t, err)
	if want := (project{root: dir, start: filepath.Join(dir, "sub/deep"), gitDir: filepath.Join(dir, ".git")}); p != want {
		t.Errorf("got %+v, want %+v", p, want)
	}
}

func TestFindProjectLinkedWorktree(t *testing.T) {
	dir := committed(t, files{"a": "1"})
	linked := filepath.Join(tempDir(t), "linked")
	runGit(t, dir, "worktree", "add", "-q", linked)
	home := tempDir(t)
	p, err := findProject(linked, home, home)
	must(t, err)
	if want := (project{root: linked, start: linked, gitDir: filepath.Join(dir, ".git")}); p != want {
		t.Errorf("got %+v, want %+v", p, want)
	}
	if got := outside(p.root, p.gitDir); got != p.gitDir {
		t.Errorf("got %q as the repository outside the project, want %s", got, p.gitDir)
	}
}

func TestFindSession(t *testing.T) {
	state := tempDir(t)
	var ids []string
	for range 2 {
		s, err := createSession(state, sessionInfo{Project: "/p/app"})
		must(t, err)
		defer s.lock.Close()
		ids = append(ids, s.id())
	}
	if _, err := findSession(state, "", "/p/app/sub"); err == nil || !strings.Contains(err.Error(), ids[0]) || !strings.Contains(err.Error(), ids[1]) {
		t.Errorf("got %v, want both ids", err)
	}
	if s, err := findSession(state, ids[1], "/"); err != nil || s.id() != ids[1] {
		t.Errorf("got %v, %v", s, err)
	}
	if _, err := findSession(state, "", "/p/application"); err == nil {
		t.Error("another project's session was found")
	}
	if _, err := findSession(state, "../"+filepath.Base(state), "/"); err == nil {
		t.Error("a path was taken for an id")
	}
}
