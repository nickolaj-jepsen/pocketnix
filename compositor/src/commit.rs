//! Commit building, packing, hashing, and video/pixel selection.

use std::collections::HashSet;
use std::sync::Arc;

use serde_json::Value;
use serde_json::json;
use smithay::reexports::wayland_server::protocol::wl_output;

use crate::guestram::Frames;
use crate::guestram::Loan;
use crate::protocol;
use crate::protocol::Commit;
use crate::protocol::ContentHash;
use crate::protocol::Rect;
use crate::scene::Layer;
use crate::scene::ToplevelView;
use crate::scene::WindowView;
use crate::stats::Stats;
use crate::surface::Mirror;
use crate::surface::PixelFormat;
use crate::surface::Surf;
use crate::video;
use crate::video::Busy;
use crate::video::EncoderFactory;
use crate::video::Pending;
use crate::video::Track;

/// Data at least this big goes as PAGES to an app that maps guest RAM:
/// smaller data costs a frame buffer slot for little gain.
const PAGES_ABOVE: usize = 256 << 10;

/// What the app was last sent for a surface.
#[derive(Clone, PartialEq, Debug)]
pub(crate) struct Sent {
    /// Buffer size and format, None when hidden.
    pub(crate) content: Option<(u32, u32, PixelFormat)>,
    pub(crate) placement: Placement,
}

/// A COMMIT's placement fields: everything but content.
#[derive(Clone, Copy, PartialEq, Debug, Default)]
pub(crate) struct Placement {
    pub(crate) z: u16,
    pub(crate) x: i32,
    pub(crate) y: i32,
    pub(crate) dst_width: u32,
    pub(crate) dst_height: u32,
    pub(crate) src: (u32, u32, u32, u32),
    pub(crate) transform: u8,
}

/// What the app holds of one surface. It starts without any, so everything
/// it's first sent is whole: that is its replay.
#[derive(Default)]
pub(crate) struct SurfaceWire {
    /// How far into the surface's [crate::scene::DamageLog] its copy goes.
    pub(crate) seq: u64,
    pub(crate) sent: Option<Sent>,
    pub(crate) busy: Busy,
    /// Set while the surface is in video, by docs/gui-protocol.md's meaning.
    pub(crate) video: Option<Track>,
    /// The app asked for a keyframe that hasn't gone yet.
    pub(crate) keyframe: bool,
}

/// What this connection allows of video, for as long as the connection lasts.
pub(crate) struct VideoOffer {
    /// None without an encoder to run.
    pub(crate) encoders: Option<Arc<dyn EncoderFactory>>,
    /// The hello's `videoSurfaces` if it offered a codec we know: 0 is no video at all.
    pub(crate) surfaces: usize,
    /// Surfaces the app said it can't decode, by `video-pixels`. They outlive a [SurfaceWire].
    pub(crate) pixels_only: HashSet<u32>,
    /// Surfaces whose encoder failed: a restarted one would only fail the same way.
    pub(crate) failed: HashSet<u32>,
    pub(crate) shared: Arc<video::Shared>,
}

impl VideoOffer {
    pub(crate) fn allows(&self, surface: u32) -> bool {
        self.surfaces > 0 && self.encoders.is_some() && !self.pixels_only.contains(&surface) && !self.failed.contains(&surface)
    }
}

/// A COMMIT ready to send.
pub(crate) struct Built {
    pub(crate) commit: Commit,
    /// Its encoded data.
    pub(crate) data: Vec<u8>,
    /// Its content hash, when asked for.
    pub(crate) hash: Option<u64>,
    /// The frame buffer slot a PAGES commit lends the app.
    pub(crate) loan: Option<Loan>,
    /// A VIDEO commit's picture, for which `data` stays empty.
    pub(crate) picture: Option<Pending>,
}

pub(crate) fn to_px(v: i32, scale: f64) -> i32 {
    (v as f64 * scale).round() as i32
}

pub(crate) fn toplevel_json(window: &WindowView, t: &ToplevelView) -> Value {
    let scale = window.scale;
    json!({
        "type": "toplevel",
        "id": t.id,
        "window": window.id,
        "parent": t.parent,
        "title": t.title,
        "appId": t.app_id,
        "app": t.app,
        "launch": t.launch,
        "tab": t.tab,
        "width": to_px(t.size.w, scale),
        "height": to_px(t.size.h, scale),
        "minWidth": to_px(t.min_size.w, scale),
        "minHeight": to_px(t.min_size.h, scale),
        "maxWidth": to_px(t.max_size.w, scale),
        "maxHeight": to_px(t.max_size.h, scale),
        "scale": scale,
        "decoration": if t.server_side { "server" } else { "client" },
        "touch": t.touch,
    })
}

fn wire_format(format: PixelFormat) -> u8 {
    match format {
        PixelFormat::Rgba8888 => protocol::FORMAT_RGBA8888,
        PixelFormat::Rgbx8888 => protocol::FORMAT_RGBX8888,
    }
}

