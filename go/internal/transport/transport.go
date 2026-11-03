// Package transport names the agent's listen and dial addresses, so the same
// agent and client code runs over vsock (on the phone), TCP or a unix socket
// (desktop development and tests).
//
// Addresses are "vsock:<port>" to listen, "vsock:<cid>:<port>" to dial,
// "tcp:<host>:<port>" and "unix:<path>".
package transport

import (
	"errors"
	"fmt"
	"log"
	"net"
	"os"
	"strconv"
	"strings"

	"github.com/mdlayher/vsock"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/unixsock"
)

// ErrNoTCP refuses a tcp: address to listen on in the remote build, whose agent
// is a machine's user behind ssh. Trying again can't help.
var ErrNoTCP = errors.New("the remote build doesn't listen on TCP, which admits anyone who reaches the port: use a unix socket")

// Listen opens a listener on addr. A vsock listener only accepts the host
// (CID 2): any other peer is a process inside the guest, which must not get
// the app's access to PTYs and forwards. A unix listener only accepts root and
// its own uid, whatever the socket's directory allows, and refuses with
// [unixsock.ErrInUse] a path another process still serves. A TCP listener
// admits anyone, and the remote build refuses one with [ErrNoTCP].
func Listen(addr string) (net.Listener, error) {
	scheme, rest, ok := strings.Cut(addr, ":")
	if !ok {
		return nil, fmt.Errorf("address %q has no scheme", addr)
	}
	switch scheme {
	case "vsock":
		port, err := strconv.ParseUint(rest, 10, 32)
		if err != nil {
			return nil, fmt.Errorf("vsock port %q: %w", rest, err)
		}
		l, err := vsock.Listen(uint32(port), nil)
		if err != nil {
			return nil, err
		}
		return hostOnly{l}, nil
	case "tcp":
		if !tcpListenBuilt {
			return nil, ErrNoTCP
		}
		return net.Listen("tcp", rest)
	case "unix":
		if err := unixsock.Claim(rest); err != nil {
			return nil, err
		}
		l, err := net.Listen("unix", rest)
		if err != nil {
			return nil, err
		}
		if err := os.Chmod(rest, 0o600); err != nil {
			l.Close()
			return nil, err
		}
		return ownerOnly{l}, nil
	default:
		return nil, fmt.Errorf("unknown address scheme %q", scheme)
	}
}

// Dial connects to addr.
func Dial(addr string) (net.Conn, error) {
	scheme, rest, ok := strings.Cut(addr, ":")
	if !ok {
		return nil, fmt.Errorf("address %q has no scheme", addr)
	}
	switch scheme {
	case "vsock":
		cidStr, portStr, ok := strings.Cut(rest, ":")
		if !ok {
			return nil, fmt.Errorf("vsock dial address %q wants <cid>:<port>", rest)
		}
		cid, err := strconv.ParseUint(cidStr, 10, 32)
		if err != nil {
			return nil, fmt.Errorf("vsock cid %q: %w", cidStr, err)
		}
		port, err := strconv.ParseUint(portStr, 10, 32)
		if err != nil {
			return nil, fmt.Errorf("vsock port %q: %w", portStr, err)
		}
		return vsock.Dial(uint32(cid), uint32(port), nil)
	case "tcp", "unix":
		return net.Dial(scheme, rest)
	default:
		return nil, fmt.Errorf("unknown address scheme %q", scheme)
	}
}

// ownerOnly admits root and this process's uid, as a backend's socket does
// (docs/architecture.md "The agent link").
type ownerOnly struct{ net.Listener }

func (l ownerOnly) Accept() (net.Conn, error) {
	for {
		c, err := l.Listener.Accept()
		if err != nil {
			return nil, err
		}
		uid, err := unixsock.PeerUID(c.(*net.UnixConn))
		switch {
		case err != nil:
			log.Printf("refusing unix connection: %v", err)
		case uid == 0 || int(uid) == os.Getuid():
			return c, nil
		default:
			log.Printf("refusing unix connection from uid %d", uid)
		}
		c.Close()
	}
}

type hostOnly struct{ net.Listener }

func (l hostOnly) Accept() (net.Conn, error) {
	for {
		c, err := l.Listener.Accept()
		if err != nil {
			return nil, err
		}
		if a, ok := c.RemoteAddr().(*vsock.Addr); ok && a.ContextID == vsock.Host {
			return c, nil
		}
		log.Printf("refusing vsock connection from %v: not the host", c.RemoteAddr())
		c.Close()
	}
}
