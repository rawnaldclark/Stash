//! Song samples into the DAC's wire layout.
//!
//! USB Audio Type I PCM is signed, little-endian and left-justified: a sample takes one subslot of 1 to 4 bytes per
//! channel, and its bits sit at the most significant end. A 16-bit sample in a 3- or 4-byte subslot is therefore the
//! same two bytes with zero bytes below them, and a DAC that reads 24 or 32 bits gets exactly the 16 it was sent:
//! padding is bit-exact. The source is what Stash's output stage already produces: interleaved little-endian
//! 16-bit, packed 24-bit or 32-bit integers.
//!
//! [`SoftwareGain`] is the one thing here that changes samples. It exists for DACs without a hardware volume control
//! and for the ramp at the start of playback; while it does anything, [`Packer::is_bit_perfect`] is false.

use crate::error::{Error, Result};

/// The song's PCM as it arrives: `bytes_per_sample` of 2, 3 (packed 24-bit) or 4, interleaved.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct SourceLayout {
    pub bytes_per_sample: u8,
    pub channels: u8,
}

impl SourceLayout {
    pub fn frame_bytes(self) -> usize {
        self.bytes_per_sample as usize * self.channels as usize
    }
}

/// The alternate setting's layout on the wire.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct WireLayout {
    pub subslot_bytes: u8,
    /// The bits of the subslot the DAC reads, from the top.
    pub bit_resolution: u8,
    pub channels: u8,
}

impl WireLayout {
    pub fn frame_bytes(self) -> usize {
        self.subslot_bytes as usize * self.channels as usize
    }
}

/// Which source channel feeds each wire channel.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ChannelLayout {
    /// As many channels on the wire as in the song, in the same order.
    Exact,
    /// A mono song on a DAC with two or more channels: the one channel goes to the first two, unchanged; any further
    /// channels are silent.
    MonoToStereo,
    /// The DAC has more channels than the song: the song's channels go to the first ones, the rest are silent.
    Padded,
}

impl ChannelLayout {
    /// The layout for `source` channels on `wire` channels, or none when the wire has fewer.
    pub fn between(source: u8, wire: u8) -> Option<Self> {
        if source == 0 || wire < source {
            None
        } else if source == wire {
            Some(Self::Exact)
        } else if source == 1 {
            Some(Self::MonoToStereo)
        } else {
            Some(Self::Padded)
        }
    }

    fn map(self, source: u8, wire: u8) -> Vec<Option<u8>> {
        (0..wire)
            .map(|channel| match self {
                Self::Exact => Some(channel),
                Self::MonoToStereo => (channel < 2).then_some(0),
                Self::Padded => (channel < source).then_some(channel),
            })
            .collect()
    }
}

/// Gain applied to the samples in software: attenuation only, never above 0 dB.
///
/// Not bit-perfect by definition. The product is rounded to the DAC's resolution with triangular (TPDF) dither of
/// one step, so a quiet 16-bit song does not turn into quantisation distortion; with a 24- or 32-bit setting the
/// dither sits far below the song's own noise floor.
#[derive(Clone, Debug)]
pub struct SoftwareGain {
    /// Linear gain in 2.30 fixed point: 1 << 30 is unity.
    current: i64,
    target: i64,
    /// Added to `current` once per frame until it reaches `target`.
    step: i64,
    dither: bool,
    rng: u64,
}

const UNITY: i64 = 1 << 30;

impl SoftwareGain {
    /// A gain stage that starts silent. Call [`Self::set_db`] or [`Self::ramp_to_db`].
    pub fn silent() -> Self {
        Self { current: 0, target: 0, step: 0, dither: true, rng: 0x9e37_79b9_7f4a_7c15 }
    }

    pub fn with_dither(mut self, dither: bool) -> Self {
        self.dither = dither;
        self
    }

    fn linear(db: f64) -> i64 {
        if db.is_nan() || db == f64::NEG_INFINITY {
            return 0;
        }
        // Never above unity: positive gain is not offered.
        ((10f64.powf(db.min(0.0) / 20.0) * UNITY as f64).round() as i64).clamp(0, UNITY)
    }

