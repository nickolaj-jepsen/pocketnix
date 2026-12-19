//go:build remote

package agent

import (
	"context"
	"io"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// The remote build (nix/go.nix) has neither FUSE nor D-Bus: what needs them a
// remote's config switches off (docs/getting-started.md, "A remote machine"),
// so these only refuse what a config that leaves them on would ask.

// hostFSBuilt says this build can mount host folders, so serves the hostfs
// feature: it doesn't, and a peer sees that in the features map.
const hostFSBuilt = false

// jobsBuilt says this build can't run jobs either: the phone starts no remote.
const jobsBuilt = false

// HostUnits are none.
func HostUnits() Units { return nil }

// hostMount is never made here.
type hostMount struct{}

func (h *hostFolders) mountHostFolder(string, *hostFolder) (*hostMount, error) {
	return nil, errNotBuilt("mounting host folders")
}

func (h *hostFolders) unmountHostFolder(string, string, *hostMount) error { return nil }

func (h *hostFolders) sweepHostMounts(string, map[string]*hostFolder) {}

func setTimeZone(string) error { return errNotBuilt("setting the timezone") }

// WatchInhibitors does nothing here: no inhibitor ever reaches the app.
func (s *Server) WatchInhibitors(context.Context) {}

// LogindInhibit always fails; its caller goes on without the inhibitor.
func LogindInhibit(string) (io.Closer, error) { return nil, errNotBuilt("logind inhibitors") }

func errNotBuilt(what string) error {
	return protocol.Errorf(protocol.CodeDisabled, "%s isn't in this remote build of the agent", what)
}
