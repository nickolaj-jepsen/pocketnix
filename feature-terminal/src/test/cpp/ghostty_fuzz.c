// libFuzzer over ghostty_shim.c (nix/ghostty-fuzz.nix): guest output is untrusted, and a native fault powers off the VM.
// The input is the terminal's output, whole, so a corpus of escape sequences seeds it as it is; the bytes that end
// each batch also choose what the app does between batches.
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include "ghostty_shim.h"

void __sanitizer_cov_pcs_init(const uintptr_t *start, const uintptr_t *stop);
extern uintptr_t __start___sancov_pcs1[], __stop___sancov_pcs1[];

// Zig's counters share clang's section, so libFuzzer has them, but its PC table is one word per counter under a section
// name of its own: libFuzzer wants a PC and flags, and refuses to start unless the tables add up to the counters.
int LLVMFuzzerInitialize(int *argc, char ***argv) {
  (void)argc;
  (void)argv;
  size_t pcs = (size_t)(__stop___sancov_pcs1 - __start___sancov_pcs1);
  uintptr_t *table = calloc(pcs, 2 * sizeof(uintptr_t));
  if (!table) abort();
  for (size_t i = 0; i < pcs; i++) table[2 * i] = __start___sancov_pcs1[i];
  __sanitizer_cov_pcs_init(table, table + 2 * pcs);
  return 0;
}

static void check(int ok) {
  if (!ok) abort();
}

static uint32_t u32_at(const uint8_t *p) {
  return (uint32_t)p[0] | (uint32_t)p[1] << 8 | (uint32_t)p[2] << 16 | (uint32_t)p[3] << 24;
}

// Walks a read's framing as the Kotlin side does, whose decoder would throw on the main thread.
static void check_frames(pn_bytes b, size_t head) {
  size_t at = 0;
  while (at < b.len) {
    check(b.len - at >= head + 4);
    uint32_t len = u32_at(b.data + at + head);
    at += head + 4;
    check(b.len - at >= len);
    at += len;
  }
}

static void check_events(pn_term *t) {
  pn_bytes b = pn_take_events(t);
  check_frames(b, 1);
  size_t at = 0;
  while (at < b.len) {
    uint8_t kind = b.data[at];
    uint32_t len = u32_at(b.data + at + 1);
    check(kind <= PN_EVENT_FRAME);
    if (kind == PN_EVENT_NOTIFY) check(len >= 4 && u32_at(b.data + at + 5) <= len - 4);
    at += 5 + len;
  }
}

static uint16_t u16_at(const uint8_t *p) {
  return (uint16_t)(p[0] | p[1] << 8);
}

// Walks a frame as GhosttyGrid does, which trusts what it reads to fit its rows and to be code points.
static void check_frame(const uint8_t *f, size_t n, size_t cap) {
  check(n <= cap);
  if (cap < PN_FRAME_HEADER_BYTES) {
    check(n == 0);
    return;
  }
  check(n >= PN_FRAME_HEADER_BYTES);
  uint16_t columns = u16_at(f), rows = u16_at(f + 2), packed = u16_at(f + 6);
  check(f[4] < PN_FRAME_SELECTION * 2);
  check(f[5] <= 3);
  uint32_t cursor_column = u32_at(f + 8), cursor_row = u32_at(f + 12);
  check(cursor_column == UINT32_MAX ? cursor_row == UINT32_MAX : cursor_column < columns && cursor_row < rows);
  check(u32_at(f + 16) >> 24 == 0xff && u32_at(f + 20) >> 24 == 0xff && u32_at(f + 24) >> 24 == 0xff);
  size_t at = PN_FRAME_HEADER_BYTES;
  for (uint16_t r = 0; r < packed; r++) {
    check(n - at >= PN_FRAME_ROW_BYTES);
    check(u16_at(f + at) < rows);
    uint16_t cells = u16_at(f + at + 2), first = u16_at(f + at + 4), last = u16_at(f + at + 6);
    check(cells <= columns);
    check(first == PN_FRAME_NOT_SELECTED ? last == PN_FRAME_NOT_SELECTED : first <= last && last < columns);
    at += PN_FRAME_ROW_BYTES;
    for (uint16_t c = 0; c < cells; c++) {
      check(n - at >= PN_FRAME_CELL_BYTES);
      check(f[at + 9] <= 2);
      uint8_t code_points = f[at + 10];
      check(code_points <= PN_FRAME_MAX_CODE_POINTS);
      at += PN_FRAME_CELL_BYTES;
      check(n - at >= (size_t)code_points * 4);
      for (uint8_t i = 0; i < code_points; i++, at += 4) {
        uint32_t cp = u32_at(f + at);
        check(cp <= 0x10ffff && (cp < 0xd800 || cp > 0xdfff));
      }
    }
  }
  check(at == n);
}

