//! The scene: what the Wayland side keeps for whoever shows it. It holds no
//! consumer's state; each consumer tracks how far it has read.

use std::collections::HashMap;
use std::collections::VecDeque;
use std::time::Instant;

use smithay::reexports::wayland_server::protocol::wl_surface::WlSurface;
use smithay::utils::Logical;
use smithay::utils::Point;
use smithay::utils::Size;
use smithay::wayland::compositor::RegionAttributes;

use crate::protocol::Rect;
use crate::windows::Meta;

/// A surface as one layer of a window, bottom to top.
pub struct Layer {
    pub surface: WlSurface,
    pub id: u32,
    /// The toplevel whose tree it's in.
    pub toplevel: u32,
    pub role: &'static str,
    pub parent: u32,
    /// Origin in the window's logical coordinates (origin at the toplevel's
    /// window geometry).
    pub loc: Point<i32, Logical>,
    pub size: Size<i32, Logical>,
    pub mapped: bool,
    pub input: Option<RegionAttributes>,
}

/// A toplevel's metadata as one flush saw it. Sizes are logical.
pub struct ToplevelView {
    pub id: u32,
    /// The parent toplevel's id, 0 for a window.
    pub parent: u32,
    pub title: String,
    pub app_id: String,
    /// The app-list entry it belongs to.
    pub app: String,
    pub launch: String,
    /// Where the window goes; empty for a dialog.
    pub tab: String,
    pub size: Size<i32, Logical>,
    pub min_size: Size<i32, Logical>,
    pub max_size: Size<i32, Logical>,
    pub server_side: bool,
    /// Whether its client has a wl_touch.
    pub touch: bool,
}

/// A window as one flush saw it.
pub struct WindowView {
    pub id: u32,
    pub scale: f64,
    pub visible: bool,
    /// The window's own toplevel, then its dialogs, parents before children.
    pub toplevels: Vec<ToplevelView>,
}

/// What an emitter reads, once per flush. A surface's content, its log and
/// its frame callbacks are behind its layer's `surface`.
pub struct SceneView<'a> {
    pub windows: &'a [WindowView],
    /// Per window id, its layers.
    pub layouts: &'a HashMap<u32, Vec<Layer>>,
    /// Toplevel id → (window id, parent id or 0).
    pub of: &'a HashMap<u32, (u32, u32)>,
    pub meta: &'a mut HashMap<u32, Meta>,
    pub start: Instant,
}

impl SceneView<'_> {
    /// The window `toplevel` draws in, if it's mapped.
    pub fn window_of(&self, toplevel: u32) -> Option<u32> {
        self.of.get(&toplevel).map(|(window, _)| *window)
    }

    /// A timestamp for a frame callback.
    pub fn time_ms(&self) -> u32 {
        self.start.elapsed().as_millis() as u32
    }
}

/// Entries a surface's [DamageLog] keeps.
const LOG_ENTRIES: usize = 256;

/// Rects a surface's [DamageLog] keeps across its entries.
const LOG_RECTS: usize = 8192;

/// What one commit did to a surface's mirror, relative to the mirror before it.
#[derive(Clone, PartialEq, Debug)]
pub enum Change {
    /// The content starts over: a new size or format, or no buffer.
    Full,
    Rects(Vec<Rect>),
    /// Damage big enough to compare the whole buffer with the one before.
    Compared {
        /// When the rows moved: their shift, and the rows the shift doesn't cover.
        scroll: Option<(i32, Vec<Rect>)>,
        /// The rows that differ, or None when most of them do.
        rows: Option<Vec<Rect>>,
    },
}

impl Change {
    fn rect_count(&self) -> usize {
        match self {
            Change::Full => 0,
            Change::Rects(rects) => rects.len(),
            Change::Compared { scroll, rows } => {
                scroll.as_ref().map_or(0, |(_, rects)| rects.len()) + rows.as_ref().map_or(0, Vec::len)
            }
        }
    }
}

/// What a consumer needs to bring its copy of a surface up to date.
#[derive(Clone, Default, PartialEq, Debug)]
pub struct Delta {
    /// Its copy is no base for anything: it needs the whole content.
    pub full: bool,
    /// Shift the copy's rows first, as the protocol's Applying a commit does.
    pub scroll: Option<i32>,
    /// Then copy these out of the mirror.
    pub rects: Vec<Rect>,
}

