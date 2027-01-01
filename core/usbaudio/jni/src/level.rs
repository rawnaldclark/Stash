//! The volume scale the listener moves with the volume keys while this driver has the DAC: levels 0 (silent) to
//! [`TOP`] (the DAC's full volume), each one a setting of the DAC's own volume control and of the software gain.
//!
//! The top of the scale is the DAC's own control, in steps of 1.5 dB with the software gain at 0 dB, so at an
//! ordinary listening level the samples leave unchanged. Below the DAC's -40 dB (or its quietest level, when that is
//! louder) the software gain takes over. A DAC without a control the driver can use has the software gain all the way,
//! in the same 1.5 dB steps from the top: the same level is then the same loudness on both.
//!
//! HEARING SAFETY. Some DACs have a volume control that does nothing, and there is no way to tell from here. That is
//! why a first start has the software gain at -30 dB AND the DAC's control down: on a DAC whose control works it is
//! nearly silent, on one whose control is a dummy it is still quiet, and the listener turns it up from there, one step
//! at a time. With a dummy control a comfortable loudness is reached in the software part of the scale.

use stash_usbaudio::volume::{DB, FIRST_START_SOFTWARE_DB, VolumeRange};

/// The loudest level: the DAC's full volume. The Kotlin side has the same number (`UsbAudioDevice.TOP_LEVEL`).
pub const TOP: u8 = 40;

/// 1.5 dB, in the 1/256 dB of the DAC's control.
const STEP: i32 = DB as i32 * 3 / 2;
const STEP_DB: f64 = 1.5;
/// How far the software gain goes down below the DAC's own control.
const SOFTWARE_SPAN_DB: f64 = 39.0;
/// A control with less than this between its quietest and its loudest level is left alone.
const NARROWEST: i32 = 10 * DB as i32;

/// What one level sets.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Setting {
    /// The DAC's own volume in 1/256 dB, or none when it has no control to use.
    pub hardware: Option<i16>,
    /// The software gain in dB: 0 leaves the samples unchanged, negative infinity is silence.
    pub software_db: f64,
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Scale {
    /// The DAC's range, when its control is used.
    range: Option<VolumeRange>,
    /// The lowest level with the software gain at 0 dB.
    unity: u8,
}

impl Scale {
    /// The scale for a DAC whose own control has `range`, or none.
    pub fn new(range: Option<VolumeRange>) -> Self {
        let range = range.filter(|r| r.max as i32 - Self::floor(r) as i32 >= NARROWEST);
        let steps = range.map_or(0, |r| (r.max as i32 - Self::floor(&r) as i32) / STEP);
        // The span is 40 dB at most (see `floor`), which is 26 steps: the scale always has a software part.
        Self { range, unity: TOP - steps.clamp(0, TOP as i32 - 2) as u8 }
    }

    /// The quietest the DAC's own control is put at: what a first start must be under, or the bottom of its range.
    fn floor(range: &VolumeRange) -> i16 {
        range.quantise(range.first_start_ceiling())
    }

    pub fn at(&self, level: u8) -> Setting {
        let level = level.min(TOP);
        let below = self.unity.saturating_sub(level);
        let hardware = self.range.map(|r| match below {
            0 => r.quantise((r.max as i32 - (TOP - level) as i32 * STEP) as i16),
            _ => Self::floor(&r),
        });
        let step_db = if self.range.is_some() { SOFTWARE_SPAN_DB / (self.unity - 1) as f64 } else { STEP_DB };
        let software_db = match (level, below) {
            (0, _) => f64::NEG_INFINITY,
            (_, 0) => 0.0,
            _ => -(below as f64) * step_db,
        };
        Setting { hardware, software_db }
    }

    /// How far below the DAC's full volume `level` is, in dB (0 at the top, negative infinity at level 0): what an
    /// ordinary stream of Android's must not exceed when it takes over. A control that does nothing isn't known here:
    /// then this is lower than what is heard.
    pub fn below_full_db(&self, level: u8) -> f64 {
        let s = self.at(level);
        let control = s.hardware.zip(self.range).map_or(0.0, |(h, r)| (h as f64 - r.max as f64) / DB as f64);
        s.software_db + control
    }

