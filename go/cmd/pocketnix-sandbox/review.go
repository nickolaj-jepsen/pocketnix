package main

import (
	"bufio"
	"fmt"
	"io"
	"os"
	"os/exec"
	"os/signal"
	"slices"
	"strings"

	"golang.org/x/sys/unix"
)

// listed is how many names a summary shows.
const listed = 20

// finish collects an ended session and reviews it. refused is the hosts its proxy refused.
func (e environment) finish(s *session, m mounts, refused string, ask bool) {
	say := func(err error) {
		fmt.Fprintf(os.Stderr, "pocketnix-sandbox: %v\nkept as %s\n", err, s.id())
	}
	c, err := collect(s, e.cfg.Git, insideGit(e.cfg, m))
	if err != nil {
		say(err)
		return
	}
	if c.empty() {
		if refused != "" {
			fmt.Fprintln(os.Stderr, "pocketnix-sandbox: refused hosts:", refused)
		}
		if err := s.remove(); err != nil {
			say(err)
		}
		return
	}
	if err := e.summary(os.Stderr, s, c, refused); err != nil {
		say(err)
		return
	}
	in := io.Reader(strings.NewReader(""))
	if ask {
		in = os.Stdin
	}
	e.review(s, c, bufio.NewReader(in), ask)
}

// summary prints what changed as a list.
func (e environment) summary(w io.Writer, s *session, c changes, refused string) error {
	b, err := openScratch(e.cfg.Git, s).git.run(nil, "diff-tree", "-r", "--no-renames", "--name-status", c.Base, c.New)
	if err != nil {
		return err
	}
	lines := strings.Split(strings.TrimSuffix(string(b), "\n"), "\n")
	if len(b) == 0 {
		lines = nil
	}
	fmt.Fprintf(w, "pocketnix-sandbox: %s changed in %s\n", count(len(lines), "file"), printable(e.short(s.Project)))
	for _, l := range lines[:min(len(lines), listed)] {
		fmt.Fprintln(w, strings.Replace(l, "\t", "  ", 1))
	}
	if more := len(lines) - listed; more > 0 {
		fmt.Fprintf(w, "and %d more\n", more)
	}
	var left []string
	if c.Ignored > 0 {
		left = append(left, count(c.Ignored, "ignored file"))
	}
	if n := len(c.LeftOut); n > 0 {
		var names []string
		for _, p := range c.LeftOut[:min(n, listed)] {
			names = append(names, printable(string(p)))
		}
		if n > listed {
			names = append(names, fmt.Sprintf("and %d more", n-listed))
		}
		left = append(left, fmt.Sprintf("%d that git can't carry (%s)", n, strings.Join(names, ", ")))
	}
	if len(left) > 0 {
		fmt.Fprintln(w, "left out:", strings.Join(left, ", "))
	}
	if refused != "" {
		fmt.Fprintln(w, "refused hosts:", refused)
	}
	return nil
}

func count(n int, what string) string {
	if n != 1 {
		what += "s"
	}
	return fmt.Sprintf("%d %s", n, what)
}

// short is a path with the home as ~.
func (e environment) short(p string) string {
	if p != e.home && within(e.home, p) {
		return "~" + strings.TrimPrefix(p, e.home)
	}
	return p
}

// review asks what to do with the changes until something is done. Without anyone to ask, or an
// answer, it keeps the session.
func (e environment) review(s *session, c changes, in *bufio.Reader, ask bool) {
	question := "[v]iew  [a]pply  [d]iscard  [k]eep (default): "
	if c.Base == c.New {
		question = "[d]iscard  [k]eep (default): "
	}
	for {
		answer := ""
		if ask {
			fmt.Fprint(os.Stderr, question)
			answer, _ = in.ReadString('\n')
		}
		var err error
		done := false
		switch strings.ToLower(strings.TrimSpace(answer)) {
		case "v", "view":
			if c.Base != c.New {
				err = e.view(s, c)
			}
		case "a", "apply":
			if c.Base != c.New {
				err = e.apply(s, c)
				done = true
			}
		case "d", "discard":
			err = s.remove()
			done = true
		case "", "k", "keep":
			fmt.Fprintf(os.Stderr, "kept as %s: pocketnix-sandbox diff, apply or discard\n", s.id())
			return
		}
		if err != nil {
			fmt.Fprintln(os.Stderr, "pocketnix-sandbox:", err)
			if done {
				fmt.Fprintln(os.Stderr, "kept as", s.id())
			}
		}
		if done {
			return
		}
	}
}

// apply writes the changes to the project and deletes the session.
func (e environment) apply(s *session, c changes) error {
	n, err := apply(s, e.cfg.Git, c)
	if err != nil {
		return err
	}
	fmt.Fprintf(os.Stderr, "applied %s to %s\n", count(n, "change"), printable(e.short(s.Project)))
	return s.remove()
}

// view prints the patch, through a pager on a terminal.
func (e environment) view(s *session, c changes) error {
	patch := openScratch(e.cfg.Git, s).git(patchArgs(c.Base, c.New)...)
	patch.Stderr = os.Stderr
	if _, err := unix.IoctlGetTermios(int(os.Stdout.Fd()), unix.TCGETS); err != nil {
		patch.Stdout = os.Stdout
		return patch.Run()
	}
	// The pager handles Ctrl-C.
	signal.Ignore(unix.SIGINT)
	defer signal.Reset(unix.SIGINT)
	pager := exec.Command(e.cfg.Less)
	pager.Env = append(slices.DeleteFunc(os.Environ(), func(kv string) bool { return strings.HasPrefix(kv, "LESS") }), "LESSSECURE=1", "LESSCHARSET=utf-8")
	pager.Stdout, pager.Stderr = os.Stdout, os.Stderr
	var err error
	if pager.Stdin, err = patch.StdoutPipe(); err != nil {
		return err
	}
	if err := patch.Start(); err != nil {
		return err
	}
	shown := pager.Run()
	// One left early ends git by SIGPIPE.
	patch.Process.Kill()
	patch.Wait()
	return shown
}
