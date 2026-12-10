//! The touchscreen: a uinput device the desktop's libinput backend reads, so that TOUCH_* reach
//! clients as `wl_touch`, which no virtual-device protocol offers. The device is made once, before
//! the desktop's first client, and held for the session: a seat that loses its last touch device
//! loses the capability, and a client needs a round trip to see it gained.

use anyhow::{Context, Result, bail};
use std::fs::{File, OpenOptions};
use std::io::Write;
use std::os::fd::AsRawFd;
use std::os::unix::fs::OpenOptionsExt;

use crate::proto::TouchEvent;

/// The device's name: the module's udev rule matches it.
const NAME: &[u8] = b"pocketnix touch";
/// Positions are normalised to 0..=RANGE over the stream's size.
const RANGE: i32 = 32767;
/// Contacts at once; evdev's type B protocol numbers them as slots.
const SLOTS: usize = 10;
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
type Event = (u16, u16, i32);

/// Which contact is in which slot, and what a TOUCH_* turns into.
#[derive(Default)]
struct Contacts {
    slots: [Option<u32>; SLOTS],
    tracking: i32,
    /// Events written since the last SYN_REPORT.
    dirty: bool,
}

impl Contacts {
    fn slot_of(&self, id: u32) -> Option<usize> {
        self.slots.iter().position(|s| *s == Some(id))
    }

    fn position(slot: usize, x: f32, y: f32, (width, height): (u32, u32)) -> [Event; 5] {
        let (nx, ny) = (normalise(x, width), normalise(y, height));
        [
            (EV_ABS, ABS_MT_SLOT, slot as i32),
            (EV_ABS, ABS_MT_POSITION_X, nx),
            (EV_ABS, ABS_MT_POSITION_Y, ny),
            (EV_ABS, ABS_X, nx),
            (EV_ABS, ABS_Y, ny),
        ]
    }

    fn lift(&mut self, slot: usize, out: &mut Vec<Event>) {
        self.slots[slot] = None;
        out.push((EV_ABS, ABS_MT_SLOT, slot as i32));
        out.push((EV_ABS, ABS_MT_TRACKING_ID, -1));
        if self.slots.iter().all(Option::is_none) {
            out.push((EV_KEY, BTN_TOUCH, 0));
        }
    }

    /// The events for one message, over a stream of `size`. A point the device can't hold or
    /// doesn't know reaches nothing.
    fn events(&mut self, ev: TouchEvent, size: (u32, u32)) -> Vec<Event> {
        let mut out = Vec::new();
        match ev {
            TouchEvent::Down { id, x, y } => {
                if let Some(slot) = self.slot_of(id) {
                    out.extend(Self::position(slot, x, y, size));
                } else if let Some(slot) = self.slots.iter().position(Option::is_none) {
                    let first = self.slots.iter().all(Option::is_none);
                    self.slots[slot] = Some(id);
                    self.tracking = (self.tracking + 1) % (TRACKING_MAX + 1);
                    out.push((EV_ABS, ABS_MT_SLOT, slot as i32));
                    out.push((EV_ABS, ABS_MT_TRACKING_ID, self.tracking));
                    out.extend(Self::position(slot, x, y, size));
                    if first {
                        out.push((EV_KEY, BTN_TOUCH, 1));
                    }
                }
            }
            TouchEvent::Motion { id, x, y } => {
                if let Some(slot) = self.slot_of(id) {
                    out.extend(Self::position(slot, x, y, size));
                }
            }
            TouchEvent::Up { id } => {
                if let Some(slot) = self.slot_of(id) {
                    self.lift(slot, &mut out);
                }
            }
            TouchEvent::Cancel => {
                for slot in 0..SLOTS {
                    if self.slots[slot].is_some() {
                        self.lift(slot, &mut out);
                    }
                }
                // A lift whose frame never came is reported here too.
                if !out.is_empty() || self.dirty {
                    out.push((EV_SYN, 0, 0));
                    self.dirty = false;
                }
            }
            TouchEvent::Frame => {
                if self.dirty {
                    out.push((EV_SYN, 0, 0));
                    self.dirty = false;
                }
            }
        }
        if !out.is_empty() && out.last() != Some(&(EV_SYN, 0, 0)) {
            self.dirty = true;
        }
        out
    }
}

/// A position along an extent as the device's range: 0 for what isn't a position.
fn normalise(at: f32, extent: u32) -> i32 {
    if !at.is_finite() || extent == 0 {
        return 0;
    }
    (at as f64 / extent as f64 * RANGE as f64).round().clamp(0.0, RANGE as f64) as i32
}

/// The held device.
pub struct Touchscreen {
    file: File,
    contacts: Contacts,
    /// A failed write is logged once: a vanished device fails every message after it.
    write_failed: bool,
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

impl Touchscreen {
    /// Makes the device, or says why it can't: no `/dev/uinput`, or none this user may open.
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
        for (code, maximum, resolution) in [
            (ABS_X, RANGE, 100),
            (ABS_Y, RANGE, 100),
            (ABS_MT_SLOT, SLOTS as i32 - 1, 0),
            (ABS_MT_POSITION_X, RANGE, 100),
            (ABS_MT_POSITION_Y, RANGE, 100),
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
        Ok(Self { file, contacts: Contacts::default(), write_failed: false })
    }

    /// Applies a TOUCH_* over the stream's current size.
    pub fn handle(&mut self, ev: TouchEvent, size: (u32, u32)) {
        let events = self.contacts.events(ev, size);
        self.write(&events);
    }

    /// Lifts every contact: the stream ended, or the app cancelled.
    pub fn release(&mut self) {
        self.handle(TouchEvent::Cancel, (0, 0));
    }

