// Package unixsock has what the agent's unix listeners share: taking over a
// socket's path, and who is at the other end.
package unixsock

import (
	"errors"
	"fmt"
	"net"
	"os"
	"syscall"
	"time"
)

// ErrInUse is [Claim]'s refusal of a socket something still serves.
var ErrInUse = errors.New("another process is serving it")

// Claim clears path for a new listener. A socket nothing serves, left by a
// process that died, is removed, since it would make bind fail. One that still
// answers is refused with [ErrInUse]: replacing it would cut off its server
// without a word. Anything other than a socket is left for bind to refuse.
func Claim(path string) error {
	fi, err := os.Lstat(path)
	if err != nil || fi.Mode()&os.ModeSocket == 0 {
		return nil
	}
	c, err := net.DialTimeout("unix", path, time.Second)
	if err == nil {
		c.Close()
		return fmt.Errorf("%s: %w", path, ErrInUse)
	}
	if errors.Is(err, syscall.ECONNREFUSED) {
		return os.Remove(path)
	}
	return fmt.Errorf("%s: %w", path, err)
}

// PeerUID is the uid of the process at the other end of c, as of its connect.
func PeerUID(c *net.UnixConn) (uint32, error) {
	raw, err := c.SyscallConn()
	if err != nil {
		return 0, err
	}
	var cred *syscall.Ucred
	var credErr error
	if err := raw.Control(func(fd uintptr) {
		cred, credErr = syscall.GetsockoptUcred(int(fd), syscall.SOL_SOCKET, syscall.SO_PEERCRED)
	}); err != nil {
		return 0, err
	}
	if credErr != nil {
		return 0, credErr
	}
	return cred.Uid, nil
}
