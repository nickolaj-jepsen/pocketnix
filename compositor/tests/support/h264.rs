//! docs/gui-protocol.md's "Checking a unit", on its own, as the app has to do it: the NAL types of
//! an access unit and the fields of its SPS.

/// A unit's NAL units, without their start codes.
pub fn nals(unit: &[u8]) -> Vec<&[u8]> {
    let mut starts = Vec::new();
    let mut i = 0;
    while i + 3 <= unit.len() {
        if unit[i..i + 3] == [0, 0, 1] {
            starts.push(i + 3);
            i += 3;
        } else {
            i += 1;
        }
    }
    (0..starts.len())
        .map(|n| {
            let end = starts.get(n + 1).map_or(unit.len(), |next| next - 3);
            // A four-byte start code's zero ends up on the NAL before it.
            let mut nal = &unit[starts[n]..end];
            while nal.last() == Some(&0) {
                nal = &nal[..nal.len() - 1];
            }
            nal
        })
        .collect()
}

struct Bits {
    bytes: Vec<u8>,
    at: usize,
}

impl Bits {
    /// Reads a NAL's payload, its emulation prevention bytes removed.
    fn new(payload: &[u8]) -> Self {
        let mut bytes = Vec::with_capacity(payload.len());
        let mut zeros = 0;
        for b in payload {
            if zeros >= 2 && *b == 3 {
                zeros = 0;
                continue;
            }
            zeros = if *b == 0 { zeros + 1 } else { 0 };
            bytes.push(*b);
        }
        Self { bytes, at: 0 }
    }

    fn bit(&mut self) -> u32 {
        let v = self.bytes[self.at / 8] >> (7 - self.at % 8) & 1;
        self.at += 1;
        v as u32
    }

    fn u(&mut self, n: u32) -> u32 {
        (0..n).fold(0, |v, _| v << 1 | self.bit())
    }

    fn ue(&mut self) -> u32 {
        let mut zeros = 0;
        while self.bit() == 0 {
            zeros += 1;
        }
        (1 << zeros) - 1 + self.u(zeros)
    }

    fn se(&mut self) -> i32 {
        let k = self.ue() as i32;
        if k % 2 == 1 { (k + 1) / 2 } else { -k / 2 }
    }
}

#[derive(Debug, Default, PartialEq)]
pub struct Sps {
    pub chroma_format_idc: u32,
    pub bit_depth_luma: u32,
    pub bit_depth_chroma: u32,
    pub frame_mbs_only: bool,
    pub coded_width: u32,
    pub coded_height: u32,
    /// In luma pixels: left, right, top, bottom.
    pub crop: [u32; 4],
    pub cropped_width: u32,
    pub cropped_height: u32,
    /// The VUI's colour, if it says: full range, primaries, transfer, matrix.
    pub colour: Option<(bool, u32, u32, u32)>,
}

const HIGH_PROFILES: [u32; 13] = [100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135];

pub fn parse_sps(nal: &[u8]) -> Sps {
    let mut b = Bits::new(&nal[1..]);
    let profile = b.u(8);
    b.u(16);
    b.ue();
    let mut sps = Sps { chroma_format_idc: 1, bit_depth_luma: 8, bit_depth_chroma: 8, ..Default::default() };
    if HIGH_PROFILES.contains(&profile) {
        sps.chroma_format_idc = b.ue();
        if sps.chroma_format_idc == 3 {
            b.bit();
        }
        sps.bit_depth_luma = b.ue() + 8;
        sps.bit_depth_chroma = b.ue() + 8;
        b.bit();
        assert_eq!(b.bit(), 0, "an SPS with scaling lists isn't parsed here");
    }
    b.ue();
    match b.ue() {
        0 => {
            b.ue();
        }
        1 => {
            b.bit();
            b.se();
            b.se();
            for _ in 0..b.ue() {
                b.se();
            }
        }
        _ => {}
    }
    b.ue();
    b.bit();
    let width_mbs = b.ue() + 1;
    let height_map_units = b.ue() + 1;
    sps.frame_mbs_only = b.bit() == 1;
    if !sps.frame_mbs_only {
        b.bit();
    }
    b.bit();
    sps.coded_width = width_mbs * 16;
    sps.coded_height = height_map_units * 16 * if sps.frame_mbs_only { 1 } else { 2 };
    if b.bit() == 1 {
        let (unit_x, unit_y) = (2, if sps.frame_mbs_only { 2 } else { 4 });
        let (left, right, top, bottom) = (b.ue(), b.ue(), b.ue(), b.ue());
        sps.crop = [left * unit_x, right * unit_x, top * unit_y, bottom * unit_y];
    }
    sps.cropped_width = sps.coded_width - sps.crop[0] - sps.crop[1];
    sps.cropped_height = sps.coded_height - sps.crop[2] - sps.crop[3];
    if b.bit() == 1 {
        if b.bit() == 1 && b.u(8) == 255 {
            b.u(32);
        }
        if b.bit() == 1 {
            b.bit();
        }
        if b.bit() == 1 {
            b.u(3);
            let full_range = b.bit() == 1;
            if b.bit() == 1 {
                let (primaries, transfer, matrix) = (b.u(8), b.u(8), b.u(8));
                sps.colour = Some((full_range, primaries, transfer, matrix));
            }
        }
    }
    sps
}

/// Whether the commit is a keyframe's, and the size the unit's picture has to be, go in. What comes
/// back is its SPS, if it has one, or why the app would call it a protocol error.
pub fn check_unit(unit: &[u8], full: bool, width: u32, height: u32) -> Result<Option<Sps>, String> {
    let (mut sps_nals, mut pps, mut idr, mut slices) = (Vec::new(), 0, 0, 0);
    let all = nals(unit);
    if all.is_empty() {
        return Err("no NAL units".into());
    }
    for nal in &all {
        match nal[0] & 0x1f {
            1 => slices += 1,
            5 => idr += 1,
            6 | 9 => {}
            7 => sps_nals.push(*nal),
            8 => pps += 1,
            t => return Err(format!("NAL type {t}")),
        }
    }
    if !full {
        return if sps_nals.is_empty() && pps == 0 && idr == 0 && slices > 0 {
            Ok(None)
        } else {
            Err(format!("a non-FULL commit with {} SPS, {pps} PPS, {idr} IDR slices", sps_nals.len()))
        };
    }
    if sps_nals.len() != 1 || pps != 1 || idr == 0 || slices != 0 {
        return Err(format!("a FULL commit with {} SPS, {pps} PPS, {idr} IDR and {slices} other slices", sps_nals.len()));
    }
    let sps = parse_sps(sps_nals[0]);
    if sps.chroma_format_idc != 1 || sps.bit_depth_luma != 8 || sps.bit_depth_chroma != 8 || !sps.frame_mbs_only {
        return Err(format!("{sps:?} isn't 4:2:0, 8-bit, frame_mbs_only"));
    }
    if (sps.cropped_width, sps.cropped_height) != (width.next_multiple_of(2), height.next_multiple_of(2)) {
        return Err(format!("{sps:?} for a {width}x{height} commit"));
    }
    if sps.crop[0] != 0 || sps.crop[2] != 0 || sps.crop[1] > 15 || sps.crop[3] > 15 {
        return Err(format!("{sps:?}'s crop"));
    }
    Ok(Some(sps))
}
