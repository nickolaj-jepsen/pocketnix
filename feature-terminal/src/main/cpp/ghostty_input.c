#include "ghostty_internal.h"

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
  pn_buf_clear(&t->out);
  GhosttyKey key = key_of(keycode);
  GhosttyMods mods = mods_of(meta);
  if (key == GHOSTTY_KEY_UNIDENTIFIED) return pn_buf_bytes(&t->out);
  // A plain space is the keyboard's text, not a key: it goes through input, where it can combine.
  if (key == GHOSTTY_KEY_SPACE && !(mods & GHOSTTY_MODS_CTRL)) return pn_buf_bytes(&t->out);
  uint8_t out[128];
  size_t written = 0;
  ghostty_key_encoder_set_from_terminal(t->encoder, t->term);
  ghostty_key_event_set_action(t->key_event, GHOSTTY_KEY_ACTION_PRESS);
  ghostty_key_event_set_key(t->key_event, key);
  ghostty_key_event_set_mods(t->key_event, mods);
  ghostty_key_event_set_consumed_mods(t->key_event, 0);
  ghostty_key_event_set_utf8(t->key_event, (GhosttyString){0});
  ghostty_key_event_set_unshifted_codepoint(t->key_event, key == GHOSTTY_KEY_SPACE ? ' ' : 0);
  if (ghostty_key_encoder_encode(t->encoder, t->key_event, out, sizeof(out), &written) == GHOSTTY_SUCCESS) pn_buf_append(&t->out, out, written);
  return pn_buf_bytes(&t->out);
}

pn_bytes pn_mouse(pn_term *t, int32_t action, int32_t button, float x, float y, int32_t meta) {
  pn_buf_clear(&t->out);
  if (action < 0 || action > 2 || button < 0 || button > 11) return pn_buf_bytes(&t->out);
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
  if (ghostty_mouse_encoder_encode(t->mouse_encoder, t->mouse_event, out, sizeof(out), &written) == GHOSTTY_SUCCESS) pn_buf_append(&t->out, out, written);
  return pn_buf_bytes(&t->out);
}