/// The wire bytes of `rects`, rows in rect order.
pub(crate) fn pack(m: &Mirror, rects: &[Rect]) -> Vec<u8> {
    let row = m.width as usize * 4;
    let len: u64 = rects.iter().map(|r| r.area() * 4).sum();
    let mut out = Vec::with_capacity(len as usize);
    for r in rects {
        let (x, w) = (r.x as usize * 4, r.w as usize * 4);
        for y in r.y as usize..(r.y + r.h) as usize {
            out.extend_from_slice(&m.pixels[y * row + x..y * row + x + w]);
        }
    }
    out
}

fn content_hash(m: &Mirror) -> u64 {
    let mut h = ContentHash::default();
    h.update(&m.pixels);
    h.finish()
}

/// The COMMIT a surface needs, if any. `force` (pending frame callbacks)
/// asks for one even when nothing changed; `frames`, an app that maps guest
/// RAM's frame buffers, carries big data as PAGES.
#[allow(clippy::too_many_arguments)]
pub(crate) fn build_commit(
    s: &Surf,
    wire: &mut SurfaceWire,
    layer: &Layer,
    window: &WindowView,
    z: u16,
    hash: bool,
    force: bool,
    frames: Option<&mut Frames>,
    video: &mut VideoOffer,
    in_video: &mut usize,
    stats: &mut Stats,
) -> Option<Built> {
    let scale = window.scale;
    let x = to_px(layer.loc.x, scale);
    let y = to_px(layer.loc.y, scale);
    let placement = Placement {
        z,
        x,
        y,
        dst_width: (to_px(layer.loc.x + layer.size.w, scale) - x).max(0) as u32,
        dst_height: (to_px(layer.loc.y + layer.size.h, scale) - y).max(0) as u32,
        src: s.src_rect(),
        transform: wl_output::Transform::from(s.transform) as u8,
    };
    let sent = wire.sent.clone();
    let mut commit = Commit {
        surface: layer.id,
        window: window.id,
        z,
        x,
        y,
        ..Default::default()
    };
    let Some(m) = &s.mirror else {
        if leave_video(wire, in_video, stats) {
            wire.busy.reset();
        }
        let had = sent.as_ref().is_some_and(|p| p.content.is_some());
        if !had && !force {
            return None;
        }
        commit.flags = protocol::FLAG_HIDDEN;
        stats.add("commitsHidden", 1);
        wire.sent = Some(Sent { content: None, placement });
        return Some(Built { commit, data: Vec::new(), hash: None, loan: None, picture: None });
    };
    commit.format = wire_format(m.format);
    commit.width = m.width;
    commit.height = m.height;
    commit.dst_width = placement.dst_width;
    commit.dst_height = placement.dst_height;
    (commit.src_x, commit.src_y, commit.src_width, commit.src_height) = placement.src;
    commit.transform = placement.transform;

    let content = (m.width, m.height, m.format);
    let pack_start = std::time::Instant::now();
    let delta = s.log.since(wire.seq, m.width as u64 * m.height as u64, protocol::MAX_RECTS);
    wire.seq = s.log.seq();

    let changed = delta.full || delta.scroll.is_some() || !delta.rects.is_empty();
    if changed {
        wire.busy.saw(pack_start, damaged_fraction(&delta, m));
    }
    let can_go = video.allows(layer.id)
        && window.visible
        && (m.format == PixelFormat::Rgbx8888 || s.opaque)
        && video::worth_encoding(m.width, m.height)
        && (placement.transform == 0 || (m.width % 2 == 0 && m.height % 2 == 0));
    let stays = wire.video.as_ref().is_some_and(|t| {
        if t.failed() {
            video.failed.insert(layer.id);
        }
        can_go && !t.failed() && (t.width, t.height) == (m.width, m.height) && t.has_room() && wire.busy.should_stay(pack_start)
    });
    let mut left = !stays && leave_video(wire, in_video, stats);
    if left {
        wire.busy.reset();
    }
    let mut idr = std::mem::take(&mut wire.keyframe) && stays;
    if !left && !stays && can_go && changed && *in_video < video.surfaces && wire.busy.should_enter(pack_start)
        && let Some(encoders) = video.encoders.clone()
    {
        match Track::start(encoders, m.width, m.height, video.shared.clone()) {
            Ok(track) => {
                wire.video = Some(track);
                *in_video += 1;
                idr = true;
                stats.add("videoEntered", 1);
            }
            Err(e) => {
                tracing::warn!("video encoder: {e:#}");
                video.failed.insert(layer.id);
            }
        }
    }
    let video_sent = Sent { content: Some((m.width, m.height, PixelFormat::Rgbx8888)), placement };
    if changed || idr {
        let picture = wire.video.as_ref().map(|track| track.take_picture(&m.pixels, idr));
        match picture {
            Some(Some(picture)) => {
                commit.flags = protocol::FLAG_BUFFER | if idr { protocol::FLAG_FULL } else { 0 };
                commit.format = protocol::FORMAT_RGBX8888;
                commit.encoding = protocol::ENCODING_VIDEO;
                commit.rects = vec![Rect { x: 0, y: 0, w: m.width, h: m.height }];
                wire.sent = Some(video_sent);
                stats.add(if idr { "commitsVideoFull" } else { "commitsVideo" }, 1);
                stats.time("packNs", pack_start.elapsed());
                return Some(Built { commit, data: Vec::new(), hash: None, loan: None, picture: Some(picture) });
            }
            // Only the event loop takes a slot, and it looked for one above; pixels are right regardless.
            Some(None) => left = leave_video(wire, in_video, stats),
            None => {}
        }
    } else if wire.video.is_some() {
        if sent.as_ref().map(|p| p.placement) == Some(placement) && !force {
            return None;
        }
        commit.format = protocol::FORMAT_RGBX8888;
        wire.sent = Some(video_sent);
        stats.add("commitsPlacement", 1);
        return Some(Built { commit, data: Vec::new(), hash: None, loan: None, picture: None });
    }

    let app_has = !left && sent.as_ref().is_some_and(|p| p.content == Some(content));
    // A whole buffer's data is the mirror as it is; anything less is packed.
    let mut data = std::borrow::Cow::Borrowed(&[][..]);
    if !app_has || delta.full {
        commit.flags = protocol::FLAG_BUFFER | protocol::FLAG_FULL;
        commit.rects = vec![Rect { x: 0, y: 0, w: m.width, h: m.height }];
        data = std::borrow::Cow::Borrowed(&m.pixels);
    } else if delta.scroll.is_some() || !delta.rects.is_empty() {
        commit.flags = protocol::FLAG_BUFFER;
        if let Some(dy) = delta.scroll {
            commit.flags |= protocol::FLAG_SCROLL;
            commit.scroll = dy;
        }
        commit.rects = delta.rects;
        data = std::borrow::Cow::Owned(pack(m, &commit.rects));
    } else if sent.as_ref().map(|p| p.placement) == Some(placement) && !force {
        return None;
    }
    let kind = match commit.flags {
        f if f & protocol::FLAG_FULL != 0 => "commitsFull",
        f if f & protocol::FLAG_SCROLL != 0 => "commitsScroll",
        f if f & protocol::FLAG_BUFFER != 0 => "commitsDamage",
        _ => "commitsPlacement",
    };
    stats.add(kind, 1);
    stats.time("packNs", pack_start.elapsed());
    let mut hashed = None;
    if commit.flags & protocol::FLAG_BUFFER != 0 && hash {
        let h = content_hash(m);
        commit.flags |= protocol::FLAG_HASH;
        commit.hash = h;
        hashed = Some(h);
    }
    commit.encoding = protocol::ENCODING_RAW;
    let mut loan = None;
    if let Some(frames) = frames.filter(|_| data.len() >= PAGES_ABOVE) {
        let start = std::time::Instant::now();
        if let Some((l, pages)) = frames.put(&data) {
            stats.add("pixelBytes", data.len() as u64);
            stats.add("commitsPages", 1);
            stats.time("pagesNs", start.elapsed());
            commit.encoding = protocol::ENCODING_PAGES;
            data = std::borrow::Cow::Owned(pages);
            loan = Some(l);
        }
    }
    if loan.is_none() && !data.is_empty() {
        stats.add("pixelBytes", data.len() as u64);
        let compress_start = std::time::Instant::now();
        let mut shards = Vec::new();
        let packed = protocol::compress(&data, &mut shards);
        stats.time("compressNs", compress_start.elapsed());
        stats.shards(&shards);
        match packed {
            Some(packed) => {
                commit.encoding = protocol::ENCODING_ZSTD;
                data = std::borrow::Cow::Owned(packed);
            }
            None => stats.add("sentRaw", 1),
        }
    }
    let data = data.into_owned();
    wire.sent = Some(Sent { content: Some(content), placement });
    Some(Built { commit, data, hash: hashed, loan, picture: None })
}

/// Takes a surface out of video, if it's in it. Its next commit has to be a pixel commit and FULL.
pub(crate) fn leave_video(wire: &mut SurfaceWire, in_video: &mut usize, stats: &mut Stats) -> bool {
    if wire.video.take().is_none() {
        return false;
    }
    *in_video -= 1;
    wire.keyframe = false;
    stats.add("videoLeft", 1);
    true
}

/// How much of the buffer a delta redraws, for [Busy].
fn damaged_fraction(delta: &crate::scene::Delta, m: &Mirror) -> f32 {
    if delta.full {
        return 1.0;
    }
    let area: u64 = delta.rects.iter().map(Rect::area).sum();
    (area as f64 / (m.width as u64 * m.height as u64).max(1) as f64).min(1.0) as f32
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn packing_takes_the_rects_rows_in_order() {
        let mut s = Surf::new(1);
        s.apply_buffer(&[1, 2, 3, 4, 5, 6, 7, 8], 2, 1, 8, PixelFormat::Rgba8888, vec![]);
        let m = s.mirror.as_ref().unwrap();
        assert_eq!(pack(m, &[Rect { x: 1, y: 0, w: 1, h: 1 }]), vec![7, 6, 5, 8]);
    }
}
