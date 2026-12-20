// Internal definitions shared by ghostty_shim.c, ghostty_input.c and ghostty_render.c.
#ifndef POCKETNIX_GHOSTTY_INTERNAL_H
#define POCKETNIX_GHOSTTY_INTERNAL_H

#include "ghostty_shim.h"

#include <ghostty/vt.h>
#include <stdlib.h>
#include <string.h>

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

bool pn_buf_append(buf *b, const void *data, size_t len);
void pn_buf_clear(buf *b);
pn_bytes pn_buf_bytes(const buf *b);
uint32_t pn_argb(GhosttyColorRgb c);
bool pn_get_mode(pn_term *t, GhosttyMode mode);

#endif
