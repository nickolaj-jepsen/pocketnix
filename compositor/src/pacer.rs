//! Frame-callback pacing for windows an emitter shows.

use std::collections::HashMap;
use std::collections::VecDeque;
use std::time::Duration;
use std::time::Instant;

use smithay::reexports::wayland_server::protocol::wl_callback::WlCallback;

use crate::scene::WindowView;
use crate::stats::Stats;

/// The most unpresented groups remembered per window.
const MAX_UNPRESENTED: usize = 64;

/// How many bytes of groups older than a window's newest may be on their
/// way to the screen while its clients draw the next frame: past that, more
/// frames only queue in the transport and show later.
const IN_FLIGHT_BYTES: usize = 1 << 20;

/// The most frames a second a window gets while nobody touches it, unless
/// `--animation-rate` says.
pub const ANIMATION_RATE: f64 = 60.0;

/// How long after input a window keeps the display's full rate: as long as a
/// flick goes on scrolling after the finger lifts.
const LIVELY: Duration = Duration::from_secs(2);

/// The share of its distance to the display's frames, as a divisor, that a
/// limited window's next frame makes up at each PRESENTED.
const STEER: u64 = 8;

/// The seq the app must present before the callbacks of a window's newest
/// group fire, or None to fire them now. `unpresented` holds the window's
/// unpresented groups, oldest first, newest included: each one's last seq
/// and its bytes on the wire. At most `frames_in_flight` of them stay
/// unpresented when the callbacks fire, and those older than the newest
/// hold at most IN_FLIGHT_BYTES.
fn callback_wait(unpresented: &VecDeque<(u32, usize)>, frames_in_flight: usize) -> Option<u32> {
    let n = unpresented.len();
    let (mut stay, mut ahead) = (0, 0);
    while stay + 1 < frames_in_flight && stay < n {
        if stay > 0 {
            ahead += unpresented[n - 1 - stay].1;
            if ahead > IN_FLIGHT_BYTES {
                break;
            }
        }
        stay += 1;
    }
    n.checked_sub(stay + 1).map(|i| unpresented[i].0)
}

/// How far an untouched window's frames are apart, at the least.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Limit {
    /// Whole display frames, as motion is only even on those.
    interval: Duration,
    /// One display frame.
    frame: Duration,
}

impl Limit {
    /// None where the display isn't at least twice as fast as `rate`, or with a `rate` of 0.
    pub fn new(refresh_mhz: i32, rate: f64) -> Option<Self> {
        let refresh = refresh_mhz as f64 / 1000.0;
        // Displays run a little off their nominal rate: 119.88 Hz is twice 60.
        let frames = ((refresh + 1.0) / rate).floor();
        (rate > 0.0 && frames >= 2.0)
            .then(|| Self { interval: Duration::from_secs_f64(frames / refresh), frame: Duration::from_secs_f64(1.0 / refresh) })
    }
}

/// When one window's callbacks may fire.
#[derive(Default)]
struct Cadence {
    next: Option<Instant>,
    lively_until: Option<Instant>,
}

impl Cadence {
    /// When callbacks that could fire at `now` have to wait until, if they do.
    fn wait(&self, now: Instant, limit: Option<Limit>) -> Option<Instant> {
        limit?;
        if self.lively_until.is_some_and(|t| now < t) {
            return None;
        }
        self.next.filter(|next| now < *next)
    }

    fn fired(&mut self, now: Instant, limit: Option<Limit>) {
        self.next = limit.map(|Limit { interval, .. }| match self.next {
            // A little late: the next one is due as if this one hadn't been, or
            // callbacks that wait on PRESENTED too would lose whole display frames.
            Some(next) if now >= next && now - next < interval => next + interval,
            _ => now + interval,
        });
    }

    /// The consumer showed a frame at `now`. Our clock isn't the display's, so left alone the
    /// callbacks drift across the moment it takes a frame, and frames around that show unevenly.
    /// This steers them to right after it, a little at a time as `now` jitters.
    fn presented(&mut self, now: Instant, limit: Option<Limit>) {
        let (Some(next), Some(Limit { frame, .. })) = (self.next, limit) else { return };
        let Some(ahead) = next.checked_duration_since(now) else { return };
        let frame = frame.as_nanos() as u64;
        let past = ahead.as_nanos() as u64 % frame;
        self.next = Some(if past <= frame / 2 {
            next - Duration::from_nanos(past / STEER)
        } else {
            next + Duration::from_nanos((frame - past) / STEER)
        });
    }
}

