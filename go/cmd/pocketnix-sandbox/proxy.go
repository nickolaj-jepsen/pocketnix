package main

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/http/httputil"
	"net/netip"
	"net/url"
	"slices"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
)

// allowlist is a profile's `network.allowedHosts`.
type allowlist []allowedHost

type allowedHost struct {
	// Lowercase; of `*.host`, the part from its dot on.
	name     string
	wildcard bool
	// Valid when the entry is an address.
	addr netip.Addr
	// 0 is 80 and 443.
	port uint16
}

// local tells whether the entry may name this machine: one that says so itself.
func (a allowedHost) local() bool { return a.addr.IsValid() || a.name == "localhost" && !a.wildcard }

func parseAllowlist(entries []string) (allowlist, error) {
	var l allowlist
	for _, e := range entries {
		a, err := parseAllowedHost(e)
		if err != nil {
			return nil, fmt.Errorf("%q: %w", e, err)
		}
		l = append(l, a)
	}
	return l, nil
}

func parseAllowedHost(e string) (allowedHost, error) {
	var a allowedHost
	host, port := e, ""
	if i := strings.LastIndexByte(e, ':'); i > strings.LastIndexByte(e, ']') {
		host, port = e[:i], e[i+1:]
		n, err := strconv.ParseUint(port, 10, 16)
		if err != nil || n == 0 {
			return a, fmt.Errorf("%q is no port", port)
		}
		a.port = uint16(n)
	}
	if v6, ok := strings.CutPrefix(host, "["); ok {
		addr, err := netip.ParseAddr(strings.TrimSuffix(v6, "]"))
		if err != nil || addr.Zone() != "" || !strings.HasSuffix(v6, "]") {
			return a, errors.New("not an IPv6 address in brackets")
		}
		a.addr = addr.Unmap()
		return a, nil
	}
	if addr, err := netip.ParseAddr(host); err == nil {
		a.addr = addr
		return a, nil
	}
	host = canonicalHost(host)
	if rest, ok := strings.CutPrefix(host, "*"); ok && strings.HasPrefix(rest, ".") {
		a.wildcard, host = true, rest
	}
	a.name = host
	if strings.Trim(host, ".") == "" || strings.Trim(host, "abcdefghijklmnopqrstuvwxyz0123456789-._") != "" || strings.ContainsAny(host, "*/:[] ") {
		return a, errors.New("want a host, *.host or an address (IPv6 in brackets), each with an optional :port")
	}
	return a, nil
}

func canonicalHost(h string) string { return strings.TrimSuffix(strings.ToLower(h), ".") }

// find is the entry that allows host:port; host has no brackets.
func (l allowlist) find(host string, port uint16) (allowedHost, bool) {
	addr, err := netip.ParseAddr(host)
	isAddr := err == nil
	host = canonicalHost(host)
	var found allowedHost
	ok := false
	for _, a := range l {
		switch {
		case a.port != port && (a.port != 0 || port != 80 && port != 443):
		case a.addr.IsValid():
			if isAddr && addr.Unmap() == a.addr {
				return a, true
			}
		case isAddr:
		case a.wildcard && len(host) > len(a.name) && strings.HasSuffix(host, a.name), !a.wildcard && host == a.name:
			found, ok = a, true
		}
	}
	return found, ok
}

// proxy is the sandbox's way out: CONNECT and plain http:// requests to the allowed hosts.
type proxy struct {
	allowed allowlist
	// Names the option in an answer.
	option  string
	forward http.Handler

	mu      sync.Mutex
	refused map[string]int
}

func newProxy(allowed allowlist, option string) *proxy {
	p := &proxy{allowed: allowed, option: option, refused: map[string]int{}}
	p.forward = &httputil.ReverseProxy{
		// The outbound Host is the URL's, not the client's header, which could name another site.
		Rewrite:       func(r *httputil.ProxyRequest) { r.Out.Host = r.Out.URL.Host },
		Transport:     &http.Transport{DialContext: p.dial, DisableCompression: true, IdleConnTimeout: time.Minute},
		FlushInterval: -1,
		ErrorLog:      log.New(io.Discard, "", 0),
		ErrorHandler: func(w http.ResponseWriter, r *http.Request, err error) {
			p.fail(w, hostPort(r.URL), err)
		},
	}
	return p
}

// hostPort is a URL's host with its port, which is http's without one.
func hostPort(u *url.URL) string {
	port := u.Port()
	if port == "" {
		port = "80"
	}
	return net.JoinHostPort(u.Hostname(), port)
}

