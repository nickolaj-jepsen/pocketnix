//! The guest's keymap and typing text as key presses
//! (docs/gui-protocol.md, Keyboard layout and Typing text).

use serde::Deserialize;
use smithay::backend::input::KeyState;
use smithay::input::keyboard::FilterResult;
use smithay::input::keyboard::KeyboardHandle;
use smithay::input::keyboard::KeyboardTarget;
use smithay::input::keyboard::Keysym;
use smithay::input::keyboard::ModifiersState;
use smithay::input::keyboard::XkbConfig;
use smithay::input::keyboard::xkb;
use smithay::reexports::wayland_server::Resource;
use smithay::utils::SERIAL_COUNTER;
use tracing::info;
use tracing::warn;

use crate::protocol;
use crate::state::State;

use pocketnix_common::altgr::means_alt;
use pocketnix_common::xkb_text::{Char, EVDEV_OFFSET, KEY_ENTER, KEY_TAB, Stroke, find_key, with_extra_syms};

#[derive(Deserialize, Default)]
#[serde(default)]
pub struct LayoutMsg {
    pub layout: String,
    pub variant: String,
}

#[derive(Deserialize, Default)]
#[serde(default)]
pub struct TextMsg {
    pub window: u32,
    pub text: String,
}

/// A lock MODIFIERS has a `bit` for, and the KEY code that is it in an ordinary layout.
pub struct Lock {
    pub bit: u8,
    key: u32,
    state: fn(&mut ModifiersState) -> &mut bool,
}

pub const LOCKS: [Lock; 2] = [
    Lock { bit: protocol::MOD_CAPS, key: 58, state: |m| &mut m.caps_lock },
    Lock { bit: protocol::MOD_NUM, key: 69, state: |m| &mut m.num_lock },
];

impl State {
    /// The `keyboard-layout` message: `""` is the compositor's own default.
    pub fn set_keyboard_layout(&mut self, m: LayoutMsg) {
        let want = (m.layout, m.variant);
        if self.keyboard_layout == want {
            return;
        }
        let Some(keyboard) = self.seat.get_keyboard() else { return };
        let config = if want.0.is_empty() {
            XkbConfig::default()
        } else {
            XkbConfig {
                rules: "evdev",
                layout: &want.0,
                variant: &want.1,
                ..Default::default()
            }
        };
        let mut old = keyboard.modifier_state();
        let had = LOCKS.each_ref().map(|l| self.has_lock_key(&keyboard, l));
        if let Err(e) = keyboard.set_xkb_config(self, config) {
            warn!("keyboard layout {:?} variant {:?}: {e}; keeping the current keymap", want.0, want.1);
            return;
        }
        // Without its key no MODIFIERS could turn a lock off, and the app sends none for a key gained.
        for (lock, had) in LOCKS.iter().zip(had) {
            let has = self.has_lock_key(&keyboard, lock);
            if has != had {
                *(lock.state)(&mut old) = has && self.android_mods & lock.bit != 0;
            }
        }
        // A held key counts as the new keymap reads it, which may make the right Alt an AltGr or the
        // other way round, so `old` isn't put back whole.
        let held = keyboard.modifier_state();
        let m = ModifiersState {
            shift: old.shift || held.shift,
            ctrl: old.ctrl || held.ctrl,
            alt: (old.alt || held.alt) && self.means_alt(&held),
            logo: old.logo || held.logo,
            caps_lock: old.caps_lock,
            num_lock: old.num_lock,
            ..held
        };
        self.set_modifiers(&keyboard, m);
        info!("keyboard layout {:?} variant {:?}", want.0, want.1);
        self.keyboard_layout = want;
    }

