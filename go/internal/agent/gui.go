package agent

import (
	"errors"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"strconv"
	"time"

	"golang.org/x/sys/unix"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// guiSocket returns the session user's runtime directory and the GUI
// socket's path.
func guiSocket(cfg *File) (runtime, path string, err error) {
	return runtimeSocket(cfg, cfg.GUISocket, protocol.GUISocket)
}

// runtimeSocket returns the session user's runtime directory and a socket's
// path: configured, absolute or relative to that directory, or else fallback.
func runtimeSocket(cfg *File, configured, fallback string) (runtime, path string, err error) {
	u, err := sessionUser(cfg.User)
	if err != nil {
		return "", "", err
	}
	runtime = runtimeDir(u.uid)
	path = configured
	if path == "" {
		path = fallback
	}
	if !filepath.IsAbs(path) {
		path = filepath.Join(runtime, path)
	}
	return runtime, filepath.Clean(path), nil
}

// dialGUI connects to the compositor's GUI socket, or refuses with
// [protocol.CodeDisabled] while the GUI is off.
func dialGUI(cfg *File) (*net.UnixConn, error) {
	if !cfg.GUI.HasBackend(protocol.BackendWayland) {
		return nil, protocol.Errorf(protocol.CodeDisabled, "GUI is not enabled")
	}
	runtime, p, err := guiSocket(cfg)
	if err != nil {
		return nil, err
	}
	return dialInRuntime(runtime, p, "GUI socket")
}

// dialInRuntime connects to a backend's socket p below the session user's
// runtime directory. That directory is the user's, so the socket is opened
// through its os.Root and connected to by that descriptor: nothing the user
// puts there can lead root's connection to another socket.
func dialInRuntime(runtime, p, what string) (*net.UnixConn, error) {
	fail := func(err error) error { return fmt.Errorf("%s %s: %w", what, p, err) }
	dir, err := configuredDir(runtime, filepath.Dir(p), false, nil)
	if err != nil {
		return nil, fail(err)
	}
	defer dir.Close()
	// O_PATH opens a symlink as itself, which the type check then refuses.
	f, err := dir.OpenFile(filepath.Base(p), unix.O_PATH|unix.O_CLOEXEC, 0)
	if err != nil {
		return nil, fail(err)
	}
	defer f.Close()
	fi, err := f.Stat()
	if err != nil {
		return nil, fail(err)
	}
	if fi.Mode().Type() != os.ModeSocket {
		return nil, fail(errors.New("not a socket"))
	}
	// connect(2) through the descriptor's /proc link reaches the inode opened
	// above; it also lifts sun_path's 108-byte limit.
	conn, err := net.DialTimeout("unix", "/proc/self/fd/"+strconv.Itoa(int(f.Fd())), 10*time.Second)
	if err != nil {
		var op *net.OpError
		if errors.As(err, &op) {
			err = op.Err
		}
		return nil, fail(err)
	}
	return conn.(*net.UnixConn), nil
}

// dialVideo connects to the video bridge's socket (docs/video-protocol.md), or
// refuses with [protocol.CodeDisabled] without the backend. Its socket
// activation is what starts the bridge.
func dialVideo(cfg *File) (*net.UnixConn, error) {
	if !cfg.GUI.HasBackend(protocol.BackendVideo) {
		return nil, protocol.Errorf(protocol.CodeDisabled, "the video backend is not installed")
	}
	runtime, p, err := runtimeSocket(cfg, cfg.VideoSocket, protocol.VideoSocket)
	if err != nil {
		return nil, err
	}
	return dialInRuntime(runtime, p, "video socket")
}

// backendFeatures drops from versions the GUI backends gui didn't install:
// video unless it did, and the gui stream only when it lists others alone.
func backendFeatures(versions map[string]int, gui *protocol.GUI) map[string]int {
	if !gui.HasBackend(protocol.BackendVideo) {
		delete(versions, protocol.FeatureVideo)
	}
	if gui != nil && gui.Enable && len(gui.Backends) > 0 && !gui.HasBackend(protocol.BackendWayland) {
		delete(versions, protocol.FeatureGUI)
	}
	return versions
}
