#include "ghostty_shim.h"

#include <ghostty/vt.h>
#include <stdlib.h>
#include <string.h>

// More than a batch of output can answer: past it, events are dropped rather than held.
#define MAX_EVENTS_BYTES (16u << 20)
// A half-written sequence longer than this leaves no copy for reading the primary screen until it ends.
#define CONTINUATION_MAX_BYTES (1u << 20)
// What a program may hold in a Kitty clipboard write.
#define CLIPBOARD_WRITE_MAX_BYTES (1u << 20)
// [pn_new]'s scrollback is in rows, but a page's bytes grow with what its cells hold, which the guest chooses.
#define SCROLLBACK_MAX_BYTES (64u << 20)
// Longer than any link the menu offers (MAX_URL_CHARS).
#define MAX_URL_BYTES 4096
#define MAX_GRAPHEME 32
#define KEPT_BUFFER_BYTES (1u << 16)

typedef struct {
  uint8_t *data;
  size_t len;
  size_t cap;
} buf;

struct pn_term {
  GhosttyTerminal term;
  GhosttyKeyEncoder encoder;
  GhosttyKeyEvent key_event;
  GhosttyMouseEncoder mouse_encoder;
  GhosttyMouseEvent mouse_event;
  GhosttyRenderState render;
  GhosttyRenderStateRowIterator render_rows;
  GhosttyRenderStateRowCells render_cells;
  // While a program holds the screen (mode 2026) [render] keeps the frame it left there.
  bool held;
  uint16_t packed_columns;
  uint16_t packed_rows;
  uint32_t *graphemes;
  size_t graphemes_cap;
  // The primary screen with the alternate left, while the alternate shows; see read_terminal.
  GhosttyTerminal copy;
  uint8_t *version;
  size_t version_len;
  GhosttySizeReportSize size;
  bool colors_pending;
  GhosttyColorRgb colors[PN_PALETTE_SIZE];
  buf events;
  // Each public read's answer, valid until the next.
  buf out;
};

static bool buf_reserve(buf *b, size_t more) {
  if (more > SIZE_MAX - b->len) return false;
  size_t need = b->len + more;
  if (need <= b->cap) return true;
  size_t cap = b->cap ? b->cap : 256;
  while (cap < need) cap = cap > SIZE_MAX / 2 ? need : cap * 2;
  uint8_t *data = realloc(b->data, cap);
  if (!data) return false;
  b->data = data;
  b->cap = cap;
  return true;
}

static bool buf_append(buf *b, const void *data, size_t len) {
  if (!buf_reserve(b, len)) return false;
  if (len) memcpy(b->data + b->len, data, len);
  b->len += len;
  return true;
}

static bool buf_u32(buf *b, uint32_t v) {
  uint8_t le[4] = {(uint8_t)v, (uint8_t)(v >> 8), (uint8_t)(v >> 16), (uint8_t)(v >> 24)};
  return buf_append(b, le, sizeof(le));
}

static void buf_utf8(buf *b, uint32_t cp) {
  uint8_t u[4];
  size_t n;
  if (cp > 0x10ffff || (cp >= 0xd800 && cp <= 0xdfff)) cp = 0xfffd;
  if (cp < 0x80) {
    u[0] = (uint8_t)cp;
    n = 1;
  } else if (cp < 0x800) {
    u[0] = (uint8_t)(0xc0 | (cp >> 6));
    u[1] = (uint8_t)(0x80 | (cp & 0x3f));
    n = 2;
  } else if (cp < 0x10000) {
    u[0] = (uint8_t)(0xe0 | (cp >> 12));
    u[1] = (uint8_t)(0x80 | ((cp >> 6) & 0x3f));
    u[2] = (uint8_t)(0x80 | (cp & 0x3f));
    n = 3;
  } else {
    u[0] = (uint8_t)(0xf0 | (cp >> 18));
    u[1] = (uint8_t)(0x80 | ((cp >> 12) & 0x3f));
    u[2] = (uint8_t)(0x80 | ((cp >> 6) & 0x3f));
    u[3] = (uint8_t)(0x80 | (cp & 0x3f));
    n = 4;
  }
  buf_append(b, u, n);
}

// Empties [b] for a next answer; one big answer's memory doesn't stay with an idle terminal.
static void buf_clear(buf *b) {
  b->len = 0;
  if (b->cap > KEPT_BUFFER_BYTES) {
    free(b->data);
    *b = (buf){0};
  }
}

static pn_bytes buf_bytes(const buf *b) {
  pn_bytes out = {b->data, b->len};
  return out;
}

static void event(pn_term *t, uint8_t kind, const void *a, size_t a_len, const void *b, size_t b_len) {
  size_t size = 1 + 4 + a_len + b_len;
  if (a_len > MAX_EVENTS_BYTES || b_len > MAX_EVENTS_BYTES || t->events.len + size > MAX_EVENTS_BYTES) return;
  if (!buf_reserve(&t->events, size)) return;
  buf_append(&t->events, &kind, 1);
  buf_u32(&t->events, (uint32_t)(a_len + b_len));
  buf_append(&t->events, a, a_len);
  buf_append(&t->events, b, b_len);
}

static void on_write_pty(GhosttyTerminal term, void *ud, const uint8_t *data, size_t len) {
  (void)term;
  event(ud, PN_EVENT_REPLY, data, len, NULL, 0);
}

static void on_bell(GhosttyTerminal term, void *ud) {
  (void)term;
  event(ud, PN_EVENT_BELL, NULL, 0, NULL, 0);
}

static void on_title_changed(GhosttyTerminal term, void *ud) {
  (void)term;
  event(ud, PN_EVENT_TITLE, NULL, 0, NULL, 0);
}

// A full reset keeps the colours a program set in the stream, unlike every other terminal's.
static void on_reset(GhosttyTerminal term, void *ud) {
  (void)term;
  ((pn_term *)ud)->colors_pending = true;
}

static void on_render_hold(GhosttyTerminal term, void *ud, bool held) {
  pn_term *t = ud;
  t->held = held;
  if (held) ghostty_render_state_update(t->render, term);
  else event(t, PN_EVENT_FRAME, NULL, 0, NULL, 0);
}

static GhosttyString on_xtversion(GhosttyTerminal term, void *ud) {
  (void)term;
  pn_term *t = ud;
  GhosttyString s = {t->version, t->version_len};
  return s;
}

static bool on_size(GhosttyTerminal term, void *ud, GhosttySizeReportSize *out) {
  (void)term;
  *out = ((pn_term *)ud)->size;
  return true;
}

// An xterm-like VT220 with colours and OSC 52; no Sixel, which the library doesn't decode.
static bool on_device_attributes(GhosttyTerminal term, void *ud, GhosttyDeviceAttributes *out) {
  (void)term;
  (void)ud;
  out->primary.conformance_level = 62;
  out->primary.features[0] = GHOSTTY_DA_FEATURE_ANSI_COLOR;
  out->primary.features[1] = GHOSTTY_DA_FEATURE_CLIPBOARD;
  out->primary.num_features = 2;
  out->secondary.device_type = GHOSTTY_DA_DEVICE_TYPE_VT220;
  out->secondary.firmware_version = 0;
  out->secondary.rom_cartridge = 0;
  out->tertiary.unit_id = 0;
  return true;
}