/// Frame callbacks of the windows an emitter shows, paced by what its
/// consumer has presented, and for a window nobody touches by a
/// [Limit] too.
pub(crate) struct Pacer {
    /// Per window id, callbacks sent with a commit, with the seq that must
    /// be presented before they fire.
    held: HashMap<u32, Vec<(u32, WlCallback)>>,
    /// Per window id, the groups sent and not yet presented, oldest first:
    /// the last seq of each, and its bytes on the wire.
    unpresented: HashMap<u32, VecDeque<(u32, usize)>>,
    frames_in_flight: usize,
    limit: Option<Limit>,
    /// Per window id, kept until the window goes.
    cadences: HashMap<u32, Cadence>,
    /// Per window id, callbacks that only wait for its cadence.
    due: HashMap<u32, Vec<WlCallback>>,
}

impl Pacer {
    pub(crate) fn new(frames_in_flight: usize) -> Self {
        Self {
            held: HashMap::new(),
            unpresented: HashMap::new(),
            frames_in_flight,
            limit: None,
            cadences: HashMap::new(),
            due: HashMap::new(),
        }
    }

    /// Fires `callbacks`, which nothing else holds back, and those already
    /// due for `window`, or keeps them all until its cadence allows.
    pub(crate) fn release(&mut self, window: u32, callbacks: Vec<WlCallback>, time: u32, stats: &mut Stats) {
        let now = Instant::now();
        let cadence = self.cadences.entry(window).or_default();
        if cadence.wait(now, self.limit).is_some() {
            if !callbacks.is_empty() {
                stats.add("callbacksDelayed", callbacks.len() as u64);
                self.due.entry(window).or_default().extend(callbacks);
            }
            return;
        }
        let mut fire = self.due.remove(&window).unwrap_or_default();
        fire.extend(callbacks);
        if fire.is_empty() {
            return;
        }
        cadence.fired(now, self.limit);
        stats.add("callbacksFired", fire.len() as u64);
        fire.into_iter().for_each(|cb| cb.done(time));
    }

    /// Someone is using `window`: it gets the display's full rate for a while.
    pub(crate) fn touched(&mut self, window: u32, time: u32, stats: &mut Stats) {
        self.cadences.entry(window).or_default().lively_until = Some(Instant::now() + LIVELY);
        self.release(window, Vec::new(), time, stats);
    }

    /// Fires what its window's cadence allows by now, and returns when the next of the rest may.
    pub(crate) fn tick(&mut self, limit: Option<Limit>, time: u32, stats: &mut Stats) -> Option<Instant> {
        self.limit = limit;
        let windows: Vec<u32> = self.due.keys().copied().collect();
        for window in windows {
            self.release(window, Vec::new(), time, stats);
        }
        self.due.keys().filter_map(|w| self.cadences.get(w)?.next).min()
    }

    /// A group for `window` ending at `seq` went out with `callbacks`.
    /// A window the app doesn't show gets no PRESENTED, so its callbacks wait for one.
    pub(crate) fn group_sent(&mut self, window: &WindowView, seq: u32, bytes: usize, callbacks: Vec<WlCallback>, time: u32, stats: &mut Stats) {
        let unpresented = self.unpresented.entry(window.id).or_default();
        unpresented.push_back((seq, bytes));
        if unpresented.len() > MAX_UNPRESENTED {
            unpresented.pop_front();
        }
        if callbacks.is_empty() {
            return;
        }
        match callback_wait(unpresented, if window.visible { self.frames_in_flight } else { 1 }) {
            Some(wait) => {
                self.held.entry(window.id).or_default().extend(callbacks.into_iter().map(|cb| (wait, cb)));
            }
            None => self.release(window.id, callbacks, time, stats),
        }
    }

    /// The consumer showed `window`'s groups up to `seq`.
    pub(crate) fn presented(&mut self, window: u32, seq: u32, time: u32, stats: &mut Stats) {
        if let Some(unpresented) = self.unpresented.get_mut(&window) {
            while unpresented.front().is_some_and(|(s, _)| *s <= seq) {
                unpresented.pop_front();
            }
        }
        if let Some(cadence) = self.cadences.get_mut(&window) {
            cadence.presented(Instant::now(), self.limit);
        }
        let Some(held) = self.held.get_mut(&window) else { return };
        let shown: Vec<WlCallback> = held.extract_if(.., |(s, _)| *s <= seq).map(|(_, cb)| cb).collect();
        if !shown.is_empty() {
            self.release(window, shown, time, stats);
        }
    }

