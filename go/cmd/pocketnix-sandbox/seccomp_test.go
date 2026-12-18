package main

import (
	"bufio"
	"bytes"
	"errors"
	"fmt"
	"maps"
	"os"
	"os/exec"
	"runtime"
	"strings"
	"testing"
	"unsafe"

	"golang.org/x/sys/unix"
)

const underFilter = "POCKETNIX_SANDBOX_TEST_FILTER"

func TestMain(m *testing.M) {
	if os.Getenv(underFilter) != "" {
		tryUnderFilter()
		return
	}
	os.Exit(m.Run())
}

// tryUnderFilter prints what each call answers once this process has the filter.
func tryUnderFilter() {
	runtime.LockOSThread()
	f := filter()
	prog := unix.SockFprog{Len: uint16(len(f)), Filter: &f[0]}
	if err := unix.Prctl(unix.PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0); err != nil {
		fmt.Println("no_new_privs", err)
		return
	}
	if _, _, e := unix.RawSyscall(unix.SYS_SECCOMP, unix.SECCOMP_SET_MODE_FILTER, unix.SECCOMP_FILTER_FLAG_TSYNC, uintptr(unsafe.Pointer(&prog))); e != 0 {
		fmt.Println("seccomp", e)
		return
	}
	answer := func(name string, err error) {
		var e unix.Errno
		errors.As(err, &e)
		fmt.Printf("%s %s\n", name, unix.ErrnoName(e))
	}
	for name, family := range map[string]int{"unix": unix.AF_UNIX, "inet": unix.AF_INET, "vsock": unix.AF_VSOCK, "packet": unix.AF_PACKET} {
		_, err := unix.Socket(family, unix.SOCK_STREAM, 0)
		answer(name, err)
	}
	_, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_STREAM, 0)
	answer("socketpair", err)
	// The kernel reads the family's low word alone.
	_, _, e := unix.RawSyscall(unix.SYS_SOCKET, 1<<32|unix.AF_VSOCK, unix.SOCK_STREAM, 0)
	answer("vsock-high", e)
	_, _, e = unix.RawSyscall(unix.SYS_IO_URING_SETUP, 1, 0, 0)
	answer("io_uring", e)
	null, err := os.Open(os.DevNull)
	if err != nil {
		fmt.Println("null", err)
		return
	}
	for name, request := range map[string]uint{"tiocsti": unix.TIOCSTI, "tioclinux": unix.TIOCLINUX, "tcgets": unix.TCGETS} {
		_, _, e := unix.RawSyscall(unix.SYS_IOCTL, null.Fd(), uintptr(request), 0)
		answer(name, e)
	}
}

func TestFilter(t *testing.T) {
	cmd := exec.Command(os.Args[0])
	cmd.Env = append(os.Environ(), underFilter+"=1")
	out, err := cmd.CombinedOutput()
	must(t, err)
	got := map[string]string{}
	for s := bufio.NewScanner(bytes.NewReader(out)); s.Scan(); {
		name, errno, _ := strings.Cut(s.Text(), " ")
		got[name] = errno
	}
	want := map[string]string{
		"unix": "", "inet": "", "socketpair": "",
		"vsock": "EAFNOSUPPORT", "vsock-high": "EAFNOSUPPORT", "packet": "EAFNOSUPPORT",
		"io_uring": "ENOSYS",
		"tiocsti":  "EPERM", "tioclinux": "EPERM",
		// Past the filter: /dev/null is no terminal.
		"tcgets": "ENOTTY",
	}
	if !maps.Equal(got, want) {
		t.Errorf("got %v, want %v\n%s", got, want, out)
	}
}
