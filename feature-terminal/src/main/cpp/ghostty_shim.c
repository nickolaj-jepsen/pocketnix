#include "ghostty_internal.h"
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

bool pn_buf_append(buf *b, const void *data, size_t len) {
  if (!buf_reserve(b, len)) return false;
  if (len) memcpy(b->data + b->len, data, len);
  b->len += len;
  return true;
}

static bool buf_u32(buf *b, uint32_t v) {
  uint8_t le[4] = {(uint8_t)v, (uint8_t)(v >> 8), (uint8_t)(v >> 16), (uint8_t)(v >> 24)};
  return pn_buf_append(b, le, sizeof(le));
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
  pn_buf_append(b, u, n);
}

// Empties [b] for a next answer; one big answer's memory doesn't stay with an idle terminal.
void pn_buf_clear(buf *b) {
  b->len = 0;
  if (b->cap > KEPT_BUFFER_BYTES) {
    free(b->data);
    *b = (buf){0};
  }
}

pn_bytes pn_buf_bytes(const buf *b) {
  pn_bytes out = {b->data, b->len};
  return out;
}

static void event(pn_term *t, uint8_t kind, const void *a, size_t a_len, const void *b, size_t b_len) {
  size_t size = 1 + 4 + a_len + b_len;
  if (a_len > MAX_EVENTS_BYTES || b_len > MAX_EVENTS_BYTES || t->events.len + size > MAX_EVENTS_BYTES) return;
  if (!buf_reserve(&t->events, size)) return;
  pn_buf_append(&t->events, &kind, 1);
  buf_u32(&t->events, (uint32_t)(a_len + b_len));
  pn_buf_append(&t->events, a, a_len);
  pn_buf_append(&t->events, b, b_len);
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
  if (buf_u32(&head, (uint32_t)n->title.len) && pn_buf_append(&head, n->title.ptr, n->title.len)) {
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

uint32_t pn_argb(GhosttyColorRgb c) {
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
  for (int i = 0; i < PN_PALETTE_INDEXED; i++) out[i] = pn_argb(indexed[i]);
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
  pn_buf_clear(&t->out);
  pn_buf_append(&t->out, t->events.data, t->events.len);
  t->events.len = 0;
  out = pn_buf_bytes(&t->out);
  return out;
}

bool pn_get_mode(pn_term *t, GhosttyMode mode) {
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
  return pn_get_mode(t, GHOSTTY_MODE_BRACKETED_PASTE);
}

bool pn_synchronized_output(pn_term *t) {
  return pn_get_mode(t, GHOSTTY_MODE_SYNCHRONIZED_OUTPUT);
}

pn_bytes pn_title(pn_term *t) {
  GhosttyString title = {0};
  pn_buf_clear(&t->out);
  if (ghostty_terminal_get(t->term, GHOSTTY_TERMINAL_DATA_TITLE, &title) == GHOSTTY_SUCCESS) pn_buf_append(&t->out, title.ptr, title.len);
  return pn_buf_bytes(&t->out);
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
    pn_buf_append(out, text, text_len);
    ghostty_free(NULL, text, text_len);
  }
  ghostty_formatter_free(formatter);
}

pn_bytes pn_transcript(pn_term *t, bool main) {
  pn_buf_clear(&t->out);
  GhosttyTerminal term = read_terminal(t, main);
  if (term) format_plain(term, NULL, &t->out);
  return pn_buf_bytes(&t->out);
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
  pn_buf_clear(&t->out);
  GhosttyTerminal term = read_terminal(t, main);
  if (!term) return pn_buf_bytes(&t->out);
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
    if (!pn_buf_append(&t->out, &flag, 1) || !buf_u32(&t->out, (uint32_t)text.len) || !pn_buf_append(&t->out, text.data, text.len)) break;
  }
  free(text.data);
  return pn_buf_bytes(&t->out);
}

pn_bytes pn_links(pn_term *t, bool main) {
  pn_buf_clear(&t->out);
  GhosttyTerminal term = read_terminal(t, main);
  if (!term) return pn_buf_bytes(&t->out);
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
        if (!buf_u32(&t->out, (uint32_t)(int32_t)at) || !buf_u32(&t->out, x) || !buf_u32(&t->out, (uint32_t)len) || !pn_buf_append(&t->out, url, len)) return pn_buf_bytes(&t->out);
      }
      memcpy(previous, url, len);
      previous_len = len;
    }
    if (!wraps) previous_len = 0;
  }
  return pn_buf_bytes(&t->out);
}

void pn_scroll(pn_term *t, int32_t rows) {
  GhosttyTerminalScrollViewport scroll = {.tag = GHOSTTY_TERMINAL_SCROLL_VIEWPORT_DELTA};
  scroll.value.delta = rows;
  ghostty_terminal_scroll_viewport(t->term, scroll);
}

bool pn_scroll_to_bottom(pn_term *t) {
  bool following = false;
  ghostty_terminal_get(t->term, GHOSTTY_TERMINAL_DATA_VIEWPORT_ACTIVE, &following);
  GhosttySelection selection = {0};
  if (following || ghostty_terminal_get(t->term, GHOSTTY_TERMINAL_DATA_SELECTION, &selection) == GHOSTTY_SUCCESS) return false;
  GhosttyTerminalScrollViewport scroll = {.tag = GHOSTTY_TERMINAL_SCROLL_VIEWPORT_BOTTOM};
  return ghostty_terminal_scroll_viewport(t->term, scroll) == GHOSTTY_SUCCESS;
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
  pn_buf_clear(&t->out);
  GhosttySelection selection = {0};
  if (ghostty_terminal_get(t->term, GHOSTTY_TERMINAL_DATA_SELECTION, &selection) == GHOSTTY_SUCCESS) format_plain(t->term, &selection, &t->out);
  return pn_buf_bytes(&t->out);
}

pn_bytes pn_hyperlink_at(pn_term *t, int32_t row, int32_t column) {
  pn_buf_clear(&t->out);
  GhosttyGridRef ref;
  if (!cell_ref(t, GHOSTTY_POINT_TAG_VIEWPORT, row, column, &ref)) return pn_buf_bytes(&t->out);
  uint8_t url[MAX_URL_BYTES];
  size_t len = 0;
  if (ghostty_grid_ref_hyperlink_uri(&ref, url, sizeof(url), &len) == GHOSTTY_SUCCESS) pn_buf_append(&t->out, url, len);
  return pn_buf_bytes(&t->out);
}
