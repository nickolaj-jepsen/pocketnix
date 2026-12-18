package main

import (
	"bufio"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strconv"
	"strings"
	"testing"
)

func TestAllowlist(t *testing.T) {
	list := []string{"example.com", "*.wild.org", "Ported.net:8443", "192.0.2.7", "[2001:db8::1]:22", "localhost:3000"}
	l, err := parseAllowlist(list)
	must(t, err)
	for _, c := range []struct {
		host string
		port uint16
		want bool
	}{
		{"example.com", 443, true},
		{"example.com", 80, true},
		{"example.com", 22, false},
		{"EXAMPLE.com.", 443, true},
		{"evilexample.com", 443, false},
		{"example.com.evil.org", 443, false},
		{"a.example.com", 443, false},
		{"a.wild.org", 443, true},
		{"a.b.Wild.org", 443, true},
		{"wild.org", 443, false},
		{".wild.org", 443, false},
		{"evilwild.org", 443, false},
		{"ported.net", 8443, true},
		{"ported.net", 443, false},
		{"192.0.2.7", 443, true},
		{"::ffff:192.0.2.7", 443, true},
		{"192.0.2.8", 443, false},
		{"2001:db8:0::1", 22, true},
		{"2001:db8::1", 443, false},
		{"localhost", 3000, true},
		{"127.0.0.1", 3000, false},
		{"", 443, false},
	} {
		if _, got := l.find(c.host, c.port); got != c.want {
			t.Errorf("%s port %d: got %v, want %v", c.host, c.port, got, c.want)
		}
	}
}

func TestAllowlistRefusesWhatItCantRead(t *testing.T) {
	for _, e := range []string{"", "*", "*.", "*example.com", "a.*.com", "https://example.com", "example.com/path", "example.com:", "example.com:0", "example.com:99999", "2001:db8::1", "[example.com]", "[::1", "a b"} {
		if l, err := parseAllowlist([]string{e}); err == nil {
			t.Errorf("%q was taken as %+v", e, l)
		}
	}
}

// startProxy serves a proxy with the entries, and returns it with a client that uses it.
func startProxy(t *testing.T, allowed ...string) (*proxy, string, *http.Client) {
	t.Helper()
	l, err := parseAllowlist(allowed)
	must(t, err)
	p := newProxy(l, "the option")
	srv := httptest.NewServer(p)
	t.Cleanup(srv.Close)
	u, err := url.Parse(srv.URL)
	must(t, err)
	return p, u.Host, &http.Client{Transport: &http.Transport{Proxy: http.ProxyURL(u)}}
}

func get(t *testing.T, c *http.Client, url string) (int, string) {
	t.Helper()
	res, err := c.Get(url)
	must(t, err)
	defer res.Body.Close()
	b, err := io.ReadAll(res.Body)
	must(t, err)
	return res.StatusCode, string(b)
}

func TestProxyRefusesUnlistedHost(t *testing.T) {
	p, _, client := startProxy(t, "example.com")
	status, body := get(t, client, "http://refused.example/")
	if status != http.StatusForbidden || !strings.Contains(body, "refused.example") || !strings.Contains(body, "the option") {
		t.Errorf("got %d %q, want a 403 naming the host and the option", status, body)
	}
	if _, err := client.Get("https://refused.example/"); err == nil {
		t.Error("CONNECT to an unlisted host succeeded")
	}
	if p.refused["refused.example:80"] != 1 || p.refused["refused.example:443"] != 1 {
		t.Errorf("counted %v", p.refused)
	}
}

