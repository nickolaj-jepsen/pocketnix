#include "ghostty_internal.h"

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
  return pn_argb(c);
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
    put_u32(p, has_back ? pn_argb(back) : 0);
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
  bool reverse = pn_get_mode(t, GHOSTTY_MODE_REVERSE_COLORS);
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
  put_u32(&h, pn_argb(foreground));
  put_u32(&h, pn_argb(background));
  put_u32(&h, colors.cursor_has_value ? pn_argb(colors.cursor) : pn_argb(foreground));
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
