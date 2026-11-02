package unixsock

import (
	"errors"
	"net"
	"os"
	"path/filepath"
	"testing"
)

func TestClaimRefusesASocketThatAnswers(t *testing.T) {
	path := filepath.Join(t.TempDir(), "s")
	l, err := net.Listen("unix", path)
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	if err := Claim(path); !errors.Is(err, ErrInUse) {
		t.Fatalf("Claim = %v, want ErrInUse", err)
	}
	if _, err := os.Lstat(path); err != nil {
		t.Fatalf("the served socket is gone: %v", err)
	}
}

func TestClaimRemovesAStaleSocket(t *testing.T) {
	path := filepath.Join(t.TempDir(), "s")
	l, err := net.ListenUnix("unix", &net.UnixAddr{Name: path, Net: "unix"})
	if err != nil {
		t.Fatal(err)
	}
	l.SetUnlinkOnClose(false)
	l.Close()
	if err := Claim(path); err != nil {
		t.Fatalf("Claim = %v", err)
	}
	if _, err := net.Listen("unix", path); err != nil {
		t.Fatalf("listening after the claim: %v", err)
	}
}

func TestClaimLeavesOtherFiles(t *testing.T) {
	path := filepath.Join(t.TempDir(), "s")
	if err := os.WriteFile(path, nil, 0o600); err != nil {
		t.Fatal(err)
	}
	if err := Claim(path); err != nil {
		t.Fatalf("Claim = %v", err)
	}
	if _, err := os.Lstat(path); err != nil {
		t.Fatalf("the file is gone: %v", err)
	}
}

func TestPeerUIDIsOurOwn(t *testing.T) {
	path := filepath.Join(t.TempDir(), "s")
	l, err := net.Listen("unix", path)
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	c, err := net.Dial("unix", path)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	got, err := l.Accept()
	if err != nil {
		t.Fatal(err)
	}
	defer got.Close()
	uid, err := PeerUID(got.(*net.UnixConn))
	if err != nil || int(uid) != os.Getuid() {
		t.Fatalf("PeerUID = %d, %v; want %d", uid, err, os.Getuid())
	}
}
