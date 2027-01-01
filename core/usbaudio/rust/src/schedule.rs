//! How many sample frames go into each isochronous packet.
//!
//! A packet goes out every service interval (2^(bInterval-1) frames of 1 ms at full speed, or microframes of 125 µs
//! from high speed up). At 44.1 kHz and 1 ms that is 44.1 frames a packet: nine packets of 44 and one of 45. The
//! count is kept as an exact fraction, so the frames sent over any stretch of time are the rate times the time, to
//! the frame, for ever.
//!
//! An asynchronous DAC runs on its own crystal and reports, on its feedback endpoint, how many frames it consumed per
//! (micro)frame: 10.14 fixed point in three bytes at full speed (USB 2.0 5.12.4.2), 16.16 in four bytes at high
//! speed. From the first valid report on, the packets follow the DAC's number instead of the nominal one.
//!
//! Many devices get the format wrong (16.16 at full speed, a per-millisecond count at high speed). As the kernel's
//! own driver does, a report is therefore read by magnitude: it is shifted by whole bits until it lands next to the
//! nominal rate, and that shift is kept. A report that still is not within [`FEEDBACK_WINDOW`] of the nominal rate is
//! ignored, and no packet ever holds more frames than the endpoint has room for.

use crate::error::{Error, Result};
use crate::transport::Speed;

/// 125 µs units in a second: the denominator of the nominal frame count.
const UNITS_PER_SECOND: u64 = 8000;

/// A feedback report further than 1/8 from the nominal rate is not believed: crystals are off by parts in ten
/// thousand, and a value this far out is a wrong format or garbage.
pub const FEEDBACK_WINDOW: Fraction = Fraction { num: 1, den: 8 };

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Fraction {
    pub num: u64,
    pub den: u64,
}

/// The service interval of an isochronous endpoint at a given speed.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct ServiceInterval {
    pub speed: Speed,
    /// `bInterval` of the endpoint descriptor.
    pub b_interval: u8,
}

impl ServiceInterval {
    /// Fails for a `bInterval` outside 1..=16 (USB 2.0 table 9-13) and for low speed, which has no isochronous
    /// endpoints.
    pub fn new(speed: Speed, b_interval: u8) -> Result<Self> {
        if speed == Speed::Low {
            return Err(Error::Unsupported("a low-speed USB device cannot carry audio".into()));
        }
        if !(1..=16).contains(&b_interval) {
            return Err(Error::Unsupported(format!("endpoint interval {b_interval} is outside 1 to 16")));
        }
        Ok(Self { speed, b_interval })
    }

    /// Bus time units (frames or microframes) between two packets.
    pub fn units(self) -> u64 {
        1 << (self.b_interval - 1)
    }

    /// The interval in 125 µs steps.
    pub fn eighths_of_ms(self) -> u64 {
        self.units() * (self.speed.unit_us() as u64 / 125)
    }

    pub fn micros(self) -> u64 {
        self.eighths_of_ms() * 125
    }

    /// The most frames a packet needs at `rate` when the device runs exactly on the nominal rate.
    pub fn frames_ceil(self, rate: u32) -> u32 {
        (rate as u64 * self.eighths_of_ms()).div_ceil(UNITS_PER_SECOND) as u32
    }
}

/// What became of a feedback report.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Feedback {
    /// The packets now follow it. `shift` is how many bits the raw value was shifted left to read as 16.16 frames
    /// per bus time unit (negative: right): 2 for a correct full-speed report, 0 for a correct high-speed one.
    Applied { shift: i8 },
    /// Fewer than three bytes, or zero.
    Empty,
    /// Not within [`FEEDBACK_WINDOW`] of the nominal rate in any reading. The last good value stays in force.
    OutOfRange,
}

#[derive(Clone, Debug)]
pub struct PacketSchedule {
    rate: u32,
    interval: ServiceInterval,
    capacity_frames: u32,
    /// Frames per packet as a fraction: the nominal rate over 8000, or the DAC's report over 65536.
    step: Fraction,
    /// The part of a frame carried over to the next packet, in `step.den`-ths.
    remainder: u64,
    /// The shift that made the first report plausible; kept, so a drifting value is not re-read at another scale.
    shift: Option<i8>,
    feedback_reports: u64,
    feedback_ignored: u64,
    clamped_frames: u64,
}

