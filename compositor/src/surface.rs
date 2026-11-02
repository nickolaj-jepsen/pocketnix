// Copyright 2024 Google LLC
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
//
// The damage-only commits and scroll detection come from the wprs fork's
// damage_patch.rs; the mirror now holds wire-ready rows and the packing
// produces the GUI protocol's commits.

//! Per-surface state: the mirror of the surface's content (the reference
//! copy a consumer holds once it has applied everything) and the log of how
//! that content changed.

use std::collections::HashMap;
use std::sync::Mutex;

use smithay::reexports::wayland_server::protocol::wl_callback::WlCallback;
use smithay::reexports::wayland_server::protocol::wl_shm;
use smithay::utils::Logical;
use smithay::utils::Size;
use smithay::utils::Transform;
use smithay::wayland::compositor::SurfaceData;

use crate::damage::Viewport;
use crate::protocol::{self, ContentHash, Rect};
use crate::scene::Change;
use crate::scene::DamageLog;

/// Above this fraction of the buffer's area, damage is checked for a scroll
/// and otherwise sent whole.
const MAX_PATCH_FRACTION: f64 = 0.5;

pub struct Mirror {
    pub width: u32,
    pub height: u32,
    pub format: u8,
    /// Tightly packed rows, `width * 4` bytes each, in the wire's byte order:
    /// a whole buffer's data as it's sent. Reused while the size stays.
    pub pixels: Vec<u8>,
    /// Each row's [row_hash], kept current with `pixels`.
    row_hashes: Vec<u64>,
}

pub struct Surf {
    pub id: u32,
    pub mirror: Option<Mirror>,
    pub log: DamageLog,
    pub callbacks: Vec<WlCallback>,
    pub buffer_scale: i32,
    pub transform: Transform,
    pub viewport: Viewport,
    pub entered_output: bool,
    /// The scale this surface was last told to prefer.
    pub applied_scale: Option<f64>,
}

pub struct SurfCell(pub Mutex<Surf>);

pub fn with_surf<T>(data: &SurfaceData, f: impl FnOnce(&mut Surf) -> T) -> Option<T> {
    data.data_map.get::<SurfCell>().map(|cell| f(&mut cell.0.lock().unwrap()))
}

impl Surf {
    pub fn new(id: u32) -> Self {
        Self {
            id,
            mirror: None,
            log: DamageLog::default(),
            callbacks: Vec::new(),
            buffer_scale: 1,
            transform: Transform::Normal,
            viewport: Viewport::default(),
            entered_output: false,
            applied_scale: None,
        }
    }

    /// The surface's size in its client's logical coordinates.
    pub fn logical_size(&self) -> Size<i32, Logical> {
        if let Some(dst) = self.viewport.dst {
            return dst;
        }
        if let Some(src) = self.viewport.src {
            return Size::from((src.size.w.round() as i32, src.size.h.round() as i32));
        }
        match &self.mirror {
            Some(m) => Size::<i32, smithay::utils::Buffer>::from((m.width as i32, m.height as i32))
                .to_logical(self.buffer_scale.max(1), self.transform),
            None => Size::from((0, 0)),
        }
    }

    /// The shown part of the transformed buffer, in buffer pixels.
    pub fn src_rect(&self) -> (u32, u32, u32, u32) {
        let Some(m) = &self.mirror else { return (0, 0, 0, 0) };
        let rotated = matches!(
            self.transform,
            Transform::_90 | Transform::_270 | Transform::Flipped90 | Transform::Flipped270
        );
        let (w, h) = if rotated {
            (m.height, m.width)
        } else {
            (m.width, m.height)
        };
        match self.viewport.src {
            Some(src) => {
                let s = self.buffer_scale.max(1) as f64;
                let x = (src.loc.x * s).round().clamp(0.0, w as f64) as u32;
                let y = (src.loc.y * s).round().clamp(0.0, h as f64) as u32;
                let sw = (src.size.w * s).round().max(0.0) as u32;
                let sh = (src.size.h * s).round().max(0.0) as u32;
                (x, y, sw.min(w - x), sh.min(h - y))
            }
            None => (0, 0, w, h),
        }
    }

