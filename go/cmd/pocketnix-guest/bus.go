//go:build !remote

package main

import "github.com/nickolaj-jepsen/pocketnix/go/internal/notifyd"

func notifyDaemon(socket, version string) error { return notifyd.Run(socket, version) }
