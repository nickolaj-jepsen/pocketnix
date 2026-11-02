//go:build !remote

package agent

import (
	"context"
	"errors"
	"io"
	"log"
	"os"
	"time"

	"github.com/godbus/dbus/v5"
)

const (
	login1        = "org.freedesktop.login1"
	login1Path    = "/org/freedesktop/login1"
	login1Manager = "org.freedesktop.login1.Manager"
)

// WatchInhibitors follows logind's inhibitors until ctx ends. logind
// signals every change, so an idle guest isn't woken to look.
func (s *Server) WatchInhibitors(ctx context.Context) { s.wakes.watch(ctx) }

func (t *wakeTracker) watch(ctx context.Context) {
	for {
		err := t.watchInhibitors(ctx)
		t.setInhibitors(nil)
		if ctx.Err() != nil {
			return
		}
		log.Printf("logind inhibitors: %v (retrying)", err)
		select {
		case <-ctx.Done():
			return
		case <-time.After(10 * time.Second):
		}
	}
}

func (t *wakeTracker) watchInhibitors(ctx context.Context) error {
	conn, err := dbus.ConnectSystemBus(dbus.WithContext(ctx))
	if err != nil {
		return err
	}
	defer conn.Close()
	// BlockInhibited and NCurrentInhibitors change with every inhibitor.
	if err := conn.AddMatchSignalContext(ctx,
		dbus.WithMatchSender(login1), dbus.WithMatchObjectPath(login1Path),
		dbus.WithMatchInterface("org.freedesktop.DBus.Properties"), dbus.WithMatchMember("PropertiesChanged"),
		dbus.WithMatchArg(0, login1Manager),
	); err != nil {
		return err
	}
	signals := make(chan *dbus.Signal, 16)
	conn.Signal(signals)
	obj := conn.Object(login1, login1Path)
	for {
		var list []inhibitor
		if err := obj.CallWithContext(ctx, login1Manager+".ListInhibitors", 0).Store(&list); err != nil {
			return err
		}
		t.setInhibitors(list)
		select {
		case <-ctx.Done():
			return ctx.Err()
		case _, ok := <-signals:
			if !ok {
				return errors.New("system bus connection closed")
			}
		}
		// One list answers a burst of signals.
		for len(signals) > 0 {
			<-signals
		}
	}
}

// LogindInhibit takes a logind sleep inhibitor (mode block) as "pocketnix",
// held until the returned file is closed.
func LogindInhibit(why string) (io.Closer, error) {
	conn, err := dbus.ConnectSystemBus()
	if err != nil {
		return nil, err
	}
	defer conn.Close()
	var fd dbus.UnixFD
	if err := conn.Object(login1, login1Path).Call(login1Manager+".Inhibit", 0, "sleep", "pocketnix", why, "block").Store(&fd); err != nil {
		return nil, err
	}
	return os.NewFile(uintptr(fd), "logind inhibitor"), nil
}
