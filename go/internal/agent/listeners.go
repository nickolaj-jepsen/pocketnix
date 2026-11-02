package agent

import (
	"bufio"
	"context"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"log"
	"net/netip"
	"os"
	"path/filepath"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

const (
	// PortPollInterval is how often the port watcher rescans /proc without hints.
	PortPollInterval = 2 * time.Second
	// portRescanDebounce gives a hinted listener time to reach /proc/net/tcp
	// (a hint comes before the port is hashed) and folds a burst into one scan.
	portRescanDebounce = 100 * time.Millisecond
	// tcpListen is TCP_LISTEN, the st column of /proc/net/tcp.
	tcpListen = 0x0A
)

// PortHints wakes the port watcher when the guest's TCP listeners may have
// changed. String names it in the log.
type PortHints interface {
	// Wait blocks until the next hint, and errors once closed.
	Wait() error
	Close() error
	fmt.Stringer
}

// portWatch is the forwardOffers state: the watcher, its latest scan and
// the snapshot the app last heard.
type portWatch struct {
	mu       sync.Mutex
	watching bool
	load     func() (PortHints, error)
	// stop ends the running watcher; nil while offers are off.
	stop context.CancelFunc
	// gen tells a stopped watcher's late scan from the running one's.
	gen int
	// uid is the session user's; -1 when unknown.
	uid int
	// socks is the running watcher's latest scan, LISTEN sockets only; nil before it.
	socks []socket
	// own counts the agent's TCP listeners per port, each being served once per count.
	own  map[int]int
	last *protocol.PortListeners
}

// WatchPorts follows the guest's TCP listeners whenever the config's
// forwardOffers is on, from now and across reloads, and pushes them to every
// control stream. Unless load is nil or fails, its hints say when to rescan;
// otherwise /proc is polled every PortPoll.
func (s *Server) WatchPorts(load func() (PortHints, error)) { s.forward.watch(load) }

func (f *forward) watch(load func() (PortHints, error)) {
	f.ports.mu.Lock()
	f.ports.watching, f.ports.load = true, load
	f.ports.mu.Unlock()
	f.configured()
}

// configured follows a new config: it resolves the session user's uid,
// starts or stops the watcher, and pushes what the new filter leaves.
func (f *forward) configured() {
	p := &f.ports
	p.mu.Lock()
	cfg := f.core.config()
	on := p.watching && cfg.ForwardOffers.Enable
	p.uid = -1
	if u, err := sessionUser(cfg.User); err == nil {
		p.uid = u.uid
	} else if on {
		log.Printf("port offers: %v", err)
	}
	switch {
	case on && p.stop == nil:
		var ctx context.Context
		ctx, p.stop = context.WithCancel(context.Background())
		p.gen++
		go f.watchPorts(ctx, p.gen, p.load)
	case !on && p.stop != nil:
		p.stop()
		p.stop, p.socks = nil, nil
		p.gen++
	}
	p.mu.Unlock()
	f.changed()
}

func (f *forward) watchPorts(ctx context.Context, gen int, load func() (PortHints, error)) {
	poll := f.tune.PortPoll
	if poll <= 0 {
		poll = PortPollInterval
	}
	var tick <-chan time.Time
	polling := func() {
		t := time.NewTicker(poll)
		context.AfterFunc(ctx, func() { t.Stop() })
		tick = t.C
	}
	wake := make(chan struct{}, 1)
	ended := make(chan error, 1)
	var hints PortHints
	err := errors.New("forced")
	if load != nil {
		hints, err = load()
	}
	if err == nil {
		log.Printf("port watcher: %v", hints)
		context.AfterFunc(ctx, func() { hints.Close() })
		go func() {
			for {
				if err := hints.Wait(); err != nil {
					ended <- err
					return
				}
				select {
				case wake <- struct{}{}:
				default:
				}
			}
		}()
	} else {
		log.Printf("port watcher: polling /proc every %v (%v)", poll, err)
		polling()
	}
	var lastErr string
	for {
		socks, err := scanSockets(f.procNet())
		if err != nil {
			if err.Error() != lastErr {
				log.Printf("port watcher: %v", err)
			}
			lastErr = err.Error()
		} else {
			lastErr = ""
			f.scanned(gen, socks)
		}
		select {
		case <-ctx.Done():
			return
		case <-tick:
		case err := <-ended:
			// Offers turned off close the hints too.
			if ctx.Err() != nil {
				return
			}
			log.Printf("port watcher: %v ended: %v; polling /proc every %v", hints, err, poll)
			polling()
		case <-wake:
			// A hint during the wait stays queued: its socket may reach /proc only after this scan.
			select {
			case <-ctx.Done():
				return
			case <-time.After(portRescanDebounce):
			}
		}
	}
}

func (f *forward) procNet() string {
	if f.tune.ProcNet == "" {
		return "/proc/net"
	}
	return f.tune.ProcNet
}

func (f *forward) scanned(gen int, socks []socket) {
	f.ports.mu.Lock()
	if gen != f.ports.gen {
		f.ports.mu.Unlock()
		return
	}
	f.ports.socks = socks
	f.ports.mu.Unlock()
	f.changed()
}

// ownPort counts one more (d 1) or one fewer (d -1) agent listener on port.
func (f *forward) ownPort(port, d int) {
	f.ports.mu.Lock()
	if f.ports.own == nil {
		f.ports.own = map[int]int{}
	}
	if f.ports.own[port] += d; f.ports.own[port] <= 0 {
		delete(f.ports.own, port)
	}
	f.ports.mu.Unlock()
	f.changed()
}

// changed pushes the snapshot if it differs from the last one pushed:
// after a scan, or a config or listener of the agent's that filters it
// differently. With offers off it is empty, which withdraws the offers an
// earlier config, or an earlier run of the agent, made.
func (f *forward) changed() {
	p := &f.ports
	p.mu.Lock()
	on := p.stop != nil
	if on && p.socks == nil {
		p.mu.Unlock()
		return
	}
	cfg := f.core.config()
	snap := protocol.PortListeners{LAN: cfg.ForwardOffers.LAN, Ports: []int{}}
	if on {
		snap.Ports = offerable(p.socks, p.uid, cfg.Forwards, p.own)
		if len(snap.Ports) > protocol.MaxPortListeners {
			log.Printf("port offers: %d ports, offering the lowest %d", len(snap.Ports), protocol.MaxPortListeners)
			snap.Ports = snap.Ports[:protocol.MaxPortListeners]
		}
	}
	prev := p.last
	if prev != nil && prev.LAN == snap.LAN && slices.Equal(prev.Ports, snap.Ports) {
		p.mu.Unlock()
		return
	}
	p.last = &snap
	p.mu.Unlock()
	switch {
	case on:
		log.Printf("port offers: %v", snap.Ports)
	case prev != nil:
		log.Printf("port offers: off, withdrawn")
	}
	f.core.pushLatest(func() any { return f.snapshot() })
}

// snapshot is the snapshot for a control stream: empty before the first
// scan and while offers are off.
func (f *forward) snapshot() protocol.PortListeners {
	p := &f.ports
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.last != nil {
		return *p.last
	}
	return protocol.PortListeners{LAN: f.core.config().ForwardOffers.LAN}
}

// socket is a line of /proc/net/tcp or tcp6.
type socket struct {
	local netip.AddrPort
	state int
	uid   int
}

// dialable is where serveForward's dial reaches a listener.
var dialable = []netip.Addr{
	netip.IPv4Unspecified(),
	netip.IPv6Unspecified(),
	netip.MustParseAddr("127.0.0.1"),
	netip.MustParseAddr("::ffff:127.0.0.1"),
	netip.IPv6Loopback(),
}

// owned maps each port that has a LISTEN socket on a dialable address to
// whether uid owns every such socket. A forward dials by port, so one other
// owner may be the one that answers.
func owned(socks []socket, uid int) map[int]bool {
	ports := map[int]bool{}
	for _, sk := range socks {
		if sk.state != tcpListen || !slices.Contains(dialable, sk.local.Addr()) {
			continue
		}
		port := int(sk.local.Port())
		mine, seen := ports[port]
		ports[port] = sk.uid == uid && (mine || !seen)
	}
	return ports
}

// offerable is the set forwardOffers pushes: the ports, ascending and
// unique, whose dialable LISTEN sockets uid owns all of, from 1024 up, that
// are neither a module TCP forward's guest port nor the agent's own.
func offerable(socks []socket, uid int, forwards []protocol.Forward, own map[int]int) []int {
	ports := []int{}
	for port, mine := range owned(socks, uid) {
		if !mine || port < 1024 || own[port] > 0 || moduleForward(forwards, port) {
			continue
		}
		ports = append(ports, port)
	}
	slices.Sort(ports)
	return ports
}

func moduleForward(forwards []protocol.Forward, port int) bool {
	return slices.ContainsFunc(forwards, func(f protocol.Forward) bool {
		return f.GuestPort == port && f.Protocol == protocol.ProtocolTCP
	})
}

// sessionListener errs unless the session user owns every dialable
// listener on port, read from /proc now: a forward the module didn't
// declare reaches only the session user's servers.
func (f *forward) sessionListener(port int) error {
	socks, err := scanSockets(f.procNet())
	if err != nil {
		return err
	}
	f.ports.mu.Lock()
	uid := f.ports.uid
	f.ports.mu.Unlock()
	mine, listening := owned(socks, uid)[port]
	switch {
	case !listening:
		return fmt.Errorf("nothing listens on port %d", port)
	case !mine:
		return fmt.Errorf("port %d has a listener that isn't the session user's, and isn't a module forward", port)
	}
	return nil
}

// scanSockets reads the LISTEN sockets of dir's tcp and tcp6 (absent
// without IPv6), never nil.
func scanSockets(dir string) ([]socket, error) {
	socks := []socket{}
	for _, name := range []string{"tcp", "tcp6"} {
		f, err := os.Open(filepath.Join(dir, name))
		if name == "tcp6" && errors.Is(err, fs.ErrNotExist) {
			continue
		}
		if err != nil {
			return nil, err
		}
		for _, sk := range parseProcNet(f) {
			if sk.state == tcpListen {
				socks = append(socks, sk)
			}
		}
		f.Close()
	}
	return socks, nil
}

// parseProcNet reads /proc/net/tcp or tcp6, skipping the header and any
// line it can't parse.
func parseProcNet(r io.Reader) []socket {
	var socks []socket
	sc := bufio.NewScanner(r)
	for sc.Scan() {
		// sl local_address rem_address st tx_queue:rx_queue tr:tm->when retrnsmt uid …
		f := strings.Fields(sc.Text())
		if len(f) < 8 {
			continue
		}
		local, ok := parseHexAddrPort(f[1])
		state, err1 := strconv.ParseUint(f[3], 16, 8)
		uid, err2 := strconv.Atoi(f[7])
		if !ok || err1 != nil || err2 != nil {
			continue
		}
		socks = append(socks, socket{local: local, state: int(state), uid: uid})
	}
	return socks
}

// parseHexAddrPort parses /proc/net/tcp's ADDR:PORT, where the kernel prints
// each 32-bit word of the address in host order and the port in hex.
func parseHexAddrPort(s string) (netip.AddrPort, bool) {
	a, p, _ := strings.Cut(s, ":")
	port, err := strconv.ParseUint(p, 16, 16)
	if err != nil {
		return netip.AddrPort{}, false
	}
	b, err := hex.DecodeString(a)
	if err != nil || (len(b) != 4 && len(b) != 16) {
		return netip.AddrPort{}, false
	}
	for i := 0; i < len(b); i += 4 {
		binary.NativeEndian.PutUint32(b[i:], binary.BigEndian.Uint32(b[i:]))
	}
	addr, _ := netip.AddrFromSlice(b)
	return netip.AddrPortFrom(addr, uint16(port)), true
}
