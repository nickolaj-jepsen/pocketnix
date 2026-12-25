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

use crate::state::State;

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
        let old = keyboard.modifier_state();
        if let Err(e) = keyboard.set_xkb_config(self, config) {
            warn!("keyboard layout {:?} variant {:?}: {e}; keeping the current keymap", want.0, want.1);
            return;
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

    /// Whether Android's Alt means Alt in `m`. Android sets it for AltGr too, so while AltGr has
    /// level 3 on, only a held left Alt does.
    pub fn means_alt(&self, m: &ModifiersState) -> bool {
        const KEY_LEFTALT: u32 = 56;
        const KEY_RIGHTALT: u32 = 100;
        let altgr = m.iso_level3_shift && self.pressed_keys.contains_key(&KEY_RIGHTALT);
        !altgr || self.pressed_keys.contains_key(&KEY_LEFTALT)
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