    /// Nothing will present an unmapped window.
    pub(crate) fn window_gone(&mut self, window: u32, time: u32) {
        self.unpresented.remove(&window);
        self.cadences.remove(&window);
        let due = self.due.remove(&window).unwrap_or_default();
        let held = self.held.remove(&window).unwrap_or_default().into_iter().map(|(_, cb)| cb);
        due.into_iter().chain(held).for_each(|cb| cb.done(time));
    }

    /// The callbacks still waiting, per window, for whoever shows it next.
    pub(crate) fn into_held(self) -> impl Iterator<Item = (u32, Vec<WlCallback>)> {
        let held = self.held.into_iter().map(|(window, held)| (window, held.into_iter().map(|(_, cb)| cb).collect()));
        self.due.into_iter().chain(held)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn groups(g: &[(u32, usize)]) -> VecDeque<(u32, usize)> {
        g.iter().copied().collect()
    }

    #[test]
    fn one_in_flight_waits_for_the_newest_group() {
        assert_eq!(callback_wait(&groups(&[(4, 100)]), 1), Some(4));
    }

    #[test]
    fn small_groups_keep_frames_in_flight() {
        assert_eq!(callback_wait(&groups(&[(4, 100)]), 3), None);
        assert_eq!(callback_wait(&groups(&[(4, 100), (5, 100)]), 3), None);
        assert_eq!(callback_wait(&groups(&[(4, 100), (5, 100), (6, 100)]), 3), Some(4));
    }

    #[test]
    fn large_older_groups_shorten_the_pipeline() {
        let big = 8 << 20;
        assert_eq!(callback_wait(&groups(&[(4, big), (5, big)]), 3), Some(4));
        assert_eq!(callback_wait(&groups(&[(4, 100), (5, big)]), 3), None);
    }

    /// Two display frames.
    const APART: Duration = Duration::from_millis(16);
    const LIMIT: Option<Limit> = Some(Limit { interval: APART, frame: Duration::from_millis(8) });

    #[test]
    fn an_animations_frames_are_whole_display_frames() {
        let ms = |refresh, rate| Limit::new(refresh, rate).map(|l| l.interval.as_secs_f64() * 1000.0);
        assert!((ms(120_000, 60.0).unwrap() - 16.667).abs() < 0.001);
        assert!((ms(119_880, 60.0).unwrap() - 16.683).abs() < 0.001);
        assert!((ms(144_000, 60.0).unwrap() - 13.889).abs() < 0.001);
        assert_eq!(ms(90_000, 60.0), None);
        assert_eq!(ms(60_000, 60.0), None);
        assert_eq!(ms(120_000, 0.0), None);
    }

    #[test]
    fn a_window_that_draws_now_and_then_never_waits() {
        let t = Instant::now();
        let mut c = Cadence::default();
        assert_eq!(c.wait(t, LIMIT), None);
        c.fired(t, LIMIT);
        assert_eq!(c.wait(t + APART / 2, LIMIT), Some(t + APART));
        assert_eq!(c.wait(t + APART, LIMIT), None);
        c.fired(t + APART * 10, LIMIT);
        assert_eq!(c.wait(t + APART * 10, LIMIT), Some(t + APART * 11));
    }

    #[test]
    fn a_late_frame_doesnt_delay_the_ones_after_it() {
        let t = Instant::now();
        let mut c = Cadence::default();
        c.fired(t, LIMIT);
        c.fired(t + APART + APART / 4, LIMIT);
        assert_eq!(c.wait(t + APART + APART / 2, LIMIT), Some(t + APART * 2));
    }

    #[test]
    fn a_touched_window_has_the_full_rate_for_a_while() {
        let t = Instant::now();
        let mut c = Cadence { next: None, lively_until: Some(t + LIVELY) };
        c.fired(t, LIMIT);
        assert_eq!(c.wait(t, LIMIT), None);
        let after = t + LIVELY;
        c.fired(after, LIMIT);
        assert_eq!(c.wait(after, LIMIT), Some(after + APART));
    }

    #[test]
    fn frames_settle_right_after_the_displays() {
        // From either side of the display's frames, which come every 8 ms from `t` on.
        for start in [3, 5] {
            let t = Instant::now();
            let mut c = Cadence::default();
            let mut now = t + Duration::from_millis(start);
            for i in 1..100 {
                c.fired(now, LIMIT);
                c.presented(t + APART * i, LIMIT);
                now = c.next.unwrap();
            }
            let off = (now - t).as_micros() % 8000;
            assert!(off.min(8000 - off) < 100, "{off} us past a display frame from {start} ms");
        }
    }
}