static void on_desktop_notification(GhosttyTerminal term, void *ud, const GhosttyTerminalDesktopNotification *n) {
  (void)term;
  if (n->title.len > MAX_EVENTS_BYTES) return;
  buf head = {0};
  if (buf_u32(&head, (uint32_t)n->title.len) && buf_append(&head, n->title.ptr, n->title.len)) {
    event(ud, PN_EVENT_NOTIFY, head.data, head.len, n->body.ptr, n->body.len);
  }
  free(head.data);
}

static bool is_text_mime(GhosttyString mime) {
  static const char text[] = "text/plain";
  return mime.len >= sizeof(text) - 1 && memcmp(mime.ptr, text, sizeof(text) - 1) == 0;
}

// The phone has one clipboard, so every destination is it. Reads stay at the library's default, ignored: guest output
// must have no route to the phone's clipboard.
static void on_clipboard_write(GhosttyTerminal term, void *ud, const GhosttyClipboardWrite *w) {
  (void)term;
  bool wrote = w->contents_len == 0;
  if (wrote) event(ud, PN_EVENT_COPY, NULL, 0, NULL, 0);
  for (size_t i = 0; i < w->contents_len && !wrote; i++) {
    if (!is_text_mime(w->contents[i].mime)) continue;
    event(ud, PN_EVENT_COPY, w->contents[i].data.ptr, w->contents[i].data.len, NULL, 0);
    wrote = true;
  }
  GhosttyClipboardWriteReply reply = {.size = sizeof(reply), .result = wrote ? GHOSTTY_CLIPBOARD_WRITE_RESULT_SUCCESS : GHOSTTY_CLIPBOARD_WRITE_RESULT_UNSUPPORTED};
  w->reply(w, &reply);
}

static void read_colors(GhosttyTerminal term, GhosttyColorRgb *out) {
  memset(out, 0, sizeof(GhosttyColorRgb) * PN_PALETTE_SIZE);
  ghostty_terminal_get(term, GHOSTTY_TERMINAL_DATA_COLOR_PALETTE, out);
  ghostty_terminal_get(term, GHOSTTY_TERMINAL_DATA_COLOR_FOREGROUND, &out[PN_PALETTE_FOREGROUND]);
  ghostty_terminal_get(term, GHOSTTY_TERMINAL_DATA_COLOR_BACKGROUND, &out[PN_PALETTE_BACKGROUND]);
  ghostty_terminal_get(term, GHOSTTY_TERMINAL_DATA_COLOR_CURSOR, &out[PN_PALETTE_CURSOR]);
}

static void drop_copy(pn_term *t) {
  if (t->copy) ghostty_terminal_free(t->copy);
  t->copy = NULL;
}

// A guest's images are nothing to the phone without a renderer that draws them, and the file media would read the
// phone's own files.
static void refuse_images(GhosttyTerminal term) {
  uint64_t none = 0;
  bool off = false;
  ghostty_terminal_set(term, GHOSTTY_TERMINAL_OPT_KITTY_IMAGE_STORAGE_LIMIT, &none);
  ghostty_terminal_set(term, GHOSTTY_TERMINAL_OPT_KITTY_IMAGE_MEDIUM_FILE, &off);
  ghostty_terminal_set(term, GHOSTTY_TERMINAL_OPT_KITTY_IMAGE_MEDIUM_TEMP_FILE, NULL);
  ghostty_terminal_set(term, GHOSTTY_TERMINAL_OPT_KITTY_IMAGE_MEDIUM_SHARED_MEM, &off);
}

pn_term *pn_new(uint16_t columns, uint16_t rows, uint32_t cell_width, uint32_t cell_height, size_t scrollback, const uint8_t *version, size_t version_len) {
  pn_term *t = calloc(1, sizeof(*t));
  if (!t) return NULL;
  t->version = malloc(version_len ? version_len : 1);
  if (!t->version) goto fail;
  if (version_len) memcpy(t->version, version, version_len);
  t->version_len = version_len;
  if (ghostty_terminal_new(NULL, &t->term, columns, rows) != GHOSTTY_SUCCESS) goto fail;
  if (ghostty_key_encoder_new(NULL, &t->encoder) != GHOSTTY_SUCCESS) goto fail;
  if (ghostty_key_event_new(NULL, &t->key_event) != GHOSTTY_SUCCESS) goto fail;
  if (ghostty_mouse_encoder_new(NULL, &t->mouse_encoder) != GHOSTTY_SUCCESS) goto fail;
  if (ghostty_mouse_event_new(NULL, &t->mouse_event) != GHOSTTY_SUCCESS) goto fail;
  if (ghostty_render_state_new(NULL, &t->render) != GHOSTTY_SUCCESS) goto fail;
  if (ghostty_render_state_row_iterator_new(NULL, &t->render_rows) != GHOSTTY_SUCCESS) goto fail;
  if (ghostty_render_state_row_cells_new(NULL, &t->render_cells) != GHOSTTY_SUCCESS) goto fail;

  // Before any input: a snapshot taken in the middle of a sequence needs it (ghostty_snapshot_encode_alloc).
  size_t continuation = CONTINUATION_MAX_BYTES;
  size_t clipboard = CLIPBOARD_WRITE_MAX_BYTES;
  size_t scrollback_bytes = SCROLLBACK_MAX_BYTES;
  GhosttyTerminal term = t->term;
  ghostty_terminal_set(term, GHOSTTY_TERMINAL_OPT_CONTINUATION_MAX_BYTES, &continuation);
  ghostty_terminal_set(term, GHOSTTY_TERMINAL_OPT_SCROLLBACK_MAX_LINES, &scrollback);
  ghostty_terminal_set(term, GHOSTTY_TERMINAL_OPT_SCROLLBACK_MAX_BYTES, &scrollback_bytes);
  ghostty_terminal_set(term, GHOSTTY_TERMINAL_OPT_CLIPBOARD_WRITE_MAX_BYTES, &clipboard);
  // Desktop's cursor-style-blink unset: the library's own default is not to blink.
  bool blink = true;
  ghostty_terminal_set(term, GHOSTTY_TERMINAL_OPT_DEFAULT_CURSOR_BLINK, &blink);
  refuse_images(term);
  ghostty_terminal_set(term, GHOSTTY_TERMINAL_OPT_USERDATA, t);
  ghostty_terminal_set(term, GHOSTTY_TERMINAL_OPT_WRITE_PTY, (const void *)on_write_pty);
  ghostty_terminal_set(term, GHOSTTY_TERMINAL_OPT_BELL, (const void *)on_bell);
  ghostty_terminal_set(term, GHOSTTY_TERMINAL_OPT_TITLE_CHANGED, (const void *)on_title_changed);
  ghostty_terminal_set(term, GHOSTTY_TERMINAL_OPT_RESET, (const void *)on_reset);
  ghostty_terminal_set(term, GHOSTTY_TERMINAL_OPT_RENDER_HOLD, (const void *)on_render_hold);
  ghostty_terminal_set(term, GHOSTTY_TERMINAL_OPT_XTVERSION, (const void *)on_xtversion);
  ghostty_terminal_set(term, GHOSTTY_TERMINAL_OPT_SIZE, (const void *)on_size);
  ghostty_terminal_set(term, GHOSTTY_TERMINAL_OPT_DEVICE_ATTRIBUTES, (const void *)on_device_attributes);
  ghostty_terminal_set(term, GHOSTTY_TERMINAL_OPT_DESKTOP_NOTIFICATION, (const void *)on_desktop_notification);
  ghostty_terminal_set(term, GHOSTTY_TERMINAL_OPT_CLIPBOARD_WRITE, (const void *)on_clipboard_write);
  pn_resize(t, columns, rows, cell_width, cell_height);
  read_colors(term, t->colors);
  return t;

fail:
  pn_free(t);
  return NULL;
}