// A public name may resolve to this machine. name.localhost stands for one, where something resolves it.
func TestProxyRefusesNameForLoopback(t *testing.T) {
	for _, addr := range []string{"127.0.0.1:80", "127.9.9.9:80", "[::1]:80", "[::ffff:127.0.0.1]:80", "0.0.0.0:80", "[::]:80", "169.254.169.254:80", "[fe80::1%lo]:80"} {
		if refuseLocal("tcp", addr, nil) == nil {
			t.Errorf("%s was let through", addr)
		}
	}
	if err := refuseLocal("tcp", "192.0.2.7:80", nil); err != nil {
		t.Errorf("192.0.2.7: %v", err)
	}
	own, err := net.InterfaceAddrs()
	must(t, err)
	for _, a := range own {
		ip, _, err := net.ParseCIDR(a.String())
		must(t, err)
		if refuseLocal("tcp", net.JoinHostPort(ip.String(), "80"), nil) == nil {
			t.Errorf("this machine's %s was let through", ip)
		}
	}

	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { fmt.Fprint(w, "reached") }))
	defer srv.Close()
	port := srv.Listener.Addr().(*net.TCPAddr).Port
	p, _, client := startProxy(t, fmt.Sprintf("*.localhost:%d", port))
	if _, err := net.LookupHost("name.localhost"); err != nil {
		t.Skip("nothing resolves name.localhost here")
	}
	status, body := get(t, client, fmt.Sprintf("http://name.localhost:%d/", port))
	if status != http.StatusForbidden || len(p.refused) != 1 {
		t.Errorf("got %d %q, refused %v", status, body, p.refused)
	}
}

func TestProxyReachesThisMachineWhenNamed(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { fmt.Fprint(w, "reached") }))
	defer srv.Close()
	port := strconv.Itoa(srv.Listener.Addr().(*net.TCPAddr).Port)
	for _, host := range []string{"127.0.0.1", "localhost"} {
		_, _, client := startProxy(t, host+":"+port)
		if status, body := get(t, client, "http://"+host+":"+port); body != "reached" {
			t.Errorf("%s: got %d %q", host, status, body)
		}
	}
}

func TestProxyForwardsConnect(t *testing.T) {
	echo, err := net.Listen("tcp", "127.0.0.1:0")
	must(t, err)
	defer echo.Close()
	go func() {
		c, err := echo.Accept()
		if err != nil {
			return
		}
		defer c.Close()
		// Answers only once the client has ended its side.
		b, _ := io.ReadAll(c)
		fmt.Fprintf(c, "got %s", b)
	}()
	to := echo.Addr().String()
	_, at, _ := startProxy(t, to)
	conn, err := net.Dial("tcp", at)
	must(t, err)
	defer conn.Close()
	// What follows the request in one write is the tunnel's.
	fmt.Fprintf(conn, "CONNECT %s HTTP/1.1\r\nHost: %s\r\n\r\nearly", to, to)
	r := bufio.NewReader(conn)
	res, err := http.ReadResponse(r, &http.Request{Method: http.MethodConnect})
	must(t, err)
	if res.StatusCode != http.StatusOK {
		t.Fatalf("got %s", res.Status)
	}
	fmt.Fprint(conn, " and late")
	must(t, conn.(*net.TCPConn).CloseWrite())
	b, err := io.ReadAll(r)
	must(t, err)
	if string(b) != "got early and late" {
		t.Errorf("got %q", b)
	}
}

// A Host header naming another site than the URL would reach that site on a shared server.
func TestProxySetsHostFromURL(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { fmt.Fprint(w, r.Host) }))
	defer srv.Close()
	to := srv.Listener.Addr().String()
	_, at, _ := startProxy(t, to)
	conn, err := net.Dial("tcp", at)
	must(t, err)
	defer conn.Close()
	fmt.Fprintf(conn, "GET http://%s/ HTTP/1.1\r\nHost: other.example\r\nConnection: close\r\n\r\n", to)
	res, err := http.ReadResponse(bufio.NewReader(conn), nil)
	must(t, err)
	b, err := io.ReadAll(res.Body)
	must(t, err)
	if string(b) != to {
		t.Errorf("the server saw the host %q, want %s", b, to)
	}
}
