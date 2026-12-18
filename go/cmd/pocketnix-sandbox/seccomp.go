package main

import (
	"bytes"
	"encoding/binary"
	"os"
	"runtime"

	"golang.org/x/sys/unix"
)

// Offsets into struct seccomp_data. Arguments are read by their low word, on the little-endian
// machines this builds for: the kernel takes each of those checked as an int.
const (
	seccompNr   = 0
	seccompArch = 4
	seccompArg0 = 16
	seccompArg1 = 24
)

// filter refuses what would reach past the namespaces: sockets of any family but the ordinary
// ones, vsock above all, as it has no namespace of its own; io_uring, which makes sockets without
// socket(); and typing into the caller's terminal. All else is allowed.
func filter() []unix.SockFilter {
	arch := uint32(unix.AUDIT_ARCH_X86_64)
	if runtime.GOARCH == "arm64" {
		arch = unix.AUDIT_ARCH_AARCH64
	}
	load := func(off uint32) unix.SockFilter {
		return unix.SockFilter{Code: unix.BPF_LD | unix.BPF_W | unix.BPF_ABS, K: off}
	}
	ret := func(k uint32) unix.SockFilter { return unix.SockFilter{Code: unix.BPF_RET | unix.BPF_K, K: k} }
	// Skips the next n unless the loaded word is k.
	unless := func(k uint32, n uint8) unix.SockFilter {
		return unix.SockFilter{Code: unix.BPF_JMP | unix.BPF_JEQ | unix.BPF_K, K: k, Jf: n}
	}
	// Skips the next n if it is.
	when := func(k uint32, n uint8) unix.SockFilter {
		return unix.SockFilter{Code: unix.BPF_JMP | unix.BPF_JEQ | unix.BPF_K, K: k, Jt: n}
	}
	allow := ret(unix.SECCOMP_RET_ALLOW)
	fail := func(e unix.Errno) unix.SockFilter { return ret(unix.SECCOMP_RET_ERRNO | uint32(e)) }

	f := []unix.SockFilter{
		load(seccompArch),
		when(arch, 1),
		fail(unix.ENOSYS),
		load(seccompNr),
	}
	if runtime.GOARCH == "amd64" {
		const x32 = 0x40000000
		f = append(f, unix.SockFilter{Code: unix.BPF_JMP | unix.BPF_JGE | unix.BPF_K, K: x32, Jf: 1}, fail(unix.ENOSYS))
	}
	return append(f,
		unless(unix.SYS_IO_URING_SETUP, 1),
		fail(unix.ENOSYS),
		unless(unix.SYS_IOCTL, 5),
		load(seccompArg1),
		when(unix.TIOCSTI, 1),
		unless(unix.TIOCLINUX, 1),
		fail(unix.EPERM),
		allow,
		when(unix.SYS_SOCKET, 1),
		unless(unix.SYS_SOCKETPAIR, 6),
		load(seccompArg0),
		when(unix.AF_UNIX, 4),
		when(unix.AF_INET, 3),
		when(unix.AF_INET6, 2),
		when(unix.AF_NETLINK, 1),
		fail(unix.EAFNOSUPPORT),
		allow,
	)
}

// filterFile holds the filter as bwrap reads it.
func filterFile() (*os.File, error) {
	var b bytes.Buffer
	if err := binary.Write(&b, binary.NativeEndian, filter()); err != nil {
		return nil, err
	}
	fd, err := unix.MemfdCreate("seccomp", unix.MFD_CLOEXEC)
	if err != nil {
		return nil, os.NewSyscallError("memfd_create", err)
	}
	f := os.NewFile(uintptr(fd), "seccomp")
	if _, err := f.Write(b.Bytes()); err != nil {
		f.Close()
		return nil, err
	}
	_, err = f.Seek(0, 0)
	return f, err
}
