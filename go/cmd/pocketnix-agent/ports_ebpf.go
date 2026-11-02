//go:build !remote

package main

import (
	"fmt"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/agent"
	"github.com/nickolaj-jepsen/pocketnix/go/internal/portwatch"
)

// portHints wakes the port watcher, which otherwise polls /proc.
var portHints = loadEBPF

// ebpfHints are the kernel's TCP sockets entering or leaving LISTEN.
type ebpfHints struct{ *portwatch.EBPF }

func loadEBPF() (agent.PortHints, error) {
	w, err := portwatch.LoadEBPF()
	if err != nil {
		return nil, fmt.Errorf("eBPF: %w", err)
	}
	return ebpfHints{w}, nil
}

func (h ebpfHints) Wait() error {
	_, err := h.Read()
	return err
}

func (ebpfHints) String() string { return "eBPF on the inet_sock_set_state raw tracepoint" }
