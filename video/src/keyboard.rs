//! The virtual keyboard's keymap, MODIFIERS and typing text as key presses (docs/gui-protocol.md,
//! Keyboard layout and Typing text). The compositor has the same rules over Smithay's keyboard.

use anyhow::{Context, Result, bail};
use pocketnix_common::xkb_text::{Char, EVDEV_OFFSET, KEY_ENTER, KEY_TAB, Stroke, find_key, with_extra_syms};
use std::fs::File;
use std::io::Write;
use std::os::fd::{AsFd, FromRawFd, OwnedFd};
use wayland_client::protocol::wl_keyboard::KeyState;
use wayland_protocols_misc::zwp_virtual_keyboard_v1::client::zwp_virtual_keyboard_v1::ZwpVirtualKeyboardV1;
use xkbcommon::xkb::{self, Keysym};

use crate::proto::{MOD_ALT, MOD_CAPS, MOD_CTRL, MOD_LOGO, MOD_NUM, MOD_SHIFT};

/// `xkb_v1` in `wl_keyboard.keymap_format`.
const KEYMAP_FORMAT_XKB_V1: u32 = 1;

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
        let mut found: Vec<Option<Stroke>> = syms.iter().map(|s| find_key(&self.keymap, held, locked, 0, *s)).collect();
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
                    found = syms.iter().map(|s| find_key(&keymap, held, locked, 0, *s)).collect();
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
        let key = if stroke.mods.is_some() { stroke.key - EVDEV_OFFSET } else { stroke.key };
        vk.key(time, key, KeyState::Pressed.into());
        vk.key(time, key, KeyState::Released.into());
        if stroke.mods.is_some() {
            vk.modifiers(held, 0, locked, 0);
        }
    }
}

fn compile(context: &xkb::Context, layout: &str, variant: &str) -> Result<xkb::Keymap> {
    xkb::Keymap::new_from_names(context, "evdev", "", layout, variant, None, xkb::KEYMAP_COMPILE_NO_FLAGS)
        .with_context(|| format!("layout {layout:?} variant {variant:?} doesn't compile"))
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
        let stroke = find_key(&keymap, 0, 0, 0, xkb::utf32_to_keysym('A' as u32)).unwrap();
        assert_eq!(stroke.key - EVDEV_OFFSET, 30);
        assert_eq!(stroke.mods, Some((true, false)));
    }

    #[test]
    fn a_missing_character_compiles_onto_a_spare_keycode() {
        let (context, keymap) = us();
        let sym = xkb::utf32_to_keysym('é' as u32);
        assert!(find_key(&keymap, 0, 0, 0, sym).is_none());
        let text = with_extra_syms(&keymap, &[sym]).unwrap();
        let extended =
            xkb::Keymap::new_from_string(&context, text, xkb::KEYMAP_FORMAT_TEXT_V1, xkb::KEYMAP_COMPILE_NO_FLAGS)
                .unwrap();
        assert!(find_key(&extended, 0, 0, 0, sym).is_some());
    }
}
