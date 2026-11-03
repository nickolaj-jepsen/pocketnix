//! The virtual keyboard's keymap, MODIFIERS and typing text as key presses (docs/gui-protocol.md,
//! Keyboard layout and Typing text). The compositor has the same rules over Smithay's keyboard.

use anyhow::{Context, Result, bail};
use std::fs::File;
use std::io::Write;
use std::os::fd::{AsFd, FromRawFd, OwnedFd};
use wayland_client::protocol::wl_keyboard::KeyState;
use wayland_protocols_misc::zwp_virtual_keyboard_v1::client::zwp_virtual_keyboard_v1::ZwpVirtualKeyboardV1;
use xkbcommon::xkb::{self, Keycode, Keysym};

use crate::proto::{MOD_ALT, MOD_CAPS, MOD_CTRL, MOD_LOGO, MOD_NUM, MOD_SHIFT};

const KEY_TAB: u32 = 15;
const KEY_ENTER: u32 = 28;
/// `xkb_v1` in `wl_keyboard.keymap_format`.
const KEYMAP_FORMAT_XKB_V1: u32 = 1;
/// XKB keycodes are evdev's plus this.
const EVDEV_OFFSET: u32 = 8;

#[derive(Clone, Copy, Debug)]
struct Stroke {
    /// An evdev code.
    key: u32,
    /// The Shift and level-3 its level needs, or None to leave them.
    mods: Option<(bool, bool)>,
}

enum Char {
    Fixed(Stroke),
    Sym(Keysym),
}

pub struct Keyboard {
    context: xkb::Context,
    keymap: xkb::Keymap,
    /// The layout and variant asked for last.
    names: (String, String),
    /// MODIFIERS' bits.
    mods: u8,
}

impl Keyboard {
    /// The default keymap: the environment's `XKB_DEFAULT_LAYOUT` and friends, `us` otherwise.
    pub fn new() -> Result<Self> {
        let context = xkb::Context::new(xkb::CONTEXT_NO_FLAGS);
        let keymap = compile(&context, "", "").context("the default keymap")?;
        Ok(Self { context, keymap, names: Default::default(), mods: 0 })
    }

    /// Makes `vk` use the keymap, and sets the modifiers again, as a new keymap starts without them.
    pub fn install(&self, vk: &ZwpVirtualKeyboardV1) -> Result<()> {
        send_keymap(vk, &self.keymap.get_as_string(xkb::KEYMAP_FORMAT_TEXT_V1))?;
        self.send_modifiers(vk);
        Ok(())
    }

    /// The `keyboard-layout` message. One that doesn't compile leaves the keymap as it is.
    pub fn set_layout(&mut self, vk: &ZwpVirtualKeyboardV1, layout: String, variant: String) {
        let names = (layout, variant);
        if names == self.names {
            return;
        }
        match compile(&self.context, &names.0, &names.1).and_then(|k| {
            self.keymap = k;
            self.install(vk)
        }) {
            Ok(()) => self.names = names,
            Err(e) => eprintln!("keyboard layout {names:?}: {e:#}; keeping the keymap"),
        }
    }

    /// The MODIFIERS message.
    pub fn set_mods(&mut self, vk: &ZwpVirtualKeyboardV1, mods: u8) {
        self.mods = mods;
        self.send_modifiers(vk);
    }

    fn mask(&self, name: &str) -> u32 {
        let i = self.keymap.mod_get_index(name);
        if i == xkb::MOD_INVALID { 0 } else { 1 << i }
    }

    /// The modifiers MODIFIERS holds down, and the locks it says are on.
    fn masks(&self) -> (u32, u32) {
        let bit = |b: u8, name: &str| {
            if self.mods & b != 0 { self.mask(name) } else { 0 }
        };
        (
            bit(MOD_SHIFT, xkb::MOD_NAME_SHIFT)
                | bit(MOD_CTRL, xkb::MOD_NAME_CTRL)
                | bit(MOD_ALT, xkb::MOD_NAME_ALT)
                | bit(MOD_LOGO, xkb::MOD_NAME_LOGO),
            bit(MOD_CAPS, xkb::MOD_NAME_CAPS) | bit(MOD_NUM, xkb::MOD_NAME_NUM),
        )
    }

