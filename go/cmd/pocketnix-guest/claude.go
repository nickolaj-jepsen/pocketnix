package main

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"path/filepath"
	"strings"
	"unicode"
	"unicode/utf8"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/client"
	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// Claude Code's permission prompts, asked on the phone as well: a hook of
// https://code.claude.com/docs/en/hooks. Empty output leaves the prompt alone.

const (
	// maxHookText and maxHookLines bound what is asked, in runes and lines: a
	// notification must show all of what its Allow covers. The lines are as a
	// phone wraps them, about hookColumns wide.
	maxHookText  = 400
	maxHookLines = 8
	hookColumns  = 50
)

// The PermissionRequest hook's answers, and the choices' keys.
const (
	claudeAllow = "allow"
	claudeDeny  = "deny"
)

// claudeEvents are the hook events claudeHook handles, with the matcher of
// those about a tool: under a narrower one, an allow may not take effect.
var claudeEvents = []struct{ name, matcher string }{
	{"PermissionRequest", "*"},
	{"PostToolUse", "*"},
	{"PostToolUseFailure", "*"},
	{"Stop", ""},
	{"Interrupt", ""},
	{"UserPromptSubmit", ""},
	{"SessionEnd", ""},
}

// claudeInput is what Claude Code gives a hook.
type claudeInput struct {
	Event     string          `json:"hook_event_name"`
	Session   string          `json:"session_id"`
	Cwd       string          `json:"cwd"`
	Agent     string          `json:"agent_id"`
	Tool      string          `json:"tool_name"`
	ToolInput json.RawMessage `json:"tool_input"`
}

// claudeHook runs one hook call: JSON on in, and on out the decision the phone
// made, or nothing. socket is the agent's. It writes only as its last step, so
// a failure never leaves half a decision.
func claudeHook(socket string, in io.Reader, out io.Writer) (err error) {
	defer func() {
		if p := recover(); p != nil {
			err = fmt.Errorf("panic: %v", p)
		}
	}()
	var h claudeInput
	if err := json.NewDecoder(in).Decode(&h); err != nil {
		return fmt.Errorf("the hook's input: %w", err)
	}
	// Claude holds a background subagent's prompt back until its hook returns,
	// and the input doesn't tell one from a foreground subagent.
	if h.Session == "" || h.Agent != "" {
		return nil
	}
	session := "claude/" + h.Session
	switch h.Event {
	case "PermissionRequest":
		return claudeAsk(socket, session, h, out)
	case "PostToolUse", "PostToolUseFailure":
		call, err := claudeRef(session, h)
		if err != nil {
			return err
		}
		return claudeCancel(socket, call)
	case "Stop", "Interrupt", "UserPromptSubmit", "SessionEnd":
		return claudeCancel(socket, session)
	}
	return nil
}

func claudeAsk(socket, session string, h claudeInput, out io.Writer) error {
	// A bare allow doesn't answer these.
	if h.Tool == "AskUserQuestion" || h.Tool == "ExitPlanMode" {
		return nil
	}
	if h.Tool == "" {
		return errors.New("not asked: the input names no tool")
	}
	ref, err := claudeRef(session, h)
	if err != nil {
		return err
	}
	title := fmt.Sprintf("Claude: allow %s in %s?", h.Tool, filepath.Base(h.Cwd))
	body, err := claudeBody(h)
	if err != nil {
		return err
	}
	if err := showable(title, body); err != nil {
		return err
	}
	reply, err := client.GuestCall(socket, protocol.GuestRequest{
		Type: protocol.GuestAsk, Title: title, Body: body, AppName: "Claude Code", Ref: ref,
		Actions: []protocol.NotifyAction{{Key: claudeAllow, Label: "Allow", Auth: true}, {Key: claudeDeny, Label: "Deny"}},
	})
	if err != nil || reply.Cancelled {
		return err
	}
	decision := map[string]any{"behavior": reply.Text}
	switch reply.Text {
	case claudeAllow:
	case claudeDeny:
		decision["message"] = "Denied on the phone."
	default:
		return fmt.Errorf("unknown answer %q", reply.Text)
	}
	b, err := json.Marshal(map[string]any{"hookSpecificOutput": map[string]any{"hookEventName": h.Event, "decision": decision}})
	if err != nil {
		return err
	}
	_, err = out.Write(append(b, '\n'))
	return err
}

