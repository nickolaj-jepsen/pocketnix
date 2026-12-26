//! The virtual keyboard's keymap, MODIFIERS and typing text as key presses (docs/gui-protocol.md,
//! Keyboard layout and Typing text). The compositor has the same rules over Smithay's keyboard.

use anyhow::{Context, Result, bail};
use pocketnix_common::altgr::{KEY_LEFTALT, KEY_RIGHTALT, means_alt};
use pocketnix_common::xkb_text::{Char, EVDEV_OFFSET, KEY_ENTER, KEY_TAB, Stroke, find_key, with_extra_syms};
use std::collections::BTreeSet;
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
    /// MODIFIERS' bits, as the app sent them last.
    android_mods: u8,
    /// `android_mods`, but for an Alt that is AltGr's.
    mods: u8,
    held: BTreeSet<u32>,
}

impl Keyboard {
    /// The default keymap: the environment's `XKB_DEFAULT_LAYOUT` and friends, `us` otherwise.
    pub fn new() -> Result<Self> {
        let context = xkb::Context::new(xkb::CONTEXT_NO_FLAGS);
        let keymap = compile(&context, "", "").context("the default keymap")?;
        Ok(Self { context, keymap, names: Default::default(), android_mods: 0, mods: 0, held: BTreeSet::new() })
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
            self.set_keymap(k);
            self.install(vk)
        }) {
            Ok(()) => self.names = names,
            Err(e) => eprintln!("keyboard layout {names:?}: {e:#}; keeping the keymap"),
        }
    }

    fn set_keymap(&mut self, keymap: xkb::Keymap) {
        self.keymap = keymap;
        self.drop_altgrs_alt();
    }

    /// The MODIFIERS message.
    pub fn set_mods(&mut self, vk: &ZwpVirtualKeyboardV1, mods: u8) {
        self.told(mods);
        self.send_modifiers(vk);
    }

    fn told(&mut self, mods: u8) {
        self.android_mods = mods;
        self.mods = mods;
        self.drop_altgrs_alt();
    }

    /// The KEY message.
    pub fn key(&mut self, vk: &ZwpVirtualKeyboardV1, time: u32, key: u32, pressed: bool) {
        let state = if pressed { KeyState::Pressed } else { KeyState::Released };
        vk.key(time, key, state.into());
        let before = self.masks();
        self.hold(key, pressed);
        if self.masks() != before {
            self.send_modifiers(vk);
        }
    }

    fn hold(&mut self, key: u32, pressed: bool) {
        if pressed {
            self.held.insert(key);
            if key == KEY_LEFTALT {
                // Beside AltGr no MODIFIERS follows, as Android's Alt was on already.
                self.mods |= self.android_mods & MOD_ALT;
            }
        } else {
            self.held.remove(&key);
        }
        self.drop_altgrs_alt();
    }

    /// Lets go of every key and modifier, and turns the locks off.
    pub fn release(&mut self, vk: &ZwpVirtualKeyboardV1, time: u32) {
        for key in std::mem::take(&mut self.held) {
            vk.key(time, key, KeyState::Released.into());
        }
        self.set_mods(vk, 0);
    }

    fn drop_altgrs_alt(&mut self) {
        let level3 = self.right_alt() & self.mask(xkb::MOD_NAME_ISO_LEVEL3_SHIFT) != 0;
        if !means_alt(level3, |k| self.held.contains(&k)) {
            self.mods &= !MOD_ALT;
        }
    }

    /// What a held right Alt sets in the keymap: level 3 when it's AltGr there, which MODIFIERS has
    /// no bit for and wlroots doesn't take from a virtual keyboard's keys.
    fn right_alt(&self) -> u32 {
        if !self.held.contains(&KEY_RIGHTALT) {
            return 0;
        }
        let mut state = xkb::State::new(&self.keymap);
        state.update_key((KEY_RIGHTALT + EVDEV_OFFSET).into(), xkb::KeyDirection::Down);
        state.serialize_mods(xkb::STATE_MODS_DEPRESSED)
    }

    fn mask(&self, name: &str) -> u32 {
        let i = self.keymap.mod_get_index(name);
        if i == xkb::MOD_INVALID { 0 } else { 1 << i }
    }

    /// The modifiers MODIFIERS and AltGr hold down, and the locks MODIFIERS says are on.
    fn masks(&self) -> (u32, u32) {
        let bit = |b: u8, name: &str| {
            if self.mods & b != 0 { self.mask(name) } else { 0 }
        };
        (
            bit(MOD_SHIFT, xkb::MOD_NAME_SHIFT)
                | bit(MOD_CTRL, xkb::MOD_NAME_CTRL)
                | bit(MOD_ALT, xkb::MOD_NAME_ALT)
                | bit(MOD_LOGO, xkb::MOD_NAME_LOGO)
                | self.right_alt(),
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

    const KEY_2: u32 = 3;

    fn keyboard(layout: &str) -> Keyboard {
        let mut keyboard = Keyboard::new().unwrap();
        keyboard.set_keymap(compile(&keyboard.context, layout, "").unwrap());
        keyboard
    }

    /// What the 2 key types now, and whether Alt is held with it.
    fn typed(keyboard: &Keyboard) -> (Option<char>, bool) {
        let (held, locked) = keyboard.masks();
        let mut state = xkb::State::new(&keyboard.keymap);
        state.update_mask(held, 0, locked, 0, 0, 0);
        let c = char::from_u32(state.key_get_utf32((KEY_2 + EVDEV_OFFSET).into()));
        (c, held & keyboard.mask(xkb::MOD_NAME_ALT) != 0)
    }

    #[test]
    fn altgr_types_its_level_without_alt() {
        let mut keyboard = keyboard("dk");
        keyboard.hold(KEY_RIGHTALT, true);
        keyboard.told(MOD_ALT);
        assert_eq!(typed(&keyboard), (Some('@'), false));
        keyboard.hold(KEY_RIGHTALT, false);
        assert_eq!(typed(&keyboard), (Some('2'), false), "AltGr's Alt came on as it went up");
    }

    #[test]
    fn the_left_alt_stays_on_beside_altgr() {
        let mut keyboard = keyboard("dk");
        keyboard.hold(KEY_LEFTALT, true);
        keyboard.told(MOD_ALT);
        keyboard.hold(KEY_RIGHTALT, true);
        assert_eq!(typed(&keyboard), (Some('@'), true));
        keyboard.hold(KEY_LEFTALT, false);
        assert_eq!(typed(&keyboard), (Some('@'), false));
    }

    /// Android's Alt is on for AltGr already, so the app sends no MODIFIERS for the left one.
    #[test]
    fn the_left_alt_pressed_beside_altgr_is_alt() {
        let mut keyboard = keyboard("dk");
        keyboard.hold(KEY_RIGHTALT, true);
        keyboard.told(MOD_ALT);
        keyboard.hold(KEY_LEFTALT, true);
        assert_eq!(typed(&keyboard), (Some('@'), true));
        keyboard.hold(KEY_RIGHTALT, false);
        assert_eq!(typed(&keyboard), (Some('2'), true));
    }

    #[test]
    fn the_left_alt_without_modifiers_leaves_no_alt_on() {
        let mut keyboard = keyboard("dk");
        keyboard.hold(KEY_LEFTALT, true);
        keyboard.hold(KEY_LEFTALT, false);
        assert_eq!(typed(&keyboard), (Some('2'), false));
    }

    #[test]
    fn the_right_alt_is_alt_in_a_layout_without_altgr() {
        let mut keyboard = keyboard("us");
        keyboard.hold(KEY_RIGHTALT, true);
        keyboard.told(MOD_ALT);
        assert_eq!(typed(&keyboard), (Some('2'), true));
    }

    #[test]
    fn a_held_right_alt_means_what_the_new_layout_says() {
        let mut keyboard = keyboard("us");
        keyboard.hold(KEY_RIGHTALT, true);
        keyboard.told(MOD_ALT);
        let (dk, us) = (compile(&keyboard.context, "dk", "").unwrap(), us().1);
        keyboard.set_keymap(dk);
        assert_eq!(typed(&keyboard), (Some('@'), false));
        keyboard.set_keymap(us);
        assert_eq!(typed(&keyboard), (Some('2'), true));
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
