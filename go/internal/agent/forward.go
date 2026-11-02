package agent

import (
	"bufio"
	"errors"
	"fmt"
	"io"
	"net"
	"strconv"
	"syscall"
	"time"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// forward is the forward feature: TCP and UDP streams to the guest's
// loopback, and the port offers ([protocol.PortListeners]) its watcher makes.
type forward struct {
	core agentCore
	tune *PortWatchConfig
	// ports is the watcher's state, under its own lock.
	ports portWatch
}

// PortWatchConfig tunes the port watcher; its zero value watches the real
// /proc.
type PortWatchConfig struct {
	// PortPoll is how often the port watcher polls /proc without hints;
	// zero is PortPollInterval.
	PortPoll time.Duration
	// ProcNet holds the tcp and tcp6 tables the port watcher reads; empty
	// is /proc/net.
	ProcNet string
}

// serveForward relays one TCP connection to port on the loopback.
func (f *forward) serveForward(c net.Conn, h protocol.Hello, v int) {
	port := h.Port
	if port < 1 || port > 65535 {
		reject(c, protocol.CodeInvalid, fmt.Sprintf("port %d out of range", port))
		return
	}
	if !moduleForward(f.core.config().Forwards, port) {
		if err := f.sessionListener(port); err != nil {
			rejectErr(c, err)
			return
		}
	}
	t, err := net.DialTimeout("tcp", net.JoinHostPort("127.0.0.1", strconv.Itoa(port)), 10*time.Second)
	// A server for "localhost" may listen on ::1 alone (Node, Vite).
	if errors.Is(err, syscall.ECONNREFUSED) {
		if t6, err6 := net.DialTimeout("tcp", net.JoinHostPort("::1", strconv.Itoa(port)), 10*time.Second); err6 == nil {
			t, err = t6, nil
		}
	}
	if err != nil {
		rejectErr(c, err)
		return
	}
	defer t.Close()
	if protocol.WriteJSON(c, f.core.hello(v)) != nil {
		return
	}
	splice(c, t)
}

// serveUDP relays datagrams between the stream and a UDP socket connected to
// port on the loopback, until the app closes the stream.
func (f *forward) serveUDP(c net.Conn, h protocol.Hello, v int) {
	port := h.Port
	if port < 1 || port > 65535 {
		reject(c, protocol.CodeInvalid, fmt.Sprintf("port %d out of range", port))
		return
	}
	u, err := net.Dial("udp", net.JoinHostPort("127.0.0.1", strconv.Itoa(port)))
	if err != nil {
		rejectErr(c, err)
		return
	}
	defer u.Close()
	if protocol.WriteJSON(c, f.core.hello(v)) != nil {
		return
	}
	go func() {
		defer c.Close()
		buf := make([]byte, protocol.MaxDatagram)
		for {
			n, err := u.Read(buf)
			// Nothing listening yet (ICMP port unreachable): the service may start later.
			if errors.Is(err, syscall.ECONNREFUSED) {
				continue
			}
			if err != nil || protocol.WriteDatagram(c, buf[:n]) != nil {
				return
			}
		}
	}()
	r := bufio.NewReader(c)
	buf := make([]byte, protocol.MaxDatagram)
	for {
		n, err := protocol.ReadDatagram(r, buf)
		if err != nil {
			return
		}
		u.Write(buf[:n])
	}
}

// splice copies both ways, passing each side's EOF on as a half-close.
func splice(a, b net.Conn) {
	done := make(chan struct{}, 2)
	cp := func(dst, src net.Conn) {
		io.Copy(dst, src)
		if cw, ok := dst.(interface{ CloseWrite() error }); ok {
			cw.CloseWrite()
		} else {
			dst.Close()
		}
		done <- struct{}{}
	}
	go cp(a, b)
	go cp(b, a)
	<-done
	<-done
}