impl Delta {
    fn absorb(&mut self, change: &Change, area: u64, max_rects: usize) {
        if self.full {
            return;
        }
        match change {
            Change::Full => *self = Delta { full: true, ..Default::default() },
            Change::Rects(rects) => self.add(rects, area, max_rects),
            Change::Compared { scroll, rows } => {
                // A scroll moves the copy's rows, which changes before it have left behind.
                if let Some((dy, rects)) = scroll
                    && self.scroll.is_none()
                    && self.rects.is_empty()
                {
                    self.scroll = Some(*dy);
                    self.rects.clone_from(rects);
                    return;
                }
                match rows {
                    Some(rows) => self.add(rows, area, max_rects),
                    None => *self = Delta { full: true, ..Default::default() },
                }
            }
        }
    }

    fn add(&mut self, rects: &[Rect], area: u64, max_rects: usize) {
        self.rects.extend_from_slice(rects);
        if self.rects.len() > max_rects {
            self.rects = vec![bounding(&self.rects)];
        }
        // Rects pile up over commits; past the buffer's area the whole buffer is cheaper.
        if self.rects.iter().map(Rect::area).sum::<u64>() > area {
            *self = Delta { full: true, ..Default::default() };
        }
    }
}

/// A surface's recent changes, numbered by a content sequence that grows
/// with each one. Bounded, however far behind a consumer falls: one that has
/// fallen out of it gets a full [Delta], never a wrong one.
#[derive(Default)]
pub struct DamageLog {
    /// The newest entry's sequence.
    seq: u64,
    entries: VecDeque<Change>,
    rects: usize,
}

impl DamageLog {
    /// The sequence of the content as it stands; 0 before the first change.
    /// A consumer that has taken the content keeps this to pass to [Self::since].
    pub fn seq(&self) -> u64 {
        self.seq
    }

    pub fn push(&mut self, change: Change) {
        // One entry has to stay within the bound by itself.
        let change = match change {
            Change::Rects(rects) if rects.len() > LOG_RECTS => Change::Rects(vec![bounding(&rects)]),
            change => change,
        };
        self.seq += 1;
        self.rects += change.rect_count();
        self.entries.push_back(change);
        while self.entries.len() > LOG_ENTRIES || (self.rects > LOG_RECTS && self.entries.len() > 1) {
            if let Some(old) = self.entries.pop_front() {
                self.rects -= old.rect_count();
            }
        }
    }

    /// What has changed after the content at sequence `seq`, for a buffer of
    /// `area` pixels. A consumer takes at most `max_rects` rects, or their
    /// bounding box.
    pub fn since(&self, seq: u64, area: u64, max_rects: usize) -> Delta {
        let behind = self.seq.saturating_sub(seq);
        let mut delta = Delta::default();
        if behind > self.entries.len() as u64 {
            delta.full = true;
            return delta;
        }
        for change in self.entries.iter().skip(self.entries.len() - behind as usize) {
            delta.absorb(change, area, max_rects);
        }
        delta
    }
}

fn bounding(rects: &[Rect]) -> Rect {
    let x0 = rects.iter().map(|r| r.x).min().unwrap_or(0);
    let y0 = rects.iter().map(|r| r.y).min().unwrap_or(0);
    let x1 = rects.iter().map(|r| r.x + r.w).max().unwrap_or(0);
    let y1 = rects.iter().map(|r| r.y + r.h).max().unwrap_or(0);
    Rect { x: x0, y: y0, w: x1 - x0, h: y1 - y0 }
}

#[cfg(test)]
mod tests {
    use super::*;

    const AREA: u64 = 100 * 100;
    const MAX: usize = 4096;

    fn rect(y: u32) -> Rect {
        Rect { x: 0, y, w: 10, h: 1 }
    }

    #[test]
    fn two_consumers_read_the_same_log_from_their_own_places() {
        let mut log = DamageLog::default();
        log.push(Change::Full);
        let behind = log.seq();
        log.push(Change::Rects(vec![rect(1)]));
        let caught_up = log.seq();
        log.push(Change::Rects(vec![rect(2)]));

        assert_eq!(log.since(behind, AREA, MAX).rects, vec![rect(1), rect(2)]);
        assert_eq!(log.since(caught_up, AREA, MAX).rects, vec![rect(2)]);
        assert_eq!(log.since(log.seq(), AREA, MAX), Delta::default());
        // Reading takes nothing away.
        assert_eq!(log.since(behind, AREA, MAX).rects, vec![rect(1), rect(2)]);
    }

