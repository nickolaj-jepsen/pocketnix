//go:build remote

package main

import "errors"

// The remote build has no D-Bus: on a remote, the session bus's notification
// daemon and portals are the machine's own.

func notifyDaemon(string, string) error {
	return errors.New("notifyd isn't in the remote build")
}

func portal([]string) error {
	return errors.New("portal isn't in the remote build")
}
