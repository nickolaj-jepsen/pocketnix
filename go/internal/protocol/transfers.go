package protocol

// Transfers (docs/architecture.md, Integrations): guest requests the app carries
// out with Android's pickers, share sheet or clipboard, and the bytes that
// cross for them. The agent can't dial the app, so each is an [Event] with a
// Ref; the app answers on streams whose Hello carries that Ref, and ends the
// request with TypeGuestDone where no stream does.
//
// A guest request may attach descriptors (SCM_RIGHTS with its line): save and
// a typed copy read the first, a typed paste writes to it. The guest program
// opened it with its own rights, so these reach any file its user can.

// A GuestCopy or GuestPaste with a MIME other than text/plain moves bytes
// through the attached descriptor instead of Text: a copy hands Android its
// contents, a paste fetches the clipboard's data of that type into it.
