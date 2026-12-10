//! The touchscreen itself: a uinput device with touch capabilities only, which the desktop's
//! libinput backend reads, and the evdev events each contact turns into.

use anyhow::{Context, Result, bail};
use std::fs::{File, OpenOptions};
use std::io::Write;
use std::os::fd::AsRawFd;
use std::os::unix::fs::OpenOptionsExt;

use crate::contact::{Contact, RANGE, SLOTS};

/// The device's name: the module's udev rule matches it.
const NAME: &[u8] = b"pocketnix touch";
/// Tracking ids wrap within what the device declares.
const TRACKING_MAX: i32 = 65535;

const EV_SYN: u16 = 0;
const EV_KEY: u16 = 1;
const EV_ABS: u16 = 3;
const BTN_TOUCH: u16 = 0x14a;
const ABS_X: u16 = 0x00;
const ABS_Y: u16 = 0x01;
const ABS_MT_SLOT: u16 = 0x2f;
const ABS_MT_POSITION_X: u16 = 0x35;
const ABS_MT_POSITION_Y: u16 = 0x36;
const ABS_MT_TRACKING_ID: u16 = 0x39;
const INPUT_PROP_DIRECT: libc::c_int = 1;

// <linux/uinput.h>
const UI_DEV_CREATE: libc::c_ulong = 0x5501;
const UI_DEV_SETUP: libc::c_ulong = 0x405c_5503;
const UI_ABS_SETUP: libc::c_ulong = 0x401c_5504;
const UI_SET_EVBIT: libc::c_ulong = 0x4004_5564;
const UI_SET_KEYBIT: libc::c_ulong = 0x4004_5565;
const UI_SET_ABSBIT: libc::c_ulong = 0x4004_5567;
const UI_SET_PROPBIT: libc::c_ulong = 0x4004_556e;

/// One `input_event`'s fields; the kernel stamps the time itself.
pub type Event = (u16, u16, i32);

/// Which slots are held, and the events a contact turns into. A contact that doesn't fit the
/// slots' state (a down on a held slot, a move or up on a free one) is refused like a malformed
/// one.
#[derive(Default)]
pub struct Pad {
    held: [bool; SLOTS as usize],
    tracking: i32,
    /// Events written since the last SYN_REPORT.
    dirty: bool,
}

impl Pad {
    fn position(slot: u8, x: u16, y: u16) -> [Event; 5] {
        let (x, y) = (i32::from(x), i32::from(y));
        [
            (EV_ABS, ABS_MT_SLOT, i32::from(slot)),
            (EV_ABS, ABS_MT_POSITION_X, x),
            (EV_ABS, ABS_MT_POSITION_Y, y),
            (EV_ABS, ABS_X, x),
            (EV_ABS, ABS_Y, y),
        ]
    }

    fn lift(&mut self, slot: usize, out: &mut Vec<Event>) {
        self.held[slot] = false;
        out.push((EV_ABS, ABS_MT_SLOT, slot as i32));
        out.push((EV_ABS, ABS_MT_TRACKING_ID, -1));
        if !self.held.iter().any(|h| *h) {
            out.push((EV_KEY, BTN_TOUCH, 0));
        }
    }

    /// The events for one contact, or why it's refused.
    pub fn events(&mut self, c: Contact) -> Result<Vec<Event>> {
        let mut out = Vec::new();
        match c {
            Contact::Down { slot, x, y } => {
                if self.held[slot as usize] {
                    bail!("a down on held slot {slot}");
                }
                let first = !self.held.iter().any(|h| *h);
                self.held[slot as usize] = true;
                self.tracking = (self.tracking + 1) % (TRACKING_MAX + 1);
                out.push((EV_ABS, ABS_MT_SLOT, i32::from(slot)));
                out.push((EV_ABS, ABS_MT_TRACKING_ID, self.tracking));
                out.extend(Self::position(slot, x, y));
                if first {
                    out.push((EV_KEY, BTN_TOUCH, 1));
                }
            }
            Contact::Move { slot, x, y } => {
                if !self.held[slot as usize] {
                    bail!("a move on free slot {slot}");
                }
                out.extend(Self::position(slot, x, y));
            }
            Contact::Up { slot } => {
                if !self.held[slot as usize] {
                    bail!("an up on free slot {slot}");
                }
                self.lift(slot as usize, &mut out);
            }
            Contact::Cancel => return Ok(self.cancel()),
            Contact::Frame => {
                if self.dirty {
                    out.push((EV_SYN, 0, 0));
                    self.dirty = false;
                }
                return Ok(out);
            }
        }
        self.dirty = true;
        Ok(out)
    }

