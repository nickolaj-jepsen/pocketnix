//! Shared XKB keymap lookup and spare-keycode extension for typing text as key presses.

use xkbcommon::xkb::{self, Keycode, Keysym};

pub const KEY_TAB: u32 = 15;
pub const KEY_ENTER: u32 = 28;
/// XKB keycodes are evdev codes plus this offset.
pub const EVDEV_OFFSET: u32 = 8;

/// One key press: an XKB keycode, with the Shift and level-3 modifiers its level needs,
/// or `None` to leave them as they are.
#[derive(Clone, Copy, Debug)]
pub struct Stroke {
    pub key: u32,
    pub mods: Option<(bool, bool)>,
}

pub enum Char {
    Fixed(Stroke),
    Sym(Keysym),
}

/// The lowest keycode, then the lowest level, that types `sym` in `group` under the given
/// depressed modifiers and locks, with the Shift and level-3 modifiers that reach that level.
pub fn find_key(
    keymap: &xkb::Keymap,
    held: u32,
    locked: u32,
    group: u32,
    sym: Keysym,
) -> Option<Stroke> {
    let bit = |name: &str| {
        let i = keymap.mod_get_index(name);
        if i == xkb::MOD_INVALID { 0 } else { 1u32 << i }
    };
    let (shift, level3) = (
        bit(xkb::MOD_NAME_SHIFT),
        bit(xkb::MOD_NAME_ISO_LEVEL3_SHIFT),
    );
    let held = held & !(shift | level3);
    let mut scratch = xkb::State::new(keymap);
    for raw in keymap.min_keycode().raw()..=keymap.max_keycode().raw() {
        let key = Keycode::new(raw);
        scratch.update_mask(held, 0, locked, 0, 0, group);
        let layout = scratch.key_get_layout(key);
        for level in 0..keymap.num_levels_for_key(key, layout) {
            if !keymap
                .key_get_syms_by_level(key, layout, level)
                .contains(&sym)
            {
                continue;
            }
            for (s, l3) in [(false, false), (true, false), (false, true), (true, true)] {
                let mods = held | if s { shift } else { 0 } | if l3 { level3 } else { 0 };
                scratch.update_mask(mods, 0, locked, 0, 0, group);
                if scratch.key_get_level(key, layout) == level {
                    return Some(Stroke {
                        key: raw,
                        mods: Some((s, l3)),
                    });
                }
            }
        }
    }
    None
}

/// `keymap` with each of `syms` bound to a spare keycode that has no symbols;
/// `None` when there is no room for any.
pub fn with_extra_syms(keymap: &xkb::Keymap, syms: &[Keysym]) -> Option<String> {
    let free = (keymap.min_keycode().raw()..=keymap.max_keycode().raw())
        .map(Keycode::new)
        .filter(|k| keymap.num_layouts_for_key(*k) == 0)
        .filter_map(|k| keymap.key_get_name(k).map(str::to_owned));
    let lines: String = free
        .zip(syms)
        .map(|(name, sym)| format!("\tkey <{name}> {{ [ {} ] }};\n", xkb::keysym_get_name(*sym)))
        .collect();
    if lines.is_empty() {
        return None;
    }
    let mut text = keymap.get_as_string(xkb::KEYMAP_FORMAT_TEXT_V1);
    let symbols = text.find("xkb_symbols")?;
    let end = symbols + text[symbols..].find("\n};")? + 1;
    text.insert_str(end, &lines);
    Some(text)
}
