// Package control speaks to pocketnix's adb-only ControlProvider and ControlActivity.
package control

import (
	"context"
	"errors"
	"fmt"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/adb"
)

// ActivityClass and ActionLaunch mirror ControlActivity and its ACTION_LAUNCH.
const (
	ActivityClass = "dev.nickolaj.pocketnix.ControlActivity"
	ActionLaunch  = "dev.nickolaj.pocketnix.action.DEBUG_LAUNCH"
)

// AmStart sends action to pkg's ControlActivity, which keeps no history: a
// task's base intent gets replayed, so scripted actions never go to the main
// activity. Each of extras goes into the command line as it is, so a value that
// isn't this CLI's own goes through adb.ShellQuote first. It returns am's stdout.
func AmStart(dev adb.Device, pkg, action string, extras ...string) (string, error) {
	cmd := append([]string{"am start -n", pkg + "/" + ActivityClass, "-a", action}, extras...)
	return dev.Shell(strings.Join(cmd, " "))
}

// Provider is one of the app's ContentProviders that only the adb shell user may call.
type Provider struct {
	Dev       adb.Device
	Authority string
}

var bundleField = regexp.MustCompile(`(\w+)=([^,}]*)`)

// Call runs a provider method and returns its result bundle; a bundle with an
// "error" key is returned as an error. Each extra is `content`'s
// <key>:<type>:<value>, e.g. "input:s:ls".
func (p Provider) Call(method, arg string, extras ...string) (map[string]string, error) {
	cmd := fmt.Sprintf("content call --uri content://%s --method %s", p.Authority, method)
	if arg != "" {
		cmd += " --arg " + adb.ShellQuote(arg)
	}
	for _, e := range extras {
		cmd += " --extra " + adb.ShellQuote(e)
	}
	out, err := p.Dev.Shell(cmd)
	if err != nil {
		return nil, err
	}
	i := strings.Index(out, "Bundle[")
	if i < 0 {
		return nil, fmt.Errorf("provider %s: unexpected output %q", method, out)
	}
	bundle := out[i:]
	// An error message may hold commas; it runs to the bundle's end.
	if j := strings.Index(bundle, "error="); j >= 0 {
		msg := bundle[j+len("error="):]
		if k := strings.LastIndex(msg, "}]"); k >= 0 {
			msg = msg[:k]
		}
		return nil, fmt.Errorf("provider %s: %s", method, strings.TrimSpace(msg))
	}
	res := map[string]string{}
	for _, m := range bundleField.FindAllStringSubmatch(bundle, -1) {
		res[m[1]] = strings.TrimSpace(m[2])
	}
	return res, nil
}

