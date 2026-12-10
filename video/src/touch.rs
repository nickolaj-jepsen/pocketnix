//! Touch, by way of the touch helper (`pocketnix-touch`), which holds the guest's touchscreen: a
//! uinput device the desktop's libinput backend reads, so that TOUCH_* reach clients as
//! `wl_touch`, which no virtual-device protocol offers. The connection is made before the
//! desktop's first client, and held for the session: a seat that loses its last touch device
//! loses the capability, and a client needs a round trip to see it gained.

use anyhow::{Context, Result, bail};
use std::io::{Read, Write};
use std::os::unix::net::UnixStream;
use std::path::Path;
use std::time::Duration;

use crate::contact::{Contact, MESSAGE, RANGE, READY, SLOTS};
use crate::proto::TouchEvent;

/// How long the helper may take to start and make its device.
const READY_WAIT: Duration = Duration::from_secs(5);
/// A helper that takes no more for this long is taken for gone.
const WRITE_WAIT: Duration = Duration::from_secs(2);

/// Which app contact is in which slot, and what a TOUCH_* turns into.
#[derive(Default)]
struct Contacts {
    slots: [Option<u32>; SLOTS as usize],
}

impl Contacts {
    fn slot_of(&self, id: u32) -> Option<u8> {
        self.slots.iter().position(|s| *s == Some(id)).map(|s| s as u8)
    }

    /// The contact for one message, over a stream of `size`. A point the device can't hold or
    /// doesn't know reaches nothing.
    fn contact(&mut self, ev: TouchEvent, (width, height): (u32, u32)) -> Option<Contact> {
        Some(match ev {
            TouchEvent::Down { id, x, y } => {
                let (x, y) = (normalise(x, width), normalise(y, height));
                if let Some(slot) = self.slot_of(id) {
                    Contact::Move { slot, x, y }
                } else {
                    let slot = self.slots.iter().position(Option::is_none)?;
                    self.slots[slot] = Some(id);
                    Contact::Down { slot: slot as u8, x, y }
                }
            }
            TouchEvent::Motion { id, x, y } => {
                Contact::Move { slot: self.slot_of(id)?, x: normalise(x, width), y: normalise(y, height) }
            }
            TouchEvent::Up { id } => {
                let slot = self.slot_of(id)?;
                self.slots[slot as usize] = None;
                Contact::Up { slot }
            }
            TouchEvent::Cancel => {
                self.slots = Default::default();
                Contact::Cancel
            }
            TouchEvent::Frame => Contact::Frame,
        })
    }
}

/// A position along an extent as the device's range: 0 for what isn't a position.
fn normalise(at: f32, extent: u32) -> u16 {
    if !at.is_finite() || extent == 0 {
        return 0;
    }
    (at as f64 / extent as f64 * RANGE as f64).round().clamp(0.0, RANGE as f64) as u16
}

/// A connection to the helper, whose device exists.
pub struct Touchscreen {
    conn: UnixStream,
    contacts: Contacts,
}

impl Touchscreen {
    /// Connects, or says why touch is off: no helper, or one that has no device.
    pub fn connect(socket: &Path) -> Result<Self> {
        let mut conn =
            UnixStream::connect(socket).with_context(|| format!("connecting to {}", socket.display()))?;
        conn.set_read_timeout(Some(READY_WAIT))?;
        let mut ready = [0u8];
        conn.read_exact(&mut ready).context("the touch helper never said it was ready")?;
        if ready[0] != READY {
            bail!("the touch helper said {} for ready", ready[0]);
        }
        conn.set_write_timeout(Some(WRITE_WAIT))?;
        Ok(Self { conn, contacts: Contacts::default() })
    }

    /// Whether the helper still holds the connection: it reads end-of-file once the helper is gone
    /// or has dropped this client for another. A write finds that out only when a touch comes.
    pub fn is_alive(&self) -> bool {
        use std::os::fd::AsRawFd;
        let mut byte = 0u8;
        // SAFETY: a one-byte buffer, and a socket the connection owns.
        let n = unsafe {
            libc::recv(self.conn.as_raw_fd(), (&raw mut byte).cast(), 1, libc::MSG_PEEK | libc::MSG_DONTWAIT)
        };
        n != 0 && (n > 0 || std::io::Error::last_os_error().kind() == std::io::ErrorKind::WouldBlock)
    }