void pn_free(pn_term *t) {
  if (!t) return;
  drop_copy(t);
  if (t->render_cells) ghostty_render_state_row_cells_free(t->render_cells);
  if (t->render_rows) ghostty_render_state_row_iterator_free(t->render_rows);
  if (t->render) ghostty_render_state_free(t->render);
  if (t->mouse_event) ghostty_mouse_event_free(t->mouse_event);
  if (t->mouse_encoder) ghostty_mouse_encoder_free(t->mouse_encoder);
  free(t->graphemes);
  if (t->key_event) ghostty_key_event_free(t->key_event);
  if (t->encoder) ghostty_key_encoder_free(t->encoder);
  if (t->term) ghostty_terminal_free(t->term);
  free(t->version);
  free(t->events.data);
  free(t->out.data);
  free(t);
}

static uint32_t argb(GhosttyColorRgb c) {
  return 0xff000000u | ((uint32_t)c.r << 16) | ((uint32_t)c.g << 8) | c.b;
}

static GhosttyColorRgb rgb(uint32_t c) {
  GhosttyColorRgb out = {(uint8_t)(c >> 16), (uint8_t)(c >> 8), (uint8_t)c};
  return out;
}

bool pn_default_palette(uint32_t *out) {
  GhosttyTerminal term = NULL;
  if (ghostty_terminal_new(NULL, &term, 1, 1) != GHOSTTY_SUCCESS) return false;
  GhosttyColorRgb indexed[PN_PALETTE_INDEXED];
  bool ok = ghostty_terminal_get(term, GHOSTTY_TERMINAL_DATA_COLOR_PALETTE_DEFAULT, indexed) == GHOSTTY_SUCCESS;
  ghostty_terminal_free(term);
  if (!ok) return false;
  for (int i = 0; i < PN_PALETTE_INDEXED; i++) out[i] = argb(indexed[i]);
  // The library has no default of its own for these.
  out[PN_PALETTE_FOREGROUND] = 0xffffffffu;
  out[PN_PALETTE_BACKGROUND] = 0xff000000u;
  out[PN_PALETTE_CURSOR] = 0xffffffffu;
  return true;
}

static bool get_bool(GhosttyTerminal term, GhosttyTerminalData what) {
  bool v = false;
  ghostty_terminal_get(term, what, &v);
  return v;
}

static void note_colors(pn_term *t) {
  GhosttyColorRgb now[PN_PALETTE_SIZE];
  read_colors(t->term, now);
  if (memcmp(now, t->colors, sizeof(now)) == 0) return;
  memcpy(t->colors, now, sizeof(now));
  event(t, PN_EVENT_COLORS, NULL, 0, NULL, 0);
}

// The library keeps the program's overrides when given new defaults, and the stream is the only way to drop them.
static void drop_overrides(pn_term *t) {
  static const uint8_t reset[] = "\x1b]104\x1b\\\x1b]110\x1b\\\x1b]111\x1b\\\x1b]112\x1b\\";
  ghostty_terminal_vt_write(t->term, reset, sizeof(reset) - 1);
  t->colors_pending = false;
}

// If the stream is between sequences, where the overrides can go.
static void drop_overrides_at_ground(pn_term *t) {
  if (t->colors_pending && get_bool(t->term, GHOSTTY_TERMINAL_DATA_VT_GROUND)) drop_overrides(t);
}

void pn_write(pn_term *t, const uint8_t *data, size_t len) {
  drop_copy(t);
  size_t off = 0;
  while (t->colors_pending && off < len) {
    GhosttyTerminalWriteStop stop = GHOSTTY_INIT_SIZED(GhosttyTerminalWriteStop);
    GhosttyResult r = ghostty_terminal_vt_write_until(t->term, data + off, len - off, GHOSTTY_TERMINAL_BOUNDARY_GROUND, &stop);
    off += stop.consumed;
    if (r == GHOSTTY_SUCCESS) drop_overrides(t);
    else if (r != GHOSTTY_NO_VALUE) break;
  }
  if (off < len) ghostty_terminal_vt_write(t->term, data + off, len - off);
  drop_overrides_at_ground(t);
  note_colors(t);
}

void pn_resize(pn_term *t, uint16_t columns, uint16_t rows, uint32_t cell_width, uint32_t cell_height) {
  drop_copy(t);
  if (columns == 0 || rows == 0) return;
  t->size.columns = columns;
  t->size.rows = rows;
  t->size.cell_width = cell_width;
  t->size.cell_height = cell_height;
  ghostty_terminal_resize(t->term, columns, rows, cell_width, cell_height);
}

void pn_reset(pn_term *t) {
  drop_copy(t);
  ghostty_terminal_reset(t->term);
  t->colors_pending = true;
  drop_overrides_at_ground(t);
  note_colors(t);
}

void pn_set_theme(pn_term *t, const uint32_t *palette) {
  drop_copy(t);
  GhosttyColorRgb indexed[PN_PALETTE_INDEXED];
  for (int i = 0; i < PN_PALETTE_INDEXED; i++) indexed[i] = rgb(palette[i]);
  GhosttyColorRgb foreground = rgb(palette[PN_PALETTE_FOREGROUND]);
  GhosttyColorRgb background = rgb(palette[PN_PALETTE_BACKGROUND]);
  GhosttyColorRgb cursor = rgb(palette[PN_PALETTE_CURSOR]);
  ghostty_terminal_set(t->term, GHOSTTY_TERMINAL_OPT_COLOR_PALETTE, indexed);
  ghostty_terminal_set(t->term, GHOSTTY_TERMINAL_OPT_COLOR_FOREGROUND, &foreground);
  ghostty_terminal_set(t->term, GHOSTTY_TERMINAL_OPT_COLOR_BACKGROUND, &background);
  ghostty_terminal_set(t->term, GHOSTTY_TERMINAL_OPT_COLOR_CURSOR, &cursor);
  t->colors_pending = true;
  drop_overrides_at_ground(t);
  read_colors(t->term, t->colors);
}

pn_bytes pn_take_events(pn_term *t) {
  pn_bytes out;
  buf_clear(&t->out);
  buf_append(&t->out, t->events.data, t->events.len);
  t->events.len = 0;
  out = buf_bytes(&t->out);
  return out;
}

static bool get_mode(pn_term *t, GhosttyMode mode) {
  GhosttyTerminalModeConfig config = {.mode = mode, .value = false};
  ghostty_terminal_get(t->term, GHOSTTY_TERMINAL_DATA_MODE, &config);
  return config.value;
}

bool pn_alternate_screen(pn_term *t) {
  GhosttyTerminalScreen screen = GHOSTTY_TERMINAL_SCREEN_PRIMARY;
  ghostty_terminal_get(t->term, GHOSTTY_TERMINAL_DATA_ACTIVE_SCREEN, &screen);
  return screen == GHOSTTY_TERMINAL_SCREEN_ALTERNATE;
}

bool pn_mouse_tracking(pn_term *t) {
  return get_bool(t->term, GHOSTTY_TERMINAL_DATA_MOUSE_TRACKING);
}

bool pn_bracketed_paste(pn_term *t) {
  return get_mode(t, GHOSTTY_MODE_BRACKETED_PASTE);
}