// Renders into exactly [cap] bytes, which a canary follows, until it's all out.
static void check_render(pn_term *t, size_t cap, bool full) {
  enum { CANARY = 16 };
  uint8_t *frame = malloc(cap + CANARY);
  check(frame != NULL);
  memset(frame + cap, 0xa5, CANARY);
  // Each call packs a row or says there's no room for a header, so a frame per row and a last one finish it.
  for (int calls = 0; calls < 1 << 12; calls++) {
    size_t n = pn_render(t, frame, cap, full);
    full = false;
    for (int i = 0; i < CANARY; i++) check(frame[cap + i] == 0xa5);
    check_frame(frame, n, cap);
    if (n == 0 || !(frame[4] & PN_FRAME_MORE)) break;
    check(calls < (1 << 12) - 1);
  }
  free(frame);
}

static int16_t i16_at(const uint8_t *p) {
  return (int16_t)u16_at(p);
}

static void app_step(pn_term *t, uint8_t op, const uint8_t *arg, size_t arg_len) {
  bool main = op & 0x80;
  bool alternate = pn_alternate_screen(t);
  switch (op & 0x1f) {
    case 0:
      if (arg_len >= 2) pn_resize(t, (uint16_t)(1 + arg[0] % 200), (uint16_t)(1 + arg[1] % 60), 8, 16);
      break;
    case 1:
      pn_reset(t);
      break;
    case 2: {
      uint32_t palette[PN_PALETTE_SIZE];
      for (int i = 0; i < PN_PALETTE_SIZE; i++) palette[i] = 0xff000000u | (uint32_t)(i * 0x010305 + op);
      pn_set_theme(t, palette);
      break;
    }
    case 3:
      pn_transcript(t, main);
      check(pn_alternate_screen(t) == alternate);
      break;
    case 4:
      check_frames(pn_rows(t, main), 1);
      check(pn_alternate_screen(t) == alternate);
      break;
    case 5:
      check_frames(pn_links(t, main), 8);
      check(pn_alternate_screen(t) == alternate);
      break;
    case 6:
      check(pn_scrollback_rows(t, main) >= 0);
      break;
    case 7:
      if (arg_len >= 2) pn_key(t, arg[0], (int32_t)arg[1] << 12 | (arg[1] & 3));
      break;
    case 8:
      pn_title(t);
      pn_mouse_tracking(t);
      pn_bracketed_paste(t);
      pn_synchronized_output(t);
      break;
    case 9:
      pn_drop_copy(t);
      break;
    case 10:
      check_render(t, arg_len >= 1 ? (size_t)arg[0] * 16 : 64, main);
      break;
    case 11:
      check_render(t, 1 << 18, main);
      break;
    case 12:
      if (arg_len >= 8) pn_select(t, i16_at(arg), i16_at(arg + 2), i16_at(arg + 4), i16_at(arg + 6));
      break;
    case 13:
      if (arg_len >= 4) pn_select_word(t, i16_at(arg), i16_at(arg + 2));
      break;
    case 14:
      pn_selection_text(t);
      break;
    case 15:
      pn_clear_selection(t);
      break;
    case 16:
      if (arg_len >= 4) pn_hyperlink_at(t, i16_at(arg), i16_at(arg + 2));
      break;
    case 17:
      if (arg_len >= 6) pn_mouse(t, arg[0] % 4, arg[1] % 13, i16_at(arg + 2), i16_at(arg + 4), op);
      break;
    case 18:
      if (arg_len >= 2) pn_scroll(t, i16_at(arg));
      break;
    case 19:
      pn_scroll_to_bottom(t);
      break;
    case 20:
      pn_end_hold(t);
      break;
    case 21:
      if (arg_len >= 1) pn_scroll_to_prompt(t, (int8_t)arg[0]);
      break;
    default:
      break;
  }
  check_events(t);
}

int LLVMFuzzerTestOneInput(const uint8_t *data, size_t size) {
  if (size < 3) return 0;
  static const uint8_t version[] = "fuzz";
  pn_term *t = pn_new((uint16_t)(1 + data[0] % 200), (uint16_t)(1 + data[1] % 60), 8, 16, 200, version, sizeof(version) - 1);
  check(t != NULL);
  size_t batch = 1 + (size_t)data[2] * 8;
  for (size_t at = 3; at < size;) {
    size_t n = size - at < batch ? size - at : batch;
    pn_write(t, data + at, n);
    check_events(t);
    at += n;
    app_step(t, data[at - 1], data + at, size - at);
  }
  pn_transcript(t, true);
  check_render(t, 1 << 18, true);
  pn_free(t);
  return 0;
}
