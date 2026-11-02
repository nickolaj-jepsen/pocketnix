package agent

import (
	"bufio"
	"fmt"
	"maps"
	"net"
	"os"
	"slices"
	"sync"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// A Feature is one slice of the agent's behaviour: the stream kinds, control
// requests, guest-socket requests and connect snapshots it serves, under one
// name and version. The agent's features map ([protocol.Hello] "features") is
// the registered features' names and versions.
//
// Registering one key twice in a namespace panics at startup, and a stream
// kind counts once across Streams and OutOfProcess. Keys repeat across
// namespaces on purpose, so each namespace is its own map. A guest request
// whose handling depends on more than its type (copy and paste are transfers
// for a MIME type other than text) has one handler that branches.
type Feature struct {
	// Name is one of the feature names in nix/wire.nix; Version is what this
	// build serves of it.
	Name    string
	Version int

	// Streams serve a stream kind after the Hello's admission.
	Streams map[string]StreamHandler
	// OutOfProcess hands a stream kind to another guest process
	// (docs/architecture.md "The agent link").
	OutOfProcess map[string]Handover
	// Control answers control requests by type.
	Control map[string]ControlHandler
	// Guest answers guest-socket requests by type with one reply.
	Guest map[string]GuestHandler
	// GuestStreams keep the guest connection after the request, with no
	// idle deadline.
	GuestStreams map[string]GuestStreamHandler
	// Snapshots are written to every new control stream after the Hello,
	// under the writer's lock, in registration order across features.
	Snapshots []Snapshot
}

// A StreamHandler serves one accepted stream after its Hello. v is the
// negotiated protocol version, which the handler's own Hello carries.
type StreamHandler func(c net.Conn, hello protocol.Hello, v int)

// A ControlHandler answers one control request. w is the requesting control
// stream (host-state belongs to it); raw is the request's line, for fields
// the flat [protocol.Request] lacks. An error may carry a code
// ([protocol.Error] "code").
type ControlHandler func(w *lockedWriter, req protocol.Request, raw []byte, v int) (any, error)

// A GuestHandler answers one guest-socket request; fds are the descriptors
// that came with its line, which the caller closes after it returns. A
// handler that reads more of the connection (transfers) gets c and r.
type GuestHandler func(c net.Conn, r *bufio.Reader, req protocol.GuestRequest, fds []*os.File) protocol.GuestReply

// A GuestStreamHandler owns the guest connection from the request on.
type GuestStreamHandler func(c net.Conn, r *bufio.Reader, req protocol.GuestRequest)

// A Snapshot is one connect-time message for a new control stream; v is the
// stream's negotiated protocol version.
type Snapshot func(v int) any

// A Handover reaches the guest process serving a stream kind. The agent runs
// its own admission on the app's Hello and negotiates the version, rejecting
// a mismatch itself; it then dials the backend's socket and sends the Hello's
// JSON line, its "version" set to the negotiated one, with the stream's
// descriptor in one SCM_RIGHTS message. The backend answers the Hello itself,
// with that version. The backend's socket admits only root and its own uid,
// by peer credentials. A backend that can't be reached gets the app an
// "unavailable" error.
type Handover struct {
	// Dial connects to the backend's socket for the current config. It opens
	// the path without following a user-planted symlink, as dialGUI does.
	Dial func(cfg *File) (*net.UnixConn, error)
}

// registry is the registered features' handlers, one map per namespace, and
// their snapshots in registration order. Its zero value is empty and ready.
type registry struct {
	mu           sync.RWMutex
	versions     map[string]int
	streams      map[string]StreamHandler
	outOfProcess map[string]Handover
	control      map[string]ControlHandler
	guest        map[string]GuestHandler
	guestStreams map[string]GuestStreamHandler
	snapshots    []Snapshot
}

// Register adds f to the agent's features. It panics, registering nothing of
// f, when f's name or one of its keys is registered already. Features that
// register after a control stream opened miss that stream's snapshots.
func (s *Server) Register(f Feature) {
	s.features.register(f)
}

func (r *registry) register(f Feature) {
	r.mu.Lock()
	defer r.mu.Unlock()
	if _, ok := r.versions[f.Name]; ok {
		panic(fmt.Sprintf("agent: feature %q is registered twice", f.Name))
	}
	unique(f.Name, "stream", slices.Concat(keys(r.streams), keys(r.outOfProcess)), keys(f.Streams), keys(f.OutOfProcess))
	unique(f.Name, "control request", keys(r.control), keys(f.Control))
	unique(f.Name, "guest request", slices.Concat(keys(r.guest), keys(r.guestStreams)), keys(f.Guest), keys(f.GuestStreams))

	r.versions = add(r.versions, map[string]int{f.Name: f.Version})
	r.streams = add(r.streams, f.Streams)
	r.outOfProcess = add(r.outOfProcess, f.OutOfProcess)
	r.control = add(r.control, f.Control)
	r.guest = add(r.guest, f.Guest)
	r.guestStreams = add(r.guestStreams, f.GuestStreams)
	r.snapshots = append(r.snapshots, f.Snapshots...)
}

// unique panics when a key in adds is in have or repeats across adds: the
// keys a feature adds to one namespace, and those it holds already.
func unique(feature, namespace string, have []string, adds ...[]string) {
	seen := map[string]bool{}
	for _, k := range have {
		seen[k] = true
	}
	for _, ks := range adds {
		for _, k := range ks {
			if seen[k] {
				panic(fmt.Sprintf("agent: feature %q registers %s %q, which is registered already", feature, namespace, k))
			}
			seen[k] = true
		}
	}
}

func keys[V any](m map[string]V) []string { return slices.Collect(maps.Keys(m)) }

func add[V any](to, from map[string]V) map[string]V {
	if to == nil {
		to = map[string]V{}
	}
	maps.Copy(to, from)
	return to
}

// stream is kind's in-process handler, or nil with handedOver true when
// another process serves it.
func (r *registry) stream(kind string) (serve StreamHandler, handedOver bool) {
	r.mu.RLock()
	defer r.mu.RUnlock()
	_, handedOver = r.outOfProcess[kind]
	return r.streams[kind], handedOver
}

func (r *registry) controlHandler(typ string) ControlHandler {
	r.mu.RLock()
	defer r.mu.RUnlock()
	return r.control[typ]
}

func (r *registry) guestHandler(typ string) GuestHandler {
	r.mu.RLock()
	defer r.mu.RUnlock()
	return r.guest[typ]
}

func (r *registry) guestStream(typ string) GuestStreamHandler {
	r.mu.RLock()
	defer r.mu.RUnlock()
	return r.guestStreams[typ]
}

// featureVersions is the features map: each registered feature's name and
// version, in a new map.
func (r *registry) featureVersions() map[string]int {
	r.mu.RLock()
	defer r.mu.RUnlock()
	return maps.Clone(r.versions)
}

func (r *registry) snapshotList() []Snapshot {
	r.mu.RLock()
	defer r.mu.RUnlock()
	return slices.Clone(r.snapshots)
}

// registerFeatures registers the features every agent serves. Their order is
// the connect snapshots': Config, Updates, Wake, PortListeners.
func (s *Server) registerFeatures() {
	s.Register(Feature{
		Name: protocol.FeatureControl, Version: protocol.FeatureControlVersion,
		Streams: map[string]StreamHandler{protocol.StreamControl: s.serveControl},
		Control: map[string]ControlHandler{
			protocol.TypePing: answer(func(protocol.Request) (any, error) {
				return protocol.Envelope{Type: protocol.TypePong}, nil
			}),
			// The echo acknowledges; the VM stopping is the real answer.
			protocol.TypePoweroff: acked(func(req protocol.Request) error { return s.power(req.Type) }),
			protocol.TypeReboot:   acked(func(req protocol.Request) error { return s.power(req.Type) }),
		},
		Snapshots: []Snapshot{func(int) any { return configMessage(s.config()) }},
	})
	s.Register(Feature{
		Name: protocol.FeatureManaged, Version: protocol.FeatureManagedVersion,
		Control: map[string]ControlHandler{
			protocol.TypeUpdates: answer(func(protocol.Request) (any, error) { return s.Updates.State(), nil }),
			protocol.TypeUpdateCheck: acked(func(req protocol.Request) error {
				return s.Updates.Check(Options{Pin: req.Pin})
			}),
			protocol.TypeUpdateApply: acked(func(req protocol.Request) error {
				return s.Updates.Apply(Options{Pin: req.Pin, AllowBuilds: req.AllowBuilds})
			}),
			protocol.TypeSelections: answer(s.selections),
			protocol.TypePackageAdd: acked(func(req protocol.Request) error {
				return s.Updates.AddPackages(req.Packages, req.AllowBuilds)
			}),
			protocol.TypePackageRemove: acked(func(req protocol.Request) error { return s.Updates.RemovePackages(req.Packages) }),
			protocol.TypeRun:           acked(func(req protocol.Request) error { return s.Updates.Run(req.Package, req.AllowBuilds) }),
			protocol.TypeUpdateCancel:  acked(func(protocol.Request) error { return s.Updates.Cancel() }),
			protocol.TypeStorage:       answer(func(protocol.Request) (any, error) { return rootStorage("/") }),
			protocol.TypeReclaim:       acked(func(protocol.Request) error { return s.Updates.Reclaim() }),
			protocol.TypeSwitchGeneration: acked(func(req protocol.Request) error {
				return s.Updates.SwitchGeneration(req.Generation)
			}),
		},
		Snapshots: []Snapshot{func(int) any { return s.Updates.State() }},
	})
	s.Register(Feature{
		Name: protocol.FeatureHost, Version: protocol.FeatureHostVersion,
		Control: map[string]ControlHandler{
			// Host state belongs to the stream it came on.
			protocol.TypeHostState: func(w *lockedWriter, req protocol.Request, _ []byte, _ int) (any, error) {
				return protocol.Envelope{Type: req.Type}, s.setHostState(w, req.Host)
			},
		},
		Guest:     map[string]GuestHandler{protocol.GuestHost: guestText(s.guestHost)},
		Snapshots: []Snapshot{func(int) any { return s.wake() }},
	})
	s.Register(Feature{
		Name: protocol.FeatureForward, Version: protocol.FeatureForwardVersion,
		Streams:   map[string]StreamHandler{protocol.StreamForward: s.serveForward, protocol.StreamUDP: s.serveUDP},
		Snapshots: []Snapshot{func(int) any { return s.portSnapshot() }},
	})
	s.Register(Feature{
		Name: protocol.FeatureTerminal, Version: protocol.FeatureTerminalVersion,
		Streams: map[string]StreamHandler{protocol.StreamPTY: s.servePTY, protocol.StreamFont: s.serveFont},
		Control: map[string]ControlHandler{
			protocol.TypeHistory: answer(func(req protocol.Request) (any, error) {
				entries, err := history(s.config(), req.Limit)
				return protocol.History{Type: protocol.TypeHistory, Entries: entries}, err
			}),
		},
	})
	s.Register(Feature{
		Name: protocol.FeatureGUI, Version: protocol.FeatureGUIVersion,
		Streams:      map[string]StreamHandler{protocol.StreamGUI: s.serveGUI},
		GuestStreams: map[string]GuestStreamHandler{protocol.GuestFrameBuffers: s.frameBuffers},
	})
	s.Register(Feature{
		Name: protocol.FeatureAudio, Version: protocol.FeatureAudioVersion,
		Streams: map[string]StreamHandler{protocol.StreamAudio: s.serveAudio},
	})
	s.Register(Feature{
		Name: protocol.FeatureFiles, Version: protocol.FeatureFilesVersion,
		Streams: map[string]StreamHandler{
			protocol.StreamFile:  s.serveFile,
			protocol.StreamShare: s.serveShare,
			protocol.StreamSave:  s.serveSave,
		},
		Control: map[string]ControlHandler{
			protocol.TypeShareText: answer(func(req protocol.Request) (any, error) {
				p, err := s.shareText(req.Text)
				return protocol.Done{Type: protocol.TypeShareText, Path: p}, err
			}),
			protocol.TypeGuestDone:   acked(s.guestDone),
			protocol.TypeResolvePath: answer(func(req protocol.Request) (any, error) { return s.resolvePath(req.Path) }),
		},
		Guest: map[string]GuestHandler{
			protocol.GuestOpen:     guestText(s.guestOpen),
			protocol.GuestShare:    s.transferHandler(0, s.shareOutTransfer),
			protocol.GuestPick:     s.transferHandler(pickWait, s.pick),
			protocol.GuestSave:     s.transferHandler(pickWait, s.save),
			protocol.GuestSaveData: s.transferHandler(pickWait, s.saveData),
		},
	})
	s.Register(Feature{
		Name: protocol.FeatureHostFS, Version: protocol.FeatureHostFSVersion,
		Streams: map[string]StreamHandler{protocol.StreamHostFS: s.serveHostFS},
		Control: map[string]ControlHandler{
			protocol.TypeHostFolders: acked(func(req protocol.Request) error { return s.applyHostFolders(req.Folders) }),
		},
	})
	notify := func(_ net.Conn, _ *bufio.Reader, req protocol.GuestRequest, _ []*os.File) protocol.GuestReply {
		return replied(s.guestNotify(req))
	}
	s.Register(Feature{
		Name: protocol.FeatureNotify, Version: protocol.FeatureNotifyVersion,
		Control: map[string]ControlHandler{
			protocol.TypeNotifyAction: acked(s.notifyFromApp),
			protocol.TypeNotifyClosed: acked(s.notifyFromApp),
		},
		Guest: map[string]GuestHandler{protocol.GuestNotify: notify, protocol.GuestNotifyClose: notify},
		GuestStreams: map[string]GuestStreamHandler{
			protocol.GuestSubscribe: func(c net.Conn, r *bufio.Reader, _ protocol.GuestRequest) { s.subscribe(c, r) },
		},
	})
	s.Register(Feature{
		Name: protocol.FeatureClipboard, Version: protocol.FeatureClipboardVersion,
		Control: map[string]ControlHandler{protocol.TypeSetClipboard: acked(s.setClipboardFromApp)},
		Guest: map[string]GuestHandler{
			protocol.GuestCopy:           s.guestCopy,
			protocol.GuestPaste:          s.guestPaste,
			protocol.GuestClipboardTypes: s.transferHandler(0, s.clipboardTypes),
		},
		GuestStreams: map[string]GuestStreamHandler{
			protocol.GuestSubscribeClipboard: func(c net.Conn, r *bufio.Reader, _ protocol.GuestRequest) { s.subscribeClipboard(c, r) },
		},
	})
}

// answer serves a control request whose answer serve makes.
func answer(serve func(req protocol.Request) (any, error)) ControlHandler {
	return func(_ *lockedWriter, req protocol.Request, _ []byte, _ int) (any, error) { return serve(req) }
}

// acked serves a control request that serve runs, answered with its own type.
func acked(serve func(req protocol.Request) error) ControlHandler {
	return func(_ *lockedWriter, req protocol.Request, _ []byte, _ int) (any, error) {
		return protocol.Envelope{Type: req.Type}, serve(req)
	}
}

// selections writes the request's selections, if any, and answers with the
// ones in force.
func (s *Server) selections(req protocol.Request) (any, error) {
	changed := false
	if req.Selections != nil {
		var err error
		if changed, err = s.Updates.WriteSelections(*req.Selections); err != nil {
			return nil, err
		}
	}
	sel, err := s.Updates.ReadSelections()
	sel.Changed = changed
	return sel, err
}

// setClipboardFromApp takes Android's clipboard.
func (s *Server) setClipboardFromApp(req protocol.Request) error {
	if len(req.Text) > protocol.MaxClipboardText {
		return protocol.Errorf(protocol.CodeInvalid, "clipboard text over %d KiB", protocol.MaxClipboardText>>10)
	}
	s.setClipboard(req.Text)
	s.setClipboardTypes(req.Types, req.Text, req.Sensitive, true)
	s.publishClipboard()
	return nil
}
