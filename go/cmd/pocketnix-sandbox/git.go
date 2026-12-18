package main

import (
	"bytes"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"slices"
	"strings"

	"golang.org/x/sys/unix"
)

// gitFunc prepares a git command.
type gitFunc func(args ...string) *exec.Cmd

// gitError is git's failure with what it said.
type gitError struct {
	args []string
	err  error
	said string
}

func (e *gitError) Error() string {
	return fmt.Sprintf("git %s: %v\n%s", e.args[0], e.err, strings.TrimSpace(e.said))
}
func (e *gitError) Unwrap() error { return e.err }

// run feeds stdin to git and returns its output.
func (git gitFunc) run(stdin []byte, args ...string) ([]byte, error) {
	cmd := git(args...)
	var out, said bytes.Buffer
	cmd.Stdin, cmd.Stdout, cmd.Stderr = bytes.NewReader(stdin), &out, &said
	if err := cmd.Run(); err != nil {
		return nil, &gitError{args, err, said.String()}
	}
	return out.Bytes(), nil
}

// in is git run from dir below its directory.
func (git gitFunc) in(dir string) gitFunc {
	return func(args ...string) *exec.Cmd { return git(append([]string{"-C", dir}, args...)...) }
}

// withoutGit drops the variables that point git elsewhere, but for those named.
func withoutGit(env []string, keep ...string) []string {
	return slices.DeleteFunc(slices.Clone(env), func(kv string) bool {
		name, _, _ := strings.Cut(kv, "=")
		return strings.HasPrefix(name, "GIT_") && !slices.Contains(keep, name)
	})
}

// isolatedGit keeps git from every configuration but a repository's own.
var isolatedGit = []string{"GIT_CONFIG_NOSYSTEM=1", "GIT_CONFIG_GLOBAL=/dev/null", "GIT_ATTR_NOSYSTEM=1"}

// projectGit is git in the project itself, with the user's configuration: which files it ignores
// depends on it.
func projectGit(exe, project string) gitFunc {
	return func(args ...string) *exec.Cmd {
		cmd := exec.Command(exe, args...)
		cmd.Dir = project
		cmd.Env = withoutGit(os.Environ(), "GIT_CONFIG_GLOBAL", "GIT_CONFIG_SYSTEM", "GIT_CONFIG_NOSYSTEM")
		return cmd
	}
}

// scratch is the session's own bare repository, which both sides of the changes are written to: the
// project's repository, its filters and its attributes take no part.
type scratch struct {
	dir string
	git gitFunc
}

// openScratch is the session's repository, with the project as its work tree.
func openScratch(exe string, s *session) scratch {
	r := scratch{dir: s.path("git")}
	r.git = func(args ...string) *exec.Cmd {
		cmd := exec.Command(exe, args...)
		cmd.Dir = s.Project
		// git also reads attributes and ignores from XDG_CONFIG_HOME.
		cmd.Env = append(append(withoutGit(os.Environ()), isolatedGit...), "XDG_CONFIG_HOME="+r.dir, "GIT_DIR="+r.dir, "GIT_WORK_TREE="+s.Project)
		return cmd
	}
	return r
}

// make creates the repository anew.
func (r scratch) make(exe string) error {
	if err := removeTree(r.dir); err != nil {
		return err
	}
	init := gitFunc(func(args ...string) *exec.Cmd {
		cmd := exec.Command(exe, args...)
		cmd.Env = append(withoutGit(os.Environ()), isolatedGit...)
		return cmd
	})
	if _, err := init.run(nil, "init", "-q", "--bare", "--template=", "--initial-branch=main", r.dir); err != nil {
		return err
	}
	// A name that is special on Windows or macOS is an ordinary one here.
	for _, kv := range [][2]string{{"core.protectNTFS", "false"}, {"core.protectHFS", "false"}, {"core.fileMode", "true"}, {"core.symlinks", "true"}} {
		if _, err := r.git.run(nil, "config", kv[0], kv[1]); err != nil {
			return err
		}
	}
	if err := os.MkdirAll(filepath.Join(r.dir, "info"), 0o700); err != nil {
		return err
	}
	// Above the project's own .gitattributes, so that nothing converts a byte.
	return os.WriteFile(filepath.Join(r.dir, "info/attributes"), []byte("* -text -ident -filter -working-tree-encoding !diff\n"), 0o600)
}