    /// Takes a new committed buffer into the mirror and logs the change:
    /// `damage` in buffer pixels, `src` the client's buffer.
    pub fn apply_buffer(&mut self, src: &[u8], width: u32, height: u32, stride: usize, format: u8, damage: Vec<Rect>) {
        let same = self
            .mirror
            .as_ref()
            .is_some_and(|m| m.width == width && m.height == height && m.format == format);
        if !same {
            let mut mirror = Mirror {
                width,
                height,
                format,
                pixels: vec![0; width as usize * height as usize * 4],
                row_hashes: vec![0; height as usize],
            };
            mirror.take_whole(src, stride);
            self.mirror = Some(mirror);
            self.log.push(Change::Full);
            return;
        }
        let m = self.mirror.as_mut().unwrap();
        let rects: Vec<Rect> = damage.into_iter().filter_map(|r| clip(r, width, height)).collect();
        if rects.is_empty() {
            return;
        }
        let area: u64 = rects.iter().map(Rect::area).sum();
        let whole = width as u64 * height as u64;
        if area as f64 >= whole as f64 * MAX_PATCH_FRACTION {
            let old_hashes = m.row_hashes.clone();
            m.take_whole(src, stride);
            // Damage that overstates the change: the rows that differ.
            let same: Vec<bool> = old_hashes.iter().zip(&m.row_hashes).map(|(a, b)| a == b).collect();
            let unchanged = same.iter().filter(|s| **s).count();
            let (dy, matched) = detect_scroll(&old_hashes, &m.row_hashes);
            let n = matched.iter().filter(|m| **m).count();
            let scroll = (dy != 0 && n > unchanged && n * 2 > height as usize).then(|| (dy as i32, unmatched_rows(&matched, width)));
            let rows = (unchanged * 2 > height as usize).then(|| unmatched_rows(&same, width));
            self.log.push(Change::Compared { scroll, rows });
        } else {
            m.copy_rects(src, stride, &rects);
            self.log.push(Change::Rects(rects));
        }
    }

    pub fn remove_buffer(&mut self) {
        self.mirror = None;
        self.log.push(Change::Full);
    }
}

impl Mirror {
    /// Copies the whole client buffer in, converting and hashing each row
    /// while it's in cache.
    fn take_whole(&mut self, src: &[u8], stride: usize) {
        let row = self.width as usize * 4;
        for (y, (dst, h)) in self.pixels.chunks_exact_mut(row.max(1)).zip(&mut self.row_hashes).enumerate() {
            to_wire(&src[y * stride..y * stride + row], dst);
            *h = row_hash(dst);
        }
    }

    fn copy_rects(&mut self, src: &[u8], stride: usize, rects: &[Rect]) {
        let row = self.width as usize * 4;
        for r in rects {
            let (x, w) = (r.x as usize * 4, r.w as usize * 4);
            for y in r.y as usize..(r.y + r.h) as usize {
                to_wire(&src[y * stride + x..y * stride + x + w], &mut self.pixels[y * row + x..y * row + x + w]);
            }
        }
        let mut rows: Vec<(u32, u32)> = rects.iter().map(|r| (r.y, r.y + r.h)).collect();
        rows.sort_unstable();
        let mut done = 0;
        for (y0, y1) in rows {
            for y in y0.max(done)..y1 {
                self.row_hashes[y as usize] = row_hash(&self.pixels[y as usize * row..(y as usize + 1) * row]);
            }
            done = done.max(y1);
        }
    }

    /// The wire bytes of `rects`, rows in rect order.
    pub fn pack(&self, rects: &[Rect]) -> Vec<u8> {
        let row = self.width as usize * 4;
        let len: u64 = rects.iter().map(|r| r.area() * 4).sum();
        let mut out = Vec::with_capacity(len as usize);
        for r in rects {
            let (x, w) = (r.x as usize * 4, r.w as usize * 4);
            for y in r.y as usize..(r.y + r.h) as usize {
                out.extend_from_slice(&self.pixels[y * row + x..y * row + x + w]);
            }
        }
        out
    }

    pub fn hash(&self) -> u64 {
        let mut h = ContentHash::default();
        h.update(&self.pixels);
        h.finish()
    }
}

/// The wire format for a wl_shm format, if it's one we advertise.
pub fn wire_format(format: wl_shm::Format) -> Option<u8> {
    match format {
        wl_shm::Format::Argb8888 => Some(protocol::FORMAT_RGBA8888),
        wl_shm::Format::Xrgb8888 => Some(protocol::FORMAT_RGBX8888),
        _ => None,
    }
}