    /// The `text` message: types `text` into `window` as key presses.
    pub fn type_text(&mut self, m: TextMsg) {
        if !self.focus_window(m.window) {
            return;
        }
        let Some(keyboard) = self.seat.get_keyboard() else { return };
        let chars: Vec<Char> = m
            .text
            .chars()
            .filter_map(|c| match c {
                '\n' => Some(Char::Fixed(Stroke { key: KEY_ENTER + EVDEV_OFFSET, mods: None })),
                '\t' => Some(Char::Fixed(Stroke { key: KEY_TAB + EVDEV_OFFSET, mods: None })),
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
        let mut found = self.find_keys(&keyboard, &syms);
        let mut missing: Vec<Keysym> = syms.iter().zip(&found).filter(|(_, k)| k.is_none()).map(|(s, _)| *s).collect();
        missing.sort_by_key(|s| s.raw());
        missing.dedup();

        // Missing characters go on spare keycodes, and the keymap comes back after. A new keymap
        // starts from the keys held alone: the locks and MODIFIERS' held modifiers are set again.
        let modifiers = keyboard.modifier_state();
        let mut original = None;
        if !missing.is_empty() {
            let (current, extended) = keyboard.with_xkb_state(self, |ctx| {
                let xkb = ctx.xkb().lock().unwrap();
                // SAFETY: the keymap reference doesn't outlive this closure.
                let keymap = unsafe { xkb.keymap() };
                (keymap.get_as_string(xkb::KEYMAP_FORMAT_TEXT_V1), with_extra_syms(keymap, &missing))
            });
            match extended.map(|k| keyboard.set_keymap_from_string(self, k)) {
                Some(Ok(())) => {
                    original = Some(current);
                    self.set_modifiers(&keyboard, modifiers);
                    found = self.find_keys(&keyboard, &syms);
                }
                Some(Err(e)) => warn!("typing: the keymap with extra symbols didn't compile: {e}"),
                None => warn!("typing: no spare keycode for {} symbols", missing.len()),
            }
        }

        let mut found = found.into_iter();
        for c in &chars {
            let stroke = match c {
                Char::Fixed(s) => Some(*s),
                Char::Sym(_) => found.next().flatten(),
            };
            if let Some(stroke) = stroke {
                self.press(&keyboard, stroke);
            }
        }
        if let Some(original) = original {
            match keyboard.set_keymap_from_string(self, original) {
                Ok(()) => self.set_modifiers(&keyboard, modifiers),
                Err(e) => warn!("typing: restoring the keymap: {e}"),
            }
        }
    }

    fn find_keys(&mut self, keyboard: &KeyboardHandle<State>, syms: &[Keysym]) -> Vec<Option<Stroke>> {
        keyboard.with_xkb_state(self, |ctx| {
            let xkb = ctx.xkb().lock().unwrap();
            // SAFETY: the keymap and state references don't outlive this closure.
            let (keymap, live) = unsafe { (xkb.keymap(), xkb.state()) };
            let held = live.serialize_mods(xkb::STATE_MODS_DEPRESSED);
            let locked = live.serialize_mods(xkb::STATE_MODS_LOCKED);
            let group = live.serialize_layout(xkb::STATE_LAYOUT_EFFECTIVE);
            syms.iter().map(|s| find_key(keymap, held, locked, group, *s)).collect()
        })
    }

    fn press(&mut self, keyboard: &KeyboardHandle<State>, stroke: Stroke) {
        let saved = keyboard.modifier_state();
        if let Some((shift, level3)) = stroke.mods {
            let mut m = saved;
            m.shift = shift;
            m.iso_level3_shift = level3;
            self.set_modifiers(keyboard, m);
        }
        for state in [KeyState::Pressed, KeyState::Released] {
            let serial = SERIAL_COUNTER.next_serial();
            let time = self.time_ms();
            keyboard.input::<(), _>(self, stroke.key.into(), state, serial, time, |_, _, _| FilterResult::Forward);
            if state == KeyState::Pressed
                && let Some(client) = keyboard.current_focus().and_then(|f| f.client())
            {
                self.input_serials.push(serial, client.id());
            }
        }
        if stroke.mods.is_some() {
            self.set_modifiers(keyboard, saved);
        }
    }

    /// Taps `lock`'s key if that turns the lock to `on`.
    pub fn tap_lock(&mut self, keyboard: &KeyboardHandle<State>, lock: &Lock, on: bool) {
        if *(lock.state)(&mut keyboard.modifier_state()) == on || !self.has_lock_key(keyboard, lock) {
            return;
        }
        for state in [KeyState::Pressed, KeyState::Released] {
            let (serial, time) = (SERIAL_COUNTER.next_serial(), self.time_ms());
            keyboard.input::<(), _>(self, (lock.key + EVDEV_OFFSET).into(), state, serial, time, |_, _, _| {
                FilterResult::Forward
            });
        }
    }

    /// Whether a tap of `lock`'s key toggles it, both by itself and with what's held now. A layout
    /// may have Ctrl there, even one whose keysym is Caps_Lock, or the lock with Shift alone.
    fn has_lock_key(&mut self, keyboard: &KeyboardHandle<State>, lock: &Lock) -> bool {
        let key = (lock.key + EVDEV_OFFSET).into();
        keyboard.with_xkb_state(self, |ctx| {
            let xkb = ctx.xkb().lock().unwrap();
            // SAFETY: the keymap and state references don't outlive this closure.
            let (keymap, live) = unsafe { (xkb.keymap(), xkb.state()) };
            let held = live.serialize_mods(xkb::STATE_MODS_DEPRESSED);
            let locked = live.serialize_mods(xkb::STATE_MODS_LOCKED);
            let group = live.serialize_layout(xkb::STATE_LAYOUT_EFFECTIVE);
            [0, held].into_iter().all(|held| {
                let mut scratch = xkb::State::new(keymap);
                scratch.update_mask(held, 0, locked, 0, 0, group);
                let mut m = ModifiersState::default();
                m.update_with(&scratch);
                let before = *(lock.state)(&mut m);
                scratch.update_key(key, xkb::KeyDirection::Down);
                scratch.update_key(key, xkb::KeyDirection::Up);
                m.update_with(&scratch);
                *(lock.state)(&mut m) != before
            })
        })
    }

    /// [means_alt] in `m`, with the keys held now.
    pub fn means_alt(&self, m: &ModifiersState) -> bool {
        means_alt(m.iso_level3_shift, |k| self.pressed_keys.contains_key(&k))
    }

    /// Sets the modifier state and tells the focused client when it changed.
    pub fn set_modifiers(&mut self, keyboard: &KeyboardHandle<State>, m: ModifiersState) {
        if keyboard.set_modifier_state(m) != 0
            && let Some(focus) = keyboard.current_focus()
        {
            let seat = self.seat.clone();
            focus.modifiers(&seat, self, keyboard.modifier_state(), SERIAL_COUNTER.next_serial());
        }
    }
}