    #[test]
    fn a_scroll_counts_only_on_a_copy_nothing_else_has_changed() {
        let scroll = Change::Compared { scroll: Some((7, vec![rect(99)])), rows: Some(vec![rect(50)]) };
        let mut log = DamageLog::default();
        log.push(Change::Rects(vec![rect(1)]));
        log.push(scroll);

        let at_the_scroll = log.since(1, AREA, MAX);
        assert_eq!((at_the_scroll.scroll, at_the_scroll.rects), (Some(7), vec![rect(99)]));
        let before_it = log.since(0, AREA, MAX);
        assert_eq!((before_it.scroll, before_it.rects), (None, vec![rect(1), rect(50)]));
    }

    #[test]
    fn a_scroll_without_rows_to_fall_back_on_is_full_for_a_copy_behind_it() {
        let mut log = DamageLog::default();
        log.push(Change::Rects(vec![rect(1)]));
        log.push(Change::Compared { scroll: Some((7, vec![rect(99)])), rows: None });
        assert!(log.since(0, AREA, MAX).full);
        assert!(!log.since(1, AREA, MAX).full);
    }

    #[test]
    fn a_second_scroll_falls_back_on_its_rows() {
        let mut log = DamageLog::default();
        log.push(Change::Compared { scroll: Some((7, vec![rect(99)])), rows: None });
        log.push(Change::Compared { scroll: Some((3, vec![rect(98)])), rows: Some(vec![rect(5)]) });
        let delta = log.since(0, AREA, MAX);
        assert_eq!((delta.scroll, delta.rects), (Some(7), vec![rect(99), rect(5)]));
    }

    #[test]
    fn nothing_comes_back_from_a_full_change() {
        let mut log = DamageLog::default();
        log.push(Change::Rects(vec![rect(1)]));
        log.push(Change::Full);
        log.push(Change::Rects(vec![rect(2)]));
        assert_eq!(log.since(0, AREA, MAX), Delta { full: true, ..Default::default() });
    }

    #[test]
    fn rects_past_the_limit_become_their_bounding_box() {
        let mut log = DamageLog::default();
        log.push(Change::Rects(vec![rect(1), rect(3), rect(5)]));
        assert_eq!(log.since(0, AREA, 2).rects, vec![Rect { x: 0, y: 1, w: 10, h: 5 }]);
    }

    #[test]
    fn rects_past_the_area_are_full() {
        let mut log = DamageLog::default();
        log.push(Change::Rects(vec![Rect { x: 0, y: 0, w: 100, h: 60 }]));
        assert!(!log.since(0, AREA, MAX).full);
        log.push(Change::Rects(vec![Rect { x: 0, y: 0, w: 100, h: 60 }]));
        assert!(log.since(0, AREA, MAX).full);
    }

    #[test]
    fn history_that_fell_out_of_the_log_is_full_and_what_remains_is_not() {
        let mut log = DamageLog::default();
        log.push(Change::Rects(vec![rect(1)]));
        let long_ago = log.seq();
        for _ in 0..LOG_ENTRIES {
            log.push(Change::Rects(vec![rect(2)]));
        }
        assert!(log.since(long_ago - 1, AREA, MAX).full);
        assert_eq!(log.since(log.seq() - 1, AREA, MAX).rects, vec![rect(2)]);
        assert!(log.entries.len() <= LOG_ENTRIES);
    }

    #[test]
    fn many_rects_push_old_entries_out() {
        let mut log = DamageLog::default();
        for _ in 0..4 {
            log.push(Change::Rects(vec![rect(1); LOG_RECTS / 2]));
        }
        assert!(log.rects <= LOG_RECTS);
        assert!(log.since(0, u64::MAX, usize::MAX).full);
        assert!(!log.since(log.seq() - 1, u64::MAX, usize::MAX).full);
    }

    #[test]
    fn one_commit_with_too_many_rects_keeps_their_bounding_box() {
        let mut log = DamageLog::default();
        log.push(Change::Rects((0..LOG_RECTS as u32 + 1).map(rect).collect()));
        assert_eq!(log.rects, 1);
        assert_eq!(log.since(0, u64::MAX, usize::MAX).rects, vec![Rect { x: 0, y: 0, w: 10, h: LOG_RECTS as u32 + 1 }]);
    }
}