bool pn_synchronized_output(pn_term *t) {
  return get_mode(t, GHOSTTY_MODE_SYNCHRONIZED_OUTPUT);
}

pn_bytes pn_title(pn_term *t) {
  GhosttyString title = {0};
  buf_clear(&t->out);
  if (ghostty_terminal_get(t->term, GHOSTTY_TERMINAL_DATA_TITLE, &title) == GHOSTTY_SUCCESS) buf_append(&t->out, title.ptr, title.len);
  return buf_bytes(&t->out);
}

// android.view.KeyEvent's KEYCODE_*, which Android keeps forever. KeyHandler in terminal-emulator takes the same keys.
static GhosttyKey key_of(int32_t keycode) {
  switch (keycode) {
    case 4: return GHOSTTY_KEY_ESCAPE;  // KEYCODE_BACK
    case 19: return GHOSTTY_KEY_ARROW_UP;
    case 20: return GHOSTTY_KEY_ARROW_DOWN;
    case 21: return GHOSTTY_KEY_ARROW_LEFT;
    case 22: return GHOSTTY_KEY_ARROW_RIGHT;
    case 23: return GHOSTTY_KEY_ENTER;  // KEYCODE_DPAD_CENTER
    case 61: return GHOSTTY_KEY_TAB;
    case 62: return GHOSTTY_KEY_SPACE;
    case 66: return GHOSTTY_KEY_ENTER;
    case 67: return GHOSTTY_KEY_BACKSPACE;  // KEYCODE_DEL
    case 92: return GHOSTTY_KEY_PAGE_UP;
    case 93: return GHOSTTY_KEY_PAGE_DOWN;
    case 111: return GHOSTTY_KEY_ESCAPE;
    case 112: return GHOSTTY_KEY_DELETE;  // KEYCODE_FORWARD_DEL
    case 120: return GHOSTTY_KEY_PRINT_SCREEN;  // KEYCODE_SYSRQ
    case 121: return GHOSTTY_KEY_PAUSE;  // KEYCODE_BREAK
    case 122: return GHOSTTY_KEY_HOME;
    case 123: return GHOSTTY_KEY_END;
    case 124: return GHOSTTY_KEY_INSERT;
    case 131: return GHOSTTY_KEY_F1;
    case 132: return GHOSTTY_KEY_F2;
    case 133: return GHOSTTY_KEY_F3;
    case 134: return GHOSTTY_KEY_F4;
    case 135: return GHOSTTY_KEY_F5;
    case 136: return GHOSTTY_KEY_F6;
    case 137: return GHOSTTY_KEY_F7;
    case 138: return GHOSTTY_KEY_F8;
    case 139: return GHOSTTY_KEY_F9;
    case 140: return GHOSTTY_KEY_F10;
    case 141: return GHOSTTY_KEY_F11;
    case 142: return GHOSTTY_KEY_F12;
    case 143: return GHOSTTY_KEY_NUM_LOCK;
    case 144: return GHOSTTY_KEY_NUMPAD_0;
    case 145: return GHOSTTY_KEY_NUMPAD_1;
    case 146: return GHOSTTY_KEY_NUMPAD_2;
    case 147: return GHOSTTY_KEY_NUMPAD_3;
    case 148: return GHOSTTY_KEY_NUMPAD_4;
    case 149: return GHOSTTY_KEY_NUMPAD_5;
    case 150: return GHOSTTY_KEY_NUMPAD_6;
    case 151: return GHOSTTY_KEY_NUMPAD_7;
    case 152: return GHOSTTY_KEY_NUMPAD_8;
    case 153: return GHOSTTY_KEY_NUMPAD_9;
    case 154: return GHOSTTY_KEY_NUMPAD_DIVIDE;
    case 155: return GHOSTTY_KEY_NUMPAD_MULTIPLY;
    case 156: return GHOSTTY_KEY_NUMPAD_SUBTRACT;
    case 157: return GHOSTTY_KEY_NUMPAD_ADD;
    case 158: return GHOSTTY_KEY_NUMPAD_DECIMAL;
    case 159: return GHOSTTY_KEY_NUMPAD_COMMA;
    case 160: return GHOSTTY_KEY_NUMPAD_ENTER;
    case 161: return GHOSTTY_KEY_NUMPAD_EQUAL;
    default: return GHOSTTY_KEY_UNIDENTIFIED;
  }
}

static GhosttyMods mods_of(int32_t meta) {
  GhosttyMods mods = 0;
  if (meta & 0x1) mods |= GHOSTTY_MODS_SHIFT;  // META_SHIFT_ON
  if (meta & 0x2) mods |= GHOSTTY_MODS_ALT;  // META_ALT_ON
  if (meta & 0x1000) mods |= GHOSTTY_MODS_CTRL;  // META_CTRL_ON
  if (meta & 0x100000) mods |= GHOSTTY_MODS_CAPS_LOCK;  // META_CAPS_LOCK_ON
  if (meta & 0x200000) mods |= GHOSTTY_MODS_NUM_LOCK;  // META_NUM_LOCK_ON
  return mods;
}

pn_bytes pn_key(pn_term *t, int32_t keycode, int32_t meta) {
  buf_clear(&t->out);
  GhosttyKey key = key_of(keycode);
  GhosttyMods mods = mods_of(meta);
  if (key == GHOSTTY_KEY_UNIDENTIFIED) return buf_bytes(&t->out);
  // A plain space is the keyboard's text, not a key: it goes through input, where it can combine.
  if (key == GHOSTTY_KEY_SPACE && !(mods & GHOSTTY_MODS_CTRL)) return buf_bytes(&t->out);
  uint8_t out[128];
  size_t written = 0;
  ghostty_key_encoder_set_from_terminal(t->encoder, t->term);
  ghostty_key_event_set_action(t->key_event, GHOSTTY_KEY_ACTION_PRESS);
  ghostty_key_event_set_key(t->key_event, key);
  ghostty_key_event_set_mods(t->key_event, mods);
  ghostty_key_event_set_consumed_mods(t->key_event, 0);
  ghostty_key_event_set_utf8(t->key_event, (GhosttyString){0});
  ghostty_key_event_set_unshifted_codepoint(t->key_event, key == GHOSTTY_KEY_SPACE ? ' ' : 0);
  if (ghostty_key_encoder_encode(t->encoder, t->key_event, out, sizeof(out), &written) == GHOSTTY_SUCCESS) buf_append(&t->out, out, written);
  return buf_bytes(&t->out);
}

static GhosttyTerminal make_copy(pn_term *t) {
  uint8_t *snapshot = NULL;
  size_t snapshot_len = 0;
  if (ghostty_snapshot_encode_alloc(t->term, NULL, &snapshot, &snapshot_len) != GHOSTTY_SUCCESS) return NULL;
  GhosttySnapshotDecoder decoder = NULL;
  GhosttyTerminal copy = NULL;
  if (ghostty_snapshot_decoder_new_buf(NULL, &decoder, snapshot, snapshot_len) == GHOSTTY_SUCCESS) {
    uint64_t none = 0;
    ghostty_snapshot_decoder_set(decoder, GHOSTTY_SNAPSHOT_DECODER_OPT_KITTY_IMAGE_STORAGE_LIMIT, &none);
    if (ghostty_snapshot_decoder_decode(decoder, &copy) != GHOSTTY_SUCCESS) copy = NULL;
  }
  if (decoder) ghostty_snapshot_decoder_free(decoder);
  ghostty_free(NULL, snapshot, snapshot_len);
  if (!copy) return NULL;
  // CAN ends whatever sequence the copy restored half-written. 1049l leaves the alternate screen however it was entered.
  static const uint8_t leave[] = "\x18\x1b[?1049l";
  ghostty_terminal_vt_write(copy, leave, sizeof(leave) - 1);
  return copy;
}

