//go:build !remote

package main

import (
	"encoding/json"
	"log"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/godbus/dbus/v5"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// The xdg-desktop-portal Settings backend: apps that ask the desktop whether
// it's light or dark get Android's answer. Any other key gets an error, on
// which the portal asks the next backend in its config.

const (
	settingsIface = "org.freedesktop.impl.portal.Settings"

	appearanceNamespace = "org.freedesktop.appearance"
	colorSchemeKey      = "color-scheme"

	// The portal's color-scheme values.
	preferDark  = uint32(1)
	preferLight = uint32(2)

	// rewatch is how long follow waits for the agent's directory to be back.
	rewatch = 2 * time.Second
)

type appearance struct {
	conn *dbus.Conn
	// hostState is the file the agent keeps [protocol.HostState] in.
	hostState string

	// mu is held over a signal too, so that the last one sent is of the latest scheme.
	mu sync.Mutex
	// scheme is 0 until the phone has said.
	scheme uint32
}

func (a *appearance) colorScheme() uint32 {
	a.mu.Lock()
	defer a.mu.Unlock()
	return a.scheme
}

// Read answers one key.
func (a *appearance) Read(namespace, key string) (dbus.Variant, *dbus.Error) {
	scheme := a.colorScheme()
	if namespace != appearanceNamespace || key != colorSchemeKey || scheme == 0 {
		return dbus.Variant{}, dbus.NewError("org.freedesktop.portal.Error.NotFound", []any{"Requested setting not found"})
	}
	return dbus.MakeVariant(scheme), nil
}

// ReadAll answers the keys in the namespaces that match any of patterns.
func (a *appearance) ReadAll(patterns []string) (map[string]map[string]dbus.Variant, *dbus.Error) {
	all := map[string]map[string]dbus.Variant{}
	if scheme := a.colorScheme(); scheme != 0 && namespaceMatches(appearanceNamespace, patterns) {
		all[appearanceNamespace] = map[string]dbus.Variant{colorSchemeKey: dbus.MakeVariant(scheme)}
	}
	return all, nil
}

// namespaceMatches goes by the portal's rule: no pattern or an empty one matches
// every namespace, and a trailing "*" any ending.
func namespaceMatches(namespace string, patterns []string) bool {
	for _, p := range patterns {
		prefix, glob := strings.CutSuffix(p, "*")
		if p == "" || p == namespace || glob && strings.HasPrefix(namespace, prefix) {
			return true
		}
	}
	return len(patterns) == 0
}

// refresh takes the theme from the agent's file and signals a change. A file
// that is gone or doesn't say leaves the theme as it was.
func (a *appearance) refresh() {
	b, err := os.ReadFile(a.hostState)
	if err != nil {
		return
	}
	var st protocol.HostState
	if err := json.Unmarshal(b, &st); err != nil {
		log.Printf("%s: %v", a.hostState, err)
		return
	}
	if st.Dark == nil {
		return
	}
	scheme := preferLight
	if *st.Dark {
		scheme = preferDark
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.scheme != scheme {
		a.scheme = scheme
		a.signal()
	}
}

// signal tells apps the scheme, once the phone has said. The caller holds mu.
func (a *appearance) signal() {
	if a.scheme == 0 {
		return
	}
	if err := a.conn.Emit(portalPath, settingsIface+".SettingChanged", appearanceNamespace, colorSchemeKey, dbus.MakeVariant(a.scheme)); err != nil {
		log.Printf("signal the theme: %v", err)
	}
}

// overrule signals the phone's theme again after another backend has signalled
// its own: the portal's order of backends holds for reads alone, and it passes
// on every one's signals.
func (a *appearance) overrule() error {
	signals := make(chan *dbus.Signal, 16)
	a.conn.Signal(signals)
	err := a.conn.AddMatchSignal(
		dbus.WithMatchInterface(settingsIface), dbus.WithMatchMember("SettingChanged"),
		dbus.WithMatchArg(0, appearanceNamespace), dbus.WithMatchArg(1, colorSchemeKey))
	if err != nil {
		return err
	}
	go func() {
		for s := range signals {
			// The bus sends its own signals here too, whatever the match.
			if s.Name != settingsIface+".SettingChanged" || slices.Contains(a.conn.Names(), s.Sender) {
				continue
			}
			a.mu.Lock()
			a.signal()
			a.mu.Unlock()
		}
	}()
	return nil
}

// follow refreshes on each new state from the agent, for good. The agent's
// restart takes the directory away and makes it anew.
func (a *appearance) follow() {
	for ; ; time.Sleep(rewatch) {
		watch, err := watchDir(filepath.Dir(a.hostState), syscall.IN_MOVED_TO)
		if err != nil {
			continue
		}
		// What came before the watch was there.
		a.refresh()
		for a.nextState(watch) {
			a.refresh()
		}
		watch.Close()
	}
}

// nextState waits for the file to be replaced; false once watch has lost its directory.
func (a *appearance) nextState(watch *os.File) bool {
	buf := make([]byte, 4<<10)
	for {
		n, err := watch.Read(buf)
		if err != nil {
			return false
		}
		replaced := false
		for mask, name := range inotifyEvents(buf[:n]) {
			if mask&syscall.IN_IGNORED != 0 {
				return false
			}
			replaced = replaced || name == filepath.Base(a.hostState)
		}
		if replaced {
			return true
		}
	}
}