    /// Lifts every contact and reports, as for a peer that's gone.
    pub fn cancel(&mut self) -> Vec<Event> {
        let mut out = Vec::new();
        for slot in 0..self.held.len() {
            if self.held[slot] {
                self.lift(slot, &mut out);
            }
        }
        // A lift whose frame never came is reported here too.
        if !out.is_empty() || self.dirty {
            out.push((EV_SYN, 0, 0));
            self.dirty = false;
        }
        out
    }
}

/// The held device. Its descriptor never leaves this process: whoever holds one could destroy the
/// device and make another of any kind.
pub struct Device {
    file: File,
}

fn ioctl(fd: &File, request: libc::c_ulong, arg: *const libc::c_void) -> Result<()> {
    // SAFETY: `request` is a uinput ioctl whose argument is the integer or the struct `arg` points
    // to, which the caller builds to the size the request encodes.
    if unsafe { libc::ioctl(fd.as_raw_fd(), request, arg) } < 0 {
        return Err(std::io::Error::last_os_error().into());
    }
    Ok(())
}

fn ioctl_int(fd: &File, request: libc::c_ulong, value: libc::c_int) -> Result<()> {
    ioctl(fd, request, value as usize as *const libc::c_void)
}

impl Device {
    /// Makes the device, or says why it can't: no `/dev/uinput`, or none this process may open.
    pub fn create() -> Result<Self> {
        let file = OpenOptions::new()
            .write(true)
            .custom_flags(libc::O_NONBLOCK | libc::O_CLOEXEC)
            .open("/dev/uinput")
            .context("opening /dev/uinput")?;
        ioctl_int(&file, UI_SET_PROPBIT, INPUT_PROP_DIRECT)?;
        ioctl_int(&file, UI_SET_EVBIT, EV_KEY as _)?;
        ioctl_int(&file, UI_SET_KEYBIT, BTN_TOUCH as _)?;
        ioctl_int(&file, UI_SET_EVBIT, EV_ABS as _)?;
        let range = i32::from(RANGE);
        for (code, maximum, resolution) in [
            (ABS_X, range, 100),
            (ABS_Y, range, 100),
            (ABS_MT_SLOT, i32::from(SLOTS) - 1, 0),
            (ABS_MT_POSITION_X, range, 100),
            (ABS_MT_POSITION_Y, range, 100),
            (ABS_MT_TRACKING_ID, TRACKING_MAX, 0),
        ] {
            ioctl_int(&file, UI_SET_ABSBIT, code as _)?;
            // struct uinput_abs_setup: the code, then input_absinfo (value, min, max, fuzz, flat, res).
            let mut setup = [0u8; 28];
            setup[0..2].copy_from_slice(&code.to_ne_bytes());
            for (at, v) in [(8, 0), (12, maximum), (16, 0), (20, 0), (24, resolution)] {
                setup[at..at + 4].copy_from_slice(&(v as i32).to_ne_bytes());
            }
            ioctl(&file, UI_ABS_SETUP, setup.as_ptr().cast())?;
        }
        // The vendor and product are the udev rule's (`pocketnix.guest` in nix/module.nix) to match.
        // struct uinput_setup: input_id (bus, vendor, product, version), the name, ff_effects_max.
        let mut setup = [0u8; 92];
        for (at, v) in [(0, 0x06u16), (2, 0x1209), (4, 0x7070), (6, 1)] {
            setup[at..at + 2].copy_from_slice(&v.to_ne_bytes());
        }
        if NAME.len() >= 80 {
            bail!("the device's name is too long");
        }
        setup[8..8 + NAME.len()].copy_from_slice(NAME);
        ioctl(&file, UI_DEV_SETUP, setup.as_ptr().cast())?;
        ioctl(&file, UI_DEV_CREATE, std::ptr::null())?;
        Ok(Self { file })
    }

