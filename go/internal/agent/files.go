package agent

import (
	"errors"
	"fmt"
	"io"
	"io/fs"
	"net"
	"net/url"
	"os"
	"path"
	"path/filepath"
	"strings"

	"github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"
)

// The app's file provider (Android's DocumentsProvider) and share sheet
// reach the guest's files through these streams. The agent runs as root, so
// every operation goes through an os.Root on the configured directory (no
// path escapes it, symlinks included), and what it creates belongs to the
// session user.

// files is the files feature: the file provider's and the share sheet's
// streams, the guest's open and share requests, and its requests that wait on
// the app.
type files struct {
	core agentCore
	// stateDir is [Server.StateDir], which is set after New.
	stateDir  *string
	transfers transfers
}

func (x *files) serveFile(c net.Conn, h protocol.Hello, v int) {
	root, err := x.openFilesRoot()
	if err != nil {
		rejectErr(c, err)
		return
	}
	defer root.Close()
	p, err := cleanRel(h.Path)
	if err != nil {
		rejectErr(c, err)
		return
	}
	owner := x.owner()
	reply := x.core.hello(v)
	switch h.Op {
	case protocol.FileStat:
		fi, err := stat(root, p)
		if err != nil {
			rejectErr(c, err)
			return
		}
		reply.File = &fi
		protocol.WriteJSON(c, reply)
	case protocol.FileList:
		entries, err := list(root, p)
		if err != nil {
			rejectErr(c, err)
			return
		}
		reply.Size = int64(len(entries))
		if protocol.WriteJSON(c, reply) != nil {
			return
		}
		for _, e := range entries {
			if protocol.WriteJSON(c, e) != nil {
				return
			}
		}
	case protocol.FileRead:
		f, err := root.Open(osPath(p))
		if err != nil {
			rejectErr(c, err)
			return
		}
		defer f.Close()
		fi, err := f.Stat()
		if err != nil || fi.IsDir() {
			reject(c, protocol.CodeInvalid, fmt.Sprintf("%s: not a file", p))
			return
		}
		reply.Size = fi.Size()
		if protocol.WriteJSON(c, reply) != nil {
			return
		}
		io.CopyN(c, f, fi.Size())
	case protocol.FileWrite:
		if p == "" {
			reject(c, protocol.CodeDenied, "can't write the root")
			return
		}
		if protocol.WriteJSON(c, reply) != nil {
			return
		}
		if err := x.writeFile(root, p, c, h.Size, owner); err != nil {
			rejectErr(c, err)
			return
		}
		protocol.WriteJSON(c, protocol.Done{Type: protocol.TypeDone, Path: p})
	case protocol.FileOpen:
		x.serveOpen(c, root, p, h.Mode, owner, v)
	case protocol.FileCreate:
		fi, err := create(root, p, h.Name, h.Dir, owner)
		if err != nil {
			rejectErr(c, err)
			return
		}
		reply.File = &fi
		protocol.WriteJSON(c, reply)
	case protocol.FileDelete:
		if p == "" {
			reject(c, protocol.CodeDenied, "can't delete the root")
			return
		}
		if err := root.RemoveAll(osPath(p)); err != nil {
			rejectErr(c, err)
			return
		}
		protocol.WriteJSON(c, reply)
	case protocol.FileRename:
		if err := validName(h.Name); err != nil || p == "" {
			reject(c, protocol.CodeInvalid, fmt.Sprintf("can't rename %q to %q", p, h.Name))
			return
		}
		to := path.Join(path.Dir(p), h.Name)
		if _, err := root.Lstat(osPath(to)); err == nil {
			reject(c, "", to+" exists")
			return
		}
		if err := root.Rename(osPath(p), osPath(to)); err != nil {
			rejectErr(c, err)
			return
		}
		fi, err := stat(root, to)
		if err != nil {
			rejectErr(c, err)
			return
		}
		reply.File = &fi
		protocol.WriteJSON(c, reply)
	default:
		reject(c, protocol.CodeUnknownOp, fmt.Sprintf("unknown file operation %q", h.Op))
	}
}

// cleanRel validates a provider path: slash-separated, relative, no "..".
func cleanRel(p string) (string, error) {
	if p == "" || p == "." {
		return "", nil
	}
	c := path.Clean(p)
	if path.IsAbs(c) || c == ".." || strings.HasPrefix(c, "../") {
		return "", protocol.Errorf(protocol.CodeInvalid, "bad path %q", p)
	}
	return c, nil
}

func osPath(p string) string {
	if p == "" {
		return "."
	}
	return filepath.FromSlash(p)
}

func validName(n string) error {
	if n == "" || n == "." || n == ".." || strings.ContainsAny(n, "/\x00") {
		return protocol.Errorf(protocol.CodeInvalid, "bad name %q", n)
	}
	return nil
}

func info(p string, fi fs.FileInfo) protocol.FileInfo {
	name := path.Base(p)
	if p == "" {
		name = ""
	}
	return protocol.FileInfo{
		Path: p, Name: name, Dir: fi.IsDir(), Size: fi.Size(),
		MTime:    fi.ModTime().UnixMilli(),
		Writable: fi.Mode().Perm()&0o200 != 0,
	}
}

func stat(root *os.Root, p string) (protocol.FileInfo, error) {
	fi, err := root.Stat(osPath(p))
	if err != nil {
		return protocol.FileInfo{}, err
	}
	return info(p, fi), nil
}