impl PacketSchedule {
    /// `capacity_frames` is what one packet of the endpoint can hold (`wMaxPacketSize` over the frame size). Fails
    /// when that is less than the nominal rate needs: the endpoint cannot carry the rate at all.
    pub fn new(rate: u32, interval: ServiceInterval, capacity_frames: u32) -> Result<Self> {
        if rate == 0 {
            return Err(Error::Unsupported("a sample rate of 0".into()));
        }
        let needed = interval.frames_ceil(rate);
        if needed > capacity_frames {
            return Err(Error::Unsupported(format!(
                "the endpoint holds {capacity_frames} frames a packet and {rate} Hz needs {needed}"
            )));
        }
        Ok(Self {
            rate,
            interval,
            capacity_frames,
            step: Fraction { num: rate as u64 * interval.eighths_of_ms(), den: UNITS_PER_SECOND },
            remainder: 0,
            shift: None,
            feedback_reports: 0,
            feedback_ignored: 0,
            clamped_frames: 0,
        })
    }

    pub fn rate(&self) -> u32 {
        self.rate
    }

    pub fn interval(&self) -> ServiceInterval {
        self.interval
    }

    /// The frames for the next packet.
    pub fn next_packet(&mut self) -> u32 {
        self.remainder += self.step.num;
        let frames = self.remainder / self.step.den;
        self.remainder %= self.step.den;
        if frames > self.capacity_frames as u64 {
            // More than the endpoint holds: the excess is dropped, not saved up for later packets.
            self.clamped_frames += frames - self.capacity_frames as u64;
            return self.capacity_frames;
        }
        frames as u32
    }

    /// Takes one packet read from the feedback endpoint.
    pub fn on_feedback(&mut self, report: &[u8]) -> Feedback {
        let raw = match report.len() {
            0..=2 => 0,
            3 => u32::from_le_bytes([report[0], report[1], report[2], 0]),
            _ => u32::from_le_bytes([report[0], report[1], report[2], report[3]]),
        } as u64;
        if raw == 0 {
            self.feedback_ignored += 1;
            return Feedback::Empty;
        }
        // The nominal rate as 16.16 frames per bus time unit, kept as a fraction: nominal = n_num / n_den.
        let n_num = (self.rate as u64) << 16;
        let n_den = 1_000_000 / self.interval.speed.unit_us() as u64;
        let within = |value: u64, low: Fraction, high: Fraction| {
            // nominal * low <= value <= nominal * high, without dividing.
            let v = value as u128 * n_den as u128;
            v * low.den as u128 >= n_num as u128 * low.num as u128
                && v * high.den as u128 <= n_num as u128 * high.num as u128
        };
        let shifted = |shift: i8| if shift >= 0 { raw << shift } else { raw >> -shift };
        let shift = self.shift.or_else(|| {
            // Readings are a factor of two apart, so at most one lands between 3/4 and 3/2 of the nominal rate.
            (-8..=8).find(|s| within(shifted(*s), Fraction { num: 3, den: 4 }, Fraction { num: 3, den: 2 }))
        });
        let window = FEEDBACK_WINDOW;
        let low = Fraction { num: window.den - window.num, den: window.den };
        let high = Fraction { num: window.den + window.num, den: window.den };
        let Some(shift) = shift.filter(|s| within(shifted(*s), low, high)) else {
            // Perhaps the kept shift was wrong: look again at the next report.
            self.shift = None;
            self.feedback_ignored += 1;
            return Feedback::OutOfRange;
        };
        let per_packet = Fraction { num: shifted(shift) * self.interval.units(), den: 1 << 16 };
        // Carry the part-frame over at the new denominator.
        self.remainder = (self.remainder as u128 * per_packet.den as u128 / self.step.den as u128) as u64;
        self.step = per_packet;
        self.shift = Some(shift);
        self.feedback_reports += 1;
        Feedback::Applied { shift }
    }