// EscapeExtra escapes an extra's value for `content`, which takes a
// backslash as escaping the next character and splits at unescaped colons.
func EscapeExtra(s string) string {
	return strings.NewReplacer(`\`, `\\`, ":", `\:`).Replace(s)
}

// InputExtras encodes text and enter for ControlProvider's input extras.
func InputExtras(text string, enter bool) []string {
	return []string{"input:s:" + EscapeExtra(text), "enter:b:" + strconv.FormatBool(enter)}
}

// Client is the app's ControlProvider.
type Client struct {
	Provider
	// Poll overrides the package Poll interval when > 0.
	Poll time.Duration
}

func (c Client) pollInterval() time.Duration {
	if c.Poll > 0 {
		return c.Poll
	}
	return Poll
}

// New returns a Client for pkg's ControlProvider on dev.
func New(dev adb.Device, pkg string) Client {
	return Client{Provider: Provider{Dev: dev, Authority: pkg + ".control"}}
}

// Dump reads the provider's dump: every tab, or tab (if >= 0) alone, with its
// last lines (if > 0; the app's default otherwise).
func (c Client) Dump(tab, lines int) (string, error) {
	q := url.Values{}
	if tab >= 0 {
		q.Set("tab", strconv.Itoa(tab))
	}
	if lines > 0 {
		q.Set("lines", strconv.Itoa(lines))
	}
	uri := "content://" + c.Authority + "/dump"
	if len(q) > 0 {
		uri += "?" + q.Encode()
	}
	out, err := c.Dev.Shell("content read --uri " + adb.ShellQuote(uri))
	if err != nil {
		return "", err
	}
	if msg, ok := strings.CutPrefix(out, "error: "); ok {
		return "", fmt.Errorf("dump: %s", strings.TrimSpace(msg))
	}
	// Anything else that isn't a dump is `content` reporting a failure (no such provider, a refusal).
	if !strings.HasPrefix(out, "state=") {
		return "", fmt.Errorf("dump: %s", strings.TrimSpace(out))
	}
	return out, nil
}

// Offers lists the app's port forward offers, one line per guest port.
func (c Client) Offers() (string, error) {
	res, err := c.Call("offers", "")
	if err != nil {
		return "", err
	}
	out, err := url.QueryUnescape(res["offers"])
	if err != nil {
		return "", fmt.Errorf("offers: %w", err)
	}
	return out, nil
}

// Shell reads the shell's strip, one line of JSON.
func (c Client) Shell() (string, error) {
	res, err := c.Call("shell", "")
	if err != nil {
		return "", err
	}
	out, err := url.QueryUnescape(res["shell"])
	if err != nil {
		return "", fmt.Errorf("shell: %w", err)
	}
	return out, nil
}

// Stats reads the app's stats snapshot, one line of JSON.
func (c Client) Stats() (string, error) {
	out, err := c.Dev.Shell("content read --uri " + adb.ShellQuote("content://"+c.Authority+"/stats"))
	if err != nil {
		return "", err
	}
	out = strings.TrimSpace(out)
	if msg, ok := strings.CutPrefix(out, "error: "); ok {
		return "", fmt.Errorf("stats: %s", msg)
	}
	if !strings.HasPrefix(out, "{") {
		return "", fmt.Errorf("stats: %s", out)
	}
	return out, nil
}

// Poll is how often a wait reads the dump again.
var Poll = 500 * time.Millisecond

// ErrNotYet is a wait's error when its condition didn't hold within the timeout.
var ErrNotYet = errors.New("not within the timeout")

// Until polls Dump(tab, lines) until done holds for it, and returns the last
// dump either way: an error wrapping ErrNotYet after timeout, or ctx's error.
func (c Client) Until(ctx context.Context, tab, lines int, timeout time.Duration, done func(dump string) bool) (string, error) {
	return c.UntilEvery(ctx, tab, lines, timeout, c.pollInterval(), done)
}

// UntilEvery is Until, reading the dump every interval.
func (c Client) UntilEvery(ctx context.Context, tab, lines int, timeout, every time.Duration, done func(dump string) bool) (string, error) {
	deadline := time.Now().Add(timeout)
	for {
		out, err := c.Dump(tab, lines)
		if err != nil {
			return "", err
		}
		if done(out) {
			return out, nil
		}
		if time.Now().After(deadline) {
			return out, fmt.Errorf("%w (%s)", ErrNotYet, timeout)
		}
		select {
		case <-ctx.Done():
			return out, ctx.Err()
		case <-time.After(every):
		}
	}
}

// Wait polls tab's dump until a transcript line matches re, and returns the
// last dump either way.
func (c Client) Wait(ctx context.Context, tab, lines int, re *regexp.Regexp, timeout time.Duration) (string, error) {
	out, err := c.Until(ctx, tab, lines, timeout, func(dump string) bool { return TabLine(dump, tab, re) != nil })
	if errors.Is(err, ErrNotYet) {
		err = fmt.Errorf("tab %d: no line matched %q within %s", tab, re, timeout)
	}
	return out, err
}

// WaitDump polls the dump until one of its own lines matches re, and returns
// that line's submatches and the last dump.
func (c Client) WaitDump(ctx context.Context, re *regexp.Regexp, timeout time.Duration) ([]string, string, error) {
	var m []string
	// One transcript line per tab keeps the dump small; its own lines are all there.
	out, err := c.Until(ctx, -1, 1, timeout, func(dump string) bool {
		m = OwnLine(dump, re)
		return m != nil
	})
	if errors.Is(err, ErrNotYet) {
		err = fmt.Errorf("no dump line matched %q within %s", re, timeout)
	}
	return m, out, err
}

// Close closes terminal tab id, hanging up what runs in it.
func (c Client) Close(tab int) error {
	_, err := c.Call("close", strconv.Itoa(tab))
	return err
}

// Launch opens app as the launcher does (ControlActivity's DEBUG_LAUNCH) and,
// unless timeout is 0, waits for a window of it that wasn't there before and
// returns its dump line.
func (c Client) Launch(ctx context.Context, app string, timeout time.Duration) (string, error) {
	before, err := c.Dump(-1, 1)
	if err != nil {
		return "", err
	}
	had := Windows(before, app)
	pkg := strings.TrimSuffix(c.Authority, ".control")
	// The extra mirrors ControlActivity.EXTRA_APP.
	out, err := AmStart(c.Dev, pkg, ActionLaunch, "--es app "+adb.ShellQuote(app))
	if err != nil {
		return "", err
	}
	// am reports a missing activity or package on stdout, exiting 0.
	if strings.Contains(out, "Error") {
		return "", fmt.Errorf("launch %s: %s", app, strings.TrimSpace(out))
	}
	if timeout == 0 {
		return "", nil
	}
	var line string
	_, err = c.Until(ctx, -1, 1, timeout, func(dump string) bool {
		for _, l := range strings.Split(dump, "\n") {
			if m := GUIWindow.FindStringSubmatch(l); m != nil && m[2] == app && !had[m[1]] {
				line = l
				return true
			}
		}
		return false
	})
	if errors.Is(err, ErrNotYet) {
		err = fmt.Errorf("launch %s: no new window within %s (is the phone unlocked, with pocketnix in front?)", app, timeout)
	}
	return line, err
}
