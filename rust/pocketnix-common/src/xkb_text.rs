//! Shared XKB keymap lookup and spare-keycode extension for typing text as key presses.

use std::collections::{HashMap, VecDeque};

use xkbcommon::xkb::{self, Keycode, Keysym};

const KEY_TAB: u32 = 15;
const KEY_ENTER: u32 = 28;
/// XKB keycodes are evdev codes plus this offset.
pub const EVDEV_OFFSET: u32 = 8;

/// One key press: an XKB keycode, with the Shift and level-3 modifiers its level needs,
/// or `None` to leave them as they are.
#[derive(Clone, Copy, Debug)]
pub struct Stroke {
    pub key: u32,
    pub mods: Option<(bool, bool)>,
}

enum Char {
    Fixed(u32),
    Sym(Keysym),
}

/// The most characters [Typing::next] gives at once.
const SLICE: usize = 256;

/// Text on its way to a client as key presses.
pub struct Typing {
    chars: VecDeque<Char>,
    /// The layout's keymap, once one with extra symbols has taken its place.
    layout: Option<SpareKeys>,
    /// The last step bound the next character, so if it's still missing it can't be typed.
    bound: bool,
    dropped: usize,
}

/// What to do next, before asking again.
pub enum Step {
    /// Use this keymap, with the modifiers and locks as they were.
    Keymap(String),
    Press(Vec<Stroke>),
}

impl Typing {
    pub fn new(text: &str) -> Self {
        let chars = text
            .chars()
            .filter_map(|c| match c {
                '\n' => Some(Char::Fixed(KEY_ENTER + EVDEV_OFFSET)),
                '\t' => Some(Char::Fixed(KEY_TAB + EVDEV_OFFSET)),
                c if c.is_control() => None,
                c => Some(Char::Sym(xkb::utf32_to_keysym(c as u32))),
            })
            .collect();
        Self {
            chars,
            layout: None,
            bound: false,
            dropped: 0,
        }
    }

    /// The next step, given the keymap in use and its state, or `None` when it's all typed and the
    /// layout's keymap is back.
    pub fn next(
        &mut self,
        keymap: &xkb::Keymap,
        held: u32,
        locked: u32,
        group: u32,
    ) -> Option<Step> {
        let mut found: HashMap<Keysym, Option<Stroke>> = HashMap::new();
        loop {
            for c in self.chars.iter().take(SLICE) {
                if let Char::Sym(sym) = c {
                    found
                        .entry(*sym)
                        .or_insert_with(|| find_key(keymap, held, locked, group, *sym));
                }
            }
            let strokes: Vec<Stroke> = self
                .chars
                .iter()
                .take(SLICE)
                .map_while(|c| match c {
                    Char::Fixed(key) => Some(Stroke {
                        key: *key,
                        mods: None,
                    }),
                    Char::Sym(sym) => found[sym],
                })
                .collect();
            if !strokes.is_empty() {
                self.chars.drain(..strokes.len());
                self.bound = false;
                return Some(Step::Press(strokes));
            }
            if self.chars.is_empty() {
                return self.layout.take().map(|l| Step::Keymap(l.keymap));
            }
            let layout = self.layout.get_or_insert_with(|| SpareKeys::of(keymap));
            if self.bound || layout.keys.is_empty() {
                self.bound = false;
                self.chars.pop_front();
                self.dropped += 1;
                continue;
            }
            let mut missing: Vec<Keysym> = Vec::new();
            for c in self.chars.iter().take(SLICE) {
                if let Char::Sym(sym) = c
                    && !missing.contains(sym)
                    && found[sym].is_none_or(|s| layout.has(s.key))
                {
                    missing.push(*sym);
                }
            }
            self.bound = true;
            return Some(Step::Keymap(layout.with(&missing)));
        }
    }

    /// Leaves out the characters still to come, and returns how many: what's left is the layout's
    /// keymap coming back.
    pub fn stop(&mut self) -> usize {
        std::mem::take(&mut self.chars).len()
    }