    /// Forgets the DAC's reports: back to the nominal rate, as after the stream was stopped.
    pub fn reset(&mut self) {
        self.step = Fraction { num: self.rate as u64 * self.interval.eighths_of_ms(), den: UNITS_PER_SECOND };
        self.remainder = 0;
        self.shift = None;
    }

    /// True once a feedback report steers the packets.
    pub fn follows_feedback(&self) -> bool {
        self.step.den != UNITS_PER_SECOND
    }

    /// The rate the packets currently add up to, in millihertz: the nominal rate, or the DAC's own as it reports it.
    pub fn effective_rate_millihz(&self) -> u64 {
        // frames per packet * packets per second * 1000
        (self.step.num as u128 * UNITS_PER_SECOND as u128 * 1000
            / (self.step.den as u128 * self.interval.eighths_of_ms() as u128)) as u64
    }

    /// Reports taken, reports ignored.
    pub fn feedback_counts(&self) -> (u64, u64) {
        (self.feedback_reports, self.feedback_ignored)
    }

    /// Frames a report asked for beyond what the endpoint holds.
    pub fn clamped_frames(&self) -> u64 {
        self.clamped_frames
    }
}

/// A full-speed feedback value for `millihz`: 10.14 frames per 1 ms frame, three bytes.
pub fn encode_feedback_full_speed(millihz: u64) -> [u8; 3] {
    let value = (millihz as u128 * (1 << 14) / 1_000_000) as u32;
    let b = value.to_le_bytes();
    [b[0], b[1], b[2]]
}

/// A high-speed feedback value for `millihz`: 16.16 frames per 125 µs microframe, four bytes.
pub fn encode_feedback_high_speed(millihz: u64) -> [u8; 4] {
    ((millihz as u128 * (1 << 16) / 8_000_000) as u32).to_le_bytes()
}

#[cfg(test)]
mod tests {
    use super::*;

    const RATES: [u32; 8] = [44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000];

    fn schedule(rate: u32, speed: Speed, b_interval: u8) -> PacketSchedule {
        let interval = ServiceInterval::new(speed, b_interval).unwrap();
        PacketSchedule::new(rate, interval, interval.frames_ceil(rate) + 1).unwrap()
    }

    #[test]
    fn cd_rate_at_one_millisecond_is_nine_packets_of_44_and_one_of_45() {
        let mut s = schedule(44100, Speed::Full, 1);
        let packets: Vec<u32> = (0..30).map(|_| s.next_packet()).collect();
        let cycle = [44, 44, 44, 44, 44, 44, 44, 44, 44, 45];
        assert_eq!(packets[..10], cycle);
        assert_eq!(packets[10..20], cycle);
        assert_eq!(packets[20..], cycle);
        assert_eq!(packets[..10].iter().sum::<u32>(), 441);
    }

    #[test]
    fn every_rate_and_interval_adds_up_exactly_over_ten_minutes() {
        // Full speed sends every 1 ms; high speed every 125 µs, 250 µs, 500 µs or 1 ms (bInterval 1 to 4).
        let intervals =
            [(Speed::Full, 1), (Speed::High, 1), (Speed::High, 2), (Speed::High, 3), (Speed::High, 4), (Speed::Super, 1)];
        for rate in RATES {
            for (speed, b_interval) in intervals {
                let mut s = schedule(rate, speed, b_interval);
                let packets_per_second = 8000 / s.interval().eighths_of_ms();
                let (mut total, mut low, mut high) = (0u64, u32::MAX, 0u32);
                for second in 1..=600u64 {
                    for _ in 0..packets_per_second {
                        let frames = s.next_packet();
                        total += frames as u64;
                        low = low.min(frames);
                        high = high.max(frames);
                    }
                    // Exact at every whole second, not just at the end.
                    assert_eq!(total, rate as u64 * second, "{rate} Hz, {speed:?}, bInterval {b_interval}");
                }
                // Packets never differ by more than one frame, and never exceed what the rate needs.
                assert!(high - low <= 1, "{rate} Hz {speed:?} {b_interval}: {low}..{high}");
                assert_eq!(high, s.interval().frames_ceil(rate));
            }
        }
    }

