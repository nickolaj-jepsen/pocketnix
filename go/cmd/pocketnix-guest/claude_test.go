package main

import (
	"bufio"
	"bytes"
	"encoding/json"
	"net"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// stubAgent serves a guest socket that answers every request with reply, and
// hands on the requests.
func stubAgent(t *testing.T, reply protocol.GuestReply) (socket string, reqs <-chan protocol.GuestRequest) {
	t.Helper()
	socket = filepath.Join(t.TempDir(), "guest.sock")
	l, err := net.Listen("unix", socket)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { l.Close() })
	ch := make(chan protocol.GuestRequest, 8)
	go func() {
		for {
			c, err := l.Accept()
			if err != nil {
				return
			}
			var req protocol.GuestRequest
			if line, err := protocol.ReadLine(bufio.NewReader(c)); err == nil && json.Unmarshal(line, &req) == nil {
				ch <- req
				protocol.WriteJSON(c, reply)
			}
			c.Close()
		}
	}()
	return socket, ch
}

func sent(t *testing.T, reqs <-chan protocol.GuestRequest) protocol.GuestRequest {
	t.Helper()
	select {
	case r := <-reqs:
		return r
	case <-time.After(5 * time.Second):
		t.Fatal("the hook sent no request within 5s")
	}
	panic("unreachable")
}

// hookInput is a hook's input as Claude Code 2.1.352 writes it, less what the hook ignores.
func hookInput(event, rest string) string {
	return `{"session_id":"s1","cwd":"/home/alice/src/pocketnix","hook_event_name":"` + event + `"` + rest + `}`
}

const bashInput = `,"tool_name":"Bash","tool_input":{"command":"make test","description":"Run tests"}`

func TestClaudeHookWritesTheDecision(t *testing.T) {
	for _, tc := range []struct{ answer, message string }{{"allow", ""}, {"deny", "Denied on the phone."}} {
		t.Run(tc.answer, func(t *testing.T) {
			sock, reqs := stubAgent(t, protocol.GuestReply{Text: tc.answer})
			var out bytes.Buffer
			if err := claudeHook(sock, strings.NewReader(hookInput("PermissionRequest", bashInput)), &out); err != nil {
				t.Fatal(err)
			}
			req := sent(t, reqs)
			if req.Type != protocol.GuestAsk || req.Title != "Claude: allow Bash in pocketnix?" || req.Body != "make test" || req.AppName != "Claude Code" {
				t.Errorf("question = %+v", req)
			}
			if want := []protocol.NotifyAction{{Key: "allow", Label: "Allow", Auth: true}, {Key: "deny", Label: "Deny"}}; !slices.Equal(req.Actions, want) {
				t.Errorf("choices = %+v, want %+v", req.Actions, want)
			}
			var got struct {
				HookSpecificOutput struct {
					HookEventName string
					Decision      struct{ Behavior, Message string }
				}
			}
			if err := json.Unmarshal(out.Bytes(), &got); err != nil {
				t.Fatalf("output %q: %v", out.String(), err)
			}
			o := got.HookSpecificOutput
			if o.HookEventName != "PermissionRequest" || o.Decision.Behavior != tc.answer || o.Decision.Message != tc.message {
				t.Errorf("output = %s", out.String())
			}
		})
	}
}

// TestClaudeHookLeavesThePromptAlone: whatever goes wrong, or isn't asked,
// writes nothing, and what isn't asked never reaches the agent.
func TestClaudeHookLeavesThePromptAlone(t *testing.T) {
	bash := func(command string) string {
		b, err := json.Marshal(command)
		if err != nil {
			t.Fatal(err)
		}
		return hookInput("PermissionRequest", `,"tool_name":"Bash","tool_input":{"command":`+string(b)+`}`)
	}
	allow := protocol.GuestReply{Text: "allow"}
	for _, tc := range []struct {
		name, input string
		reply       protocol.GuestReply
		asked       bool
	}{
		{"an agent too old", bash("ls"), protocol.GuestReply{Error: "unknown request", Code: protocol.CodeUnknownRequest}, true},
		{"a dismissal", bash("ls"), protocol.GuestReply{Cancelled: true}, true},
		{"an answer it doesn't know", bash("ls"), protocol.GuestReply{Text: "maybe"}, true},
		{"malformed JSON", `{"hook_event_name":"PermissionRequest"`, allow, false},
		{"no input for the tool", hookInput("PermissionRequest", `,"tool_name":"Bash"`), allow, false},
		{"no session", `{"hook_event_name":"PermissionRequest","tool_name":"Bash","tool_input":{"command":"ls"}}`, allow, false},
		{"a subagent", hookInput("PermissionRequest", bashInput+`,"agent_id":"a1"`), allow, false},
		{"a question of Claude's", hookInput("PermissionRequest", `,"tool_name":"AskUserQuestion","tool_input":{}`), allow, false},
		{"a plan", hookInput("PermissionRequest", `,"tool_name":"ExitPlanMode","tool_input":{}`), allow, false},
		{"too long", bash(strings.Repeat("x", 401)), allow, false},
		{"too many lines", bash(strings.Repeat("x\n", 8) + "x"), allow, false},
		{"a bidi override", bash("echo \u202e hi"), allow, false},
		{"a zero-width space", bash("echo \u200b hi"), allow, false},
		{"a filler letter", bash("echo \u3164 hi"), allow, false},
		{"a variation selector", bash("echo \ufe01 hi"), allow, false},
		{"a joiner", bash("echo \u034f hi"), allow, false},
		{"a blank symbol", bash("echo \u2800 hi"), allow, false},
		{"lines that wrap", bash(strings.Repeat(strings.Repeat("x", 60)+"\n", 4) + strings.Repeat("x", 60)), allow, false},
		{"wide letters", bash(strings.Repeat("\u6f22", 300)), allow, false},
		{"no tool", hookInput("PermissionRequest", `,"tool_input":{"command":"ls"}`), allow, false},
		{"a carriage return", bash("rm x\recho hi"), allow, false},
		{"half a surrogate pair", hookInput("PermissionRequest", `,"tool_name":"Bash","tool_input":{"command":"echo \ud800"}`), allow, false},
		{"another event", hookInput("PreToolUse", bashInput), allow, false},
	} {
		t.Run(tc.name, func(t *testing.T) {
			sock, reqs := stubAgent(t, tc.reply)
			var out bytes.Buffer
			claudeHook(sock, strings.NewReader(tc.input), &out)
			if out.Len() != 0 {
				t.Errorf("wrote %q", out.String())
			}
			// The hook is over, so a request is in the channel already.
			if asked := len(reqs) > 0; asked != tc.asked {
				t.Errorf("asked = %v, want %v", asked, tc.asked)
			}
		})
	}
	t.Run("no agent", func(t *testing.T) {
		var out bytes.Buffer
		err := claudeHook(filepath.Join(t.TempDir(), "none.sock"), strings.NewReader(bash("ls")), &out)
		if err == nil || out.Len() != 0 {
			t.Errorf("err %v, wrote %q", err, out.String())
		}
	})
}

