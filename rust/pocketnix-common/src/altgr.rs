//! Android's Alt beside AltGr (docs/gui-protocol.md, Input).

pub const KEY_LEFTALT: u32 = 56;
pub const KEY_RIGHTALT: u32 = 100;

/// Whether MODIFIERS' Alt means Alt. Android sets it for AltGr too, so while the right Alt has
/// `level3` on, only a held left Alt does. `held` says whether a KEY code is held down.
pub fn means_alt(level3: bool, held: impl Fn(u32) -> bool) -> bool {
    let altgr = level3 && held(KEY_RIGHTALT);
    !altgr || held(KEY_LEFTALT)
}
