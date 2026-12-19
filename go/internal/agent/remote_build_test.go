//go:build remote

package agent_test

import (
	"testing"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// TestRemoteBuildReportsWhatItLeavesOut: the build without FUSE and D-Bus names
// hostfs and jobs nowhere, so a peer goes by the features map, and what's asked
// of it anyway fails with a code rather than obscurely.
func TestRemoteBuildReportsWhatItLeavesOut(t *testing.T) {
	h := start(t, baseConfig(), tcpAddr)
	ctl, err := h.client.Control()
	must(t, err)
	defer ctl.Close()
	for _, f := range []string{"hostfs", "jobs"} {
		if _, ok := ctl.Features[f]; ok {
			t.Errorf("features = %v, want no %s", ctl.Features, f)
		}
	}
	if err := ctl.JobRun("backup", "r1"); protocol.CodeOf(err) != protocol.CodeUnknownRequest {
		t.Errorf("a job-run: %v, want code %s", err, protocol.CodeUnknownRequest)
	}
	for _, f := range []string{"control", "terminal", "gui", "forward", "files", "host", "managed", "notify", "clipboard", "watch"} {
		if ctl.Features[f] == 0 {
			t.Errorf("features = %v, want %s", ctl.Features, f)
		}
	}

	c, err := h.client.Dial()
	must(t, err)
	defer c.Close()
	must(t, protocol.WriteJSON(c, protocol.Hello{Type: protocol.TypeHello, Version: protocol.Version, Stream: protocol.StreamHostFS}))
	if _, err := protocol.ReadHello(c); protocol.CodeOf(err) != protocol.CodeUnknownStream {
		t.Errorf("a hostfs stream: %v, want code %s", err, protocol.CodeUnknownStream)
	}
}
