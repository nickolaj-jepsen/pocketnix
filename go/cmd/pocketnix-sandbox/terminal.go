package main

import (
	"os"
	"os/signal"

	"golang.org/x/sys/unix"
)

// terminal is the one on stdin, as it was before the command. A nil one is no terminal.
type terminal struct {
	fd         int
	state      *unix.Termios
	foreground bool
}

func openTerminal() *terminal {
	t := &terminal{fd: int(os.Stdin.Fd())}
	var err error
	if t.state, err = unix.IoctlGetTermios(t.fd, unix.TCGETS); err != nil {
		return nil
	}
	t.foreground = t.inForeground()
	return t
}

func (t *terminal) inForeground() bool {
	pgrp, err := unix.IoctlGetInt(t.fd, unix.TIOCGPGRP)
	return err == nil && pgrp == unix.Getpgrp()
}

// takeBack undoes what the command left of the terminal, and tells whether there is one to ask on.
// A shell's job groups die with it, and leave the terminal to a group without anyone in it.
func (t *terminal) takeBack() bool {
	if t == nil || !t.foreground {
		return t != nil && t.inForeground()
	}
	signal.Ignore(unix.SIGTTOU)
	defer signal.Reset(unix.SIGTTOU)
	if unix.IoctlSetPointerInt(t.fd, unix.TIOCSPGRP, unix.Getpgrp()) != nil {
		return false
	}
	return unix.IoctlSetTermios(t.fd, unix.TCSETSW, t.state) == nil
}
