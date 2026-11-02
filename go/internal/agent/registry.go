package agent

import (
	"bufio"
	"net"
	"os"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// A Feature is one slice of the agent's behaviour: the stream kinds, control
// requests, guest-socket requests and connect snapshots it serves, under one
// name and version. The agent's features map ([protocol.Hello] "features") is
// the registered features' names and versions.
//
// Registering one key twice in a namespace panics at startup, and a stream
// kind counts once across Streams and OutOfProcess. Keys repeat across
// namespaces on purpose, so each namespace is its own map. A guest request
// whose handling depends on more than its type (copy and paste are transfers
// for a MIME type other than text) has one handler that branches.
type Feature struct {
	// Name is one of the feature names in nix/wire.nix; Version is what this
	// build serves of it.
	Name    string
	Version int

	// Streams serve a stream kind after the Hello's admission.
	Streams map[string]StreamHandler
	// OutOfProcess hands a stream kind to another guest process
	// (docs/architecture.md "The agent link").
	OutOfProcess map[string]Handover
	// Control answers control requests by type.
	Control map[string]ControlHandler
	// Guest answers guest-socket requests by type with one reply.
	Guest map[string]GuestHandler
	// GuestStreams keep the guest connection after the request, with no
	// idle deadline.
	GuestStreams map[string]GuestStreamHandler
	// Snapshots are written to every new control stream after the Hello,
	// under the writer's lock, in registration order across features.
	Snapshots []Snapshot
}

// A StreamHandler serves one accepted stream after its Hello. v is the
// negotiated protocol version, which the handler's own Hello carries.
type StreamHandler func(c net.Conn, hello protocol.Hello, v int)

// A ControlHandler answers one control request. w is the requesting control
// stream (host-state belongs to it); raw is the request's line, for fields
// the flat [protocol.Request] lacks. An error may carry a code
// ([protocol.Error] "code").
type ControlHandler func(w *lockedWriter, req protocol.Request, raw []byte, v int) (any, error)

// A GuestHandler answers one guest-socket request; fds are the descriptors
// that came with its line, which the caller closes after it returns. A
// handler that reads more of the connection (transfers) gets c and r.
type GuestHandler func(c net.Conn, r *bufio.Reader, req protocol.GuestRequest, fds []*os.File) protocol.GuestReply

// A GuestStreamHandler owns the guest connection from the request on.
type GuestStreamHandler func(c net.Conn, r *bufio.Reader, req protocol.GuestRequest)

// A Snapshot is one connect-time message for a new control stream; v is the
// stream's negotiated protocol version.
type Snapshot func(v int) any

// A Handover reaches the guest process serving a stream kind. The agent runs
// its own admission on the app's Hello and negotiates the version, rejecting
// a mismatch itself; it then dials the backend's socket and sends the Hello's
// JSON line, its "version" set to the negotiated one, with the stream's
// descriptor in one SCM_RIGHTS message. The backend answers the Hello itself,
// with that version. The backend's socket admits only root and its own uid,
// by peer credentials. A backend that can't be reached gets the app an
// "unavailable" error.
type Handover struct {
	// Dial connects to the backend's socket for the current config. It opens
	// the path without following a user-planted symlink, as dialGUI does.
	Dial func(cfg *File) (*net.UnixConn, error)
}
