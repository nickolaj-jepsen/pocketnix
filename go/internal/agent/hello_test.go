//go:build !remote

package agent_test

import (
	"errors"
	"io"
	"net"
	"path/filepath"
	"testing"
	"time"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// TestHelloFeatures: every stream's Hello from the agent carries its features
// map, whether the app's Hello has one (with names this agent doesn't know)
// or is a legacy app's without.
func TestHelloFeatures(t *testing.T) {
	h := start(t, baseConfig(), tcpAddr)
	served := map[string]int{"terminal": 2, "forward": 1, "gui": 1, "audio": 1, "files": 1, "hostfs": 1, "control": 1, "managed": 1, "host": 1, "notify": 2, "clipboard": 1, "watch": 1, "jobs": 1}
	for _, tc := range []struct {
		name, stream string
		app          map[string]int
	}{
		{"legacy app", protocol.StreamControl, nil},
		{"app", protocol.StreamControl, map[string]int{"terminal": 1, "teleport": 3}},
		{"pty", protocol.StreamPTY, map[string]int{"terminal": 1}},
	} {
		t.Run(tc.name, func(t *testing.T) {
			c, err := h.client.Dial()
			must(t, err)
			defer c.Close()
			must(t, protocol.WriteJSON(c, protocol.Hello{Type: protocol.TypeHello, Version: protocol.Version, Stream: tc.stream, Features: tc.app}))
			got, err := protocol.ReadHello(c)
			must(t, err)
			for f, v := range served {
				if got.Features[f] != v {
					t.Errorf("features[%q] = %d, want %d (map %v)", f, got.Features[f], v, got.Features)
				}
			}
		})
	}

	ctl, err := h.client.Control()
	must(t, err)
	defer ctl.Close()
	if ctl.Features["gui"] != 1 {
		t.Errorf("the client's Control.Features = %v, want gui 1", ctl.Features)
	}
}

func videoConfig(backends ...any) map[string]any {
	cfg := baseConfig()
	cfg["gui"] = map[string]any{"enable": true, "defaults": map[string]any{}, "backends": backends}
	return cfg
}

// TestHelloFollowsBackends: a real Hello advertises what's installed, and a
// video stream is refused accordingly.
func TestHelloFollowsBackends(t *testing.T) {
	for _, tc := range []struct {
		name         string
		backends     []any
		gui, video   bool
		videoRefused string
	}{
		{"wayland", []any{"wayland"}, true, false, protocol.CodeDisabled},
		{"both", []any{"wayland", "video"}, true, true, protocol.CodeUnavailable},
		{"video alone", []any{"video"}, false, true, protocol.CodeUnavailable},
	} {
		t.Run(tc.name, func(t *testing.T) {
			h := start(t, videoConfig(tc.backends...), tcpAddr)
			c, err := h.client.Dial()
			must(t, err)
			defer c.Close()
			must(t, protocol.WriteJSON(c, protocol.Hello{Type: protocol.TypeHello, Version: protocol.Version, Stream: protocol.StreamControl}))
			got, err := protocol.ReadHello(c)
			must(t, err)
			if _, ok := got.Features[protocol.FeatureGUI]; ok != tc.gui {
				t.Errorf("gui advertised = %v, want %v", ok, tc.gui)
			}
			if _, ok := got.Features[protocol.FeatureVideo]; ok != tc.video {
				t.Errorf("video advertised = %v, want %v", ok, tc.video)
			}
			v, err := h.client.Dial()
			must(t, err)
			defer v.Close()
			must(t, protocol.WriteJSON(v, protocol.Hello{Type: protocol.TypeHello, Version: protocol.Version, Stream: protocol.StreamVideo}))
			_, err = protocol.ReadHello(v)
			var re *protocol.RemoteError
			if !errors.As(err, &re) || re.Code != tc.videoRefused {
				t.Errorf("video stream: %v, want code %s", err, tc.videoRefused)
			}
		})
	}
}

// TestReloadEndsControlStreamsWhenBackendsChange: the app reads the features
// map once per stream, so it has to say Hello again. A reload that leaves them
// alone leaves the stream.
func TestReloadEndsControlStreamsWhenBackendsChange(t *testing.T) {
	h := start(t, videoConfig("wayland"), tcpAddr)
	ctl := func() net.Conn {
		c, err := h.client.Dial()
		must(t, err)
		t.Cleanup(func() { c.Close() })
		must(t, protocol.WriteJSON(c, protocol.Hello{Type: protocol.TypeHello, Version: protocol.Version, Stream: protocol.StreamControl}))
		_, err = protocol.ReadHello(c)
		must(t, err)
		return c
	}
	ended := func(c net.Conn, wait time.Duration) bool {
		// Pushes are fine; only the stream's end counts.
		must(t, c.SetReadDeadline(time.Now().Add(wait)))
		_, err := io.Copy(io.Discard, c)
		return err == nil
	}
	same := ctl()
	h.write(videoConfig("wayland"))
	must(t, h.srv.Reload())
	if ended(same, 2*time.Second) {
		t.Error("a reload that changed no backend ended the stream")
	}
	changed := ctl()
	h.write(videoConfig("wayland", "video"))
	must(t, h.srv.Reload())
	if !ended(changed, time.Minute) {
		t.Error("a reload that changed the backends left the stream open")
	}
	got, err := func() (protocol.Hello, error) {
		c, err := h.client.Dial()
		must(t, err)
		defer c.Close()
		must(t, protocol.WriteJSON(c, protocol.Hello{Type: protocol.TypeHello, Version: protocol.Version, Stream: protocol.StreamControl}))
		return protocol.ReadHello(c)
	}()
	must(t, err)
	if _, ok := got.Features[protocol.FeatureVideo]; !ok {
		t.Errorf("the next Hello has no video: %v", got.Features)
	}
}

func TestUnknownBackendIsRefused(t *testing.T) {
	h := start(t, videoConfig("wayland"), tcpAddr)
	h.write(videoConfig("vidoe"))
	if err := h.srv.Reload(); err == nil {
		t.Error("a config with an unknown backend loaded")
	}
}

func TestVideoHandsTheStreamToTheBridge(t *testing.T) {
	sock := filepath.Join(t.TempDir(), "video.sock")
	conns := fakeBackend(t, sock)
	cfg := videoConfig("wayland", "video")
	cfg["videoSocket"] = sock
	h := start(t, cfg, unixAddr)

	app, err := h.client.Dial()
	must(t, err)
	defer app.Close()
	must(t, protocol.WriteJSON(app, map[string]any{
		"type": protocol.TypeHello, "version": protocol.Version, "stream": protocol.StreamVideo,
		"width": 504, "codecs": []string{"h264"},
	}))
	bridge := accepted(t, conns)
	// Fields only the bridge reads come with the Hello.
	if bridge.hello["width"] != float64(504) {
		t.Errorf("the bridge's Hello: %v", bridge.hello)
	}
	got, err := protocol.ReadHello(app)
	must(t, err)
	if got.Agent != "backend" {
		t.Errorf("the app's answer came from %q", got.Agent)
	}
}