// The terminal holding the screen to read, or NULL. The library only reads the active screen, so with the alternate
// showing the primary is read from a copy that has left it, which leaves the live terminal alone.
static GhosttyTerminal read_terminal(pn_term *t, bool main) {
  if (!main || !pn_alternate_screen(t)) return t->term;
  if (!t->copy) t->copy = make_copy(t);
  return t->copy;
}

void pn_drop_copy(pn_term *t) {
  drop_copy(t);
}

// Appends [term]'s text, or only [selection]'s if there is one, as the user would copy it: wrapped lines joined and
// line ends trimmed.
static void format_plain(GhosttyTerminal term, const GhosttySelection *selection, buf *out) {
  GhosttyFormatter formatter = NULL;
  if (ghostty_formatter_terminal_new(NULL, &formatter, term) != GHOSTTY_SUCCESS) return;
  GhosttyFormatterFormat emit = GHOSTTY_FORMATTER_FORMAT_PLAIN;
  bool on = true;
  uint8_t *text = NULL;
  size_t text_len = 0;
  if (ghostty_formatter_set(formatter, GHOSTTY_FORMATTER_OPT_EMIT, &emit) == GHOSTTY_SUCCESS &&
      ghostty_formatter_set(formatter, GHOSTTY_FORMATTER_OPT_UNWRAP, &on) == GHOSTTY_SUCCESS &&
      ghostty_formatter_set(formatter, GHOSTTY_FORMATTER_OPT_TRIM, &on) == GHOSTTY_SUCCESS &&
      (!selection || ghostty_formatter_set(formatter, GHOSTTY_FORMATTER_OPT_SELECTION, selection) == GHOSTTY_SUCCESS) &&
      ghostty_formatter_format_alloc(formatter, NULL, &text, &text_len) == GHOSTTY_SUCCESS) {
    buf_append(out, text, text_len);
    ghostty_free(NULL, text, text_len);
  }
  ghostty_formatter_free(formatter);
}

pn_bytes pn_transcript(pn_term *t, bool main) {
  buf_clear(&t->out);
  GhosttyTerminal term = read_terminal(t, main);
  if (term) format_plain(term, NULL, &t->out);
  return buf_bytes(&t->out);
}

int32_t pn_scrollback_rows(pn_term *t, bool main) {
  GhosttyTerminal term = read_terminal(t, main);
  size_t rows = 0;
  if (term) ghostty_terminal_get(term, GHOSTTY_TERMINAL_DATA_SCROLLBACK_ROWS, &rows);
  return rows > INT32_MAX ? INT32_MAX : (int32_t)rows;
}

// The first cell of screen row [y], counting from the oldest; false past the end.
static bool row_start(GhosttyTerminal term, uint32_t y, GhosttyGridRef *ref, GhosttyRow *row) {
  GhosttyPoint point = {.tag = GHOSTTY_POINT_TAG_SCREEN};
  point.value.coordinate.x = 0;
  point.value.coordinate.y = y;
  memset(ref, 0, sizeof(*ref));
  if (ghostty_terminal_grid_ref(term, point, ref) != GHOSTTY_SUCCESS) return false;
  return ghostty_grid_ref_row(ref, row) == GHOSTTY_SUCCESS;
}

static void row_text(const GhosttyGridRef *start, uint16_t columns, bool wraps, buf *text) {
  GhosttyGridRef ref = *start;
  size_t printed = 0;
  text->len = 0;
  for (uint16_t x = 0; x < columns; x++) {
    // Moving along the row is the ref's own field: a lookup per cell walks the page list each time.
    ref.x = x;
    GhosttyCell cell = 0;
    if (ghostty_grid_ref_cell(&ref, &cell) != GHOSTTY_SUCCESS) break;
    GhosttyCellWide wide = GHOSTTY_CELL_WIDE_NARROW;
    ghostty_cell_get(cell, GHOSTTY_CELL_DATA_WIDE, &wide);
    if (wide == GHOSTTY_CELL_WIDE_SPACER_TAIL || wide == GHOSTTY_CELL_WIDE_SPACER_HEAD) continue;
    uint32_t cps[MAX_GRAPHEME];
    size_t n = 0;
    if (ghostty_grid_ref_graphemes(&ref, cps, MAX_GRAPHEME, &n) != GHOSTTY_SUCCESS) {
      n = 1;
      cps[0] = 0;
      ghostty_cell_get(cell, GHOSTTY_CELL_DATA_CODEPOINT, &cps[0]);
    }
    if (n == 0) {
      buf_utf8(text, ' ');
      continue;
    }
    for (size_t i = 0; i < n; i++) buf_utf8(text, cps[i]);
    printed = text->len;
  }
  // Trailing blanks are only cells, unless the row wraps on into the next.
  if (!wraps) text->len = printed;
}

pn_bytes pn_rows(pn_term *t, bool main) {
  buf_clear(&t->out);
  GhosttyTerminal term = read_terminal(t, main);
  if (!term) return buf_bytes(&t->out);
  size_t total = 0;
  uint16_t columns = 0;
  ghostty_terminal_get(term, GHOSTTY_TERMINAL_DATA_TOTAL_ROWS, &total);
  ghostty_terminal_get(term, GHOSTTY_TERMINAL_DATA_COLS, &columns);
  buf text = {0};
  for (size_t y = 0; y < total && y <= UINT32_MAX; y++) {
    GhosttyGridRef ref;
    GhosttyRow row = 0;
    if (!row_start(term, (uint32_t)y, &ref, &row)) break;
    bool wraps = false;
    ghostty_row_get(row, GHOSTTY_ROW_DATA_WRAP, &wraps);
    row_text(&ref, columns, wraps, &text);
    uint8_t flag = wraps;
    if (!buf_append(&t->out, &flag, 1) || !buf_u32(&t->out, (uint32_t)text.len) || !buf_append(&t->out, text.data, text.len)) break;
  }
  free(text.data);
  return buf_bytes(&t->out);
}

pn_bytes pn_links(pn_term *t, bool main) {
  buf_clear(&t->out);
  GhosttyTerminal term = read_terminal(t, main);
  if (!term) return buf_bytes(&t->out);
  size_t total = 0, scrollback = 0;
  uint16_t columns = 0;
  ghostty_terminal_get(term, GHOSTTY_TERMINAL_DATA_TOTAL_ROWS, &total);
  ghostty_terminal_get(term, GHOSTTY_TERMINAL_DATA_SCROLLBACK_ROWS, &scrollback);
  ghostty_terminal_get(term, GHOSTTY_TERMINAL_DATA_COLS, &columns);
  // The link before, which a run of cells continues: across a wrap too.
  uint8_t previous[MAX_URL_BYTES], url[MAX_URL_BYTES];
  size_t previous_len = 0;
  for (size_t y = 0; y < total && y <= UINT32_MAX; y++) {
    GhosttyGridRef ref;
    GhosttyRow row = 0;
    if (!row_start(term, (uint32_t)y, &ref, &row)) break;
    bool has_links = false, wraps = false;
    ghostty_row_get(row, GHOSTTY_ROW_DATA_HYPERLINK, &has_links);
    ghostty_row_get(row, GHOSTTY_ROW_DATA_WRAP, &wraps);
    for (uint16_t x = 0; has_links && x < columns; x++) {
      ref.x = x;
      size_t len = 0;
      if (ghostty_grid_ref_hyperlink_uri(&ref, url, sizeof(url), &len) != GHOSTTY_SUCCESS) len = 0;
      if (len > 0 && (len != previous_len || memcmp(url, previous, len) != 0)) {
        int64_t at = (int64_t)y - (int64_t)scrollback;
        if (!buf_u32(&t->out, (uint32_t)(int32_t)at) || !buf_u32(&t->out, x) || !buf_u32(&t->out, (uint32_t)len) || !buf_append(&t->out, url, len)) return buf_bytes(&t->out);
      }
      memcpy(previous, url, len);
      previous_len = len;
    }
    if (!wraps) previous_len = 0;
  }
  return buf_bytes(&t->out);
}