    /// Applies a TOUCH_* over the stream's current size. An error means the helper is gone.
    pub fn handle(&mut self, ev: TouchEvent, size: (u32, u32)) -> Result<()> {
        let Some(contact) = self.contacts.contact(ev, size) else {
            return Ok(());
        };
        let bytes: [u8; MESSAGE] = contact.encode();
        self.conn.write_all(&bytes).context("writing to the touch helper")
    }

    /// Lifts every contact: the stream ended, or the app cancelled.
    pub fn release(&mut self) -> Result<()> {
        self.handle(TouchEvent::Cancel, (0, 0))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const SIZE: (u32, u32) = (1280, 720);

    #[test]
    fn a_connection_is_alive_until_the_helper_drops_it() {
        let dir = std::env::temp_dir().join(format!("pocketnix-touch-test-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let socket = dir.join("touch.sock");
        let listener = std::os::unix::net::UnixListener::bind(&socket).unwrap();
        let helper = std::thread::spawn(move || {
            let (mut conn, _) = listener.accept().unwrap();
            conn.write_all(&[READY]).unwrap();
            conn
        });
        let touch = Touchscreen::connect(&socket).unwrap();
        let helper_side = helper.join().unwrap();
        assert!(touch.is_alive());
        drop(helper_side);
        assert!(!touch.is_alive());
        std::fs::remove_dir_all(&dir).unwrap();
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
        let a = c.contact(TouchEvent::Down { id: 7, x: 252.0, y: 252.0 }, (504, 504));
        let b = c.contact(TouchEvent::Motion { id: 7, x: 252.0, y: 252.0 }, (1008, 504));
        assert_eq!(a, Some(Contact::Down { slot: 0, x: 16384, y: 16384 }));
        assert_eq!(b, Some(Contact::Move { slot: 0, x: 8192, y: 16384 }));
    }

    #[test]
    fn contacts_take_the_first_free_slot_and_free_it() {
        let mut c = Contacts::default();
        let down = |id| TouchEvent::Down { id, x: 1.0, y: 1.0 };
        assert!(matches!(c.contact(down(40), SIZE), Some(Contact::Down { slot: 0, .. })));
        assert!(matches!(c.contact(down(41), SIZE), Some(Contact::Down { slot: 1, .. })));
        assert_eq!(c.contact(TouchEvent::Up { id: 40 }, SIZE), Some(Contact::Up { slot: 0 }));
        assert!(matches!(c.contact(down(42), SIZE), Some(Contact::Down { slot: 0, .. })));
    }

    #[test]
    fn a_second_down_for_a_held_contact_moves_it() {
        let mut c = Contacts::default();
        c.contact(TouchEvent::Down { id: 3, x: 1.0, y: 1.0 }, SIZE);
        assert!(matches!(
            c.contact(TouchEvent::Down { id: 3, x: 640.0, y: 1.0 }, SIZE),
            Some(Contact::Move { slot: 0, x: 16384, .. })
        ));
    }

    #[test]
    fn a_cancel_frees_every_slot() {
        let mut c = Contacts::default();
        c.contact(TouchEvent::Down { id: 1, x: 5.0, y: 5.0 }, SIZE);
        assert_eq!(c.contact(TouchEvent::Cancel, SIZE), Some(Contact::Cancel));
        assert_eq!(c.contact(TouchEvent::Motion { id: 1, x: 1.0, y: 1.0 }, SIZE), None);
    }

    #[test]
    fn what_the_device_cannot_hold_reaches_nothing() {
        let mut c = Contacts::default();
        assert_eq!(c.contact(TouchEvent::Motion { id: 3, x: 1.0, y: 1.0 }, SIZE), None);
        assert_eq!(c.contact(TouchEvent::Up { id: 3 }, SIZE), None);
        for id in 0..u32::from(SLOTS) {
            assert!(c.contact(TouchEvent::Down { id, x: 1.0, y: 1.0 }, SIZE).is_some());
        }
        assert_eq!(c.contact(TouchEvent::Down { id: 99, x: 1.0, y: 1.0 }, SIZE), None);
    }
}
