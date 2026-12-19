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
// the registered features' names and versions, less the GUI backends the guest
// didn't install.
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
	// Watch names the requests of Control that a watch stream serves too. One
	// that isn't in Control panics at registration.
	Watch []string
	// Guest answers guest-socket requests by type with one reply.
	Guest map[string]GuestHandler
	// GuestStreams keep the guest connection after the request, with no
	// idle deadline.
	GuestStreams map[string]GuestStreamHandler
	// Snapshots are written to every new control stream after the Hello,
	// under the writer's lock, in registration order across features.
	Snapshots []Snapshot
	// WatchSnapshots are Snapshots for a new watch stream.
	WatchSnapshots []Snapshot
}

// A StreamHandler serves one accepted stream after its Hello. v is the
// negotiated protocol version, which the handler's own Hello carries.
type StreamHandler func(c net.Conn, hello protocol.Hello, v int)

// A ControlHandler answers one control request. w is the requesting control
// or watch stream (host-state belongs to it); raw is the request's line, for fields
// the flat [protocol.Request] lacks. An error may carry a code
// ([protocol.Error] "code").
type ControlHandler func(w *lockedWriter, req protocol.Request, raw []byte, v int) (any, error)

// A GuestHandler answers one guest-socket request; fds are the descriptors
// that came with its line, which the caller closes after it returns. A
// handler that reads more of the connection (transfers) gets c and r.
type GuestHandler func(c net.Conn, r *bufio.Reader, req protocol.GuestRequest, fds []*os.File) protocol.GuestReply

// A GuestStreamHandler owns the guest connection from the request on.
type GuestStreamHandler func(c net.Conn, r *bufio.Reader, req protocol.GuestRequest)

// A Snapshot is one connect-time message for a new control or watch stream, or nil for
// none; v is the stream's negotiated protocol version, and app the features map
// of the app's Hello, nil from a legacy app.
type Snapshot func(v int, app map[string]int) any

// A Handover reaches the guest process serving a stream kind. The agent's
// listener admits the peer before any read, and the agent negotiates the
// version, rejecting a mismatch itself; it then dials the backend's socket and sends the Hello's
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
	// watch is the types in control that a watch stream serves.
	watch          map[string]struct{}
	watchSnapshots []Snapshot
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
	watch := map[string]struct{}{}
	for _, typ := range f.Watch {
		if _, ok := f.Control[typ]; !ok {
			panic(fmt.Sprintf("agent: feature %q has no control request %q for a watch stream", f.Name, typ))
		}
		watch[typ] = struct{}{}
	}

	r.versions = add(r.versions, map[string]int{f.Name: f.Version})
	r.streams = add(r.streams, f.Streams)
	r.outOfProcess = add(r.outOfProcess, f.OutOfProcess)
	r.control = add(r.control, f.Control)
	r.guest = add(r.guest, f.Guest)
	r.guestStreams = add(r.guestStreams, f.GuestStreams)
	r.snapshots = append(r.snapshots, f.Snapshots...)
	r.watch = add(r.watch, watch)
	r.watchSnapshots = append(r.watchSnapshots, f.WatchSnapshots...)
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

// stream is kind's in-process handler, or nil with handedOver true and the
// backend when another process serves it.
func (r *registry) stream(kind string) (serve StreamHandler, backend Handover, handedOver bool) {
	r.mu.RLock()
	defer r.mu.RUnlock()
	backend, handedOver = r.outOfProcess[kind]
	return r.streams[kind], backend, handedOver
}

func (r *registry) controlHandler(typ string) ControlHandler {
	r.mu.RLock()
	defer r.mu.RUnlock()
	return r.control[typ]
}

