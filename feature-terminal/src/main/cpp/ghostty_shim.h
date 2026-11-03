// One terminal over libghostty-vt, with everything its JNI half and the fuzzer (nix/ghostty-fuzz.nix) drive.
// Not thread-safe: the caller serializes all calls on one terminal.
#ifndef POCKETNIX_GHOSTTY_SHIM_H
#define POCKETNIX_GHOSTTY_SHIM_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

typedef struct pn_term pn_term;

// Bytes the terminal owns, valid until the next call on it.
typedef struct {
  const uint8_t *data;
  size_t len;
} pn_bytes;

// What a mutating call caused, in order, in pn_take_events: a kind byte, a little-endian u32 length, the payload.
// GhosttyEvent in GhosttyNative.kt reads these.
enum {
  PN_EVENT_REPLY = 0,   // bytes for the session
  PN_EVENT_BELL = 1,    // empty
  PN_EVENT_TITLE = 2,   // empty: pn_title has it
  PN_EVENT_NOTIFY = 3,  // a little-endian u32 title length, the title, the body
  PN_EVENT_COPY = 4,    // the text
  PN_EVENT_COLORS = 5,  // empty
};

// Colours as ARGB, the indexed ones first.
enum { PN_PALETTE_INDEXED = 256, PN_PALETTE_FOREGROUND = 256, PN_PALETTE_BACKGROUND = 257, PN_PALETTE_CURSOR = 258, PN_PALETTE_SIZE = 259 };

// A new terminal, or NULL. [scrollback] bounds its rows of scrollback up to a page; [version] answers XTVERSION.
pn_term *pn_new(uint16_t columns, uint16_t rows, uint32_t cell_width, uint32_t cell_height, size_t scrollback, const uint8_t *version, size_t version_len);
void pn_free(pn_term *t);

// Reads what a new terminal's colours are, into PN_PALETTE_SIZE entries; false if none could be made.
bool pn_default_palette(uint32_t *out);

void pn_write(pn_term *t, const uint8_t *data, size_t len);
void pn_resize(pn_term *t, uint16_t columns, uint16_t rows, uint32_t cell_width, uint32_t cell_height);
void pn_reset(pn_term *t);

// Makes the colours the defaults and drops the program's overrides. A sequence half-written keeps its overrides until
// it ends, as they can only be dropped through the VT stream.
void pn_set_theme(pn_term *t, const uint32_t *palette);

// The events so far, emptied by the next call that takes them.
pn_bytes pn_take_events(pn_term *t);

bool pn_alternate_screen(pn_term *t);
bool pn_mouse_tracking(pn_term *t);
bool pn_bracketed_paste(pn_term *t);
bool pn_synchronized_output(pn_term *t);
pn_bytes pn_title(pn_term *t);

// [meta] is android.view.KeyEvent's meta state; empty when [keycode], one of its KEYCODE_*, encodes to nothing.
pn_bytes pn_key(pn_term *t, int32_t keycode, int32_t meta);

// Reads of a screen: [main] is the primary one, whatever shows. While the alternate shows that reads a copy of the
// terminal, kept until the next mutating call or pn_drop_copy; without a copy (out of memory, or a half-written
// sequence past the terminal's bound) a read answers as empty.
pn_bytes pn_transcript(pn_term *t, bool main);  // UTF-8, wrapped lines joined
int32_t pn_scrollback_rows(pn_term *t, bool main);
pn_bytes pn_rows(pn_term *t, bool main);   // per row, oldest first: a wraps byte, a little-endian u32 length, UTF-8
pn_bytes pn_links(pn_term *t, bool main);  // per link: little-endian i32 row and column and u32 length, the URL
void pn_drop_copy(pn_term *t);

#endif
