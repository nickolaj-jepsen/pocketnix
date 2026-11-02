//go:build !remote

package agent_test

import (
	"testing"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// TestHelloFeatures: every stream's Hello from the agent carries its features
// map, whether the app's Hello has one (with names this agent doesn't know)
// or is a legacy app's without.
func TestHelloFeatures(t *testing.T) {
	h := start(t, baseConfig(), tcpAddr)
	served := []string{"terminal", "forward", "gui", "audio", "files", "hostfs", "control", "managed", "host", "notify", "clipboard"}
	for _, tc := range []struct {
		name, stream string
		app          map[string]int
	}{
		{"legacy app", protocol.StreamControl, nil},
		{"app", protocol.StreamControl, map[string]int{"terminal": 1, "teleport": 3}},
		{"pty", protocol.StreamPTY, map[string]int{"terminal": 1}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			c, err := h.client.Dial()
			must(t, err)
			defer c.Close()
			must(t, protocol.WriteJSON(c, protocol.Hello{Type: protocol.TypeHello, Version: protocol.Version, Stream: tc.stream, Features: tc.app}))
			got, err := protocol.ReadHello(c)
			must(t, err)
			for _, f := range served {
				if got.Features[f] != 1 {
					t.Errorf("features[%q] = %d, want 1 (map %v)", f, got.Features[f], got.Features)
				}
			}
		})
	}

	ctl, err := h.client.Control()
	must(t, err)
	defer ctl.Close()
	if ctl.Features["gui"] != 1 {
		t.Errorf("the client's Control.Features = %v, want gui 1", ctl.Features)
	}
}