// refusal is a host the profile doesn't allow.
type refusal struct{ why string }

func (r *refusal) Error() string { return r.why }

func (p *proxy) dial(ctx context.Context, network, address string) (net.Conn, error) {
	host, service, err := net.SplitHostPort(address)
	if err != nil {
		return nil, &refusal{"not a host and a port"}
	}
	port, err := strconv.ParseUint(service, 10, 16)
	if err != nil {
		return nil, &refusal{"not a port"}
	}
	entry, ok := p.allowed.find(host, uint16(port))
	if !ok {
		return nil, &refusal{"isn't in " + p.option}
	}
	d := net.Dialer{Timeout: 30 * time.Second}
	if !entry.local() {
		d.Control = refuseLocal
	}
	if entry.name != "localhost" || entry.wildcard {
		return d.DialContext(ctx, network, address)
	}
	// Not left to a resolver: this machine is what the entry allows.
	conn, err := d.DialContext(ctx, network, net.JoinHostPort("127.0.0.1", service))
	if err != nil {
		if v6, err := d.DialContext(ctx, network, net.JoinHostPort("::1", service)); err == nil {
			return v6, nil
		}
	}
	return conn, err
}

// refuseLocal keeps a public name from leading to this machine's own services.
func refuseLocal(_, address string, _ syscall.RawConn) error {
	ap, err := netip.ParseAddrPort(address)
	if err != nil {
		return err
	}
	ip := ap.Addr().Unmap().WithZone("")
	own, err := net.InterfaceAddrs()
	if err != nil {
		return err
	}
	if ip.IsLoopback() || ip.IsLinkLocalUnicast() || ip.IsUnspecified() || slices.ContainsFunc(own, func(a net.Addr) bool {
		n, err := netip.ParsePrefix(a.String())
		return err == nil && n.Addr().Unmap().WithZone("") == ip
	}) {
		return &refusal{fmt.Sprintf("leads to %s, on this machine; only an entry that is an address or localhost may", ip)}
	}
	return nil
}

// fail answers for a host that wasn't reached, counting one that isn't allowed.
func (p *proxy) fail(w http.ResponseWriter, host string, err error) {
	status := http.StatusBadGateway
	if r := (*refusal)(nil); errors.As(err, &r) {
		status = http.StatusForbidden
		p.mu.Lock()
		p.refused[host]++
		p.mu.Unlock()
		err = r
	}
	w.Header().Set("Content-Type", "text/plain; charset=utf-8")
	w.WriteHeader(status)
	fmt.Fprintf(w, "pocketnix-sandbox: %s %v\n", host, err)
}

func (p *proxy) ServeHTTP(w http.ResponseWriter, r *http.Request) {
	switch {
	case r.Method == http.MethodConnect:
		p.connect(w, r)
	case r.URL.Scheme == "http" && r.URL.Host != "":
		p.forward.ServeHTTP(w, r)
	default:
		http.Error(w, "pocketnix-sandbox: this is a proxy for CONNECT and http:// requests", http.StatusBadRequest)
	}
}

func (p *proxy) connect(w http.ResponseWriter, r *http.Request) {
	server, err := p.dial(r.Context(), "tcp", r.Host)
	if err != nil {
		p.fail(w, r.Host, err)
		return
	}
	defer server.Close()
	client, buffered, err := http.NewResponseController(w).Hijack()
	if err != nil {
		return
	}
	defer client.Close()
	if _, err := io.WriteString(client, "HTTP/1.1 200 Connection established\r\n\r\n"); err != nil {
		return
	}
	var both sync.WaitGroup
	both.Go(func() { copyHalf(server, buffered.Reader) })
	both.Go(func() { copyHalf(client, bufio.NewReader(server)) })
	both.Wait()
}

// copyHalf carries one direction, its end included.
func copyHalf(to net.Conn, from *bufio.Reader) {
	if _, err := io.Copy(to, from); err != nil {
		// The other direction has nobody left to read it.
		to.Close()
		return
	}
	if c, ok := to.(interface{ CloseWrite() error }); ok {
		c.CloseWrite()
	}
}

// report is the refused hosts with how often, or "".
func (p *proxy) report() string {
	p.mu.Lock()
	defer p.mu.Unlock()
	var hosts []string
	for h, n := range p.refused {
		hosts = append(hosts, fmt.Sprintf("%s (%d)", printable(h), n))
	}
	slices.Sort(hosts)
	return strings.Join(hosts, ", ")
}