    fn send_modifiers(&self, vk: &ZwpVirtualKeyboardV1) {
        let (held, locked) = self.masks();
        vk.modifiers(held, 0, locked, 0);
    }

    /// The `text` message: types `text` as key presses, with characters the keymap lacks on spare
    /// keycodes until the end of the message.
    pub fn type_text(&mut self, vk: &ZwpVirtualKeyboardV1, time: u32, text: &str) {
        let chars: Vec<Char> = text
            .chars()
            .filter_map(|c| match c {
                '\n' => Some(Char::Fixed(Stroke { key: KEY_ENTER, mods: None })),
                '\t' => Some(Char::Fixed(Stroke { key: KEY_TAB, mods: None })),
                c if c.is_control() => None,
                c => Some(Char::Sym(xkb::utf32_to_keysym(c as u32))),
            })
            .collect();
        let syms: Vec<Keysym> = chars
            .iter()
            .filter_map(|c| match c {
                Char::Sym(s) => Some(*s),
                Char::Fixed(_) => None,
            })
            .collect();
        let (held, locked) = self.masks();
        let mut found: Vec<Option<Stroke>> = syms.iter().map(|s| find_key(&self.keymap, held, locked, *s)).collect();
        let mut missing: Vec<Keysym> = syms.iter().zip(&found).filter(|(_, k)| k.is_none()).map(|(s, _)| *s).collect();
        missing.sort_by_key(|s| s.raw());
        missing.dedup();

        let mut extended = false;
        if !missing.is_empty() {
            match self.extended_keymap(&missing).and_then(|(text, keymap)| {
                send_keymap(vk, &text)?;
                Ok(keymap)
            }) {
                Ok(keymap) => {
                    extended = true;
                    self.send_modifiers(vk);
                    found = syms.iter().map(|s| find_key(&keymap, held, locked, *s)).collect();
                }
                Err(e) => eprintln!("typing: {e:#}"),
            }
        }

        let mut found = found.into_iter();
        for c in &chars {
            let stroke = match c {
                Char::Fixed(s) => Some(*s),
                Char::Sym(_) => found.next().flatten(),
            };
            if let Some(stroke) = stroke {
                self.press(vk, time, stroke);
            }
        }
        if extended && let Err(e) = self.install(vk) {
            eprintln!("typing: restoring the keymap: {e:#}");
        }
    }

    fn extended_keymap(&self, missing: &[Keysym]) -> Result<(String, xkb::Keymap)> {
        let Some(text) = with_extra_syms(&self.keymap, missing) else {
            bail!("no spare keycode for {} symbols", missing.len());
        };
        let keymap = xkb::Keymap::new_from_string(
            &self.context,
            text.clone(),
            xkb::KEYMAP_FORMAT_TEXT_V1,
            xkb::KEYMAP_COMPILE_NO_FLAGS,
        )
        .context("the keymap with extra symbols doesn't compile")?;
        Ok((text, keymap))
    }

    fn press(&self, vk: &ZwpVirtualKeyboardV1, time: u32, stroke: Stroke) {
        let (held, locked) = self.masks();
        if let Some((shift, level3)) = stroke.mods {
            let (s, l3) = (self.mask(xkb::MOD_NAME_SHIFT), self.mask(xkb::MOD_NAME_ISO_LEVEL3_SHIFT));
            let mods = (held & !(s | l3)) | if shift { s } else { 0 } | if level3 { l3 } else { 0 };
            vk.modifiers(mods, 0, locked, 0);
        }
        vk.key(time, stroke.key, KeyState::Pressed.into());
        vk.key(time, stroke.key, KeyState::Released.into());
        if stroke.mods.is_some() {
            vk.modifiers(held, 0, locked, 0);
        }
    }
}

