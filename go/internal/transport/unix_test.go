package transport

import (
	"errors"
	"os"
	"path/filepath"
	"testing"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/unixsock"
)

func TestUnixListenerIsPrivateAndAdmitsItsOwner(t *testing.T) {
	path := filepath.Join(t.TempDir(), "s")
	l, err := Listen("unix:" + path)
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	fi, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	if mode := fi.Mode().Perm(); mode != 0o600 {
		t.Errorf("socket mode %o, want 600", mode)
	}
	dialed := make(chan error, 1)
	go func() {
		c, err := Dial("unix:" + path)
		if err == nil {
			defer c.Close()
		}
		dialed <- err
	}()
	c, err := l.Accept()
	if err != nil {
		t.Fatal(err)
	}
	c.Close()
	if err := <-dialed; err != nil {
		t.Fatal(err)
	}
}

func TestUnixListenerLeavesAServedSocketAlone(t *testing.T) {
	path := filepath.Join(t.TempDir(), "s")
	l, err := Listen("unix:" + path)
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	if _, err := Listen("unix:" + path); !errors.Is(err, unixsock.ErrInUse) {
		t.Fatalf("a second listener: %v, want ErrInUse", err)
	}
	c, err := Dial("unix:" + path)
	if err != nil {
		t.Fatalf("the first listener lost its socket: %v", err)
	}
	c.Close()
}