/// wl_shm's ARGB8888 and XRGB8888 are little-endian words, bytes B, G, R, A
/// in memory; the wire wants R, G, B, A.
fn to_wire(src: &[u8], dst: &mut [u8]) {
    let (px, _) = src.as_chunks::<4>();
    let (out, _) = dst.as_chunks_mut::<4>();
    // Whole words with masks, so the loop vectorizes: swap bytes 0 and 2.
    for (d, p) in out.iter_mut().zip(px) {
        let v = u32::from_le_bytes(*p);
        *d = ((v & 0xff00_ff00) | ((v >> 16) & 0xff) | ((v & 0xff) << 16)).to_le_bytes();
    }
}

pub fn clip(r: Rect, width: u32, height: u32) -> Option<Rect> {
    let x1 = (r.x.saturating_add(r.w)).min(width);
    let y1 = (r.y.saturating_add(r.h)).min(height);
    (x1 > r.x && y1 > r.y).then(|| Rect { x: r.x, y: r.y, w: x1 - r.x, h: y1 - r.y })
}

/// Scroll detection's row identity. Equal hashes count as equal rows: at 64
/// bits a collision is far less likely than a bit flip in RAM.
fn row_hash(row: &[u8]) -> u64 {
    xxhash_rust::xxh3::xxh3_64(row)
}

/// The vertical shift `dy` (new row y == old row y + dy) that matches the
/// most rows, and which rows it matches.
fn detect_scroll(old_h: &[u64], new_h: &[u64]) -> (i64, Vec<bool>) {
    let height = old_h.len();
    let mut by_hash: HashMap<u64, Vec<usize>> = HashMap::new();
    for (y, h) in old_h.iter().enumerate() {
        by_hash.entry(*h).or_default().push(y);
    }
    let mut votes: HashMap<i64, usize> = HashMap::new();
    for (y, h) in new_h.iter().enumerate() {
        if let Some(ys) = by_hash.get(h) {
            // rows repeated many times (blank lines) say nothing about the shift
            if ys.len() <= 4 {
                for oy in ys {
                    let dy = *oy as i64 - y as i64;
                    if dy != 0 {
                        *votes.entry(dy).or_default() += 1;
                    }
                }
            }
        }
    }
    let dy = votes.into_iter().max_by_key(|(d, n)| (*n, -d.abs())).map_or(0, |(d, _)| d);
    let matched = (0..height)
        .map(|y| {
            let oy = y as i64 + dy;
            dy != 0 && (0..height as i64).contains(&oy) && new_h[y] == old_h[oy as usize]
        })
        .collect();
    (dy, matched)
}