// Writes into a caller's buffer, which it never passes.
typedef struct {
  uint8_t *data;
  size_t cap;
  size_t at;
} packer;

static bool pack_fits(const packer *p, size_t n) {
  return n <= p->cap - p->at;
}

static void put_u8(packer *p, uint8_t v) {
  p->data[p->at++] = v;
}

static void put_u16(packer *p, uint16_t v) {
  put_u8(p, (uint8_t)v);
  put_u8(p, (uint8_t)(v >> 8));
}

static void put_u32(packer *p, uint32_t v) {
  put_u16(p, (uint16_t)v);
  put_u16(p, (uint16_t)(v >> 16));
}

static void set_u16(uint8_t *at, uint16_t v) {
  at[0] = (uint8_t)v;
  at[1] = (uint8_t)(v >> 8);
}

static uint32_t saturate_u32(uint64_t v) {
  return v > UINT32_MAX ? UINT32_MAX : (uint32_t)v;
}

// The cell's code points, up to the frame's limit, in [t]'s own space: the library only writes them out whole.
static uint8_t cell_graphemes(pn_term *t) {
  uint32_t len = 0;
  ghostty_render_state_row_cells_get(t->render_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_GRAPHEMES_LEN, &len);
  if (len == 0) return 0;
  if (len > t->graphemes_cap) {
    uint32_t *more = realloc(t->graphemes, sizeof(uint32_t) * len);
    if (!more) return 0;
    t->graphemes = more;
    t->graphemes_cap = len;
  }
  GhosttyCodepointBuffer graphemes = {.ptr = t->graphemes, .cap = len};
  if (ghostty_render_state_row_cells_get(t->render_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_GRAPHEMES_BUF, &graphemes) != GHOSTTY_SUCCESS) return 0;
  return len > PN_FRAME_MAX_CODE_POINTS ? PN_FRAME_MAX_CODE_POINTS : (uint8_t)len;
}

static uint32_t cell_foreground(pn_term *t) {
  GhosttyColorRgb c;
  if (ghostty_render_state_row_cells_get(t->render_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_FG_COLOR, &c) != GHOSTTY_SUCCESS) return 0;
  return argb(c);
}

static uint8_t cell_attributes(const GhosttyStyle *style, bool styled, bool link) {
  uint8_t attrs = link ? PN_CELL_UNDERLINE : 0;
  if (!styled) return attrs;
  // A blinking cell shows as bold: Termux's renderer does the same, and nothing here blinks.
  GhosttyStyleFlags flags = style->flags;
  if (flags & (GHOSTTY_STYLE_FLAG_BOLD | GHOSTTY_STYLE_FLAG_BLINK)) attrs |= PN_CELL_BOLD;
  if (flags & GHOSTTY_STYLE_FLAG_ITALIC) attrs |= PN_CELL_ITALIC;
  if (flags & GHOSTTY_STYLE_FLAG_FAINT) attrs |= PN_CELL_FAINT;
  if (flags & GHOSTTY_STYLE_FLAG_INVERSE) attrs |= PN_CELL_INVERSE;
  if (flags & GHOSTTY_STYLE_FLAG_INVISIBLE) attrs |= PN_CELL_INVISIBLE;
  if (flags & GHOSTTY_STYLE_FLAG_STRIKETHROUGH) attrs |= PN_CELL_STRIKE;
  if (GHOSTTY_STYLE_UNDERLINE(*style) != GHOSTTY_SGR_UNDERLINE_NONE) attrs |= PN_CELL_UNDERLINE;
  return attrs;
}

// Packs the iterator's row, whose head fits; false if it was cut short for lack of room.
static bool pack_row(pn_term *t, packer *p, uint16_t y, uint16_t columns) {
  GhosttyRenderStateRowSelection selected = GHOSTTY_INIT_SIZED(GhosttyRenderStateRowSelection);
  bool has_selection = ghostty_render_state_row_get(t->render_rows, GHOSTTY_RENDER_STATE_ROW_DATA_SELECTION, &selected) == GHOSTTY_SUCCESS;
  put_u16(p, y);
  uint8_t *cell_count = p->data + p->at;
  put_u16(p, 0);
  put_u16(p, has_selection ? selected.start_x : PN_FRAME_NOT_SELECTED);
  put_u16(p, has_selection ? selected.end_x : PN_FRAME_NOT_SELECTED);
  if (ghostty_render_state_row_get(t->render_rows, GHOSTTY_RENDER_STATE_ROW_DATA_CELLS, &t->render_cells) != GHOSTTY_SUCCESS) return true;

  uint16_t cells = 0;
  bool whole = true;
  while (cells < columns && ghostty_render_state_row_cells_next(t->render_cells)) {
    uint8_t n = cell_graphemes(t);
    if (!pack_fits(p, PN_FRAME_CELL_BYTES + (size_t)n * 4)) {
      whole = false;
      break;
    }
    GhosttyCell raw = 0;
    GhosttyCellWide wide = GHOSTTY_CELL_WIDE_NARROW;
    bool link = false, styled = false;
    ghostty_render_state_row_cells_get(t->render_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_RAW, &raw);
    ghostty_cell_get(raw, GHOSTTY_CELL_DATA_WIDE, &wide);
    ghostty_cell_get(raw, GHOSTTY_CELL_DATA_HAS_HYPERLINK, &link);
    ghostty_render_state_row_cells_get(t->render_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_HAS_STYLING, &styled);
    GhosttyStyle style = {0};
    if (styled && ghostty_render_state_row_cells_get(t->render_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_STYLE, &style) != GHOSTTY_SUCCESS) styled = false;
    GhosttyColorRgb back;
    bool has_back = ghostty_render_state_row_cells_get(t->render_cells, GHOSTTY_RENDER_STATE_ROW_CELLS_DATA_BG_COLOR, &back) == GHOSTTY_SUCCESS;

    put_u32(p, cell_foreground(t));
    put_u32(p, has_back ? argb(back) : 0);
    put_u8(p, cell_attributes(&style, styled, link));
    put_u8(p, wide == GHOSTTY_CELL_WIDE_WIDE ? 1 : wide == GHOSTTY_CELL_WIDE_NARROW ? 0 : 2);
    put_u8(p, n);
    for (uint8_t i = 0; i < n; i++) {
      uint32_t cp = t->graphemes[i];
      // Kotlin's Character.toChars throws on anything else.
      put_u32(p, cp > 0x10ffff || (cp >= 0xd800 && cp <= 0xdfff) ? 0xfffd : cp);
    }
    cells++;
  }
  set_u16(cell_count, cells);
  return whole;
}