    pub fn write(&mut self, events: &[Event]) -> Result<()> {
        if events.is_empty() {
            return Ok(());
        }
        // struct input_event: a timeval the kernel overwrites, then type, code, value.
        let time = std::mem::size_of::<libc::timeval>();
        let mut bytes = Vec::with_capacity(events.len() * (time + 8));
        for (ty, code, value) in events {
            bytes.extend(std::iter::repeat_n(0u8, time));
            bytes.extend_from_slice(&ty.to_ne_bytes());
            bytes.extend_from_slice(&code.to_ne_bytes());
            bytes.extend_from_slice(&value.to_ne_bytes());
        }
        self.file.write_all(&bytes).context("writing to the touchscreen")
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn position(events: &[Event]) -> (i32, i32) {
        let get = |code| events.iter().find(|e| e.1 == code).map(|e| e.2).expect("a position");
        (get(ABS_MT_POSITION_X), get(ABS_MT_POSITION_Y))
    }

    #[test]
    fn a_down_and_up_fill_a_slot_and_free_it() {
        let mut p = Pad::default();
        let down = p.events(Contact::Down { slot: 0, x: 16384, y: 100 }).unwrap();
        assert!(down.contains(&(EV_KEY, BTN_TOUCH, 1)));
        assert!(down.contains(&(EV_ABS, ABS_MT_SLOT, 0)));
        assert_eq!(position(&down), (16384, 100));
        let second = p.events(Contact::Down { slot: 1, x: 1, y: 1 }).unwrap();
        assert!(second.contains(&(EV_ABS, ABS_MT_SLOT, 1)));
        assert!(!second.iter().any(|e| e.1 == BTN_TOUCH), "only the first contact presses");
        let up = p.events(Contact::Up { slot: 0 }).unwrap();
        assert!(up.contains(&(EV_ABS, ABS_MT_TRACKING_ID, -1)));
        assert!(!up.iter().any(|e| e.1 == BTN_TOUCH), "one contact is still down");
        let last = p.events(Contact::Up { slot: 1 }).unwrap();
        assert!(last.contains(&(EV_KEY, BTN_TOUCH, 0)));
    }

    #[test]
    fn a_contact_that_doesnt_fit_the_slots_is_refused() {
        let mut p = Pad::default();
        assert!(p.events(Contact::Move { slot: 2, x: 1, y: 1 }).is_err());
        assert!(p.events(Contact::Up { slot: 2 }).is_err());
        p.events(Contact::Down { slot: 2, x: 1, y: 1 }).unwrap();
        assert!(p.events(Contact::Down { slot: 2, x: 5, y: 5 }).is_err());
    }

    #[test]
    fn a_frame_ends_one_set_of_changes_and_only_one() {
        let mut p = Pad::default();
        assert!(p.events(Contact::Frame).unwrap().is_empty());
        p.events(Contact::Down { slot: 0, x: 5, y: 5 }).unwrap();
        assert_eq!(p.events(Contact::Frame).unwrap(), vec![(EV_SYN, 0, 0)]);
        assert!(p.events(Contact::Frame).unwrap().is_empty());
    }

    #[test]
    fn a_cancel_lifts_every_contact_and_reports() {
        let mut p = Pad::default();
        p.events(Contact::Down { slot: 0, x: 5, y: 5 }).unwrap();
        p.events(Contact::Down { slot: 4, x: 9, y: 9 }).unwrap();
        let out = p.events(Contact::Cancel).unwrap();
        assert_eq!(out.iter().filter(|e| *e == &(EV_ABS, ABS_MT_TRACKING_ID, -1)).count(), 2);
        assert_eq!(out.last(), Some(&(EV_SYN, 0, 0)));
        assert!(p.events(Contact::Move { slot: 0, x: 1, y: 1 }).is_err());
        assert!(p.cancel().is_empty());
    }

    #[test]
    fn a_cancel_reports_a_lift_no_frame_followed() {
        let mut p = Pad::default();
        p.events(Contact::Down { slot: 0, x: 5, y: 5 }).unwrap();
        p.events(Contact::Frame).unwrap();
        p.events(Contact::Up { slot: 0 }).unwrap();
        assert_eq!(p.cancel().last(), Some(&(EV_SYN, 0, 0)));
        assert!(p.events(Contact::Frame).unwrap().is_empty());
    }

    #[test]
    fn a_tracking_id_wraps_within_what_the_device_declares() {
        let mut p = Pad { tracking: TRACKING_MAX, ..Pad::default() };
        let out = p.events(Contact::Down { slot: 0, x: 1, y: 1 }).unwrap();
        assert!(out.contains(&(EV_ABS, ABS_MT_TRACKING_ID, 0)));
    }
}