    #[test]
    fn whole_rates_send_the_same_count_in_every_packet() {
        for (rate, speed, b_interval, frames) in [
            (48000, Speed::Full, 1, 48),
            (48000, Speed::High, 1, 6),
            (96000, Speed::High, 4, 96),
            (192000, Speed::High, 1, 24),
            (384000, Speed::High, 1, 48),
            (384000, Speed::High, 4, 384),
        ] {
            let mut s = schedule(rate, speed, b_interval);
            assert!((0..1000).all(|_| s.next_packet() == frames), "{rate} {speed:?} {b_interval}");
        }
    }

    #[test]
    fn microframe_packets_of_the_44100_family_alternate_between_two_sizes() {
        // 44.1 kHz in 125 µs packets is 5.5125 frames: 5 or 6, and 441 frames in every 80 packets.
        let mut s = schedule(44100, Speed::High, 1);
        let packets: Vec<u32> = (0..80).map(|_| s.next_packet()).collect();
        assert!(packets.iter().all(|f| *f == 5 || *f == 6));
        assert_eq!(packets.iter().sum::<u32>(), 441);
        // 352.8 kHz: 44.1 frames a microframe, the CD pattern again.
        let mut s = schedule(352800, Speed::High, 1);
        assert_eq!((0..10).map(|_| s.next_packet()).collect::<Vec<_>>(), [44, 44, 44, 44, 44, 44, 44, 44, 44, 45]);
    }

    #[test]
    fn an_endpoint_too_small_for_the_rate_is_refused() {
        let interval = ServiceInterval::new(Speed::Full, 1).unwrap();
        assert!(PacketSchedule::new(96000, interval, 95).is_err());
        assert!(PacketSchedule::new(96000, interval, 96).is_ok());
        assert!(PacketSchedule::new(44100, interval, 44).is_err());
        assert!(PacketSchedule::new(44100, interval, 45).is_ok());
        assert!(PacketSchedule::new(0, interval, 45).is_err());
    }

    #[test]
    fn intervals_outside_the_specification_are_refused() {
        assert!(ServiceInterval::new(Speed::High, 0).is_err());
        assert!(ServiceInterval::new(Speed::High, 17).is_err());
        assert!(ServiceInterval::new(Speed::Low, 1).is_err());
        assert_eq!(ServiceInterval::new(Speed::Full, 1).unwrap().micros(), 1000);
        assert_eq!(ServiceInterval::new(Speed::High, 1).unwrap().micros(), 125);
        assert_eq!(ServiceInterval::new(Speed::High, 4).unwrap().micros(), 1000);
        assert_eq!(ServiceInterval::new(Speed::Full, 2).unwrap().micros(), 2000);
    }

    #[test]
    fn full_speed_feedback_in_10_14_steers_the_packets() {
        let mut s = schedule(48000, Speed::Full, 1);
        // The DAC's crystal runs 100 ppm fast: 48004.8 Hz.
        assert_eq!(s.on_feedback(&encode_feedback_full_speed(48_004_800)), Feedback::Applied { shift: 2 });
        assert!(s.follows_feedback());
        let total: u64 = (0..100_000).map(|_| s.next_packet() as u64).sum();
        // 100 s at 48004.8 Hz is 4 800 480 frames; 10.14 resolves 1/16384 frame per packet.
        assert!((4_800_470..=4_800_480).contains(&total), "{total}");
        let rate = s.effective_rate_millihz();
        assert!((48_004_700..=48_004_800).contains(&rate), "{rate}");
    }

    #[test]
    fn high_speed_feedback_in_16_16_steers_the_packets_at_every_interval() {
        for b_interval in 1..=4u8 {
            let mut s = schedule(44100, Speed::High, b_interval);
            // 200 ppm slow: 44091.18 Hz.
            assert_eq!(s.on_feedback(&encode_feedback_high_speed(44_091_180)), Feedback::Applied { shift: 0 });
            let packets = 8000 / s.interval().eighths_of_ms() * 100;
            let total: u64 = (0..packets).map(|_| s.next_packet() as u64).sum();
            // 100 s: 4 409 118 frames, less the 16.16 rounding of the report (under 1/65536 frame a microframe).
            assert!((4_409_105..=4_409_118).contains(&total), "bInterval {b_interval}: {total}");
        }
    }