    /// Jumps to `db` (0 or less; anything above is taken as 0).
    pub fn set_db(&mut self, db: f64) {
        self.target = Self::linear(db);
        self.current = self.target;
        self.step = 0;
    }

    /// Moves to `db` in a straight line over `frames` frames.
    pub fn ramp_to_db(&mut self, db: f64, frames: u32) {
        self.target = Self::linear(db);
        if frames == 0 || self.target == self.current {
            self.current = self.target;
            self.step = 0;
            return;
        }
        let distance = self.target - self.current;
        self.step = distance / frames as i64;
        if self.step == 0 {
            self.step = distance.signum();
        }
    }

    /// Unity gain with no ramp left: the stage passes samples through untouched.
    pub fn is_transparent(&self) -> bool {
        self.current == UNITY && self.target == UNITY
    }

    pub fn is_ramping(&self) -> bool {
        self.current != self.target
    }

    /// The gain now, in dB (negative infinity when silent).
    pub fn current_db(&self) -> f64 {
        20.0 * (self.current as f64 / UNITY as f64).log10()
    }

    pub fn target_db(&self) -> f64 {
        20.0 * (self.target as f64 / UNITY as f64).log10()
    }

    fn advance(&mut self) {
        if self.current != self.target {
            let next = self.current + self.step;
            let passed = if self.step > 0 { next >= self.target } else { next <= self.target };
            self.current = if passed { self.target } else { next };
        }
    }

    /// xorshift64*: a few dozen bits of white noise per call is all the dither needs.
    fn random(&mut self) -> u64 {
        self.rng ^= self.rng >> 12;
        self.rng ^= self.rng << 25;
        self.rng ^= self.rng >> 27;
        self.rng.wrapping_mul(0x2545_f491_4f6c_dd1d)
    }

    /// Scales one sample given left-justified in 32 bits; returns it rounded to `resolution` bits, right-justified.
    fn apply(&mut self, sample: i32, resolution: u8) -> i32 {
        if self.current == 0 {
            return 0;
        }
        if self.current == UNITY {
            // The end of a ramp to 0 dB, inside one buffer: the sample itself, with no dither on top.
            return sample >> (32 - resolution as u32);
        }
        // 30 fraction bits from the gain, and 32 - resolution bits below the DAC's last bit.
        let shift = 30 + 32 - resolution as u32;
        let step = 1i64 << shift;
        let mut value = sample as i64 * self.current;
        value += if self.dither {
            // Two uniform values in [0, step): their sum, less one step, is triangular in [-step, step). With the
            // half step for rounding that is +- one step around the nearest level.
            let (a, b) = ((self.random() >> (64 - shift)) as i64, (self.random() >> (64 - shift)) as i64);
            a + b - step + step / 2
        } else {
            step / 2
        };
        let limit = 1i64 << (resolution - 1);
        (value >> shift).clamp(-limit, limit - 1) as i32
    }
}

/// Packs interleaved source frames into wire frames.
#[derive(Clone, Debug)]
pub struct Packer {
    source: SourceLayout,
    wire: WireLayout,
    layout: ChannelLayout,
    map: Vec<Option<u8>>,
    gain: Option<SoftwareGain>,
}

impl Packer {
    /// Fails when the wire cannot hold the source without losing something: fewer bits or fewer channels.
    pub fn new(source: SourceLayout, wire: WireLayout) -> Result<Self> {
        if !(2..=4).contains(&source.bytes_per_sample) || !(1..=4).contains(&wire.subslot_bytes) {
            return Err(Error::Unsupported(format!(
                "a {}-byte sample into a {}-byte subslot",
                source.bytes_per_sample, wire.subslot_bytes
            )));
        }
        let source_bits = source.bytes_per_sample * 8;
        if wire.bit_resolution < source_bits || wire.bit_resolution > wire.subslot_bytes * 8 {
            return Err(Error::Unsupported(format!(
                "{source_bits}-bit samples do not fit a setting that reads {} bits of a {}-byte subslot",
                wire.bit_resolution, wire.subslot_bytes
            )));
        }
        let Some(layout) = ChannelLayout::between(source.channels, wire.channels) else {
            return Err(Error::Unsupported(format!(
                "{} channels do not fit a setting with {}",
                source.channels, wire.channels
            )));
        };
        Ok(Self { source, wire, layout, map: layout.map(source.channels, wire.channels), gain: None })
    }

