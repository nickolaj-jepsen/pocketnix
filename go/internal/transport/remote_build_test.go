//go:build remote

package transport

import (
	"errors"
	"path/filepath"
	"testing"
)

// TestRemoteBuildListensOnlyOnUnix: an agent reachable over TCP would hand its
// user's shell to anyone who reaches the port.
func TestRemoteBuildListensOnlyOnUnix(t *testing.T) {
	if l, err := Listen("tcp:127.0.0.1:0"); !errors.Is(err, ErrNoTCP) {
		if err == nil {
			l.Close()
		}
		t.Errorf("Listen(tcp) = %v, want ErrNoTCP", err)
	}
	l, err := Listen("unix:" + filepath.Join(t.TempDir(), "agent.sock"))
	if err != nil {
		t.Fatalf("Listen(unix) = %v", err)
	}
	l.Close()
}
