package agent

import (
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"sync"
	"syscall"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// audio is the audio feature: the one stream reading the pipe, which a new one
// replaces.
type audio struct {
	core agentCore

	mu   sync.Mutex
	stop func()
	gen  uint64
}

// serve streams the guest's sound to the app: the raw PCM that
// PipeWire's pipe sink writes to the configured FIFO ([protocol.StreamAudio]).
func (a *audio) serve(c net.Conn, _ protocol.Hello, v int) {
	path := a.core.config().AudioPipe
	if path == "" {
		reject(c, protocol.CodeDisabled, "audio is not enabled")
		return
	}
	// Read-write, so the pipe always has a writer and a read waits for sound rather
	// than ending while PipeWire (socket-activated) isn't running; nonblocking, so
	// Go's poller serves reads.
	f, err := os.OpenFile(path, os.O_RDWR|syscall.O_NONBLOCK|syscall.O_NOFOLLOW, 0)
	if err == nil {
		if fi, serr := f.Stat(); serr != nil || fi.Mode().Type() != os.ModeNamedPipe {
			f.Close()
			err = fmt.Errorf("%s is not a FIFO", path)
		}
	}
	if err != nil {
		// PipeWire may not have made its pipe yet.
		rejectErr(c, protocol.WithCode(protocol.CodeUnavailable, err))
		return
	}
	defer f.Close()

	a.mu.Lock()
	if a.stop != nil {
		a.stop()
	}
	var once sync.Once
	stop := func() { once.Do(func() { f.Close(); c.Close() }) }
	a.stop = stop
	a.gen++
	gen := a.gen
	a.mu.Unlock()
	defer func() {
		a.mu.Lock()
		if a.gen == gen {
			a.stop = nil
		}
		a.mu.Unlock()
		stop()
	}()

	drainPipe(f)
	if protocol.WriteJSON(c, a.core.hello(v)) != nil {
		return
	}
	// The app sends nothing: its end closing ends the stream, even while the guest is silent.
	go func() {
		io.Copy(io.Discard, c)
		stop()
	}()
	io.Copy(c, f)
}

// drainPipe discards what f holds now: sound written while no app listened.
func drainPipe(f *os.File) {
	rc, err := f.SyscallConn()
	if err != nil {
		return
	}
	buf := make([]byte, 64<<10)
	rc.Read(func(fd uintptr) bool {
		for {
			n, err := syscall.Read(int(fd), buf)
			if errors.Is(err, syscall.EINTR) {
				continue
			}
			// Empty (EAGAIN).
			if err != nil || n == 0 {
				return true
			}
		}
	})
}
