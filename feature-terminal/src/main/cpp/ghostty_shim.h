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
  PN_EVENT_FRAME = 6,   // empty: a program's hold on the screen ended, so there's a frame to draw, though it may have begun its next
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

// A frame: what changed on screen since the last, packed little-endian and unaligned. GhosttyGrid in GhosttyGrid.kt
// reads it. The header: u16 columns, u16 rows, u8 flags (PN_FRAME_*), u8 cursor style (0 bar, 1 block, 2 underline,
// 3 hollow), u16 packed rows, i32 cursor column and row (-1 off screen), u32 foreground, background and cursor ARGB,
// u32 scrollbar total, offset and length in rows, i32 selection's first row and column and last row and column (rows as
// pn_select's). Each row: u16 y, u16 cells, u16 first and last selected column (PN_FRAME_NOT_SELECTED for none), then
// each cell: u32 foreground and background ARGB (0 for the default), u8 PN_CELL_*, u8 width (0 one column, 1 two,
// 2 the second half of a wide cell), u8 code points, then that many u32.
enum {
  PN_FRAME_HEADER_BYTES = 56,
  PN_FRAME_ROW_BYTES = 8,
  PN_FRAME_CELL_BYTES = 11,
  PN_FRAME_NOT_SELECTED = 0xffff,
  PN_FRAME_MAX_CODE_POINTS = 32,
};
enum {
  PN_FRAME_MORE = 1,  // more rows than fit: render again
  PN_FRAME_CURSOR_VISIBLE = 2,
  PN_FRAME_CURSOR_BLINKING = 4,
  PN_FRAME_REVERSE = 8,
  PN_FRAME_SELECTION = 16,
};
enum {
  PN_CELL_BOLD = 1,
  PN_CELL_ITALIC = 2,
  PN_CELL_FAINT = 4,
  PN_CELL_INVERSE = 8,
  PN_CELL_INVISIBLE = 16,
  PN_CELL_STRIKE = 32,
  PN_CELL_UNDERLINE = 64,
};

// Packs the rows changed since the last call, or every row if [full], into [dst], and returns the bytes used: never more
// than [cap], and 0 if [cap] can't hold a header. A row wider than the whole of [dst] is cut short. While a program
// holds the screen (mode 2026) this packs the frame it left there.
size_t pn_render(pn_term *t, uint8_t *dst, size_t cap, bool full);

// Lets go of a program's hold on the screen, for one that's been too long about it.
void pn_end_hold(pn_term *t);

// Moves the viewport by [rows], up being negative, within the scrollback. There it stays on its text as output comes,
// or on the oldest row once that text is trimmed off; at the bottom it follows the output.
void pn_scroll(pn_term *t, int32_t rows);

// Moves the viewport to the bottom, unless there's a selection; true if it moved.
bool pn_scroll_to_bottom(pn_term *t);

// Moves the viewport's top to the prompt [delta] prompts back (negative) or on, of those the shell marked with
// OSC 133, stopping at the oldest or the active area; nothing without marks.
void pn_scroll_to_prompt(pn_term *t, int32_t delta);

// Selects from one cell to another, inclusive. Rows count from the first of the active area, scrollback's being negative.
// False, with the selection as it was, for a row that isn't there; columns are clamped to the row.
bool pn_select(pn_term *t, int32_t start_row, int32_t start_column, int32_t end_row, int32_t end_column);

// Selects the whitespace-bounded word at a cell of the viewport, or the cell alone on a blank; false if there's no such cell.
bool pn_select_word(pn_term *t, int32_t row, int32_t column);
void pn_clear_selection(pn_term *t);

// The selection's text as the user would copy it, wrapped lines joined and line ends trimmed.
pn_bytes pn_selection_text(pn_term *t);

// The OSC 8 link at a cell of the viewport, if any.
pn_bytes pn_hyperlink_at(pn_term *t, int32_t row, int32_t column);

// What a mouse event sends the program, as its modes encode it. [action] is 0 press, 1 release, 2 motion; [button] one of
// GhosttyMouseButton, 0 for none; [x] and [y] in pixels; [meta] as pn_key's.
pn_bytes pn_mouse(pn_term *t, int32_t action, int32_t button, float x, float y, int32_t meta);

#endif