static void mark_every_row_dirty(pn_term *t) {
  if (ghostty_render_state_get(t->render, GHOSTTY_RENDER_STATE_DATA_ROW_ITERATOR, &t->render_rows) != GHOSTTY_SUCCESS) return;
  bool dirty = true;
  while (ghostty_render_state_row_iterator_next(t->render_rows)) {
    ghostty_render_state_row_set(t->render_rows, GHOSTTY_RENDER_STATE_ROW_OPT_DIRTY, &dirty);
  }
}

static bool selection_point(pn_term *t, const GhosttyGridRef *ref, size_t scrollback, int32_t *row, int32_t *column) {
  GhosttyPointCoordinate at;
  if (ghostty_terminal_point_from_grid_ref(t->term, ref, GHOSTTY_POINT_TAG_SCREEN, &at) != GHOSTTY_SUCCESS) return false;
  *row = (int32_t)((int64_t)at.y - (int64_t)scrollback);
  *column = at.x;
  return true;
}

// The selection's first and last cells in reading order; false for none.
static bool selection_bounds(pn_term *t, int32_t *bounds) {
  GhosttySelection selection = {0};
  if (ghostty_terminal_get(t->term, GHOSTTY_TERMINAL_DATA_SELECTION, &selection) != GHOSTTY_SUCCESS) return false;
  GhosttySelectionOrder order = GHOSTTY_SELECTION_ORDER_FORWARD;
  ghostty_terminal_selection_order(t->term, &selection, &order);
  size_t scrollback = 0;
  ghostty_terminal_get(t->term, GHOSTTY_TERMINAL_DATA_SCROLLBACK_ROWS, &scrollback);
  bool reversed = order == GHOSTTY_SELECTION_ORDER_REVERSE;
  return selection_point(t, reversed ? &selection.end : &selection.start, scrollback, &bounds[0], &bounds[1]) &&
         selection_point(t, reversed ? &selection.start : &selection.end, scrollback, &bounds[2], &bounds[3]);
}

size_t pn_render(pn_term *t, uint8_t *dst, size_t cap, bool full) {
  if (cap < PN_FRAME_HEADER_BYTES) return 0;
  if (!t->held) ghostty_render_state_update(t->render, t->term);

  uint16_t columns = 0, rows = 0;
  GhosttyRenderStateDirty dirty = GHOSTTY_RENDER_STATE_DIRTY_FALSE;
  ghostty_render_state_get(t->render, GHOSTTY_RENDER_STATE_DATA_COLS, &columns);
  ghostty_render_state_get(t->render, GHOSTTY_RENDER_STATE_DATA_ROWS, &rows);
  ghostty_render_state_get(t->render, GHOSTTY_RENDER_STATE_DATA_DIRTY, &dirty);
  if (full || dirty == GHOSTTY_RENDER_STATE_DIRTY_FULL || columns != t->packed_columns || rows != t->packed_rows) {
    mark_every_row_dirty(t);
    // Or the next call, after a frame with no room for them all, would start over.
    GhosttyRenderStateDirty partial = GHOSTTY_RENDER_STATE_DIRTY_PARTIAL;
    ghostty_render_state_set(t->render, GHOSTTY_RENDER_STATE_OPT_DIRTY, &partial);
  }
  t->packed_columns = columns;
  t->packed_rows = rows;

  GhosttyRenderStateColors colors = GHOSTTY_INIT_SIZED(GhosttyRenderStateColors);
  ghostty_render_state_get(t->render, GHOSTTY_RENDER_STATE_DATA_COLORS, &colors);

  packer p = {dst, cap, PN_FRAME_HEADER_BYTES};
  uint16_t packed = 0;
  bool more = false;
  if (ghostty_render_state_get(t->render, GHOSTTY_RENDER_STATE_DATA_ROW_ITERATOR, &t->render_rows) == GHOSTTY_SUCCESS) {
    uint16_t y = 0;
    bool clean = false;
    while (ghostty_render_state_row_iterator_next_dirty(t->render_rows, &y)) {
      if (!pack_fits(&p, PN_FRAME_ROW_BYTES)) {
        more = packed > 0;
        break;
      }
      size_t row_start = p.at;
      if (!pack_row(t, &p, y, columns)) {
        more = true;
        // Rows before it go first, and it comes whole in the next frame; alone in a frame it can never fit, so it stays cut.
        if (packed > 0) {
          p.at = row_start;
          break;
        }
      }
      packed++;
      ghostty_render_state_row_set(t->render_rows, GHOSTTY_RENDER_STATE_ROW_OPT_DIRTY, &clean);
      if (more) break;
    }
  }
  if (!more) {
    GhosttyRenderStateDirty none = GHOSTTY_RENDER_STATE_DIRTY_FALSE;
    ghostty_render_state_set(t->render, GHOSTTY_RENDER_STATE_OPT_DIRTY, &none);
  }

  bool cursor_visible = false, cursor_blinking = false, cursor_here = false;
  uint16_t cursor_column = 0, cursor_row = 0;
  GhosttyCursorStyle cursor_style = GHOSTTY_CURSOR_STYLE_BLOCK;
  ghostty_render_state_get(t->render, GHOSTTY_RENDER_STATE_DATA_CURSOR_VISIBLE, &cursor_visible);
  ghostty_render_state_get(t->render, GHOSTTY_RENDER_STATE_DATA_CURSOR_BLINKING, &cursor_blinking);
  ghostty_render_state_get(t->render, GHOSTTY_RENDER_STATE_DATA_CURSOR_VISUAL_STYLE, &cursor_style);
  ghostty_render_state_get(t->render, GHOSTTY_RENDER_STATE_DATA_CURSOR_VIEWPORT_HAS_VALUE, &cursor_here);
  if (cursor_here) {
    ghostty_render_state_get(t->render, GHOSTTY_RENDER_STATE_DATA_CURSOR_VIEWPORT_X, &cursor_column);
    ghostty_render_state_get(t->render, GHOSTTY_RENDER_STATE_DATA_CURSOR_VIEWPORT_Y, &cursor_row);
  }
  GhosttyTerminalScrollbar scrollbar = {0};
  ghostty_terminal_get(t->term, GHOSTTY_TERMINAL_DATA_SCROLLBAR, &scrollbar);
  int32_t selection[4] = {0};
  bool selected = selection_bounds(t, selection);

  // The library swaps the defaults under reverse video, where the Termux renderer's way, which this frame's reader
  // follows, swaps each cell's colours whatever they are.
  bool reverse = get_mode(t, GHOSTTY_MODE_REVERSE_COLORS);
  GhosttyColorRgb foreground = reverse ? colors.background : colors.foreground;
  GhosttyColorRgb background = reverse ? colors.foreground : colors.background;

  uint8_t flags = 0;
  if (more) flags |= PN_FRAME_MORE;
  if (cursor_visible) flags |= PN_FRAME_CURSOR_VISIBLE;
  if (cursor_blinking) flags |= PN_FRAME_CURSOR_BLINKING;
  if (reverse) flags |= PN_FRAME_REVERSE;
  if (selected) flags |= PN_FRAME_SELECTION;

  packer h = {dst, cap, 0};
  put_u16(&h, columns);
  put_u16(&h, rows);
  put_u8(&h, flags);
  put_u8(&h, (uint8_t)cursor_style);
  put_u16(&h, packed);
  put_u32(&h, cursor_here ? cursor_column : UINT32_MAX);
  put_u32(&h, cursor_here ? cursor_row : UINT32_MAX);
  put_u32(&h, argb(foreground));
  put_u32(&h, argb(background));
  put_u32(&h, colors.cursor_has_value ? argb(colors.cursor) : argb(foreground));
  put_u32(&h, saturate_u32(scrollbar.total));
  put_u32(&h, saturate_u32(scrollbar.offset));
  put_u32(&h, saturate_u32(scrollbar.len));
  for (int i = 0; i < 4; i++) put_u32(&h, (uint32_t)selection[i]);
  return p.at;
}

