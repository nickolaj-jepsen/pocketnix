package agent

import (
	"strings"
	"testing"
)

func TestSessionOfAStatLine(t *testing.T) {
	for _, c := range []struct {
		name, stat string
		sid        int
		ok         bool
	}{
		{"a job", "412 (sleep) S 400 412 400 34816 412 4194304 90 0 0 0 0 0 0 0 20 0 1 0 8000", 400, true},
		{"a name with a parenthesis", "412 (a) R 1 1 1) S 400 412 400 34816 412 4194304 90 0 0 0 0 0 0 0 20 0 1 0 8000", 400, true},
		{"one that has ended", "412 (sleep) Z 400 412 400 34816 412 4194304 90 0 0 0 0 0 0 0 20 0 1 0 8000", 0, false},
		{"one whose first thread has ended", "412 (server) Z 400 412 400 34816 412 4194304 90 0 0 0 0 0 0 0 20 0 12 0 8000", 400, true},
		{"a line cut short", "412 (sleep) S 400", 0, false},
		{"none", "", 0, false},
	} {
		if sid, ok := sessionOf([]byte(c.stat)); sid != c.sid || ok != c.ok {
			t.Errorf("%s: %d, %v; want %d, %v", c.name, sid, ok, c.sid, c.ok)
		}
	}
}

func TestCommandEndedByItsMarks(t *testing.T) {
	const prompt, start, end = "\x1b]133;A\a$ \x1b]133;B\a", "\x1b]133;C\a", "\x1b]133;D;0\a"
	for _, c := range []struct {
		name, out string
		cut       bool
		want      bool
	}{
		{"the first prompt", prompt, false, true},
		{"the prompt after a command", prompt + "ls" + start + "a b" + end + prompt, false, true},
		{"a command", prompt + "deploy" + start + "Continue? ", false, false},
		{"a command that marks a prompt of its own", prompt + "deploy" + start + prompt, false, false},
		{"a shell without marks", "$ ls", false, false},
		{"a command whose start is no longer kept", strings.Repeat("x", 100) + prompt, true, false},
		{"a shell that marks no starts", prompt + "deploy" + end + prompt + "deploy", false, false},
		{"a command's end alone", end + prompt, true, false},
	} {
		if got := commandEnded([]byte(c.out), !c.cut); got != c.want {
			t.Errorf("%s: %v, want %v", c.name, got, c.want)
		}
	}
}
