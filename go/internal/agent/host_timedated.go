//go:build !remote

package agent

import "github.com/godbus/dbus/v5"

// setTimeZone sets the system timezone through timedated, as timedatectl does.
func setTimeZone(id string) error {
	if err := validZone(id, tzdirs()); err != nil {
		return err
	}
	conn, err := dbus.ConnectSystemBus()
	if err != nil {
		return err
	}
	defer conn.Close()
	return conn.Object("org.freedesktop.timedate1", "/org/freedesktop/timedate1").
		Call("org.freedesktop.timedate1.SetTimezone", 0, id, false).Err
}