fn compile(context: &xkb::Context, layout: &str, variant: &str) -> Result<xkb::Keymap> {
    xkb::Keymap::new_from_names(context, "evdev", "", layout, variant, None, xkb::KEYMAP_COMPILE_NO_FLAGS)
        .with_context(|| format!("layout {layout:?} variant {variant:?} doesn't compile"))
}

/// The lowest keycode, then the lowest level, that types `sym` under the modifiers and locks,
/// with the Shift and level-3 that reach that level.
fn find_key(keymap: &xkb::Keymap, held: u32, locked: u32, sym: Keysym) -> Option<Stroke> {
    let bit = |name: &str| {
        let i = keymap.mod_get_index(name);
        if i == xkb::MOD_INVALID { 0 } else { 1u32 << i }
    };
    let (shift, level3) = (bit(xkb::MOD_NAME_SHIFT), bit(xkb::MOD_NAME_ISO_LEVEL3_SHIFT));
    let held = held & !(shift | level3);
    let mut scratch = xkb::State::new(keymap);
    for raw in keymap.min_keycode().raw()..=keymap.max_keycode().raw() {
        let key = Keycode::new(raw);
        scratch.update_mask(held, 0, locked, 0, 0, 0);
        let layout = scratch.key_get_layout(key);
        for level in 0..keymap.num_levels_for_key(key, layout) {
            if !keymap.key_get_syms_by_level(key, layout, level).contains(&sym) {
                continue;
            }
            for (s, l3) in [(false, false), (true, false), (false, true), (true, true)] {
                let mods = held | if s { shift } else { 0 } | if l3 { level3 } else { 0 };
                scratch.update_mask(mods, 0, locked, 0, 0, 0);
                if scratch.key_get_level(key, layout) == level {
                    return Some(Stroke { key: raw - EVDEV_OFFSET, mods: Some((s, l3)) });
                }
            }
        }
    }
    None
}

/// `keymap` with each of `syms` on a keycode that has no symbols, as `wtype` does it; None when
/// there's no room for any.
fn with_extra_syms(keymap: &xkb::Keymap, syms: &[Keysym]) -> Option<String> {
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

fn send_keymap(vk: &ZwpVirtualKeyboardV1, text: &str) -> Result<()> {
    // SAFETY: the name is NUL-terminated, and the result is checked.
    let fd = unsafe { libc::memfd_create(c"pocketnix-keymap".as_ptr(), libc::MFD_CLOEXEC) };
    if fd < 0 {
        return Err(std::io::Error::last_os_error()).context("memfd_create");
    }
    // SAFETY: just created, and owned from here.
    let fd = unsafe { OwnedFd::from_raw_fd(fd) };
    let mut file = File::from(fd);
    file.write_all(text.as_bytes())?;
    file.write_all(&[0])?;
    vk.keymap(KEYMAP_FORMAT_XKB_V1, file.as_fd(), text.len() as u32 + 1);
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn us() -> (xkb::Context, xkb::Keymap) {
        let context = xkb::Context::new(xkb::CONTEXT_NO_FLAGS);
        let keymap = compile(&context, "us", "").unwrap();
        (context, keymap)
    }

    #[test]
    fn a_shifted_character_needs_shift() {
        let (_c, keymap) = us();
        let stroke = find_key(&keymap, 0, 0, xkb::utf32_to_keysym('A' as u32)).unwrap();
        assert_eq!(stroke.key, 30);
        assert_eq!(stroke.mods, Some((true, false)));
    }

    #[test]
    fn a_missing_character_compiles_onto_a_spare_keycode() {
        let (context, keymap) = us();
        let sym = xkb::utf32_to_keysym('é' as u32);
        assert!(find_key(&keymap, 0, 0, sym).is_none());
        let text = with_extra_syms(&keymap, &[sym]).unwrap();
        let extended =
            xkb::Keymap::new_from_string(&context, text, xkb::KEYMAP_FORMAT_TEXT_V1, xkb::KEYMAP_COMPILE_NO_FLAGS)
                .unwrap();
        assert!(find_key(&extended, 0, 0, sym).is_some());
    }
}
