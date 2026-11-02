//go:build remote

package main

import "github.com/nickolaj-jepsen/pocketnix/go/internal/agent"

// portHints: the remote build has no eBPF, so offers, if a config turns them
// on, poll /proc.
var portHints func() (agent.PortHints, error)