// watchHandler is the handler of a control request that a watch stream serves
// too, nil for any other.
func (r *registry) watchHandler(typ string) ControlHandler {
	r.mu.RLock()
	defer r.mu.RUnlock()
	if _, ok := r.watch[typ]; !ok {
		return nil
	}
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

func (r *registry) watchSnapshotList() []Snapshot {
	r.mu.RLock()
	defer r.mu.RUnlock()
	return slices.Clone(r.watchSnapshots)
}

// registerFeatures registers the features every agent serves. Their order is
// the connect snapshots': Config, Updates, Wake, PortListeners, Asks.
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
		Watch:     []string{protocol.TypePing},
		Snapshots: []Snapshot{func(int, map[string]int) any { return configMessage(s.config()) }},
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
			protocol.TypeSelections: answer(func(req protocol.Request) (any, error) { return s.Updates.selections(req) }),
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
		Snapshots: []Snapshot{func(int, map[string]int) any { return s.Updates.State() }},
	})
	s.Register(Feature{
		Name: protocol.FeatureHost, Version: protocol.FeatureHostVersion,
		Control: map[string]ControlHandler{
			// Host state belongs to the stream it came on.
			protocol.TypeHostState: func(w *lockedWriter, req protocol.Request, _ []byte, _ int) (any, error) {
				return protocol.Envelope{Type: req.Type}, s.host.setHostState(w, req.Host)
			},
		},
		Guest:     map[string]GuestHandler{protocol.GuestHost: guestText(s.host.guestHost)},
		Snapshots: []Snapshot{func(int, map[string]int) any { return s.wakes.snapshot() }},
	})
	s.Register(Feature{
		Name: protocol.FeatureForward, Version: protocol.FeatureForwardVersion,
		Streams:   map[string]StreamHandler{protocol.StreamForward: s.forward.serveForward, protocol.StreamUDP: s.forward.serveUDP},
		Snapshots: []Snapshot{func(int, map[string]int) any { return s.forward.snapshot() }},
	})
	s.Register(Feature{
		Name: protocol.FeatureTerminal, Version: protocol.FeatureTerminalVersion,
		Streams: map[string]StreamHandler{protocol.StreamPTY: s.terminal.servePTY, protocol.StreamFont: s.terminal.serveFont},
		Control: map[string]ControlHandler{protocol.TypeHistory: answer(s.terminal.history), protocol.TypeSessions: answer(s.terminal.list)},
		Watch:   []string{protocol.TypeSessions},
	})
	s.Register(Feature{
		Name: protocol.FeatureGUI, Version: protocol.FeatureGUIVersion,
		OutOfProcess: map[string]Handover{protocol.StreamGUI: {Dial: dialGUI}},
		GuestStreams: map[string]GuestStreamHandler{protocol.GuestFrameBuffers: frameBuffers},
	})
	s.Register(Feature{
		Name: protocol.FeatureVideo, Version: protocol.FeatureVideoVersion,
		OutOfProcess: map[string]Handover{protocol.StreamVideo: {Dial: dialVideo}},
	})
	s.Register(Feature{
		Name: protocol.FeatureAudio, Version: protocol.FeatureAudioVersion,
		Streams: map[string]StreamHandler{protocol.StreamAudio: s.audio.serve},
	})
	s.Register(Feature{
		Name: protocol.FeatureFiles, Version: protocol.FeatureFilesVersion,
		Streams: map[string]StreamHandler{
			protocol.StreamFile:  s.files.serveFile,
			protocol.StreamShare: s.files.serveShare,
			protocol.StreamSave:  s.files.serveSave,
		},
		Control: map[string]ControlHandler{
			protocol.TypeShareText: answer(func(req protocol.Request) (any, error) {
				p, err := s.files.shareText(req.Text)
				return protocol.Done{Type: protocol.TypeShareText, Path: p}, err
			}),
			protocol.TypeGuestDone:   acked(s.files.guestDone),
			protocol.TypeResolvePath: answer(func(req protocol.Request) (any, error) { return s.files.resolvePath(req.Path) }),
		},
		Guest: map[string]GuestHandler{
			protocol.GuestOpen:     guestText(s.files.guestOpen),
			protocol.GuestShare:    transferHandler(0, s.files.shareOutTransfer),
			protocol.GuestPick:     transferHandler(pickWait, s.files.pick),
			protocol.GuestSave:     transferHandler(pickWait, s.files.save),
			protocol.GuestSaveData: transferHandler(pickWait, s.files.saveData),
		},
	})
	if hostFSBuilt {
		s.Register(Feature{
			Name: protocol.FeatureHostFS, Version: protocol.FeatureHostFSVersion,
			Streams: map[string]StreamHandler{protocol.StreamHostFS: s.hostfs.serve},
			Control: map[string]ControlHandler{
				protocol.TypeHostFolders: acked(func(req protocol.Request) error { return s.hostfs.apply(req.Folders) }),
			},
		})
	}
	notify := func(_ net.Conn, _ *bufio.Reader, req protocol.GuestRequest, _ []*os.File) protocol.GuestReply {
		return replied(s.notes.guestNotify(req))
	}
	asks := []Snapshot{func(_ int, app map[string]int) any {
		if app[protocol.FeatureNotify] < protocol.NotifyAskVersion {
			return nil
		}
		// An empty set too: it withdraws what a restarted agent left on the phone.
		return s.notes.asksMessage()
	}}
	s.Register(Feature{
		Name: protocol.FeatureNotify, Version: protocol.FeatureNotifyVersion,
		Control: map[string]ControlHandler{
			protocol.TypeNotifyAction: acked(s.notes.fromApp),
			protocol.TypeNotifyClosed: acked(s.notes.fromApp),
		},
		Watch: []string{protocol.TypeNotifyAction, protocol.TypeNotifyClosed},
		Guest: map[string]GuestHandler{
			protocol.GuestNotify:      notify,
			protocol.GuestNotifyClose: notify,
			protocol.GuestAsk:         transferHandler(askWait, s.notes.ask),
			protocol.GuestAskCancel: func(_ net.Conn, _ *bufio.Reader, req protocol.GuestRequest, _ []*os.File) protocol.GuestReply {
				return replied(protocol.GuestReply{}, s.notes.cancelAsks(req.Ref))
			},
		},
		GuestStreams:   map[string]GuestStreamHandler{protocol.GuestSubscribe: s.notes.subscribeGuest},
		Snapshots:      asks,
		WatchSnapshots: asks,
	})
	s.Register(Feature{
		Name: protocol.FeatureClipboard, Version: protocol.FeatureClipboardVersion,
		Control: map[string]ControlHandler{protocol.TypeSetClipboard: acked(s.clipboard.setFromApp)},
		Guest: map[string]GuestHandler{
			protocol.GuestCopy:           s.clipboard.guestCopy,
			protocol.GuestPaste:          s.clipboard.guestPaste,
			protocol.GuestClipboardTypes: transferHandler(0, s.clipboard.clipboardTypes),
		},
		GuestStreams: map[string]GuestStreamHandler{protocol.GuestSubscribeClipboard: s.clipboard.subscribeClipboard},
	})
	s.Register(Feature{
		Name: protocol.FeatureWatch, Version: protocol.FeatureWatchVersion,
		Streams: map[string]StreamHandler{protocol.StreamWatch: s.serveWatch},
	})
	if jobsBuilt {
		s.Register(Feature{
			Name: protocol.FeatureJobs, Version: protocol.FeatureJobsVersion,
			Control: map[string]ControlHandler{
				protocol.TypeJobRun:  acked(s.jobs.start),
				protocol.TypeJobStop: acked(s.jobs.stop),
			},
		})
	}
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