    #[test]
    fn feedback_in_the_wrong_format_is_read_by_its_magnitude() {
        // 16.16 at full speed (a common firmware mistake): four bytes, frames per millisecond.
        let mut s = schedule(48000, Speed::Full, 1);
        let wrong = ((48u32 << 16) + 0x100).to_le_bytes();
        assert_eq!(s.on_feedback(&wrong), Feedback::Applied { shift: 0 });
        // A per-millisecond count at high speed: eight times too large.
        let mut s = schedule(96000, Speed::High, 1);
        let wrong = (96u32 << 16).to_le_bytes();
        assert_eq!(s.on_feedback(&wrong), Feedback::Applied { shift: -3 });
        assert_eq!(s.next_packet(), 12);
        // 10.14 in three bytes at high speed, per microframe: four times too small.
        let mut s = schedule(48000, Speed::High, 1);
        let wrong = (6u32 << 14).to_le_bytes();
        assert_eq!(s.on_feedback(&wrong[..3]), Feedback::Applied { shift: 2 });
        assert_eq!(s.next_packet(), 6);
    }

    #[test]
    fn garbage_feedback_is_ignored_and_the_last_good_value_stays() {
        let mut s = schedule(48000, Speed::High, 1);
        assert_eq!(s.on_feedback(&[]), Feedback::Empty);
        assert_eq!(s.on_feedback(&[1, 2]), Feedback::Empty);
        assert_eq!(s.on_feedback(&[0, 0, 0, 0]), Feedback::Empty);
        assert!(!s.follows_feedback());
        assert_eq!(s.on_feedback(&encode_feedback_high_speed(48_010_000)), Feedback::Applied { shift: 0 });
        let good = s.effective_rate_millihz();
        // 20 % fast is not a crystal: it is not believed, in any reading.
        assert_eq!(s.on_feedback(&encode_feedback_high_speed(57_600_000)), Feedback::OutOfRange);
        assert_eq!(s.on_feedback(&[0xff; 4]), Feedback::OutOfRange);
        assert_eq!(s.effective_rate_millihz(), good);
        assert_eq!(s.feedback_counts(), (1, 5));
        // And the next good report is taken again.
        assert_eq!(s.on_feedback(&encode_feedback_high_speed(47_990_000)), Feedback::Applied { shift: 0 });
    }

    #[test]
    fn a_report_at_the_edge_of_the_window_never_overfills_a_packet() {
        // An endpoint with room for exactly the nominal count plus one frame.
        let interval = ServiceInterval::new(Speed::Full, 1).unwrap();
        let mut s = PacketSchedule::new(48000, interval, 49).unwrap();
        // 12 % fast is inside the window: 53.76 frames a packet, and the endpoint holds 49.
        assert_eq!(s.on_feedback(&encode_feedback_full_speed(53_760_000)), Feedback::Applied { shift: 2 });
        assert!((0..1000).all(|_| s.next_packet() <= 49));
        assert!(s.clamped_frames() > 4000);
    }

    #[test]
    fn switching_to_feedback_keeps_the_part_frame_already_owed() {
        let mut s = schedule(44100, Speed::Full, 1);
        for _ in 0..5 {
            assert_eq!(s.next_packet(), 44);
        }
        // Half a frame is owed. A report of exactly the nominal rate must not lose or double it.
        s.on_feedback(&encode_feedback_full_speed(44_100_000));
        let next: Vec<u32> = (0..5).map(|_| s.next_packet()).collect();
        // 10.14 holds 44.1 as 44.09997: the 45 arrives in this cycle or at the start of the next.
        assert!(next.iter().sum::<u32>() == 220 || next.iter().sum::<u32>() == 221, "{next:?}");
    }

    #[test]
    fn reset_returns_to_the_nominal_rate() {
        let mut s = schedule(48000, Speed::High, 1);
        s.on_feedback(&encode_feedback_high_speed(48_100_000));
        s.reset();
        assert!(!s.follows_feedback());
        assert_eq!(s.effective_rate_millihz(), 48_000_000);
        assert_eq!((0..8000).map(|_| s.next_packet() as u64).sum::<u64>(), 48000);
    }
}