// side is a path on one side of a change, as a git tree has it. The zero one is nothing there.
type side struct{ mode, sha string }

func (s side) link() bool { return s.mode == "120000" }

// other is something git has no entry for.
var other = side{mode: "other"}

// sides hashes files, each a regular file or a symlink, writing them to the repository if store is
// set. Its result has those that could be read.
func (r scratch) sides(files map[string]string, store bool) (map[string]side, error) {
	links := filepath.Join(r.dir, "links")
	defer os.RemoveAll(links)
	if err := os.MkdirAll(links, 0o700); err != nil {
		return nil, err
	}
	out := map[string]side{}
	var names []string
	var list bytes.Buffer
	for name, file := range files {
		rec, err := lstatRecord(file)
		if err != nil {
			continue
		}
		switch {
		case rec.symlink():
			target, err := os.Readlink(file)
			if err != nil {
				continue
			}
			// hash-object follows links, so it gets a link's target as a file.
			file = filepath.Join(links, fmt.Sprint(len(names)))
			if err := os.WriteFile(file, []byte(target), 0o600); err != nil {
				return nil, err
			}
			out[name] = side{mode: "120000"}
		case rec.regular():
			if unix.Access(file, unix.R_OK) != nil {
				continue
			}
			out[name] = side{mode: "100644"}
			if rec.mode&0o100 != 0 {
				out[name] = side{mode: "100755"}
			}
		default:
			continue
		}
		names = append(names, name)
		list.WriteString(quotePath(file) + "\n")
	}
	if len(names) == 0 {
		return out, nil
	}
	args := []string{"hash-object", "--no-filters", "--stdin-paths"}
	if store {
		args = append(args, "-w")
	}
	b, err := r.git.run(list.Bytes(), args...)
	if err != nil {
		return nil, err
	}
	shas := strings.Fields(string(b))
	if len(shas) != len(names) {
		return nil, errors.New("git hash-object answered for other files than asked")
	}
	for i, name := range names {
		out[name] = side{out[name].mode, shas[i]}
	}
	return out, nil
}

// quotePath is a path as git reads it from a line.
func quotePath(p string) string {
	var b strings.Builder
	b.WriteByte('"')
	for i := 0; i < len(p); i++ {
		if c := p[i]; c < ' ' || c > '~' || c == '"' || c == '\\' {
			fmt.Fprintf(&b, "\\%03o", c)
		} else {
			b.WriteByte(c)
		}
	}
	b.WriteByte('"')
	return b.String()
}

// withIndex calls fn with git on an empty index of its own.
func (r scratch) withIndex(fn func(git gitFunc) error) error {
	index := filepath.Join(r.dir, "sandbox-index")
	defer os.Remove(index)
	if err := os.RemoveAll(index); err != nil {
		return err
	}
	return fn(func(args ...string) *exec.Cmd {
		cmd := r.git(args...)
		cmd.Env = append(cmd.Env, "GIT_INDEX_FILE="+index)
		return cmd
	})
}

// checkOut writes a tree's files to dir.
func (r scratch) checkOut(tree, dir string) error {
	return r.withIndex(func(git gitFunc) error {
		if _, err := git.run(nil, "read-tree", tree); err != nil {
			return err
		}
		_, err := gitFunc(func(args ...string) *exec.Cmd {
			cmd := git(args...)
			cmd.Dir, cmd.Env = dir, append(cmd.Env, "GIT_WORK_TREE="+dir)
			return cmd
		}).run(nil, "checkout-index", "-a")
		return err
	})
}

