package agent

import (
	"testing"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

func TestBackendsChooseTheFeatures(t *testing.T) {
	versions := func() map[string]int {
		return map[string]int{protocol.FeatureGUI: 1, protocol.FeatureVideo: 1, protocol.FeatureAudio: 1}
	}
	for _, c := range []struct {
		name               string
		gui                *protocol.GUI
		wantGUI, wantVideo bool
	}{
		{"no gui section", nil, true, false},
		{"gui off", &protocol.GUI{Backends: []string{"video"}}, true, false},
		{"absent means wayland", &protocol.GUI{Enable: true}, true, false},
		{"wayland", &protocol.GUI{Enable: true, Backends: []string{"wayland"}}, true, false},
		{"both", &protocol.GUI{Enable: true, Backends: []string{"wayland", "video"}}, true, true},
		{"video alone", &protocol.GUI{Enable: true, Backends: []string{"video"}}, false, true},
	} {
		t.Run(c.name, func(t *testing.T) {
			got := backendFeatures(versions(), c.gui)
			if _, ok := got[protocol.FeatureGUI]; ok != c.wantGUI {
				t.Errorf("gui advertised = %v, want %v", ok, c.wantGUI)
			}
			if _, ok := got[protocol.FeatureVideo]; ok != c.wantVideo {
				t.Errorf("video advertised = %v, want %v", ok, c.wantVideo)
			}
			if got[protocol.FeatureAudio] != 1 {
				t.Errorf("audio lost: %v", got)
			}
		})
	}
}

func TestVideoStreamNeedsItsBackend(t *testing.T) {
	for _, c := range []struct {
		name string
		gui  *protocol.GUI
		code string
	}{
		{"not installed", &protocol.GUI{Enable: true}, protocol.CodeDisabled},
		{"installed, no bridge yet", &protocol.GUI{Enable: true, Backends: []string{"video"}}, protocol.CodeUnavailable},
	} {
		t.Run(c.name, func(t *testing.T) {
			_, err := dialVideo(&File{Config: protocol.Config{GUI: c.gui}})
			if got := protocol.CodeOf(err); got != c.code {
				t.Errorf("code = %q, want %q (%v)", got, c.code, err)
			}
		})
	}
}

func TestWaylandStreamNeedsItsBackend(t *testing.T) {
	_, err := dialGUI(&File{Config: protocol.Config{GUI: &protocol.GUI{Enable: true, Backends: []string{"video"}}}})
	if got := protocol.CodeOf(err); got != protocol.CodeDisabled {
		t.Errorf("code = %q, want %q (%v)", got, protocol.CodeDisabled, err)
	}
}