func list(root *os.Root, p string) ([]protocol.FileInfo, error) {
	d, err := root.Open(osPath(p))
	if err != nil {
		return nil, err
	}
	defer d.Close()
	des, err := d.ReadDir(-1)
	if err != nil {
		return nil, err
	}
	out := make([]protocol.FileInfo, 0, len(des))
	for _, de := range des {
		child := path.Join(p, de.Name())
		// Stat, not Lstat: a symlink shows as what it points to, or not at all
		// when that is outside the root or gone.
		fi, err := root.Stat(osPath(child))
		if err != nil {
			continue
		}
		out = append(out, info(child, fi))
	}
	return out, nil
}

// owner is who files the agent creates belong to; nil keeps them the agent's.
type fileOwner struct{ uid, gid int }

func (x *files) owner() *fileOwner {
	if os.Getuid() != 0 {
		return nil
	}
	u, err := sessionUser(x.core.config().User)
	if err != nil || u.uid == 0 {
		return nil
	}
	return &fileOwner{u.uid, u.gid}
}

func (o *fileOwner) chown(root *os.Root, p string) error {
	if o == nil {
		return nil
	}
	return root.Lchown(osPath(p), o.uid, o.gid)
}

// writeFile replaces p with r's bytes through a temporary file, so a failed
// transfer leaves the old contents.
func (x *files) writeFile(root *os.Root, p string, r io.Reader, size int64, owner *fileOwner) error {
	if fi, err := root.Stat(osPath(p)); err == nil && fi.IsDir() {
		return fmt.Errorf("%s is a directory", p)
	}
	f, tmp, forget, err := x.newTemp(root, p)
	if err != nil {
		return err
	}
	defer forget()
	n, err := io.Copy(f, io.LimitReader(r, size))
	if err == nil && n != size {
		// The app's upload failed midway: keep the old contents.
		err = fmt.Errorf("got %d of %d bytes", n, size)
	}
	if err == nil {
		err = install(root, f, tmp, p, owner)
	} else {
		f.Close()
	}
	if err != nil {
		root.Remove(osPath(tmp))
	}
	return err
}

// create makes name (or "name (n)" when taken) in directory dir.
func create(root *os.Root, dir, name string, isDir bool, owner *fileOwner) (protocol.FileInfo, error) {
	if err := validName(name); err != nil {
		return protocol.FileInfo{}, err
	}
	stem, ext := name, ""
	if !isDir {
		if i := strings.LastIndexByte(name, '.'); i > 0 {
			stem, ext = name[:i], name[i:]
		}
	}
	for n := 0; n < 1000; n++ {
		candidate := name
		if n > 0 {
			candidate = fmt.Sprintf("%s (%d)%s", stem, n, ext)
		}
		p := path.Join(dir, candidate)
		var err error
		if isDir {
			err = root.Mkdir(osPath(p), 0o755)
		} else {
			var f *os.File
			if f, err = root.OpenFile(osPath(p), os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o644); err == nil {
				f.Close()
			}
		}
		if errors.Is(err, fs.ErrExist) {
			continue
		}
		if err != nil {
			return protocol.FileInfo{}, err
		}
		if err := owner.chown(root, p); err != nil {
			return protocol.FileInfo{}, err
		}
		return stat(root, p)
	}
	return protocol.FileInfo{}, fmt.Errorf("no free name like %q in %q", name, dir)
}

// guestOpen asks the app to open a URL, or a file under the files root.
func (x *files) guestOpen(req protocol.GuestRequest) (string, error) {
	if req.URL != "" {
		u, err := url.Parse(req.URL)
		if err != nil || u.Scheme == "" {
			return "", protocol.Errorf(protocol.CodeInvalid, "%q is not a URL", req.URL)
		}
		return "", x.core.event(protocol.Event{Type: protocol.TypeOpen, URL: req.URL})
	}
	rel, err := x.underFilesRoot(req.Path)
	if err != nil {
		return "", err
	}
	return "", x.core.event(protocol.Event{Type: protocol.TypeOpen, Path: rel})
}

// filesRoot is the file provider's root directory.
func (x *files) filesRoot() (string, error) {
	cfg := x.core.config()
	if cfg.FilesRoot != "" {
		return cfg.FilesRoot, nil
	}
	u, err := sessionUser(cfg.User)
	if err != nil {
		return "", err
	}
	return u.home, nil
}

// openFilesRoot opens the file provider's root.
func (x *files) openFilesRoot() (*os.Root, error) {
	cfg := x.core.config()
	if cfg.FilesRoot == "" {
		root, err := x.filesRoot()
		if err != nil {
			return nil, err
		}
		return os.OpenRoot(root)
	}
	return configuredDir(userHome(cfg.User), cfg.FilesRoot, false, nil)
}

// underFilesRoot turns an absolute guest path into one relative to the file
// provider's root, which is how the app names files.
func (x *files) underFilesRoot(path string) (string, error) {
	if !filepath.IsAbs(path) {
		return "", protocol.Errorf(protocol.CodeInvalid, "%q is not an absolute path", path)
	}
	root, err := x.filesRoot()
	if err != nil {
		return "", err
	}
	real, err := filepath.EvalSymlinks(path)
	if err != nil {
		return "", err
	}
	realRoot, err := filepath.EvalSymlinks(root)
	if err != nil {
		return "", err
	}
	rel, err := filepath.Rel(realRoot, real)
	if err != nil || rel == ".." || strings.HasPrefix(rel, "../") {
		return "", protocol.Errorf(protocol.CodeDenied, "%s is outside %s, which is all the app can open (pocketnix.guest.files.root)", path, root)
	}
	if rel == "." {
		rel = ""
	}
	return filepath.ToSlash(rel), nil
}