// tree writes a tree of the entries that are there.
func (r scratch) tree(entries map[string]side) (string, error) {
	var list bytes.Buffer
	for p, e := range entries {
		if e != (side{}) {
			fmt.Fprintf(&list, "%s %s\t%s\x00", e.mode, e.sha, p)
		}
	}
	var out []byte
	err := r.withIndex(func(git gitFunc) error {
		_, err := git.run(list.Bytes(), "update-index", "-z", "--index-info")
		if err == nil {
			out, err = git.run(nil, "write-tree")
		}
		return err
	})
	return strings.TrimSpace(string(out)), err
}

// change is one path that differs between two trees.
type change struct {
	path     string
	old, new side
}

func (r scratch) diff(from, to string) ([]change, error) {
	b, err := r.git.run(nil, "diff-tree", "-r", "-z", "--raw", "--no-renames", "--no-abbrev", from, to)
	if err != nil {
		return nil, err
	}
	var out []change
	fields := strings.Split(string(b), "\x00")
	for i := 0; i+1 < len(fields); i += 2 {
		f := strings.Fields(strings.TrimPrefix(fields[i], ":"))
		if len(f) != 5 {
			return nil, fmt.Errorf("git diff-tree: %q", fields[i])
		}
		c := change{path: fields[i+1], old: side{f[0], f[2]}, new: side{f[1], f[3]}}
		if c.old.mode == "000000" {
			c.old = side{}
		}
		if c.new.mode == "000000" {
			c.new = side{}
		}
		out = append(out, c)
	}
	return out, nil
}

// patchArgs print the changes as a patch `git apply` takes.
func patchArgs(from, to string) []string {
	return []string{"diff-tree", "-r", "-p", "--binary", "--full-index", "--no-renames", "--no-ext-diff", "--no-textconv", "--no-color", from, to}
}

// ignored is the paths the repository git runs in ignores; none when there is no repository. isLink
// tells whether a directory on the way to a path is a symlink there.
func ignored(git gitFunc, paths []string, isLink func(string) bool) (map[string]bool, error) {
	out := map[string]bool{}
	if len(paths) == 0 {
		return out, nil
	}
	// One path in a submodule or beyond a symlink fails check-ignore for all of them.
	b, err := git.run(nil, "ls-files", "-s", "-z")
	if err != nil {
		return out, err
	}
	submodules := map[string][]string{}
	for e := range strings.SplitSeq(string(b), "\x00") {
		if meta, p, ok := strings.Cut(e, "\t"); ok && strings.HasPrefix(meta, "160000 ") {
			submodules[p] = nil
		}
	}
	var here bytes.Buffer
next:
	for _, p := range paths {
		for d := filepath.Dir(p); d != "."; d = filepath.Dir(d) {
			if isLink(d) {
				continue next
			}
			if _, ok := submodules[d]; ok {
				submodules[d] = append(submodules[d], p)
				continue next
			}
		}
		here.WriteString(p + "\x00")
	}
	if here.Len() > 0 {
		b, err := git.run(here.Bytes(), "check-ignore", "-z", "--stdin")
		// 1 is none of them.
		if exit := (*exec.ExitError)(nil); err != nil && !(errors.As(err, &exit) && exit.ExitCode() == 1) {
			return out, err
		}
		for p := range strings.SplitSeq(string(b), "\x00") {
			if p != "" {
				out[p] = true
			}
		}
	}
	for sub, inside := range submodules {
		if len(inside) == 0 {
			continue
		}
		// In a submodule that isn't checked out, git would find the repository around it.
		if prefix, err := git.in(sub).run(nil, "rev-parse", "--show-prefix"); err != nil || len(bytes.TrimSpace(prefix)) > 0 {
			continue
		}
		for i, p := range inside {
			inside[i] = strings.TrimPrefix(p, sub+"/")
		}
		found, err := ignored(git.in(sub), inside, func(d string) bool { return isLink(filepath.Join(sub, d)) })
		if err != nil {
			return out, err
		}
		for p := range found {
			out[sub+"/"+p] = true
		}
	}
	return out, nil
}
