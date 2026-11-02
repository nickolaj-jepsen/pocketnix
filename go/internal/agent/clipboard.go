package agent

import (
	"bufio"
	"bytes"
	"context"
	"fmt"
	"io"
	"mime"
	"net"
	"os"
	"strings"
	"sync"
	"time"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

const (
	// copyWait bounds the app's fetch of a typed copy, and pasteWait its send.
	copyWait  = 30 * time.Second
	pasteWait = 2 * time.Minute
)

// clipboard is the clipboard feature: what the clipboard holds and the
// guest's subscribers.
type clipboard struct {
	core agentCore
	// transfers is the files feature's table: the app fetches a typed copy
	// and answers a typed paste over that feature's streams.
	transfers *transfers

	mu sync.Mutex
	// text is the latest of Android's clipboard and a guest copy.
	text string
	// clipTypes are the clipboard's MIME types; clipData is a guest's typed
	// copy (of clipMIME), which a guest paste answers without the app.
	clipTypes []string
	clipMIME  string
	clipData  []byte
	// clipSensitive marks a copy as a secret; clipAndroid marks Android's
	// clipboard, as against a guest's copy.
	clipSensitive, clipAndroid bool

	// watchers are the guest connections following the clipboard.
	watchers clipWatchers
}

// clipWatchers are the guest's clipboard subscribers. Each holds only the
// latest change: a burst must never leave one on a stale value.
type clipWatchers struct {
	mu   sync.Mutex
	subs map[chan protocol.ClipboardEvent]struct{}
}

func (w *clipWatchers) unsubscribe(ch chan protocol.ClipboardEvent) {
	w.mu.Lock()
	delete(w.subs, ch)
	w.mu.Unlock()
}

// replace leaves ev as ch's only unread event; callers hold w.mu, so no
// other sender races it.
func replace(ch chan protocol.ClipboardEvent, ev protocol.ClipboardEvent) {
	select {
	case <-ch:
	default:
	}
	ch <- ev
}

// setFromApp takes Android's clipboard.
func (x *clipboard) setFromApp(req protocol.Request) error {
	if len(req.Text) > protocol.MaxClipboardText {
		return protocol.Errorf(protocol.CodeInvalid, "clipboard text over %d KiB", protocol.MaxClipboardText>>10)
	}
	x.setClipboard(req.Text)
	x.setClipboardTypes(req.Types, req.Text, req.Sensitive, true)
	x.publishClipboard()
	return nil
}

// guestCopy serves a guest copy: text goes to the clipboard and the app, any
// other type is a transfer.
func (x *clipboard) guestCopy(c net.Conn, r *bufio.Reader, req protocol.GuestRequest, fds []*os.File) protocol.GuestReply {
	if typedClipboard(req) {
		return runTransfer(c, r, req, fds, copyWait, x.typedCopy)
	}
	if len(req.Text) > protocol.MaxClipboardText {
		return failed(protocol.Errorf(protocol.CodeInvalid, "clipboard text over %d KiB", protocol.MaxClipboardText>>10))
	}
	x.setClipboard(req.Text)
	x.setClipboardTypes(nil, req.Text, req.Sensitive, false)
	x.publishClipboard()
	return replied(protocol.GuestReply{}, x.core.event(protocol.Event{Type: protocol.TypeGuestClipboard, Text: req.Text, Sensitive: req.Sensitive}))
}

// guestPaste serves a guest paste: the clipboard's text, or for any other
// type a transfer.
func (x *clipboard) guestPaste(c net.Conn, r *bufio.Reader, req protocol.GuestRequest, fds []*os.File) protocol.GuestReply {
	if typedClipboard(req) {
		return runTransfer(c, r, req, fds, pasteWait, x.typedPaste)
	}
	return protocol.GuestReply{Text: x.clipboardText()}
}

func (x *clipboard) setClipboard(text string) {
	x.mu.Lock()
	x.text = text
	x.mu.Unlock()
}

func (x *clipboard) clipboardText() string {
	x.mu.Lock()
	defer x.mu.Unlock()
	return x.text
}

// setClipboardTypes records the clipboard's types after a text copy (types
// nil) or Android's clipboard (android) arrived, forgetting a guest's typed copy.
func (x *clipboard) setClipboardTypes(types []string, text string, sensitive, android bool) {
	if types == nil && text != "" {
		types = []string{"text/plain"}
	}
	x.mu.Lock()
	x.clipTypes, x.clipMIME, x.clipData = types, "", nil
	x.clipSensitive, x.clipAndroid = sensitive, android
	x.mu.Unlock()
}

// clipboardEvent is the clipboard as it is; ok is false while it holds nothing.
func (x *clipboard) clipboardEvent() (ev protocol.ClipboardEvent, ok bool) {
	x.mu.Lock()
	defer x.mu.Unlock()
	ev = protocol.ClipboardEvent{
		Type: protocol.TypeClipboard, Text: x.text, Types: append([]string(nil), x.clipTypes...),
		Sensitive: x.clipSensitive, Android: x.clipAndroid,
	}
	return ev, len(ev.Types) > 0
}

// publishClipboard hands the clipboard to every subscriber. It reads the
// clipboard under the subscribers' lock, so whichever publish runs last
// leaves them on the latest value, however concurrent changes interleave.
func (x *clipboard) publishClipboard() {
	w := &x.watchers
	w.mu.Lock()
	defer w.mu.Unlock()
	ev, ok := x.clipboardEvent()
	if !ok {
		return
	}
	for ch := range w.subs {
		replace(ch, ev)
	}
}

// subscribeClipboard serves a GuestSubscribeClipboard on c, starting with
// the clipboard as it is.
func (x *clipboard) subscribeClipboard(c net.Conn, r *bufio.Reader, _ protocol.GuestRequest) {
	ch := make(chan protocol.ClipboardEvent, 1)
	w := &x.watchers
	w.mu.Lock()
	if w.subs == nil {
		w.subs = map[chan protocol.ClipboardEvent]struct{}{}
	}
	w.subs[ch] = struct{}{}
	if ev, ok := x.clipboardEvent(); ok {
		ch <- ev
	}
	w.mu.Unlock()
	defer w.unsubscribe(ch)
	serveSubscription(c, r, ch)
}

// typedClipboard reports whether a copy or paste req is a transfer: its MIME
// type is other than plain text.
func typedClipboard(req protocol.GuestRequest) bool {
	return req.MIME != "" && !isPlainText(req.MIME)
}

func isPlainText(t string) bool {
	m, params, err := mime.ParseMediaType(t)
	return err == nil && m == "text/plain" && (params["charset"] == "" || strings.EqualFold(params["charset"], "utf-8"))
}

// clipboardTypes answers a clipboard-types request with the clipboard's MIME types.
func (x *clipboard) clipboardTypes(context.Context, protocol.GuestRequest, *os.File) (protocol.GuestReply, error) {
	var reply protocol.GuestReply
	x.mu.Lock()
	reply.Types = append([]string{}, x.clipTypes...)
	x.mu.Unlock()
	return reply, nil
}

// typedCopy takes a guest copy of another type than text from fd and offers
// it to the app.
func (x *clipboard) typedCopy(ctx context.Context, req protocol.GuestRequest, fd *os.File) (protocol.GuestReply, error) {
	var reply protocol.GuestReply
	if fd == nil {
		return reply, protocol.Errorf(protocol.CodeInvalid, "a typed copy reads an attached descriptor")
	}
	data, err := readAll(ctx, fd, protocol.MaxClipboardData+1)
	if err != nil {
		return reply, err
	}
	if len(data) > protocol.MaxClipboardData {
		return reply, protocol.Errorf(protocol.CodeInvalid, "clipboard data over %d MiB", protocol.MaxClipboardData>>20)
	}
	x.setClipboard("")
	x.mu.Lock()
	x.clipTypes, x.clipMIME, x.clipData = []string{req.MIME}, req.MIME, data
	x.clipSensitive, x.clipAndroid = req.Sensitive, false
	x.mu.Unlock()
	x.publishClipboard()
	ref, t := x.transfers.add(req.Type)
	defer x.transfers.drop(ref)
	t.mime = req.MIME
	t.src <- io.NewSectionReader(bytes.NewReader(data), 0, int64(len(data)))
	if err := x.core.event(protocol.Event{Type: protocol.TypeGuestClipboardData, Ref: ref, MIME: req.MIME, Size: int64(len(data)), Sensitive: req.Sensitive}); err != nil {
		return reply, err
	}
	return reply, t.wait(ctx)
}

// typedPaste writes the clipboard's data of the requested type to fd.
func (x *clipboard) typedPaste(ctx context.Context, req protocol.GuestRequest, fd *os.File) (protocol.GuestReply, error) {
	var reply protocol.GuestReply
	if fd == nil {
		return reply, protocol.Errorf(protocol.CodeInvalid, "a typed paste writes to an attached descriptor")
	}
	x.mu.Lock()
	data, own, types := x.clipData, x.clipMIME != "" && mimeMatches(req.MIME, x.clipMIME), x.clipTypes
	x.mu.Unlock()
	if own {
		_, err := fd.Write(data)
		return reply, err
	}
	if !matchesAny(req.MIME, types) {
		if len(types) == 0 {
			return reply, protocol.Errorf(protocol.CodeUnavailable, "the clipboard is empty, or Android hasn't handed it over (it does when the app gains focus)")
		}
		return reply, fmt.Errorf("the clipboard has %s, not %s", strings.Join(types, ", "), req.MIME)
	}
	ref, t := x.transfers.add(req.Type)
	defer x.transfers.drop(ref)
	t.sink = fd
	if err := x.core.event(protocol.Event{Type: protocol.TypeClipboardRequest, Ref: ref, MIME: req.MIME}); err != nil {
		return reply, err
	}
	return reply, t.wait(ctx)
}

// readAll reads up to limit bytes of r until ctx ends. A pipe whose writer
// never closes leaves its read behind rather than the guest's request.
func readAll(ctx context.Context, r io.Reader, limit int64) ([]byte, error) {
	type result struct {
		b   []byte
		err error
	}
	ch := make(chan result, 1)
	go func() {
		b, err := io.ReadAll(io.LimitReader(r, limit))
		ch <- result{b, err}
	}()
	select {
	case res := <-ch:
		return res.b, res.err
	case <-ctx.Done():
		return nil, fmt.Errorf("the data didn't end in time: %w", ctx.Err())
	}
}

// mimeMatches reports whether a requested type (maybe type/*) covers t.
func mimeMatches(want, t string) bool {
	w, _, err1 := mime.ParseMediaType(want)
	m, _, err2 := mime.ParseMediaType(t)
	if err1 != nil || err2 != nil {
		return false
	}
	if w == m || w == "*/*" {
		return true
	}
	major, sub, _ := strings.Cut(w, "/")
	return sub == "*" && strings.HasPrefix(m, major+"/")
}

func matchesAny(want string, types []string) bool {
	for _, t := range types {
		if mimeMatches(want, t) {
			return true
		}
	}
	return false
}