fn unmatched_rows(matched: &[bool], width: u32) -> Vec<Rect> {
    let mut rects = Vec::new();
    let mut y = 0;
    while y < matched.len() {
        if matched[y] {
            y += 1;
            continue;
        }
        let y0 = y;
        while y < matched.len() && !matched[y] {
            y += 1;
        }
        rects.push(Rect { x: 0, y: y0 as u32, w: width, h: (y - y0) as u32 });
    }
    rects
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::scene::Delta;

    fn image(width: u32, height: u32, seed: u32) -> Vec<u8> {
        (0..width * height * 4).map(|i| ((i / 4 / width + seed) * 31 + i % (width * 4)) as u8).collect()
    }

    /// A client's BGRA pixels in the wire's RGBA order.
    fn wire(bgra: &[u8]) -> Vec<u8> {
        bgra.chunks(4).flat_map(|p| [p[2], p[1], p[0], p[3]]).collect()
    }

    /// A consumer of one surface: its copy, and how far into the log that copy goes.
    struct Copy {
        pixels: Vec<u8>,
        seq: u64,
    }

    impl Copy {
        fn taken(s: &Surf) -> Self {
            Self { pixels: s.mirror.as_ref().unwrap().pixels.clone(), seq: s.log.seq() }
        }

        fn delta(&self, s: &Surf) -> Delta {
            let m = s.mirror.as_ref().unwrap();
            s.log.since(self.seq, m.width as u64 * m.height as u64, protocol::MAX_RECTS)
        }

        /// Applies the delta the way the spec's "Applying a commit" does, and
        /// returns the result.
        fn applied(&self, s: &Surf) -> Vec<u8> {
            let m = s.mirror.as_ref().unwrap();
            let row = m.width as usize * 4;
            let delta = self.delta(s);
            let mut out = self.pixels.clone();
            if delta.full {
                return m.pixels.clone();
            }
            if let Some(dy) = delta.scroll {
                let prev = out.clone();
                for y in 0..m.height as i64 {
                    let sy = y + dy as i64;
                    if (0..m.height as i64).contains(&sy) {
                        out[y as usize * row..(y as usize + 1) * row]
                            .copy_from_slice(&prev[sy as usize * row..(sy as usize + 1) * row]);
                    }
                }
            }
            for r in &delta.rects {
                for y in r.y..r.y + r.h {
                    let a = y as usize * row + r.x as usize * 4;
                    let b = a + r.w as usize * 4;
                    out[a..b].copy_from_slice(&m.pixels[a..b]);
                }
            }
            out
        }
    }

    #[test]
    fn small_damage_sends_only_its_rects() {
        let (w, h) = (64, 48);
        let mut s = Surf::new(1);
        let first = image(w, h, 0);
        s.apply_buffer(&first, w, h, w as usize * 4, 1, vec![]);
        let copy = Copy::taken(&s);

        let mut next = first.clone();
        for b in &mut next[(10 * w as usize + 5) * 4..(10 * w as usize + 9) * 4] {
            *b ^= 0xff;
        }
        s.apply_buffer(&next, w, h, w as usize * 4, 1, vec![Rect { x: 5, y: 10, w: 4, h: 1 }]);
        let delta = copy.delta(&s);
        assert!(!delta.full);
        assert_eq!(delta.rects, vec![Rect { x: 5, y: 10, w: 4, h: 1 }]);
        assert_eq!(copy.applied(&s), wire(&next));
    }

    #[test]
    fn a_scroll_sends_the_new_rows_and_an_offset() {
        let (w, h) = (32, 100);
        let stride = w as usize * 4 + 16;
        let base = image(w, h + 7, 3);
        let padded = |rows: &[u8]| {
            let mut out = vec![0u8; stride * h as usize];
            for y in 0..h as usize {
                out[y * stride..y * stride + w as usize * 4].copy_from_slice(&rows[y * w as usize * 4..(y + 1) * w as usize * 4]);
            }
            out
        };
        let mut s = Surf::new(1);
        s.apply_buffer(&padded(&base[..(w * h * 4) as usize]), w, h, stride, 1, vec![]);
        let copy = Copy::taken(&s);

        let scrolled = &base[(7 * w * 4) as usize..((h + 7) * w * 4) as usize];
        s.apply_buffer(&padded(scrolled), w, h, stride, 1, vec![Rect { x: 0, y: 0, w, h }]);
        let delta = copy.delta(&s);
        assert_eq!(delta.scroll, Some(7));
        assert_eq!(delta.rects, vec![Rect { x: 0, y: h - 7, w, h: 7 }]);
        assert_eq!(copy.applied(&s), wire(scrolled));
    }

    #[test]
    fn a_scroll_after_small_damage_scrolls_from_the_damaged_content() {
        let (w, h) = (32, 100);
        let stride = w as usize * 4;
        let base = image(w, h + 7, 5);
        let mut s = Surf::new(1);
        s.apply_buffer(&base[..stride * h as usize], w, h, stride, 1, vec![]);

        // Every row changes in a small commit; the next scroll must match against these rows.
        let mut damaged = base.clone();
        for b in &mut damaged {
            *b = b.wrapping_add(1);
        }
        let rows: Vec<Rect> = (0..h).map(|y| Rect { x: 0, y, w, h: 1 }).collect();
        for r in rows.chunks(10) {
            s.apply_buffer(&damaged[..stride * h as usize], w, h, stride, 1, r.to_vec());
        }
        let copy = Copy::taken(&s);
        let scrolled = &damaged[7 * stride..(h as usize + 7) * stride];
        s.apply_buffer(scrolled, w, h, stride, 1, vec![Rect { x: 0, y: 0, w, h }]);
        assert_eq!(copy.delta(&s).scroll, Some(7));
        assert_eq!(copy.applied(&s), wire(scrolled));
    }

    #[test]
    fn a_consumer_with_changes_pending_gets_no_scroll_and_the_same_pixels() {
        let (w, h) = (32, 100);
        let stride = w as usize * 4;
        let base = image(w, h + 7, 5);
        let mut s = Surf::new(1);
        s.apply_buffer(&base[..stride * h as usize], w, h, stride, 1, vec![]);
        let behind = Copy::taken(&s);

        let mut touched = base.clone();
        touched[0] ^= 0xff;
        s.apply_buffer(&touched[..stride * h as usize], w, h, stride, 1, vec![Rect { x: 0, y: 0, w: 1, h: 1 }]);
        let current = Copy::taken(&s);
        let scrolled = &touched[7 * stride..(h as usize + 7) * stride];
        s.apply_buffer(scrolled, w, h, stride, 1, vec![Rect { x: 0, y: 0, w, h }]);

        assert_eq!(current.delta(&s).scroll, Some(7));
        assert_eq!(current.applied(&s), wire(scrolled));
        assert_eq!(behind.delta(&s).scroll, None);
        assert_eq!(behind.applied(&s), wire(scrolled));
    }

    #[test]
    fn whole_damage_sends_only_the_rows_that_changed() {
        let (w, h) = (16, 40);
        let stride = w as usize * 4;
        let first = image(w, h, 0);
        let mut s = Surf::new(1);
        s.apply_buffer(&first, w, h, stride, 1, vec![]);
        let copy = Copy::taken(&s);

        let mut next = first.clone();
        for b in &mut next[12 * stride + 8..12 * stride + 12] {
            *b ^= 0xff;
        }
        s.apply_buffer(&next, w, h, stride, 1, vec![Rect { x: 0, y: 0, w, h }]);
        let delta = copy.delta(&s);
        assert!(!delta.full);
        assert_eq!(delta.scroll, None);
        assert_eq!(delta.rects, vec![Rect { x: 0, y: 12, w, h: 1 }]);
        assert_eq!(copy.applied(&s), wire(&next));
    }

    #[test]
    fn whole_damage_without_a_change_sends_no_pixels() {
        let (w, h) = (16, 40);
        let first = image(w, h, 0);
        let mut s = Surf::new(1);
        s.apply_buffer(&first, w, h, w as usize * 4, 1, vec![]);
        let copy = Copy::taken(&s);
        s.apply_buffer(&first, w, h, w as usize * 4, 1, vec![Rect { x: 0, y: 0, w, h }]);
        assert_eq!(copy.delta(&s), Delta::default());
    }

    #[test]
    fn damage_piling_up_past_the_buffer_is_full() {
        let (w, h) = (16, 16);
        let mut s = Surf::new(1);
        let first = image(w, h, 0);
        s.apply_buffer(&first, w, h, w as usize * 4, 1, vec![]);
        let copy = Copy::taken(&s);

        // A third of the buffer each time: none alone is big enough to send whole.
        let mut last = first;
        for seed in 1..=4 {
            last = image(w, h, seed);
            s.apply_buffer(&last, w, h, w as usize * 4, 1, vec![Rect { x: 0, y: 0, w, h: h / 3 }]);
        }
        let delta = copy.delta(&s);
        let area: u64 = delta.rects.iter().map(Rect::area).sum();
        assert!(delta.full || area <= (w * h) as u64, "pending rects cover {area} pixels");
        let mut want = copy.pixels.clone();
        let row = w as usize * 4;
        want[..row * (h / 3) as usize].copy_from_slice(&wire(&last)[..row * (h / 3) as usize]);
        assert_eq!(copy.applied(&s), want);
    }

    #[test]
    fn a_size_change_is_full() {
        let mut s = Surf::new(1);
        s.apply_buffer(&image(8, 8, 0), 8, 8, 32, 1, vec![]);
        let copy = Copy::taken(&s);
        s.apply_buffer(&image(9, 8, 0), 9, 8, 36, 1, vec![Rect { x: 0, y: 0, w: 1, h: 1 }]);
        assert!(copy.delta(&s).full);
    }

    #[test]
    fn packing_converts_to_rgba() {
        let s = {
            let mut s = Surf::new(1);
            s.apply_buffer(&[1, 2, 3, 4, 5, 6, 7, 8], 2, 1, 8, 1, vec![]);
            s
        };
        let m = s.mirror.as_ref().unwrap();
        assert_eq!(m.pack(&[Rect { x: 1, y: 0, w: 1, h: 1 }]), vec![7, 6, 5, 8]);
    }
}