void pn_end_hold(pn_term *t) {
  if (!t->held) return;
  GhosttyTerminalModeConfig mode = {.mode = GHOSTTY_MODE_SYNCHRONIZED_OUTPUT, .value = false};
  ghostty_terminal_set(t->term, GHOSTTY_TERMINAL_OPT_MODE, &mode);
  t->held = false;
}

void pn_scroll(pn_term *t, int32_t rows) {
  GhosttyTerminalScrollViewport scroll = {.tag = GHOSTTY_TERMINAL_SCROLL_VIEWPORT_DELTA};
  scroll.value.delta = rows;
  ghostty_terminal_scroll_viewport(t->term, scroll);
}

void pn_scroll_to_bottom(pn_term *t) {
  GhosttyTerminalScrollViewport scroll = {.tag = GHOSTTY_TERMINAL_SCROLL_VIEWPORT_BOTTOM};
  ghostty_terminal_scroll_viewport(t->term, scroll);
}

void pn_scroll_to_prompt(pn_term *t, int32_t delta) {
  GhosttyTerminalScrollViewport scroll = {.tag = GHOSTTY_TERMINAL_SCROLL_VIEWPORT_DELTA_PROMPT};
  scroll.value.delta_prompt = delta;
  ghostty_terminal_scroll_viewport(t->term, scroll);
}

static int32_t clamp_column(pn_term *t, int32_t column) {
  uint16_t columns = 1;
  ghostty_terminal_get(t->term, GHOSTTY_TERMINAL_DATA_COLS, &columns);
  if (column < 0) return 0;
  return column >= columns ? columns - 1 : column;
}

// [tag]'s row and column; false if it isn't there.
static bool cell_ref(pn_term *t, GhosttyPointTag tag, int64_t row, int32_t column, GhosttyGridRef *ref) {
  if (row < 0 || row > UINT32_MAX) return false;
  GhosttyPoint point = {.tag = tag};
  point.value.coordinate.x = (uint16_t)clamp_column(t, column);
  point.value.coordinate.y = (uint32_t)row;
  memset(ref, 0, sizeof(*ref));
  return ghostty_terminal_grid_ref(t->term, point, ref) == GHOSTTY_SUCCESS;
}

bool pn_select(pn_term *t, int32_t start_row, int32_t start_column, int32_t end_row, int32_t end_column) {
  size_t scrollback = 0;
  ghostty_terminal_get(t->term, GHOSTTY_TERMINAL_DATA_SCROLLBACK_ROWS, &scrollback);
  GhosttySelection selection = {0};
  if (!cell_ref(t, GHOSTTY_POINT_TAG_SCREEN, (int64_t)scrollback + start_row, start_column, &selection.start)) return false;
  if (!cell_ref(t, GHOSTTY_POINT_TAG_SCREEN, (int64_t)scrollback + end_row, end_column, &selection.end)) return false;
  return ghostty_terminal_set(t->term, GHOSTTY_TERMINAL_OPT_SELECTION, &selection) == GHOSTTY_SUCCESS;
}

bool pn_select_word(pn_term *t, int32_t row, int32_t column) {
  static const uint32_t blanks[] = {0, ' ', '\t', 0xa0};
  GhosttyTerminalSelectWordOptions options = GHOSTTY_INIT_SIZED(GhosttyTerminalSelectWordOptions);
  if (!cell_ref(t, GHOSTTY_POINT_TAG_VIEWPORT, row, column, &options.ref)) return false;
  options.boundary_codepoints = blanks;
  options.boundary_codepoints_len = sizeof(blanks) / sizeof(blanks[0]);
  GhosttySelection selection = {0};
  if (ghostty_terminal_select_word(t->term, &options, &selection) != GHOSTTY_SUCCESS) {
    selection.start = options.ref;
    selection.end = options.ref;
  }
  return ghostty_terminal_set(t->term, GHOSTTY_TERMINAL_OPT_SELECTION, &selection) == GHOSTTY_SUCCESS;
}

void pn_clear_selection(pn_term *t) {
  ghostty_terminal_set(t->term, GHOSTTY_TERMINAL_OPT_SELECTION, NULL);
}

pn_bytes pn_selection_text(pn_term *t) {
  buf_clear(&t->out);
  GhosttySelection selection = {0};
  if (ghostty_terminal_get(t->term, GHOSTTY_TERMINAL_DATA_SELECTION, &selection) == GHOSTTY_SUCCESS) format_plain(t->term, &selection, &t->out);
  return buf_bytes(&t->out);
}

pn_bytes pn_hyperlink_at(pn_term *t, int32_t row, int32_t column) {
  buf_clear(&t->out);
  GhosttyGridRef ref;
  if (!cell_ref(t, GHOSTTY_POINT_TAG_VIEWPORT, row, column, &ref)) return buf_bytes(&t->out);
  uint8_t url[MAX_URL_BYTES];
  size_t len = 0;
  if (ghostty_grid_ref_hyperlink_uri(&ref, url, sizeof(url), &len) == GHOSTTY_SUCCESS) buf_append(&t->out, url, len);
  return buf_bytes(&t->out);
}

pn_bytes pn_mouse(pn_term *t, int32_t action, int32_t button, float x, float y, int32_t meta) {
  buf_clear(&t->out);
  if (action < 0 || action > 2 || button < 0 || button > 11) return buf_bytes(&t->out);
  // The encoder divides by these.
  GhosttyMouseEncoderSize size = GHOSTTY_INIT_SIZED(GhosttyMouseEncoderSize);
  size.cell_width = t->size.cell_width ? t->size.cell_width : 1;
  size.cell_height = t->size.cell_height ? t->size.cell_height : 1;
  size.screen_width = size.cell_width * t->size.columns;
  size.screen_height = size.cell_height * t->size.rows;
  ghostty_mouse_encoder_set_from_terminal(t->mouse_encoder, t->term);
  ghostty_mouse_encoder_set(t->mouse_encoder, GHOSTTY_MOUSE_ENCODER_OPT_SIZE, &size);
  bool pressed = button != 0;
  ghostty_mouse_encoder_set(t->mouse_encoder, GHOSTTY_MOUSE_ENCODER_OPT_ANY_BUTTON_PRESSED, &pressed);
  ghostty_mouse_event_set_action(t->mouse_event, (GhosttyMouseAction)action);
  if (button == 0) ghostty_mouse_event_clear_button(t->mouse_event);
  else ghostty_mouse_event_set_button(t->mouse_event, (GhosttyMouseButton)button);
  ghostty_mouse_event_set_mods(t->mouse_event, mods_of(meta));
  GhosttyMousePosition position = {x, y};
  ghostty_mouse_event_set_position(t->mouse_event, position);
  uint8_t out[128];
  size_t written = 0;
  if (ghostty_mouse_encoder_encode(t->mouse_encoder, t->mouse_event, out, sizeof(out), &written) == GHOSTTY_SUCCESS) buf_append(&t->out, out, written);
  return buf_bytes(&t->out);
}
