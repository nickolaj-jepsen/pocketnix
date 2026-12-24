//go:build !remote

package main

import (
	"bufio"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/godbus/dbus/v5"
)

const busConfig = `<!DOCTYPE busconfig PUBLIC "-//freedesktop//DTD D-Bus Bus Configuration 1.0//EN"
 "http://www.freedesktop.org/standards/dbus/1.0/busconfig.dtd">
<busconfig>
  <type>session</type>
  <listen>unix:path=SOCKET</listen>
  <auth>EXTERNAL</auth>
  <policy context="default">
    <allow send_destination="*" eavesdrop="true"/>
    <allow eavesdrop="true"/>
    <allow own="*"/>
  </policy>
</busconfig>
`

// privateBus makes a bus of its own the test's session bus and returns a connection to it.
func privateBus(t *testing.T) *dbus.Conn {
	t.Helper()
	daemon, err := exec.LookPath("dbus-daemon")
	if err != nil {
		t.Skip("no dbus-daemon")
	}
	dir := t.TempDir()
	conf := filepath.Join(dir, "bus.conf")
	must(t, os.WriteFile(conf, []byte(strings.Replace(busConfig, "SOCKET", filepath.Join(dir, "bus"), 1)), 0o644))
	cmd := exec.Command(daemon, "--config-file="+conf, "--nofork", "--print-address")
	out, err := cmd.StdoutPipe()
	must(t, err)
	must(t, cmd.Start())
	t.Cleanup(func() {
		cmd.Process.Kill()
		cmd.Wait()
	})
	addr, err := bufio.NewReader(out).ReadString('\n')
	must(t, err)
	t.Setenv("DBUS_SESSION_BUS_ADDRESS", strings.TrimSpace(addr))
	conn, err := dbus.Connect(strings.TrimSpace(addr))
	must(t, err)
	t.Cleanup(func() { conn.Close() })
	return conn
}

// replace puts body in path as the agent does, by a rename.
func replace(t *testing.T, path, body string) {
	t.Helper()
	tmp := path + ".new"
	must(t, os.WriteFile(tmp, []byte(body), 0o644))
	must(t, os.Rename(tmp, path))
}

// servePortal runs the portal on file and returns a proxy to it once it owns its name.
func servePortal(t *testing.T, conn *dbus.Conn, file string) dbus.BusObject {
	t.Helper()
	failed := make(chan error, 1)
	go func() { failed <- portal([]string{"--host-state", file}) }()
	deadline := time.Now().Add(5 * time.Second)
	for {
		var owned bool
		must(t, conn.BusObject().Call("org.freedesktop.DBus.NameHasOwner", 0, portalBusName).Store(&owned))
		if owned {
			return conn.Object(portalBusName, portalPath)
		}
		select {
		case err := <-failed:
			t.Fatalf("portal ended: %v", err)
		case <-time.After(10 * time.Millisecond):
		}
		if time.Now().After(deadline) {
			t.Fatal("the portal has no name within 5s")
		}
	}
}

// nextScheme returns the color-scheme of the next SettingChanged.
func nextScheme(t *testing.T, signals <-chan *dbus.Signal) uint32 {
	t.Helper()
	deadline := time.After(10 * time.Second)
	for {
		select {
		case s := <-signals:
			if s.Name != "org.freedesktop.impl.portal.Settings.SettingChanged" {
				continue
			}
			var namespace, key string
			var value uint32
			must(t, dbus.Store(s.Body, &namespace, &key, &value))
			if namespace != "org.freedesktop.appearance" || key != "color-scheme" {
				t.Fatalf("signal for %s %s", namespace, key)
			}
			return value
		case <-deadline:
			t.Fatal("no SettingChanged within 10s")
		}
	}
}

func TestAppearanceFollowsThePhone(t *testing.T) {
	conn := privateBus(t)
	dir := filepath.Join(t.TempDir(), "agent")
	must(t, os.Mkdir(dir, 0o755))
	file := filepath.Join(dir, "host.json")
	replace(t, file, `{"online":true,"dark":true,"connected":true}`)
	must(t, conn.AddMatchSignal(dbus.WithMatchInterface("org.freedesktop.impl.portal.Settings")))
	signals := make(chan *dbus.Signal, 16)
	conn.Signal(signals)
	backend := servePortal(t, conn, file)

	read := func(namespace, key string) (uint32, error) {
		var v uint32
		err := backend.Call("org.freedesktop.impl.portal.Settings.Read", 0, namespace, key).Store(&v)
		return v, err
	}
	if v, err := read("org.freedesktop.appearance", "color-scheme"); err != nil || v != 1 {
		t.Errorf("dark phone: %d, %v", v, err)
	}
	// The next backend has these.
	for _, key := range [][2]string{{"org.freedesktop.appearance", "contrast"}, {"org.gnome.desktop.interface", "color-scheme"}} {
		if v, err := read(key[0], key[1]); err == nil {
			t.Errorf("%v answered %d", key, v)
		}
	}
	if v := nextScheme(t, signals); v != 1 {
		t.Errorf("first signal: %d", v)
	}

	replace(t, file, `{"online":true,"dark":false,"connected":true}`)
	if v := nextScheme(t, signals); v != 2 {
		t.Errorf("light phone signals %d", v)
	}
	if v, err := read("org.freedesktop.appearance", "color-scheme"); err != nil || v != 2 {
		t.Errorf("light phone: %d, %v", v, err)
	}

	// Another backend's theme reaches running apps past the portal's order: the phone's follows it.
	must(t, conn.Emit(portalPath, "org.freedesktop.impl.portal.Settings.SettingChanged",
		"org.freedesktop.appearance", "color-scheme", dbus.MakeVariant(uint32(1))))
	if other, phone := nextScheme(t, signals), nextScheme(t, signals); other != 1 || phone != 2 {
		t.Errorf("another backend's %d is followed by %d", other, phone)
	}

	// The agent restarts: systemd removes its directory, and the state comes with the app.
	must(t, os.RemoveAll(dir))
	must(t, os.Mkdir(dir, 0o755))
	replace(t, file, `{"online":true,"dark":true,"connected":true}`)
	if v := nextScheme(t, signals); v != 1 {
		t.Errorf("after a restart: %d", v)
	}
}

func TestAppearanceBeforeThePhoneSaid(t *testing.T) {
	a := &appearance{hostState: filepath.Join(t.TempDir(), "host.json")}
	a.refresh()
	// An app from before the theme.
	replace(t, a.hostState, `{"online":true,"connected":true}`)
	a.refresh()
	if v, err := a.Read("org.freedesktop.appearance", "color-scheme"); err == nil {
		t.Errorf("answered %v", v)
	}
	if all, _ := a.ReadAll(nil); len(all) != 0 {
		t.Errorf("ReadAll gave %v", all)
	}
}

func TestAppearanceReadAllNamespaces(t *testing.T) {
	a := &appearance{scheme: 1}
	for _, c := range []struct {
		patterns []string
		want     bool
	}{
		{nil, true},
		{[]string{""}, true},
		{[]string{"org.freedesktop.appearance"}, true},
		{[]string{"org.gnome.*", "org.freedesktop.*"}, true},
		{[]string{"org.gnome.desktop.interface"}, false},
		{[]string{"org.freedesktop"}, false},
	} {
		all, err := a.ReadAll(c.patterns)
		if err != nil {
			t.Fatal(err)
		}
		if _, got := all["org.freedesktop.appearance"]["color-scheme"]; got != c.want {
			t.Errorf("ReadAll(%q) = %v", c.patterns, all)
		}
	}
}
