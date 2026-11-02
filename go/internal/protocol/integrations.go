package protocol

// Integrations (docs/architecture.md, Integrations): guest programs reach Android
// through the agent, and Android shares and files reach the guest.

// Event is an agent push for the app to act on. A push never has a
// top-level "id": the app takes a message with one for a request's answer.
type Event struct {
	Type  string `json:"type"`
	Title string `json:"title,omitempty"`
	Body  string `json:"body,omitempty"`
	URL   string `json:"url,omitempty"`
	Path  string `json:"path,omitempty"`
	Text  string `json:"text,omitempty"`
	// A notify's id, and the one a notify-close withdraws. Not "id": that
	// pairs answers with requests.
	Notification uint32         `json:"notification,omitempty"`
	AppName      string         `json:"appName,omitempty"`
	Urgency      string         `json:"urgency,omitempty"`
	Actions      []NotifyAction `json:"actions,omitempty"`

	// Transfers.
	Ref      string   `json:"ref,omitempty"`
	Paths    []string `json:"paths,omitempty"`
	Types    []string `json:"types,omitempty"`
	Multiple bool     `json:"multiple,omitempty"`
	Name     string   `json:"name,omitempty"`
	MIME     string   `json:"mime,omitempty"`
	Size     int64    `json:"size,omitempty"`
	// Sensitive marks a guest-clipboard or guest-clipboard-data copy as a
	// secret (a password manager's), which Android hides from its previews.
	Sensitive bool `json:"sensitive,omitempty"`
}

// File-provider operations, in Hello.Op. Paths are slash-separated and
// relative to the provider's root; "" is the root itself.
const (
	// FileList answers Hello.Size entries, then that many [FileInfo] lines.
	FileList = "list"
	// FileStat answers Hello.File.
	FileStat = "stat"
	// FileRead answers Hello.Size, then the file's bytes.
	FileRead = "read"
	// FileWrite replaces the file with the bytes the app sends after the
	// agent's Hello, up to its half-close; the agent answers [Done].
	FileWrite = "write"
	// FileCreate makes an empty file (or Hello.Dir a directory) named
	// Hello.Name in the directory Path, renamed "name (n)" if taken; answers
	// Hello.File.
	FileCreate = "create"
	// FileDelete removes Path, recursively.
	FileDelete = "delete"
	// FileRename renames Path to Hello.Name in the same directory; answers Hello.File.
	FileRename = "rename"
	// FileOpen opens Path for ranged access in Hello.Mode, Android's open
	// modes ("r", "w", "wt", "wa", "rw", "rwt"; "w" truncates); answers
	// Hello.File, whose Size is 0 for a truncating mode. Then [FileFrame]
	// requests follow, each answered in order by FileFrameOK or
	// FileFrameError. Writes land in a temporary file that only
	// FileFrameCommit puts in place; a stream that ends without it, or any
	// error, discards them. Agents older than this answer an Error.
	FileOpen = "open"
)

// FileInfo is one file under the file provider's root.
type FileInfo struct {
	// Path is relative to the root; Name is its last element.
	Path string `json:"path"`
	Name string `json:"name"`
	Dir  bool   `json:"dir,omitempty"`
	Size int64  `json:"size"`
	// MTime is in Unix milliseconds, as Android's DocumentsContract wants.
	MTime    int64 `json:"mtime"`
	Writable bool  `json:"writable,omitempty"`
}

// Done reports where a shared file or a write landed.
type Done struct {
	Type string `json:"type"` // "done"
	Path string `json:"path,omitempty"`
}

// GuestFrameBuffers is a guest request asking for Bytes of pinned memory for
// GUI frames (the compositor's, see docs/gui-protocol.md's PAGES): answered
// once with a memfd attached and Pages, then pinned until the connection
// closes. No idle deadline applies.
const GuestFrameBuffers = "frame-buffers"

// GuestRequest is a guest program's request.
type GuestRequest struct {
	Type  string `json:"type"`
	Title string `json:"title,omitempty"`
	Body  string `json:"body,omitempty"`
	URL   string `json:"url,omitempty"`
	Path  string `json:"path,omitempty"`
	Text  string `json:"text,omitempty"`
	// Notifications: Replaces is the id a notify takes over (0 for a new
	// one), ID the one a notify-close withdraws.
	Replaces uint32         `json:"replaces,omitempty"`
	ID       uint32         `json:"id,omitempty"`
	AppName  string         `json:"appName,omitempty"`
	Urgency  string         `json:"urgency,omitempty"`
	Actions  []NotifyAction `json:"actions,omitempty"`

	// Transfers.
	Paths    []string `json:"paths,omitempty"`
	Types    []string `json:"types,omitempty"`
	Multiple bool     `json:"multiple,omitempty"`
	Name     string   `json:"name,omitempty"`
	MIME     string   `json:"mime,omitempty"`
	Ref      string   `json:"ref,omitempty"`
	// Sensitive is a copy's: it reaches the app as [Event.Sensitive].
	Sensitive bool `json:"sensitive,omitempty"`

	// Frame buffers.
	Bytes int64 `json:"bytes,omitempty"`
}

// GuestReply answers a GuestRequest: Error is set when it failed.
type GuestReply struct {
	Error string `json:"error,omitempty"`
	// Code is [Error]'s Code for a failed request.
	Code string `json:"code,omitempty"`
	Text string `json:"text,omitempty"`
	// ID is a notify's notification id.
	ID uint32 `json:"id,omitempty"`

	// Transfers.
	Paths []string `json:"paths,omitempty"`
	// Names are a pick's files' names as Android gave them, in Paths' order.
	Names     []string `json:"names,omitempty"`
	Types     []string `json:"types,omitempty"`
	Ref       string   `json:"ref,omitempty"`
	Cancelled bool     `json:"cancelled,omitempty"`

	// Pages is the frame buffers' guest-physical address of each page, in order.
	Pages []uint64 `json:"pages,omitempty"`
}

// GuestSocket is where the module's agent serves guest requests.
const GuestSocket = "/run/pocketnix/guest.sock"