func claudeCancel(socket, ref string) error {
	_, err := client.GuestCall(socket, protocol.GuestRequest{Type: protocol.GuestAskCancel, Ref: ref})
	return err
}

// claudeRef names h's tool call. A permission request has no tool_use_id, so
// the tool's input is all that ties it to the call's later events.
func claudeRef(session string, h claudeInput) (string, error) {
	var v any
	if err := decodeNumbers(h.ToolInput, &v); err != nil {
		return "", err
	}
	input, err := plainJSON(v)
	if err != nil {
		return "", err
	}
	sum := sha256.Sum256([]byte(h.Tool + "\x00" + input))
	return session + "/" + hex.EncodeToString(sum[:]), nil
}

// claudeBody is everything h's call would do, as the user should read it. It
// names any tool but Bash: Android cuts a title, and an MCP tool's name is long.
func claudeBody(h claudeInput) (string, error) {
	var input map[string]any
	if err := decodeNumbers(h.ToolInput, &input); err != nil {
		return "", err
	}
	command, ok := input["command"].(string)
	if h.Tool != "Bash" || !ok {
		rest, err := plainJSON(input)
		return h.Tool + "\n" + rest, err
	}
	delete(input, "command")
	// The model's own words for the command, which needn't be true.
	delete(input, "description")
	delete(input, "timeout")
	if len(input) == 0 {
		return command, nil
	}
	rest, err := plainJSON(input)
	return command + "\n" + rest, err
}

func decodeNumbers(raw json.RawMessage, v any) error {
	d := json.NewDecoder(bytes.NewReader(raw))
	d.UseNumber()
	if err := d.Decode(v); err != nil {
		return fmt.Errorf("tool_input: %w", err)
	}
	return nil
}

// plainJSON is v on one line, its keys sorted and <, > and & as they are.
func plainJSON(v any) (string, error) {
	var b strings.Builder
	e := json.NewEncoder(&b)
	e.SetEscapeHTML(false)
	err := e.Encode(v)
	return strings.TrimSuffix(b.String(), "\n"), err
}

// showable refuses what a notification would cut, or what could show as
// something else than it is: bidi overrides and invisible characters, some of
// which Android drops from the text.
func showable(title, body string) error {
	for _, text := range []string{title, body} {
		if utf8.RuneCountInString(text) > maxHookText || shownLines(text) > maxHookLines {
			return errors.New("not asked: too long to show in full")
		}
		for _, r := range text {
			if !visible(r) && r != '\n' && r != '\t' {
				return fmt.Errorf("not asked: it has the unprintable %+q", r)
			}
		}
	}
	return nil
}

// visible reports whether r shows as itself. unicode.IsPrint alone takes
// fillers and variation selectors, which have no glyph, for letters and marks.
func visible(r rune) bool {
	const brailleBlank = '\u2800'
	// What isn't text at all decodes to utf8.RuneError.
	return unicode.IsPrint(r) && r != utf8.RuneError && r != brailleBlank &&
		!unicode.In(r, unicode.Other_Default_Ignorable_Code_Point, unicode.Variation_Selector)
}

// shownLines is how many lines text takes once wrapped.
func shownLines(text string) int {
	n := 0
	for line := range strings.SplitSeq(text, "\n") {
		columns := 0
		for _, r := range line {
			columns++
			// CJK and emoji are twice as wide. The wide scripts start at Hangul Jamo.
			if r >= '\u1100' {
				columns++
			}
		}
		n += max(1, (columns+hookColumns-1)/hookColumns)
	}
	return n
}

// claudeSettings writes the hooks object for Claude Code's settings file.
func claudeSettings(out io.Writer) error {
	type hook struct {
		Type    string   `json:"type"`
		Command string   `json:"command"`
		Args    []string `json:"args"`
	}
	type group struct {
		Matcher string `json:"matcher,omitempty"`
		Hooks   []hook `json:"hooks"`
	}
	// With args no shell runs, so when Claude ends the hook it ends this
	// process, and with it the question.
	run := []hook{{Type: "command", Command: "pocketnix-guest", Args: []string{"claude-hook"}}}
	hooks := map[string][]group{}
	for _, e := range claudeEvents {
		hooks[e.name] = []group{{Matcher: e.matcher, Hooks: run}}
	}
	b, err := json.MarshalIndent(map[string]any{"hooks": hooks}, "", "  ")
	if err != nil {
		return err
	}
	_, err = out.Write(append(b, '\n'))
	return err
}