    /// How many characters no keymap could type.
    pub fn dropped(&self) -> usize {
        self.dropped
    }
}

/// The lowest keycode, then the lowest level, that types `sym` in `group` under the given
/// depressed modifiers and locks, with the Shift and level-3 modifiers that reach that level.
fn find_key(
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

/// A keymap, and its keycodes that have no symbols.
struct SpareKeys {
    keymap: String,
    /// Where more of its `xkb_symbols` can go.
    end: usize,
    keys: Vec<(u32, String)>,
}

impl SpareKeys {
    fn of(keymap: &xkb::Keymap) -> Self {
        let text = keymap.get_as_string(xkb::KEYMAP_FORMAT_TEXT_V1);
        let end = text
            .find("xkb_symbols")
            .and_then(|at| Some(at + text[at..].find("\n};")? + 1));
        let keys = (keymap.min_keycode().raw()..=keymap.max_keycode().raw())
            .filter(|k| end.is_some() && keymap.num_layouts_for_key(Keycode::new(*k)) == 0)
            .filter_map(|k| Some((k, keymap.key_get_name(Keycode::new(k))?.to_owned())))
            .collect();
        Self {
            keymap: text,
            end: end.unwrap_or(0),
            keys,
        }
    }

    fn has(&self, key: u32) -> bool {
        self.keys.iter().any(|(k, _)| *k == key)
    }

    /// The keymap with as many of `syms` as there's room for, first ones first.
    fn with(&self, syms: &[Keysym]) -> String {
        let mut keymap = self.keymap.clone();
        let lines: String = self
            .keys
            .iter()
            .zip(syms)
            .map(|((_, name), sym)| {
                format!("\tkey <{name}> {{ [ {} ] }};\n", xkb::keysym_get_name(*sym))
            })
            .collect();
        keymap.insert_str(self.end, &lines);
        keymap
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// What `text` comes out as in the US layout, as a client reads its keymaps and presses.
    fn typed(text: &str) -> String {
        let context = xkb::Context::new(xkb::CONTEXT_NO_FLAGS);
        let compile = |text| {
            let (format, flags) = (xkb::KEYMAP_FORMAT_TEXT_V1, xkb::KEYMAP_COMPILE_NO_FLAGS);
            xkb::Keymap::new_from_string(&context, text, format, flags).unwrap()
        };
        let us = xkb::Keymap::new_from_names(&context, "evdev", "", "us", "", None, 0).unwrap();
        let mut keymap = us.clone();
        let mut typing = Typing::new(text);
        let mut out = String::new();
        while let Some(step) = typing.next(&keymap, 0, 0, 0) {
            match step {
                Step::Keymap(text) => keymap = compile(text),
                Step::Press(strokes) => out.extend(strokes.iter().map(|s| {
                    let mut state = xkb::State::new(&keymap);
                    if s.mods == Some((true, false)) {
                        let shift = keymap.mod_get_index(xkb::MOD_NAME_SHIFT);
                        state.update_mask(1 << shift, 0, 0, 0, 0, 0);
                    }
                    char::from_u32(state.key_get_utf32(s.key.into())).unwrap()
                })),
            }
        }
        let text = |k: &xkb::Keymap| k.get_as_string(xkb::KEYMAP_FORMAT_TEXT_V1);
        assert_eq!(text(&keymap), text(&us), "the layout's keymap is back");
        assert_eq!(typing.dropped(), 0);
        out
    }

    #[test]
    fn shifted_and_missing_characters_type() {
        assert_eq!(typed("Aa é\tÉ\u{7}"), "Aa é\tÉ");
    }

    #[test]
    fn more_missing_characters_than_spare_keycodes_all_type() {
        let many: String = ('一'..).step_by(7).take(400).collect();
        let text = many.clone() + "ab" + &many;
        assert_eq!(typed(&text), text);
    }
}