    /// Where a DAC starts the first time, when the listener has chosen no level for it yet: the loudest level whose
    /// software gain alone is as low as a first start must be.
    pub fn first(&self) -> u8 {
        (1..=TOP).rev().find(|level| self.at(*level).software_db <= FIRST_START_SOFTWARE_DB).unwrap_or(0)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn range(min_db: i16, max_db: i16) -> VolumeRange {
        VolumeRange { min: min_db * DB, max: max_db * DB, res: 1 }
    }

    /// How far below full volume a level is, on a DAC whose control works, in dB.
    fn total(scale: &Scale, level: u8) -> f64 {
        scale.below_full_db(level)
    }

    fn scales() -> Vec<Scale> {
        [None, Some(range(-100, 0)), Some(range(-60, 0)), Some(range(-20, 0)), Some(range(-12, 0)), Some(range(-3, 0))]
            .into_iter()
            .chain([Some(range(-50, -5)), Some(VolumeRange { min: -127 * DB, max: 0, res: 256 })])
            .map(Scale::new)
            .collect()
    }

    #[test]
    fn every_level_is_louder_than_the_one_below_and_never_by_more_than_a_few_db() {
        for scale in scales() {
            assert_eq!(scale.at(0).software_db, f64::NEG_INFINITY);
            for level in 2..=TOP {
                let step = total(&scale, level) - total(&scale, level - 1);
                assert!(step > 0.0 && step <= 4.1, "{scale:?}: level {level} is {step} dB above the one below");
            }
            assert_eq!(total(&scale, TOP), 0.0, "{scale:?}: the top is the DAC's full volume");
        }
    }

    #[test]
    fn a_first_start_is_quiet_even_when_the_dacs_volume_control_does_nothing() {
        for scale in scales() {
            let first = scale.at(scale.first());
            assert!(first.software_db <= FIRST_START_SOFTWARE_DB, "{scale:?}: {first:?}");
            assert!(first.software_db > -35.0, "{scale:?}: {first:?} would sound like a DAC that does not work");
            if let Some(range) = scale.range {
                assert_eq!(first.hardware, Some(Scale::floor(&range)));
            }
        }
    }

    #[test]
    fn ordinary_levels_leave_the_samples_alone_on_a_dac_with_a_control() {
        let scale = Scale::new(Some(range(-100, 0)));
        assert_eq!(scale.at(TOP), Setting { hardware: Some(0), software_db: 0.0 });
        assert_eq!(scale.at(TOP - 10), Setting { hardware: Some(-15 * DB), software_db: 0.0 });
        assert_eq!(scale.at(14), Setting { hardware: Some(-39 * DB), software_db: 0.0 });
        assert_eq!(scale.at(13), Setting { hardware: Some(-40 * DB), software_db: -3.0 });
        assert_eq!(scale.first(), 4);
        assert_eq!(scale.at(4), Setting { hardware: Some(-40 * DB), software_db: -30.0 });
    }

    #[test]
    fn a_dac_without_a_control_has_the_same_loudness_at_the_same_level() {
        let (with, without) = (Scale::new(Some(range(-100, 0))), Scale::new(None));
        for level in 14..=TOP {
            assert_eq!(total(&with, level), total(&without, level));
        }
        assert_eq!(without.at(TOP), Setting { hardware: None, software_db: 0.0 });
        assert_eq!(without.at(without.first()), Setting { hardware: None, software_db: -30.0 });
    }

    #[test]
    fn a_control_with_hardly_any_range_is_left_alone() {
        assert_eq!(Scale::new(Some(range(-3, 0))), Scale::new(None));
    }

    #[test]
    fn a_coarse_control_is_never_set_louder_than_the_level_asks() {
        let scale = Scale::new(Some(VolumeRange { min: -127 * DB, max: 0, res: 256 }));
        for level in 1..=TOP {
            let asked = -(((TOP - level) as i32 * STEP).min(40 * DB as i32));
            assert!(scale.at(level).hardware.unwrap() as i32 <= asked, "level {level}");
        }
    }
}
