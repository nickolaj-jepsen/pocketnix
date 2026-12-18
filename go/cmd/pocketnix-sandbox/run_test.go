package main

import (
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
)

func TestSandboxEnvDropsUnlisted(t *testing.T) {
	var p profile
	p.Environment.Pass = []string{"NPM_CONFIG_*", "ONE"}
	p.Environment.Set = map[string]string{"SET": "set", "BOTH": "set", "ONE": "set"}
	env := sandboxEnv([]string{
		"PATH=/caller", "HOME=/caller", "TERM=xterm", "LC_ALL=C",
		"NPM_CONFIG_X=1", "ONE=1", "ONE_MORE=1",
		"DBUS_SESSION_BUS_ADDRESS=unix:path=/run/user/1/bus", "POCKETNIX_GUEST_SOCKET=/s", "POCKETNIX_TAB=1",
		"WAYLAND_DISPLAY=w", "SSH_AUTH_SOCK=/a", "API_KEY=k", "XDG_RUNTIME_DIR=/caller",
	}, p, map[string]string{"BOTH": "file"}, "/home/a", "/nix/store/x/bin", 1000)
	for _, kv := range []string{"PATH=/nix/store/x/bin", "HOME=/home/a", "TERM=xterm", "LC_ALL=C", "NPM_CONFIG_X=1", "ONE=set", "SET=set", "BOTH=file", "XDG_RUNTIME_DIR=/run/user/1000"} {
		if !slices.Contains(env, kv) {
			t.Errorf("no %s in %q", kv, env)
		}
	}
	for _, kv := range env {
		name, _, _ := strings.Cut(kv, "=")
		if slices.Contains([]string{"DBUS_SESSION_BUS_ADDRESS", "POCKETNIX_GUEST_SOCKET", "POCKETNIX_TAB", "WAYLAND_DISPLAY", "SSH_AUTH_SOCK", "API_KEY", "ONE_MORE"}, name) {
			t.Errorf("%s came through", kv)
		}
	}
}

func TestSandboxPathKeepsStoreEntries(t *testing.T) {
	dir := tempDir(t)
	files{
		"store/pkg/bin/tool": "!", "profile": "-> store/pkg", "project/node_modules/.bin/x": "!",
		"cargo/bin/x": "!", "home/.cargo": "-> ../cargo", "elsewhere/x": "!",
	}.write(t, dir)
	at := func(p string) string { return filepath.Join(dir, p) }
	got := sandboxPath(strings.Join([]string{
		at("profile/bin"), at("store/pkg/bin"), at("project/node_modules/.bin"), at("home/.cargo/bin"), at("elsewhere"), at("missing"), ".", "",
	}, ":"), []binding{{at("store"), at("store")}, {at("project"), at("project")}, {at("cargo"), at("home/.cargo")}})
	want := strings.Join([]string{at("store/pkg/bin"), at("project/node_modules/.bin"), at("home/.cargo/bin")}, ":")
	if got != want {
		t.Errorf("got %s, want %s", got, want)
	}
}

func TestTokenNotInArgv(t *testing.T) {
	home := tempDir(t)
	files{"token": "s3cret\n", "app/a": "1"}.write(t, home)
	var p profile
	p.Environment.FromFiles = map[string]string{"TOKEN": "token"}
	proj := project{root: filepath.Join(home, "app"), start: filepath.Join(home, "app")}
	o, err := openProfile("p", p, proj, home, filepath.Join(home, "state"), 1000)
	must(t, err)
	if !slices.Contains(o.env, "TOKEN=s3cret") {
		t.Errorf("no token in %q", o.env)
	}
	s := startSession(t, proj.root)
	args := bwrapArgs(mounts{session: s, uid: 1000, home: home, self: "/self"}, s.StartDir)
	if slices.ContainsFunc(args, func(a string) bool { return strings.Contains(a, "s3cret") || a == "--setenv" }) {
		t.Errorf("the token is in %q", args)
	}
}

func TestProfileRefusals(t *testing.T) {
	home := tempDir(t)
	files{"there/x": "1", "state/pocketnix-sandbox/x": "1"}.write(t, home)
	with := func(set func(*profile)) (p profile) {
		set(&p)
		return p
	}
	for option, p := range map[string]profile{
		"network.allowedHosts":        with(func(p *profile) { p.Network.AllowedHosts = []string{"https://a"} }),
		"home.copy":                   with(func(p *profile) { p.Home.Copy = []string{"missing"} }),
		"home.readOnly":               with(func(p *profile) { p.Home.ReadOnly = []string{"../x"} }),
		"home.writable":               with(func(p *profile) { p.Home.Writable = []string{"state"} }),
		"environment.fromFiles.TOKEN": with(func(p *profile) { p.Environment.FromFiles = map[string]string{"TOKEN": "missing"} }),
	} {
		_, err := openProfile("p", p, project{root: home}, home, filepath.Join(home, "state/pocketnix-sandbox"), 1000)
		if err == nil || !strings.Contains(err.Error(), "pocketnix.guest.sandbox.profiles.p."+option) {
			t.Errorf("got %v, want it to name %s", err, option)
		}
	}
}

func TestCopyTreeIsWritable(t *testing.T) {
	dir := tempDir(t)
	files{"src/dir/a": "1", "src/link": "-> dir/a"}.write(t, dir)
	must(t, os.Chmod(filepath.Join(dir, "src/dir/a"), 0o444))
	must(t, copyTree(filepath.Join(dir, "src"), filepath.Join(dir, "home/.config/app")))
	copied := filepath.Join(dir, "home/.config/app")
	must(t, os.WriteFile(filepath.Join(copied, "dir/a"), []byte("2"), 0))
	if got := readFiles(t, copied); got["dir/a"] != "2" || got["link"] != "-> dir/a" {
		t.Errorf("got %q", got)
	}
}