    pub fn source(&self) -> SourceLayout {
        self.source
    }

    pub fn wire(&self) -> WireLayout {
        self.wire
    }

    pub fn channel_layout(&self) -> ChannelLayout {
        self.layout
    }

    /// Puts a gain stage in the path (or takes it out with `None`).
    pub fn set_gain(&mut self, gain: Option<SoftwareGain>) {
        self.gain = gain;
    }

    pub fn gain(&self) -> Option<&SoftwareGain> {
        self.gain.as_ref()
    }

    pub fn gain_mut(&mut self) -> Option<&mut SoftwareGain> {
        self.gain.as_mut()
    }

    /// True while every sample leaves exactly as it came: no gain stage, or one that sits at unity with no ramp left.
    pub fn is_bit_perfect(&self) -> bool {
        self.gain.as_ref().is_none_or(SoftwareGain::is_transparent)
    }

    /// Packs as many whole frames as `src` holds and `dst` has room for. Returns the frames packed; exactly that
    /// many wire frames of `dst` are written, and not a byte more.
    pub fn pack(&mut self, src: &[u8], dst: &mut [u8]) -> usize {
        let (sf, wf) = (self.source.frame_bytes(), self.wire.frame_bytes());
        let frames = (src.len() / sf).min(dst.len() / wf);
        let (src, dst) = (&src[..frames * sf], &mut dst[..frames * wf]);
        let (sb, wb) = (self.source.bytes_per_sample as usize, self.wire.subslot_bytes as usize);
        let transparent = self.is_bit_perfect();
        if transparent && self.layout == ChannelLayout::Exact && sb == wb {
            dst.copy_from_slice(src);
            return frames;
        }
        let pad = wb - sb;
        for (frame_in, frame_out) in src.chunks_exact(sf).zip(dst.chunks_exact_mut(wf)) {
            for (slot, from) in frame_out.chunks_exact_mut(wb).zip(&self.map) {
                let Some(channel) = from else {
                    slot.fill(0);
                    continue;
                };
                let sample = &frame_in[*channel as usize * sb..][..sb];
                if transparent {
                    // Left-justified: zero bytes below, the sample's own bytes on top.
                    slot[..pad].fill(0);
                    slot[pad..].copy_from_slice(sample);
                } else {
                    let gain = self.gain.as_mut().expect("not transparent means a gain stage");
                    let mut wide = [0u8; 4];
                    wide[4 - sb..].copy_from_slice(sample);
                    let scaled = gain.apply(i32::from_le_bytes(wide), self.wire.bit_resolution);
                    // Back to left-justified in the subslot.
                    let justified = (scaled as u32) << (32 - self.wire.bit_resolution as u32);
                    slot.copy_from_slice(&justified.to_le_bytes()[4 - wb..]);
                }
            }
            if !transparent && let Some(gain) = self.gain.as_mut() {
                gain.advance();
            }
        }
        frames
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn packer(source_bytes: u8, source_channels: u8, subslot: u8, resolution: u8, wire_channels: u8) -> Packer {
        Packer::new(
            SourceLayout { bytes_per_sample: source_bytes, channels: source_channels },
            WireLayout { subslot_bytes: subslot, bit_resolution: resolution, channels: wire_channels },
        )
        .unwrap()
    }

    /// Every byte value appears, so a swapped or dropped byte cannot hide.
    fn pattern(len: usize) -> Vec<u8> {
        (0..len).map(|i| (i * 7 + 13) as u8).collect()
    }

    /// Reads a wire subslot back as a sample left-justified in 32 bits.
    fn wire_sample(slot: &[u8]) -> i32 {
        let mut wide = [0u8; 4];
        wide[4 - slot.len()..].copy_from_slice(slot);
        i32::from_le_bytes(wide)
    }

    #[test]
    fn same_width_is_a_plain_copy() {
        for (bytes, channels) in [(2u8, 2u8), (3, 2), (4, 2), (2, 1), (3, 6)] {
            let src = pattern(bytes as usize * channels as usize * 50);
            let mut dst = vec![0xaa; src.len()];
            let mut p = packer(bytes, channels, bytes, bytes * 8, channels);
            assert_eq!(p.pack(&src, &mut dst), 50);
            assert_eq!(dst, src);
            assert!(p.is_bit_perfect());
        }
    }

    #[test]
    fn a_narrow_sample_keeps_its_bytes_on_top_of_zero_bytes() {
        // 16-bit 0x1234 and -2 (0xfffe), stereo.
        let src = [0x34, 0x12, 0xfe, 0xff];
        let mut dst = [0xaa; 6];
        assert_eq!(packer(2, 2, 3, 24, 2).pack(&src, &mut dst), 1);
        assert_eq!(dst, [0x00, 0x34, 0x12, 0x00, 0xfe, 0xff]);
        let mut dst = [0xaa; 8];
        assert_eq!(packer(2, 2, 4, 32, 2).pack(&src, &mut dst), 1);
        assert_eq!(dst, [0x00, 0x00, 0x34, 0x12, 0x00, 0x00, 0xfe, 0xff]);
        // 16 bits in a 4-byte subslot of which the DAC reads 24: still the top two bytes.
        let mut dst = [0xaa; 8];
        assert_eq!(packer(2, 2, 4, 24, 2).pack(&src, &mut dst), 1);
        assert_eq!(dst, [0x00, 0x00, 0x34, 0x12, 0x00, 0x00, 0xfe, 0xff]);
        // Packed 24-bit 0x123456 in a 4-byte subslot.
        let src = [0x56, 0x34, 0x12, 0x00, 0x00, 0x80];
        let mut dst = [0xaa; 8];
        assert_eq!(packer(3, 2, 4, 32, 2).pack(&src, &mut dst), 1);
        assert_eq!(dst, [0x00, 0x56, 0x34, 0x12, 0x00, 0x00, 0x00, 0x80]);
    }

    #[test]
    fn padding_is_exact_for_every_width_pair_and_every_sample_value_at_16_bits() {
        // All 65536 16-bit values through every wider subslot: the value read back, shifted down, is the value sent.
        let src: Vec<u8> = (i16::MIN..=i16::MAX).flat_map(|v| v.to_le_bytes()).collect();
        for (subslot, resolution) in [(2u8, 16u8), (3, 24), (4, 24), (4, 32)] {
            let mut dst = vec![0xaa; 65536 * subslot as usize];
            assert_eq!(packer(2, 1, subslot, resolution, 1).pack(&src, &mut dst), 65536);
            for (slot, expected) in dst.chunks_exact(subslot as usize).zip(i16::MIN..=i16::MAX) {
                assert_eq!(wire_sample(slot), (expected as i32) << 16, "subslot {subslot}");
            }
        }
        // 24-bit: the extremes, zero, and a walking bit, through 3- and 4-byte subslots.
        let mut values = vec![0i32, 1, -1, 0x7f_ffff, -0x80_0000, 0x12_3456, -0x12_3456];
        values.extend((0..23).map(|b| 1 << b));
        let src: Vec<u8> = values.iter().flat_map(|v| v.to_le_bytes()[..3].to_vec()).collect();
        for subslot in [3u8, 4] {
            let mut dst = vec![0xaa; values.len() * subslot as usize];
            packer(3, 1, subslot, subslot * 8, 1).pack(&src, &mut dst);
            for (slot, expected) in dst.chunks_exact(subslot as usize).zip(&values) {
                assert_eq!(wire_sample(slot), expected << 8);
            }
        }
    }

    #[test]
    fn a_wire_narrower_than_the_song_is_refused() {
        let wire = |subslot, resolution| WireLayout { subslot_bytes: subslot, bit_resolution: resolution, channels: 2 };
        let source = |bytes| SourceLayout { bytes_per_sample: bytes, channels: 2 };
        assert!(Packer::new(source(3), wire(2, 16)).is_err());
        assert!(Packer::new(source(4), wire(3, 24)).is_err());
        // A 4-byte subslot of which only 24 bits are read would drop the low byte of a 32-bit song.
        assert!(Packer::new(source(4), wire(4, 24)).is_err());
        assert!(Packer::new(source(3), wire(4, 24)).is_ok());
        // Resolution larger than the subslot is a broken descriptor.
        assert!(Packer::new(source(2), wire(2, 24)).is_err());
        // Fewer channels on the wire than in the song.
        assert!(Packer::new(SourceLayout { bytes_per_sample: 2, channels: 6 }, wire(2, 16)).is_err());
    }

    #[test]
    fn mono_goes_to_both_channels_and_extra_channels_are_silent() {
        let src = [0x34, 0x12, 0x78, 0x56];
        let mut dst = [0xaa; 8];
        let mut p = packer(2, 1, 2, 16, 2);
        assert_eq!(p.channel_layout(), ChannelLayout::MonoToStereo);
        assert_eq!(p.pack(&src, &mut dst), 2);
        assert_eq!(dst, [0x34, 0x12, 0x34, 0x12, 0x78, 0x56, 0x78, 0x56]);
        assert!(p.is_bit_perfect());

        // Stereo into a four-channel interface.
        let mut dst = [0xaa; 8];
        let mut p = packer(2, 2, 2, 16, 4);
        assert_eq!(p.channel_layout(), ChannelLayout::Padded);
        assert_eq!(p.pack(&src, &mut dst), 1);
        assert_eq!(dst, [0x34, 0x12, 0x78, 0x56, 0, 0, 0, 0]);
    }

    #[test]
    fn only_whole_frames_are_packed_and_nothing_else_is_written() {
        let src = pattern(4 * 5 + 3); // five stereo 16-bit frames and a torn one
        let mut dst = vec![0xaa; 6 * 4 + 2]; // room for four 24-bit frames and two bytes
        assert_eq!(packer(2, 2, 3, 24, 2).pack(&src, &mut dst), 4);
        assert_eq!(dst[24..], [0xaa, 0xaa]);
        let mut dst = vec![0xaa; 100];
        assert_eq!(packer(2, 2, 3, 24, 2).pack(&src, &mut dst), 5);
        assert!(dst[30..].iter().all(|b| *b == 0xaa));
    }

    #[test]
    fn unity_gain_is_transparent_and_anything_else_is_flagged() {
        let src = pattern(4 * 100);
        let mut p = packer(2, 2, 3, 24, 2);
        let mut plain = vec![0; 600];
        p.pack(&src, &mut plain);

        let mut gain = SoftwareGain::silent();
        gain.set_db(0.0);
        p.set_gain(Some(gain));
        assert!(p.is_bit_perfect());
        let mut through_unity = vec![0; 600];
        p.pack(&src, &mut through_unity);
        assert_eq!(through_unity, plain);

        p.gain_mut().unwrap().set_db(-6.0);
        assert!(!p.is_bit_perfect());
        let mut quieter = vec![0; 600];
        p.pack(&src, &mut quieter);
        assert_ne!(quieter, plain);
    }

    #[test]
    fn gain_scales_by_the_right_amount_at_every_resolution() {
        // -20 dB is a factor of 0.1. A sample well clear of the rounding step.
        for (source_bytes, subslot, resolution) in [(2u8, 2u8, 16u8), (2, 3, 24), (3, 3, 24), (2, 4, 32), (4, 4, 32)] {
            let value: i32 = 20000 << 16; // left-justified in 32 bits
            let src: Vec<u8> = value.to_le_bytes()[4 - source_bytes as usize..].to_vec();
            let mut p = packer(source_bytes, 1, subslot, resolution, 1);
            let mut gain = SoftwareGain::silent().with_dither(false);
            gain.set_db(-20.0);
            p.set_gain(Some(gain));
            let mut dst = vec![0; subslot as usize];
            p.pack(&src, &mut dst);
            let got = wire_sample(&dst) as f64 / value as f64;
            assert!((got - 0.1).abs() < 1e-4, "{source_bytes}->{subslot}/{resolution}: {got}");
            // Nothing below the DAC's resolution is ever set.
            assert_eq!(wire_sample(&dst) & ((1u32 << (32 - resolution)) - 1) as i32, 0);
        }
    }

    #[test]
    fn dither_stays_within_one_step_and_has_no_offset() {
        let mut p = packer(2, 1, 2, 16, 1);
        let mut gain = SoftwareGain::silent();
        gain.set_db(-6.0206); // a factor of 0.5: 1001 becomes 500.5
        p.set_gain(Some(gain));
        let src: Vec<u8> = std::iter::repeat_n(1001i16.to_le_bytes(), 20000).flatten().collect();
        let mut dst = vec![0; src.len()];
        p.pack(&src, &mut dst);
        let samples: Vec<i32> = dst.chunks_exact(2).map(|c| i16::from_le_bytes([c[0], c[1]]) as i32).collect();
        assert!(samples.iter().all(|s| (499..=502).contains(s)), "{:?}", &samples[..20]);
        let mean = samples.iter().sum::<i32>() as f64 / samples.len() as f64;
        assert!((mean - 500.5).abs() < 0.05, "{mean}");
        // More than one level is in use: it is dither, not plain rounding.
        assert!(samples.iter().any(|s| *s == 500) && samples.iter().any(|s| *s == 501));
    }

    #[test]
    fn full_scale_never_wraps_around() {
        for dither in [false, true] {
            let mut p = packer(2, 1, 2, 16, 1);
            let mut gain = SoftwareGain::silent().with_dither(dither);
            gain.set_db(-0.0001);
            p.set_gain(Some(gain));
            let src: Vec<u8> = [i16::MAX, i16::MIN].iter().cycle().take(2000).flat_map(|v| v.to_le_bytes()).collect();
            let mut dst = vec![0; src.len()];
            p.pack(&src, &mut dst);
            for (i, c) in dst.chunks_exact(2).enumerate() {
                let v = i16::from_le_bytes([c[0], c[1]]);
                if i % 2 == 0 { assert!(v > 32000, "{v}") } else { assert!(v < -32000, "{v}") }
            }
        }
    }

    #[test]
    fn a_ramp_starts_silent_rises_steadily_and_ends_transparent() {
        let frames = 480;
        let mut p = packer(2, 1, 2, 16, 1);
        let mut gain = SoftwareGain::silent().with_dither(false);
        gain.ramp_to_db(0.0, frames);
        p.set_gain(Some(gain));
        assert!(!p.is_bit_perfect());
        let src: Vec<u8> = std::iter::repeat_n(10000i16.to_le_bytes(), frames as usize + 100).flatten().collect();
        let mut dst = vec![0; src.len()];
        p.pack(&src, &mut dst);
        let samples: Vec<i16> = dst.chunks_exact(2).map(|c| i16::from_le_bytes([c[0], c[1]])).collect();
        assert_eq!(samples[0], 0);
        assert!(samples.windows(2).all(|w| w[1] >= w[0]));
        assert!((4900..=5100).contains(&samples[frames as usize / 2]));
        // Once the ramp is over the stage is transparent: the samples are the song's again, bit for bit.
        assert!(samples[frames as usize + 1..].iter().all(|s| *s == 10000));
        assert!(p.is_bit_perfect());
        assert!(!p.gain().unwrap().is_ramping());
    }

    #[test]
    fn a_ramp_to_a_lower_level_stays_flagged() {
        let mut gain = SoftwareGain::silent();
        gain.ramp_to_db(-30.0, 100);
        let mut p = packer(2, 2, 4, 32, 2);
        p.set_gain(Some(gain));
        let src = pattern(4 * 300);
        let mut dst = vec![0; 8 * 300];
        p.pack(&src, &mut dst);
        let gain = p.gain().unwrap();
        assert!(!gain.is_ramping());
        assert!((gain.current_db() + 30.0).abs() < 0.001);
        assert!(!p.is_bit_perfect());
    }

    #[test]
    fn gain_above_unity_is_never_applied_and_silence_is_exact() {
        let mut gain = SoftwareGain::silent();
        gain.set_db(12.0);
        assert!(gain.is_transparent());
        gain.set_db(f64::NEG_INFINITY);
        let mut p = packer(2, 2, 3, 24, 2);
        p.set_gain(Some(gain));
        let mut dst = vec![0xaa; 600];
        p.pack(&pattern(400), &mut dst);
        assert!(dst.iter().all(|b| *b == 0));
    }
}
