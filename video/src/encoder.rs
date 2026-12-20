//! H.264 from captured frames: libyuv's conversion and x264 (`shim/encoder.c`).

use anyhow::{Result, bail};
use std::os::raw::c_int;

#[repr(C)]
struct RawEncoder {
    _opaque: [u8; 0],
}

unsafe extern "C" {
    fn pnv_encoder_open(width: c_int, height: c_int, max_kbps: c_int) -> *mut RawEncoder;
    fn pnv_encoder_encode(
        e: *mut RawEncoder,
        y: *mut u8,
        uv: *mut u8,
        stride: c_int,
        pts: i64,
        idr: c_int,
        data: *mut *mut u8,
        keyframe: *mut c_int,
    ) -> c_int;
    fn pnv_encoder_close(e: *mut RawEncoder);
    fn pnv_argb_to_nv12(
        src: *const u8,
        stride: c_int,
        y: *mut u8,
        uv: *mut u8,
        y_stride: c_int,
        w: c_int,
        h: c_int,
    ) -> c_int;
    fn pnv_abgr_to_nv12(
        src: *const u8,
        stride: c_int,
        y: *mut u8,
        uv: *mut u8,
        y_stride: c_int,
        w: c_int,
        h: c_int,
    ) -> c_int;
}

/// A captured frame's byte order, as `wl_shm` names it.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum PixelOrder {
    Xrgb,
    Xbgr,
}

/// One x264 encoder for one picture size, and the NV12 picture it reads.
pub struct Encoder {
    raw: *mut RawEncoder,
    pub width: u32,
    pub height: u32,
    y: Vec<u8>,
    uv: Vec<u8>,
    pts: i64,
}

// SAFETY: x264's context has no thread affinity, and this owns it alone.
unsafe impl Send for Encoder {}

impl Encoder {
    /// An encoder for even `width` by `height`, capped at `max_bitrate` bit/s when not 0.
    pub fn new(width: u32, height: u32, max_bitrate: u64) -> Result<Self> {
        let kbps = (max_bitrate / 1000).min(c_int::MAX as u64) as c_int;
        // SAFETY: plain integers; the result is checked.
        let raw = unsafe { pnv_encoder_open(width as c_int, height as c_int, kbps) };
        if raw.is_null() {
            bail!("x264 refuses {width}x{height}");
        }
        let size = width as usize * height as usize;
        Ok(Self { raw, width, height, y: vec![0; size], uv: vec![0; size / 2], pts: 0 })
    }

    /// Converts a frame of this encoder's size, `stride` bytes a row. `src` must hold
    /// `stride * height` bytes.
    pub fn convert(&mut self, src: *const u8, stride: u32, order: PixelOrder) -> Result<()> {
        self.convert_padded(src, stride, order, self.width, self.height)
    }

    /// [Self::convert] for a frame of `width` by `height`, each at most this encoder's size. Past
    /// the frame the picture repeats its edge: an odd side's last column or row is padding.
    /// `src` must hold `stride * height` bytes.
    pub fn convert_padded(
        &mut self,
        src: *const u8,
        stride: u32,
        order: PixelOrder,
        width: u32,
        height: u32,
    ) -> Result<()> {
        if width > self.width || height > self.height {
            bail!("a {width}x{height} frame for a {}x{} encoder", self.width, self.height);
        }
        let row = self.width as usize;
        let (w, h) = (width as c_int, height as c_int);
        let (y, uv) = (self.y.as_mut_ptr(), self.uv.as_mut_ptr());
        // SAFETY: the caller vouches for `src`, and y and uv are sized for at least w by h. For
        // an odd side libyuv rounds the chroma up and leaves the luma's padding alone.
        let r = unsafe {
            match order {
                PixelOrder::Xrgb => pnv_argb_to_nv12(src, stride as c_int, y, uv, row as c_int, w, h),
                PixelOrder::Xbgr => pnv_abgr_to_nv12(src, stride as c_int, y, uv, row as c_int, w, h),
            }
        };
        if r != 0 {
            bail!("libyuv's conversion failed: {r}");
        }
        let (width, height) = (width as usize, height as usize);
        for line in self.y.chunks_exact_mut(row).take(height) {
            let edge = line[width - 1];
            line[width..].fill(edge);
        }
        for padding in height..self.height as usize {
            self.y.copy_within((height - 1) * row..height * row, padding * row);
        }
        Ok(())
    }

    /// Encodes the converted picture: its access unit, valid until the next call, and whether
    /// that is a keyframe.
    pub fn encode(&mut self, idr: bool) -> Result<(&[u8], bool)> {
        let mut data = std::ptr::null_mut();
        let mut keyframe = 0;
        // x264 wants its own count: capture times repeat, and it warns on any that do.
        self.pts += 1;
        // SAFETY: the planes are sized for this encoder, which copies them.
        let size = unsafe {
            pnv_encoder_encode(
                self.raw,
                self.y.as_mut_ptr(),
                self.uv.as_mut_ptr(),
                self.width as c_int,
                self.pts,
                idr as c_int,
                &mut data,
                &mut keyframe,
            )
        };
        if size <= 0 {
            bail!("x264 failed: {size}");
        }
        // SAFETY: x264 owns these bytes until its next call, which needs `&mut self`.
        Ok((unsafe { std::slice::from_raw_parts(data, size as usize) }, keyframe != 0))
    }
}

impl Drop for Encoder {
    fn drop(&mut self) {
        // SAFETY: opened in new, and closed only here.
        unsafe { pnv_encoder_close(self.raw) }
    }
}
