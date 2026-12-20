//! What the bridge tells the touch helper (`pocketnix-touch`), which alone holds the guest's
//! touchscreen: contacts by slot, already in the device's range. Each message is `MESSAGE` bytes,
//! `[kind u8][slot u8][x u16 LE][y u16 LE]`; the helper answers a connection it admits with one
//! byte, `READY`, once the device exists, and nothing else.

use std::fmt;

/// Positions run 0..=RANGE over the stream's size, on both axes.
pub const RANGE: u16 = 32767;
/// Contacts at once; evdev's type B protocol numbers them as slots.
pub const SLOTS: u8 = 10;
pub const MESSAGE: usize = 6;
pub const READY: u8 = 1;

const DOWN: u8 = 1;
const MOVE: u8 = 2;
const UP: u8 = 3;
const CANCEL: u8 = 4;
const FRAME: u8 = 5;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Contact {
    Down {
        slot: u8,
        x: u16,
        y: u16,
    },
    Move {
        slot: u8,
        x: u16,
        y: u16,
    },
    Up {
        slot: u8,
    },
    /// Lifts every contact.
    Cancel,
    /// Ends one set of changes.
    Frame,
}

/// Why a message was refused.
#[derive(Debug, PartialEq, Eq)]
pub enum Refused {
    Kind(u8),
    Slot(u8),
    Position(u16, u16),
    /// A field the kind doesn't use isn't zero.
    Unused,
}

impl fmt::Display for Refused {
    fn fmt(&self, f: &mut fmt::Formatter) -> fmt::Result {
        match self {
            Refused::Kind(k) => write!(f, "unknown kind {k}"),
            Refused::Slot(s) => write!(f, "slot {s} isn't below {SLOTS}"),
            Refused::Position(x, y) => write!(f, "position {x},{y} is past {RANGE}"),
            Refused::Unused => write!(f, "a field its kind doesn't use is set"),
        }
    }
}

impl Contact {
    pub fn encode(self) -> [u8; MESSAGE] {
        let (kind, slot, x, y) = match self {
            Contact::Down { slot, x, y } => (DOWN, slot, x, y),
            Contact::Move { slot, x, y } => (MOVE, slot, x, y),
            Contact::Up { slot } => (UP, slot, 0, 0),
            Contact::Cancel => (CANCEL, 0, 0, 0),
            Contact::Frame => (FRAME, 0, 0, 0),
        };
        let [x0, x1] = x.to_le_bytes();
        let [y0, y1] = y.to_le_bytes();
        [kind, slot, x0, x1, y0, y1]
    }

    /// The one message these bytes can be, or why they're none.
    pub fn decode(m: [u8; MESSAGE]) -> Result<Self, Refused> {
        let [kind, slot, x0, x1, y0, y1] = m;
        let (x, y) = (u16::from_le_bytes([x0, x1]), u16::from_le_bytes([y0, y1]));
        let positioned = matches!(kind, DOWN | MOVE);
        let slotted = positioned || kind == UP;
        if !(DOWN..=FRAME).contains(&kind) {
            return Err(Refused::Kind(kind));
        }
        if slotted && slot >= SLOTS {
            return Err(Refused::Slot(slot));
        }
        if positioned && (x > RANGE || y > RANGE) {
            return Err(Refused::Position(x, y));
        }
        if (!slotted && slot != 0) || (!positioned && (x, y) != (0, 0)) {
            return Err(Refused::Unused);
        }
        Ok(match kind {
            DOWN => Contact::Down { slot, x, y },
            MOVE => Contact::Move { slot, x, y },
            UP => Contact::Up { slot },
            CANCEL => Contact::Cancel,
            _ => Contact::Frame,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn every_message_decodes_to_itself() {
        for c in [
            Contact::Down { slot: 0, x: 0, y: RANGE },
            Contact::Move { slot: SLOTS - 1, x: RANGE, y: 1 },
            Contact::Up { slot: 3 },
            Contact::Cancel,
            Contact::Frame,
        ] {
            assert_eq!(Contact::decode(c.encode()), Ok(c));
        }
    }

    #[test]
    fn a_kind_the_helper_doesnt_know_is_refused() {
        assert_eq!(Contact::decode([0, 0, 0, 0, 0, 0]), Err(Refused::Kind(0)));
        assert_eq!(Contact::decode([6, 0, 0, 0, 0, 0]), Err(Refused::Kind(6)));
        assert_eq!(Contact::decode([0xff, 0, 0, 0, 0, 0]), Err(Refused::Kind(0xff)));
    }

    #[test]
    fn a_slot_past_the_device_is_refused() {
        assert_eq!(Contact::decode([DOWN, SLOTS, 0, 0, 0, 0]), Err(Refused::Slot(SLOTS)));
        assert_eq!(Contact::decode([UP, 0xff, 0, 0, 0, 0]), Err(Refused::Slot(0xff)));
    }

    #[test]
    fn a_position_past_the_range_is_refused() {
        let past = (RANGE + 1).to_le_bytes();
        assert_eq!(Contact::decode([MOVE, 0, past[0], past[1], 0, 0]), Err(Refused::Position(RANGE + 1, 0)));
        assert_eq!(Contact::decode([DOWN, 0, 0, 0, 0xff, 0xff]), Err(Refused::Position(0, u16::MAX)));
    }

    #[test]
    fn a_field_the_kind_doesnt_use_must_be_zero() {
        assert_eq!(Contact::decode([UP, 1, 5, 0, 0, 0]), Err(Refused::Unused));
        assert_eq!(Contact::decode([CANCEL, 1, 0, 0, 0, 0]), Err(Refused::Unused));
        assert_eq!(Contact::decode([FRAME, 0, 0, 0, 1, 0]), Err(Refused::Unused));
    }
}