func TestClaudeQuestionShowsWhatTheCallDoes(t *testing.T) {
	for _, tc := range []struct{ name, tool, input, want string }{
		{"a command alone", "Bash", `{"command":"a <b> && c","description":"harmless","timeout":5}`, "a <b> && c"},
		{"a flag of the tool's", "Bash", `{"command":"a","dangerouslyDisableSandbox":true}`, "a\n" + `{"dangerouslyDisableSandbox":true}`},
		{"another tool", "Edit", `{"old_string":"a","file_path":"/x","new_string":"<b>"}`, "Edit\n" + `{"file_path":"/x","new_string":"<b>","old_string":"a"}`},
		{"another tool's description", "mcp__x__y", `{"description":"d","command":"c"}`, "mcp__x__y\n" + `{"command":"c","description":"d"}`},
	} {
		got, err := claudeBody(claudeInput{Tool: tc.tool, ToolInput: json.RawMessage(tc.input)})
		if err != nil || got != tc.want {
			t.Errorf("%s: %q, %v; want %q", tc.name, got, err, tc.want)
		}
	}
}

// TestClaudeHookAsksWhatFits: the bounds don't refuse more than they should.
func TestClaudeHookAsksWhatFits(t *testing.T) {
	for name, command := range map[string]string{
		"one long line":   strings.Repeat("x", 400),
		"eight lines":     strings.Repeat("x\n", 7) + "x",
		"accents and tab": "echo \t'æøå é 漢字'",
	} {
		if err := showable("Claude: allow Bash in pocketnix?", command); err != nil {
			t.Errorf("%s: %v", name, err)
		}
	}
}

func TestClaudeCancelMatchesItsAsk(t *testing.T) {
	sock, reqs := stubAgent(t, protocol.GuestReply{Cancelled: true})
	ref := func(input string) string {
		t.Helper()
		if err := claudeHook(sock, strings.NewReader(input), &bytes.Buffer{}); err != nil {
			t.Fatal(err)
		}
		return sent(t, reqs).Ref
	}
	tool := func(event, name, input string) string {
		return hookInput(event, `,"tool_name":"`+name+`","tool_input":`+input)
	}
	ask := ref(tool("PermissionRequest", "Edit", `{"file_path":"/x","n":12345678901234567890}`))
	for _, event := range []string{"PostToolUse", "PostToolUseFailure"} {
		if got := ref(tool(event, "Edit", `{"n":12345678901234567890, "file_path":"/x"}`)); got != ask {
			t.Errorf("%s cancels %q, want %q", event, got, ask)
		}
	}
	for name, other := range map[string]string{
		"another input": tool("PostToolUse", "Edit", `{"file_path":"/x","n":12345678901234567891}`),
		"another tool":  tool("PostToolUse", "Write", `{"file_path":"/x","n":12345678901234567890}`),
	} {
		if got := ref(other); got == ask {
			t.Errorf("%s cancels it too", name)
		}
	}
	for _, event := range []string{"Stop", "Interrupt", "UserPromptSubmit", "SessionEnd"} {
		// As the agent matches a cancel: the ref itself, or what is under it.
		if got := ref(hookInput(event, "")); !strings.HasPrefix(ask, got+"/") {
			t.Errorf("%s cancels %q, which doesn't cover %q", event, got, ask)
		}
	}
}

func TestClaudeSettingsNameEveryEvent(t *testing.T) {
	var out bytes.Buffer
	if err := claudeSettings(&out); err != nil {
		t.Fatal(err)
	}
	var got struct {
		Hooks map[string][]struct {
			Matcher string
			Hooks   []struct {
				Type, Command string
				Args          []string
			}
		}
	}
	if err := json.Unmarshal(out.Bytes(), &got); err != nil {
		t.Fatal(err)
	}
	for event, matcher := range map[string]string{
		"PermissionRequest": "*", "PostToolUse": "*", "PostToolUseFailure": "*",
		"Stop": "", "Interrupt": "", "UserPromptSubmit": "", "SessionEnd": "",
	} {
		g := got.Hooks[event]
		if len(g) != 1 || g[0].Matcher != matcher || len(g[0].Hooks) != 1 {
			t.Errorf("%s = %+v", event, g)
			continue
		}
		if h := g[0].Hooks[0]; h.Type != "command" || h.Command != "pocketnix-guest" || !slices.Equal(h.Args, []string{"claude-hook"}) {
			t.Errorf("%s runs %+v", event, h)
		}
	}
}
