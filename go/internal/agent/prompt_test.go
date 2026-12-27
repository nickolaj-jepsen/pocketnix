package agent_test

import (
	"bufio"
	"fmt"
	"os"
	"os/exec"
	"slices"
	"strings"
	"syscall"
	"testing"

	"golang.org/x/sys/unix"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/client"
	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// The tests' shell is this binary, which the agent starts as a login shell:
// the one of a build sandbox has no line editor.
func init() {
	if len(os.Args) == 2 && os.Args[1] == "-l" {
		promptShell()
		os.Exit(0)
	}
}

// promptShell reads lines as a shell with a line editor and the marks of
// nix/shell-integration does, and does what each says.
func promptShell() {
	lines := func(on bool) {
		mode, err := unix.IoctlGetTermios(0, unix.TCGETS)
		if err != nil {
			panic(err)
		}
		mode.Lflag &^= unix.ICANON
		if on {
			mode.Lflag |= unix.ICANON
		}
		if err := unix.IoctlSetTermios(0, unix.TCSETS, mode); err != nil {
			panic(err)
		}
	}
	sleep, err := exec.LookPath("sleep")
	if err != nil {
		panic(err)
	}
	in := bufio.NewReader(os.Stdin)
	var job *exec.Cmd
	for {
		lines(false)
		fmt.Print("\x1b]133;A\aprompt> ")
		line, err := in.ReadString('\n')
		if err != nil {
			return
		}
		lines(true)
		fmt.Print("\x1b]133;C\a")
		switch strings.TrimSpace(line) {
		case "job":
			job = exec.Command(sleep, "3600")
			if err := job.Start(); err != nil {
				panic(err)
			}
		case "kill":
			job.Process.Kill()
			job.Wait()
		case "read":
			fmt.Print("reading ")
			in.ReadString('\n')
		case "key":
			// As `read -n1` in a function does.
			lines(false)
			fmt.Print("asking ")
			in.ReadString('\n')
		case "exec":
			lines(false)
			// The marks alone would have it at its prompt.
			fmt.Print("\x1b]133;D;0\aleaving ")
			syscall.Exec(sleep, []string{"sleep", "3600"}, os.Environ())
		}
		fmt.Print("\x1b]133;D;0\a")
	}
}

func TestSessionsSayWhichShellWaitsAtItsPrompt(t *testing.T) {
	self, err := os.Executable()
	must(t, err)
	cfg := ptyConfig("")
	cfg["shell"] = self
	h := start(t, cfg, unixAddr)
	ctl, err := h.client.Control()
	must(t, err)
	defer ctl.Close()
	p, err := h.client.OpenPTY(client.PTYOptions{Reattach: true, Rows: 24, Cols: 80})
	must(t, err)
	defer p.Close()
	idle := func() bool {
		list, err := ctl.Sessions()
		must(t, err)
		for _, s := range list {
			if s.Tab == p.Tab {
				return s.Idle
			}
		}
		t.Fatalf("session %q isn't listed", p.Tab)
		return false
	}
	say := func(line, until string) {
		p.Write([]byte(line + "\r"))
		readUntil(t, p, until)
	}
	readUntil(t, p, "prompt> ")
	eventually(t, "idle shell at its first prompt", idle)
	say("job", "prompt> ")
	if idle() {
		t.Error("a shell with a job in the background counts as idle")
	}
	say("kill", "prompt> ")
	eventually(t, "idle shell without its job", idle)
	say("read", "reading ")
	if idle() {
		t.Error("a shell that reads a line for a script counts as idle")
	}
	say("", "prompt> ")
	eventually(t, "idle shell at the next prompt", idle)
	say("key", "asking ")
	if idle() {
		t.Error("a shell whose function waits for a key counts as idle")
	}
	say("", "prompt> ")
	eventually(t, "idle shell after the function", idle)
	say("exec", "leaving ")
	eventually(t, "end of the idle shell once another program is in its place", func() bool { return !idle() })
}

// A profile's script is somebody's work, though the shell itself runs it, reads
// keys and is alone.
func TestSessionsNeverCallAProgramIdle(t *testing.T) {
	h := start(t, ptyConfig(`stty -icanon; printf '\033]133;A\007'; echo started; read line; :`), unixAddr)
	tab, _ := detached(t, h)
	ctl, err := h.client.Control()
	must(t, err)
	defer ctl.Close()
	list, err := ctl.Sessions()
	must(t, err)
	i := slices.IndexFunc(list, func(s protocol.SessionInfo) bool { return s.Tab == tab })
	if i < 0 {
		t.Fatalf("session %q isn't listed", tab)
	}
	if list[i].Idle {
		t.Error("a profile's program counts as idle")
	}
}