    fn write(&mut self, events: &[Event]) {
        if events.is_empty() {
            return;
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
        if let Err(e) = self.file.write_all(&bytes) {
            if !std::mem::replace(&mut self.write_failed, true) {
                eprintln!("writing to the touchscreen: {e}");
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const SIZE: (u32, u32) = (1280, 720);

    fn position(events: &[Event]) -> (i32, i32) {
        let get = |code| events.iter().find(|e| e.1 == code).map(|e| e.2).expect("a position");
        (get(ABS_MT_POSITION_X), get(ABS_MT_POSITION_Y))
    }

    #[test]
    fn a_position_is_normalised_over_the_stream_size() {
        assert_eq!(normalise(0.0, 1280), 0);
        assert_eq!(normalise(640.0, 1280), 16384);
        assert_eq!(normalise(1280.0, 1280), 32767);
        assert_eq!(normalise(-5.0, 1280), 0);
        assert_eq!(normalise(9999.0, 1280), 32767);
        assert_eq!(normalise(f32::NAN, 1280), 0);
        assert_eq!(normalise(10.0, 0), 0);
    }

    #[test]
    fn a_resize_changes_what_a_pixel_is() {
        let mut c = Contacts::default();
        let a = c.events(TouchEvent::Down { id: 7, x: 252.0, y: 252.0 }, (504, 504));
        let b = c.events(TouchEvent::Motion { id: 7, x: 252.0, y: 252.0 }, (1008, 504));
        assert_eq!(position(&a), (16384, 16384));
        assert_eq!(position(&b), (8192, 16384));
    }

    #[test]
    fn a_touch_down_and_up_fill_a_slot_and_free_it() {
        let mut c = Contacts::default();
        let down = c.events(TouchEvent::Down { id: 40, x: 640.0, y: 360.0 }, SIZE);
        assert!(down.contains(&(EV_KEY, BTN_TOUCH, 1)));
        assert!(down.contains(&(EV_ABS, ABS_MT_SLOT, 0)));
        let second = c.events(TouchEvent::Down { id: 41, x: 1.0, y: 1.0 }, SIZE);
        assert!(second.contains(&(EV_ABS, ABS_MT_SLOT, 1)));
        assert!(!second.iter().any(|e| e.1 == BTN_TOUCH), "only the first contact presses");
        let up = c.events(TouchEvent::Up { id: 40 }, SIZE);
        assert!(up.contains(&(EV_ABS, ABS_MT_TRACKING_ID, -1)));
        assert!(!up.iter().any(|e| e.1 == BTN_TOUCH), "one contact is still down");
        let last = c.events(TouchEvent::Up { id: 41 }, SIZE);
        assert!(last.contains(&(EV_KEY, BTN_TOUCH, 0)));
    }

    #[test]
    fn a_frame_ends_one_set_of_changes_and_only_one() {
        let mut c = Contacts::default();
        assert!(c.events(TouchEvent::Frame, SIZE).is_empty());
        c.events(TouchEvent::Down { id: 1, x: 5.0, y: 5.0 }, SIZE);
        assert_eq!(c.events(TouchEvent::Frame, SIZE), vec![(EV_SYN, 0, 0)]);
        assert!(c.events(TouchEvent::Frame, SIZE).is_empty());
    }

    #[test]
    fn a_cancel_lifts_every_contact_and_reports() {
        let mut c = Contacts::default();
        c.events(TouchEvent::Down { id: 1, x: 5.0, y: 5.0 }, SIZE);
        c.events(TouchEvent::Down { id: 2, x: 9.0, y: 9.0 }, SIZE);
        let out = c.events(TouchEvent::Cancel, SIZE);
        assert_eq!(out.iter().filter(|e| *e == &(EV_ABS, ABS_MT_TRACKING_ID, -1)).count(), 2);
        assert_eq!(out.last(), Some(&(EV_SYN, 0, 0)));
        assert!(c.events(TouchEvent::Motion { id: 1, x: 1.0, y: 1.0 }, SIZE).is_empty());
        assert!(c.events(TouchEvent::Cancel, SIZE).is_empty());
    }

    #[test]
    fn a_cancel_reports_a_lift_no_frame_followed() {
        let mut c = Contacts::default();
        c.events(TouchEvent::Down { id: 1, x: 5.0, y: 5.0 }, SIZE);
        c.events(TouchEvent::Frame, SIZE);
        c.events(TouchEvent::Up { id: 1 }, SIZE);
        let out = c.events(TouchEvent::Cancel, SIZE);
        assert_eq!(out.last(), Some(&(EV_SYN, 0, 0)));
        assert!(c.events(TouchEvent::Frame, SIZE).is_empty());
    }

    #[test]
    fn what_the_device_cannot_hold_reaches_nothing() {
        let mut c = Contacts::default();
        assert!(c.events(TouchEvent::Motion { id: 3, x: 1.0, y: 1.0 }, SIZE).is_empty());
        assert!(c.events(TouchEvent::Up { id: 3 }, SIZE).is_empty());
        for id in 0..SLOTS as u32 {
            assert!(!c.events(TouchEvent::Down { id, x: 1.0, y: 1.0 }, SIZE).is_empty());
        }
        assert!(c.events(TouchEvent::Down { id: 99, x: 1.0, y: 1.0 }, SIZE).is_empty());
    }

    #[test]
    fn a_tracking_id_wraps_within_what_the_device_declares() {
        let mut c = Contacts { tracking: TRACKING_MAX, ..Contacts::default() };
        let out = c.events(TouchEvent::Down { id: 1, x: 1.0, y: 1.0 }, SIZE);
        assert!(out.contains(&(EV_ABS, ABS_MT_TRACKING_ID, 0)));
    }
}
