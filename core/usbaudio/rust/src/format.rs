//! Which alternate setting plays a song as it is.
//!
//! A setting qualifies only when it carries the song without changing a sample:
//!
//! - the song's exact sample rate (never a nearby one: no setting, no playback through this driver);
//! - at least the song's bits (a narrower sample in a wider subslot is zero-padded below, which is bit-exact; a
//!   wider sample in a narrower one would lose bits, and is refused);
//! - at least the song's channels (see [`ChannelLayout`]);
//! - linear PCM, Type I, on an endpoint with room for the rate, with a clocking scheme this driver implements.
//!
//! Among the settings that qualify, the ranking is, in this order:
//!
//! 1. the channel layout: the song's own channel count before mono-on-stereo before extra silent channels, and
//!    fewer channels before more;
//! 2. the setting that is in use right now, when the caller names one ([`Preferences::keep`]): changing the
//!    alternate setting between two songs stops the stream, which is a gap, so a setting that still fits stays;
//! 3. the resolution closest to the song's (16-bit songs on a 16-bit setting before a 24-bit one), so the DAC's
//!    own display shows the song's format and no bandwidth is spent on zeros; [`Preferences::widest`] turns this
//!    around for DACs that are better left on one setting;
//! 4. the smallest subslot (24 bits in 3 bytes before 24 bits in 4);
//! 5. the order of the descriptors.

use crate::clock::{ClockRates, Offer};
use crate::descriptor::{
    AltSetting, AudioFunction, Configuration, DataEndpoint, Encoding, FeedbackEndpoint, RateList, SyncType, UacVersion,
};
use crate::pcm::{ChannelLayout, SourceLayout, WireLayout};
use crate::schedule::ServiceInterval;
use crate::transport::Speed;
use std::fmt;

/// A song's PCM: what has to arrive at the DAC.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct SourceFormat {
    pub sample_rate: u32,
    /// 16, 24 or 32: integer samples, 24-bit ones packed in three bytes.
    pub bits: u8,
    pub channels: u8,
}

impl SourceFormat {
    pub fn layout(self) -> SourceLayout {
        SourceLayout { bytes_per_sample: self.bits / 8, channels: self.channels }
    }
}

impl fmt::Display for SourceFormat {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{} ch {}-bit {} Hz", self.channels, self.bits, self.sample_rate)
    }
}

/// The clock sources of the device, as asked: one entry per (audio control interface, clock entity a terminal names).
#[derive(Clone, Debug, Default)]
pub struct ClockTable {
    entries: Vec<ClockEntry>,
}

#[derive(Clone, Debug)]
pub struct ClockEntry {
    pub control_interface: u8,
    /// The clock entity the terminal names (a source, or a selector or multiplier in front of one).
    pub terminal_clock: u8,
    /// The rates of the source behind it; an error text when the path to a source could not be followed.
    pub rates: std::result::Result<ClockRates, String>,
    pub through_multiplier: bool,
}

impl ClockTable {
    pub fn insert(&mut self, entry: ClockEntry) {
        self.entries
            .retain(|e| (e.control_interface, e.terminal_clock) != (entry.control_interface, entry.terminal_clock));
        self.entries.push(entry);
    }

    pub fn get(&self, control_interface: u8, terminal_clock: u8) -> Option<&ClockEntry> {
        self.entries.iter().find(|e| (e.control_interface, e.terminal_clock) == (control_interface, terminal_clock))
    }

    /// Every clock that was asked, in the order they were asked.
    pub fn entries(&self) -> &[ClockEntry] {
        &self.entries
    }
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Preferences {
    /// The (interface, alternate setting) streaming now: kept when it still fits the next song.
    pub keep: Option<(u8, u8)>,
    /// Prefer the widest resolution instead of the one closest to the song.
    pub widest: bool,
}

/// How the rate of a chosen setting is known to be available.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RateEvidence {
    /// Written in the descriptors (UAC1) or listed by the clock source (UAC2).
    Listed,
    /// The clock is fixed and already at the rate.
    FixedClock,
    /// The clock did not list its rates. The setting is a candidate, and whether it works is only known once the
    /// clock has been set and read back.
    Unlisted,
}

/// An alternate setting that carries the song unchanged.
#[derive(Clone, Debug, PartialEq)]
pub struct Candidate {
    pub control_interface: u8,
    pub interface: u8,
    pub alt_setting: u8,
    pub version: UacVersion,
    pub wire: WireLayout,
    pub channel_layout: ChannelLayout,
    /// Zero bits below each sample on the wire: the setting's resolution less the song's.
    pub padding_bits: u8,
    pub endpoint: DataEndpoint,
    /// The feedback endpoint the packets will follow (asynchronous endpoints only).
    pub feedback: Option<FeedbackEndpoint>,
    /// An asynchronous endpoint with nothing to follow: no feedback endpoint, and no capture stream that could
    /// stand in for one. The packets go at the nominal rate and the device has to cope, which is also all the
    /// Linux driver can do for such a device.
    pub open_loop: bool,
    pub interval: ServiceInterval,
    /// Frames one packet of the endpoint holds.
    pub capacity_frames: u32,
    pub terminal_link: u8,
    /// UAC2: the clock entity the stream's terminal names.
    pub terminal_clock: Option<u8>,
    pub rate_evidence: RateEvidence,
    /// UAC1: the setting lists exactly this one rate.
    pub single_rate: bool,
}

/// Why a setting does not carry the song.
#[derive(Clone, Debug, PartialEq)]
pub enum Refusal {
    /// USB Audio Class 3.0.
    Uac3,
    /// No format descriptor, or not Type I.
    NoFormat,
    NotPcm(Encoding),
    /// The descriptors contradict themselves (a resolution larger than the subslot, zero channels, ...).
    BrokenFormat(String),
    TooFewChannels { offered: u8 },
    TooFewBits { offered: u8 },
    RateNotOffered { offered: String },
    /// The stream's terminal or its clock could not be found or followed.
    Clock(String),
    /// The clock sits behind a clock multiplier.
    ClockMultiplier,
    EndpointTooSmall { holds_frames: u32, needs_frames: u32 },
    /// An asynchronous endpoint with no feedback endpoint of its own in a function that also captures: the device
    /// expects the host to take the rate from its capture stream (implicit feedback), which this driver does not do.
    ImplicitFeedback,
    /// Every packet must be of the maximum size: not PCM as this driver sends it.
    MaxPacketsOnly,
    Interval(String),
}

impl fmt::Display for Refusal {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Uac3 => f.write_str("USB Audio Class 3 is not supported"),
            Self::NoFormat => f.write_str("no Type I format"),
            Self::NotPcm(encoding) => write!(f, "not linear PCM ({encoding:?})"),
            Self::BrokenFormat(m) | Self::Clock(m) | Self::Interval(m) => f.write_str(m),
            Self::TooFewChannels { offered } => write!(f, "only {offered} ch"),
            Self::TooFewBits { offered } => write!(f, "only {offered}-bit"),
            Self::RateNotOffered { offered } => write!(f, "rate not offered (offers {offered})"),
            Self::ClockMultiplier => f.write_str("the clock runs through a clock multiplier"),
            Self::EndpointTooSmall { holds_frames, needs_frames } => {
                write!(f, "the endpoint holds {holds_frames} frames a packet and the rate needs {needs_frames}")
            }
            Self::ImplicitFeedback => {
                f.write_str("asynchronous without a feedback endpoint (implicit feedback is not supported)")
            }
            Self::MaxPacketsOnly => f.write_str("the endpoint only takes packets of the maximum size"),
        }
    }
}

/// One playback setting of the device, for a human or a settings screen.
#[derive(Clone, Debug, PartialEq)]
pub struct Offered {
    pub interface: u8,
    pub alt_setting: u8,
    pub version: UacVersion,
    pub channels: u8,
    pub bit_resolution: u8,
    pub subslot_bytes: u8,
    pub sync: SyncType,
    pub has_feedback: bool,
    /// The single rates the setting runs at, rising. Empty when it has none listed.
    pub rates: Vec<u32>,
    /// Continuous ranges (min, max), beside the single rates.
    pub rate_ranges: Vec<(u32, u32)>,
    /// The rates could not be learned (a UAC2 clock that did not answer).
    pub rates_unknown: bool,
}

impl Offered {
    fn rates_text(&self) -> String {
        let mut parts: Vec<String> = self.rates.iter().map(u32::to_string).collect();
        parts.extend(self.rate_ranges.iter().map(|(min, max)| format!("{min}-{max}")));
        if parts.is_empty() {
            return if self.rates_unknown { "unknown rates".into() } else { "no rates".into() };
        }
        format!("{} Hz", parts.join("/"))
    }
}

/// No setting of the device carries the song unchanged.
#[derive(Clone, Debug, PartialEq)]
pub struct NoFormat {
    pub source: SourceFormat,
    /// Every playback setting that was looked at, with the reason it was passed over.
    pub refused: Vec<(Offered, Refusal)>,
}

impl fmt::Display for NoFormat {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "no setting of this DAC carries {} unchanged", self.source)?;
        if self.refused.is_empty() {
            return f.write_str(": it has no USB Audio playback stream");
        }
        for (i, (offered, why)) in self.refused.iter().enumerate() {
            write!(
                f,
                "{} interface {} setting {} ({} ch {}-bit): {why}",
                if i == 0 { ":" } else { ";" },
                offered.interface,
                offered.alt_setting,
                offered.channels,
                offered.bit_resolution,
            )?;
        }
        Ok(())
    }
}

/// Lists what a setting offers. `clocks` supplies the rates of UAC2 settings.
fn offered(function: &AudioFunction, interface: u8, alt: &AltSetting, clocks: &ClockTable) -> Offered {
    let format = alt.format.as_ref();
    let mut out = Offered {
        interface,
        alt_setting: alt.number,
        version: alt.version,
        channels: format.map_or(0, |f| f.channels),
        bit_resolution: format.map_or(0, |f| f.bit_resolution),
        subslot_bytes: format.map_or(0, |f| f.subslot_bytes),
        sync: alt.data_endpoint.map_or(SyncType::None, |e| e.sync),
        has_feedback: alt.feedback_endpoint.is_some(),
        rates: Vec::new(),
        rate_ranges: Vec::new(),
        rates_unknown: false,
    };
    match format.map(|f| &f.rates) {
        Some(RateList::Discrete(rates)) => {
            out.rates = rates.clone();
            out.rates.sort_unstable();
            out.rates.dedup();
        }
        Some(RateList::Continuous { min, max }) => out.rate_ranges.push((*min, *max)),
        Some(RateList::FromClock) => match terminal_clock(function, alt).and_then(|c| clocks.get(function.control_interface, c)) {
            Some(ClockEntry { rates: Ok(rates), .. }) => {
                if !rates.frequency_access.writable() && rates.frequency_access.readable() {
                    out.rates = rates.current.into_iter().collect();
                } else {
                    out.rates = rates.discrete();
                    out.rate_ranges = rates.ranges.iter().filter(|r| r.min != r.max).map(|r| (r.min, r.max)).collect();
                }
                out.rates_unknown = out.rates.is_empty() && out.rate_ranges.is_empty();
            }
            _ => out.rates_unknown = true,
        },
        Some(RateList::Unknown) | None => out.rates_unknown = true,
    }
    out
}

/// The clock entity named by the terminal a stream is linked to.
pub fn terminal_clock(function: &AudioFunction, alt: &AltSetting) -> Option<u8> {
    use crate::descriptor::Entity;
    match function.entity(alt.terminal_link?)? {
        Entity::InputTerminal { clock, .. } | Entity::OutputTerminal { clock, .. } => *clock,
        _ => None,
    }
}

/// Every playback setting of the configuration, as offered.
pub fn playback_settings(config: &Configuration, clocks: &ClockTable) -> Vec<Offered> {
    let mut out = Vec::new();
    for function in &config.functions {
        for stream in &function.streams {
            for alt in stream.alt_settings.iter().filter(|a| a.is_playback()) {
                out.push(offered(function, stream.number, alt, clocks));
            }
        }
    }
    out
}

/// The settings that take plain PCM, from the descriptors alone: what can be known of a DAC before it is taken over.
/// The rates of a UAC2 device are its clock's to tell, so they are `rates_unknown` here.
pub fn pcm_settings(config: &Configuration) -> Vec<Offered> {
    let clocks = ClockTable::default();
    let mut out = Vec::new();
    for function in config.functions.iter().filter(|f| f.version != UacVersion::V3) {
        for stream in &function.streams {
            for alt in stream.alt_settings.iter().filter(|a| a.is_playback()) {
                let pcm = alt.format.as_ref().is_some_and(|f| {
                    f.format_type == 1
                        && f.encoding == Encoding::Pcm
                        && f.channels > 0
                        && (1..=4).contains(&f.subslot_bytes)
                        && f.bit_resolution > 0
                        && f.bit_resolution <= f.subslot_bytes * 8
                });
                if pcm {
                    out.push(offered(function, stream.number, alt, &clocks));
                }
            }
        }
    }
    out
}

fn judge(
    function: &AudioFunction,
    interface: u8,
    alt: &AltSetting,
    source: SourceFormat,
    speed: Speed,
    clocks: &ClockTable,
) -> std::result::Result<Candidate, Refusal> {
    if alt.version == UacVersion::V3 {
        return Err(Refusal::Uac3);
    }
    let format = alt.format.as_ref().ok_or(Refusal::NoFormat)?;
    if format.format_type != 1 {
        return Err(Refusal::NoFormat);
    }
    if format.encoding != Encoding::Pcm {
        return Err(Refusal::NotPcm(format.encoding));
    }
    if format.channels == 0
        || !(1..=4).contains(&format.subslot_bytes)
        || format.bit_resolution == 0
        || format.bit_resolution > format.subslot_bytes * 8
    {
        return Err(Refusal::BrokenFormat(format!(
            "impossible format: {} ch, {} bits in {} bytes",
            format.channels, format.bit_resolution, format.subslot_bytes
        )));
    }
    let Some(channel_layout) = ChannelLayout::between(source.channels, format.channels) else {
        return Err(Refusal::TooFewChannels { offered: format.channels });
    };
    if format.bit_resolution < source.bits {
        return Err(Refusal::TooFewBits { offered: format.bit_resolution });
    }
    let endpoint = alt.data_endpoint.expect("a playback setting has a data endpoint");
    let terminal_link =
        alt.terminal_link.ok_or_else(|| Refusal::Clock("the stream names no terminal".to_string()))?;

    let describe = || offered(function, interface, alt, clocks).rates_text();
    let (rate_evidence, terminal_clock, single_rate) = match &format.rates {
        RateList::Discrete(rates) => {
            if !rates.contains(&source.sample_rate) {
                return Err(Refusal::RateNotOffered { offered: describe() });
            }
            (RateEvidence::Listed, None, rates.len() == 1)
        }
        RateList::Continuous { min, max } => {
            if !(*min..=*max).contains(&source.sample_rate) {
                return Err(Refusal::RateNotOffered { offered: describe() });
            }
            (RateEvidence::Listed, None, min == max)
        }
        RateList::FromClock => {
            let clock = terminal_clock(function, alt)
                .ok_or_else(|| Refusal::Clock(format!("terminal {terminal_link} names no clock")))?;
            let entry = clocks
                .get(function.control_interface, clock)
                .ok_or_else(|| Refusal::Clock(format!("clock entity {clock} was not asked for its rates")))?;
            if entry.through_multiplier {
                return Err(Refusal::ClockMultiplier);
            }
            let rates = entry.rates.as_ref().map_err(|e| Refusal::Clock(e.clone()))?;
            let evidence = match rates.offers(source.sample_rate) {
                Offer::Listed => RateEvidence::Listed,
                Offer::FixedAtIt => RateEvidence::FixedClock,
                Offer::Unknown => RateEvidence::Unlisted,
                Offer::NotListed => return Err(Refusal::RateNotOffered { offered: describe() }),
            };
            (evidence, Some(clock), false)
        }
        RateList::Unknown => return Err(Refusal::NoFormat),
    };

    let feedback = match endpoint.sync {
        SyncType::Asynchronous => match alt.feedback_endpoint {
            Some(feedback) => Some(feedback),
            None if captures(function) => return Err(Refusal::ImplicitFeedback),
            None => None,
        },
        // Adaptive and synchronous devices follow the host; a feedback endpoint they list anyway is left alone.
        _ => None,
    };
    let interval = ServiceInterval::new(speed, endpoint.interval).map_err(|e| Refusal::Interval(e.to_string()))?;
    let wire = WireLayout {
        subslot_bytes: format.subslot_bytes,
        bit_resolution: format.bit_resolution,
        channels: format.channels,
    };
    let capacity_frames = (endpoint.max_packet_bytes() / wire.frame_bytes()) as u32;
    let needs_frames = interval.frames_ceil(source.sample_rate);
    if capacity_frames < needs_frames {
        return Err(Refusal::EndpointTooSmall { holds_frames: capacity_frames, needs_frames });
    }
    // "Only packets of the maximum size": fine when this rate fills every packet exactly and nothing will ever ask
    // for another size (48 kHz into a 192-byte endpoint, once a millisecond); otherwise it is not PCM as sent here.
    let always_full = feedback.is_none()
        && (source.sample_rate as u64 * interval.eighths_of_ms()).is_multiple_of(8000)
        && capacity_frames == needs_frames
        && endpoint.max_packet_bytes() == capacity_frames as usize * wire.frame_bytes();
    if endpoint.max_packets_only && !always_full {
        return Err(Refusal::MaxPacketsOnly);
    }
    Ok(Candidate {
        control_interface: function.control_interface,
        interface,
        alt_setting: alt.number,
        version: alt.version,
        wire,
        channel_layout,
        padding_bits: format.bit_resolution - source.bits,
        endpoint,
        feedback,
        open_loop: endpoint.sync == SyncType::Asynchronous && feedback.is_none(),
        interval,
        capacity_frames,
        terminal_link,
        terminal_clock,
        rate_evidence,
        single_rate,
    })
}

/// True when the function has a capture stream (a setting with an isochronous IN data endpoint).
fn captures(function: &AudioFunction) -> bool {
    function
        .streams
        .iter()
        .flat_map(|s| &s.alt_settings)
        .any(|a| a.data_endpoint.as_ref().is_some_and(|e| e.is_in()))
}

/// Every playback setting of `config` judged for `source`, in descriptor order and unranked: the candidate it makes,
/// or why it is passed over. For a log or a settings screen; [`choose`] is what picks, from these same verdicts.
pub fn survey(
    config: &Configuration,
    source: SourceFormat,
    speed: Speed,
    clocks: &ClockTable,
) -> Vec<(Offered, std::result::Result<Candidate, Refusal>)> {
    let mut out = Vec::new();
    for function in &config.functions {
        for stream in &function.streams {
            for alt in stream.alt_settings.iter().filter(|a| a.is_playback() || a.version == UacVersion::V3) {
                if alt.version == UacVersion::V3 && alt.number == 0 {
                    continue;
                }
                out.push((
                    offered(function, stream.number, alt, clocks),
                    judge(function, stream.number, alt, source, speed, clocks),
                ));
            }
        }
    }
    out
}

/// Every setting of `config` that carries `source` unchanged, best first; or why none does.
///
/// `clocks` must hold an entry for the clock of every UAC2 playback terminal (see [`crate::output`] for how it is
/// filled); a setting whose clock is missing from it is refused, not guessed.
pub fn choose(
    config: &Configuration,
    source: SourceFormat,
    speed: Speed,
    clocks: &ClockTable,
    preferences: Preferences,
) -> std::result::Result<Vec<Candidate>, Box<NoFormat>> {
    let mut candidates = Vec::new();
    let mut refused = Vec::new();
    if !matches!(source.bits, 16 | 24 | 32) || source.channels == 0 || source.sample_rate == 0 {
        return Err(Box::new(NoFormat { source, refused }));
    }
    for (offered, verdict) in survey(config, source, speed, clocks) {
        match verdict {
            Ok(candidate) => candidates.push(candidate),
            Err(why) => refused.push((offered, why)),
        }
    }
    if candidates.is_empty() {
        return Err(Box::new(NoFormat { source, refused }));
    }
    // A stable sort: settings that tie stay in descriptor order.
    candidates.sort_by_key(|c| {
        let layout = match c.channel_layout {
            ChannelLayout::Exact => 0,
            ChannelLayout::MonoToStereo => 1,
            ChannelLayout::Padded => 2,
        };
        let not_kept = preferences.keep != Some((c.interface, c.alt_setting));
        let width = if preferences.widest { u8::MAX - c.padding_bits } else { c.padding_bits };
        (layout, c.wire.channels, not_kept, width, c.wire.subslot_bytes)
    });
    Ok(candidates)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::clock::RateRange;
    use crate::descriptor::{ControlAccess, Entity, StreamFormat, StreamingInterface, UsageType};

    fn endpoint(sync: SyncType, max_packet: u16, interval: u8) -> DataEndpoint {
        DataEndpoint {
            address: 0x01,
            sync,
            usage: UsageType::Data,
            max_packet_raw: max_packet,
            interval,
            refresh: None,
            synch_address: None,
            sampling_frequency_control: true,
            pitch_control: false,
            max_packets_only: false,
            lock_delay_units: 0,
            lock_delay: 0,
        }
    }

    fn alt_v1(number: u8, channels: u8, subslot: u8, bits: u8, rates: &[u32], max_packet: u16) -> AltSetting {
        AltSetting {
            number,
            version: UacVersion::V1,
            num_endpoints: 1,
            terminal_link: Some(1),
            format: Some(StreamFormat {
                format_type: 1,
                encoding: Encoding::Pcm,
                raw_format: 1,
                channels,
                channel_config: 0,
                subslot_bytes: subslot,
                bit_resolution: bits,
                rates: RateList::Discrete(rates.to_vec()),
            }),
            data_endpoint: Some(endpoint(SyncType::Adaptive, max_packet, 1)),
            feedback_endpoint: None,
        }
    }

    fn alt_v2(number: u8, channels: u8, subslot: u8, bits: u8, max_packet: u16, feedback: bool) -> AltSetting {
        let mut alt = alt_v1(number, channels, subslot, bits, &[], max_packet);
        alt.version = UacVersion::V2;
        alt.format.as_mut().unwrap().rates = RateList::FromClock;
        alt.data_endpoint = Some(endpoint(SyncType::Asynchronous, max_packet, 1));
        alt.feedback_endpoint =
            feedback.then_some(FeedbackEndpoint { address: 0x81, max_packet_raw: 4, interval: 4, refresh: None });
        alt
    }

    fn config(version: UacVersion, alts: Vec<AltSetting>) -> Configuration {
        Configuration {
            value: 1,
            functions: vec![AudioFunction {
                control_interface: 0,
                version,
                adc_version_bcd: 0,
                declared_interfaces: vec![1],
                entities: vec![
                    Entity::ClockSource { id: 9, attributes: 3, controls: 0x07, assoc_terminal: 0 },
                    Entity::InputTerminal {
                        id: 1,
                        terminal_type: 0x0101,
                        assoc_terminal: 0,
                        clock: (version == UacVersion::V2).then_some(9),
                        channels: 2,
                        channel_config: 3,
                    },
                ],
                streams: vec![StreamingInterface { number: 1, alt_settings: alts }],
            }],
            ..Default::default()
        }
    }

    fn clock(rates: &[u32]) -> ClockTable {
        let mut table = ClockTable::default();
        table.insert(ClockEntry {
            control_interface: 0,
            terminal_clock: 9,
            rates: Ok(ClockRates {
                source: 9,
                ranges: rates.iter().map(|r| RateRange { min: *r, max: *r, res: 0 }).collect(),
                frequency_access: ControlAccess::ReadWrite,
                current: Some(48000),
            }),
            through_multiplier: false,
        });
        table
    }

    fn song(rate: u32, bits: u8, channels: u8) -> SourceFormat {
        SourceFormat { sample_rate: rate, bits, channels }
    }

    const ALL: [u32; 6] = [44100, 48000, 88200, 96000, 176400, 192000];

    /// A typical UAC2 DAC: 16-bit, 24-bit (3 bytes) and 32-bit settings.
    fn three_widths() -> Configuration {
        config(
            UacVersion::V2,
            vec![
                alt_v2(1, 2, 2, 16, 1024, true),
                alt_v2(2, 2, 3, 24, 1024, true),
                alt_v2(3, 2, 4, 32, 1024, true),
            ],
        )
    }

    #[test]
    fn the_closest_width_that_holds_the_song_comes_first() {
        let config = three_widths();
        let pick = |bits| {
            let all = choose(&config, song(44100, bits, 2), Speed::High, &clock(&ALL), Preferences::default()).unwrap();
            all.iter().map(|c| (c.alt_setting, c.padding_bits)).collect::<Vec<_>>()
        };
        assert_eq!(pick(16), [(1, 0), (2, 8), (3, 16)]);
        assert_eq!(pick(24), [(2, 0), (3, 8)]);
        assert_eq!(pick(32), [(3, 0)]);
    }

    #[test]
    fn widest_first_and_keeping_the_current_setting_are_preferences() {
        let config = three_widths();
        let first = |bits, preferences| {
            choose(&config, song(96000, bits, 2), Speed::High, &clock(&ALL), preferences).unwrap()[0].alt_setting
        };
        assert_eq!(first(16, Preferences { widest: true, keep: None }), 3);
        // The stream is on the 24-bit setting: a 16-bit song stays there, a 32-bit one cannot.
        let keep = Preferences { keep: Some((1, 2)), widest: false };
        assert_eq!(first(16, keep), 2);
        assert_eq!(first(24, keep), 2);
        assert_eq!(first(32, keep), 3);
    }

    #[test]
    fn a_rate_the_dac_lacks_is_never_replaced_by_a_nearby_one() {
        let config = three_widths();
        let no = choose(&config, song(88200, 16, 2), Speed::High, &clock(&[44100, 48000, 96000]), Preferences::default())
            .unwrap_err();
        assert_eq!(no.refused.len(), 3);
        assert!(no.refused.iter().all(|(_, why)| matches!(why, Refusal::RateNotOffered { .. })));
        let text = no.to_string();
        assert!(text.starts_with("no setting of this DAC carries 2 ch 16-bit 88200 Hz unchanged"), "{text}");
        assert!(text.contains("rate not offered (offers 44100/48000/96000 Hz)"), "{text}");
        // One hertz off is a different rate.
        assert!(choose(&config, song(44099, 16, 2), Speed::High, &clock(&ALL), Preferences::default()).is_err());
    }

    #[test]
    fn a_song_wider_than_every_setting_is_refused_with_the_reason() {
        let config = config(UacVersion::V1, vec![alt_v1(1, 2, 2, 16, &[44100, 48000], 200)]);
        let no = choose(&config, song(44100, 24, 2), Speed::Full, &ClockTable::default(), Preferences::default())
            .unwrap_err();
        assert_eq!(no.refused[0].1, Refusal::TooFewBits { offered: 16 });
        assert_eq!(
            no.to_string(),
            "no setting of this DAC carries 2 ch 24-bit 44100 Hz unchanged: interface 1 setting 1 (2 ch 16-bit): only 16-bit"
        );
    }

    #[test]
    fn uac1_rates_come_from_the_setting_itself() {
        let config = config(
            UacVersion::V1,
            vec![alt_v1(1, 2, 2, 16, &[44100, 48000], 200), alt_v1(2, 2, 3, 24, &[48000], 300)],
        );
        let none = ClockTable::default();
        let c = choose(&config, song(44100, 16, 2), Speed::Full, &none, Preferences::default()).unwrap();
        assert_eq!(c.len(), 1);
        assert_eq!((c[0].alt_setting, c[0].rate_evidence, c[0].single_rate), (1, RateEvidence::Listed, false));
        let c = choose(&config, song(48000, 24, 2), Speed::Full, &none, Preferences::default()).unwrap();
        assert_eq!((c[0].alt_setting, c[0].single_rate), (2, true));
        // 44.1 kHz in 24 bits: the 24-bit setting has no 44.1, the 16-bit one has no room.
        let no = choose(&config, song(44100, 24, 2), Speed::Full, &none, Preferences::default()).unwrap_err();
        assert!(matches!(no.refused[0].1, Refusal::TooFewBits { offered: 16 }));
        assert!(matches!(no.refused[1].1, Refusal::RateNotOffered { .. }));
    }

    #[test]
    fn an_endpoint_without_room_for_the_rate_is_refused() {
        // 2 ch 24-bit in 3 bytes at 96 kHz and 1 ms needs 96 frames of 6 bytes: 576 bytes.
        let config = config(UacVersion::V1, vec![alt_v1(1, 2, 3, 24, &[48000, 96000], 300)]);
        let none = ClockTable::default();
        assert!(choose(&config, song(48000, 24, 2), Speed::Full, &none, Preferences::default()).is_ok());
        let no = choose(&config, song(96000, 24, 2), Speed::Full, &none, Preferences::default()).unwrap_err();
        assert_eq!(no.refused[0].1, Refusal::EndpointTooSmall { holds_frames: 50, needs_frames: 96 });
    }

    #[test]
    fn asynchronous_without_a_feedback_endpoint_is_refused_and_adaptive_needs_none() {
        // A function that plays and captures, and whose playback endpoint has no feedback endpoint: the rate is
        // meant to be taken from the capture stream.
        let mut capture = alt_v2(1, 2, 2, 16, 1024, false);
        capture.data_endpoint.as_mut().unwrap().address = 0x82;
        let mut implicit = config(UacVersion::V2, vec![alt_v2(1, 2, 2, 16, 1024, false)]);
        implicit.functions[0].streams.push(StreamingInterface { number: 2, alt_settings: vec![capture] });
        let no =
            choose(&implicit, song(48000, 16, 2), Speed::High, &clock(&ALL), Preferences::default()).unwrap_err();
        assert_eq!(no.refused[0].1, Refusal::ImplicitFeedback);

        // With no capture stream there is nothing to follow at all: the setting is taken, open loop.
        let alone = config(UacVersion::V2, vec![alt_v2(1, 2, 2, 16, 1024, false)]);
        let c = choose(&alone, song(48000, 16, 2), Speed::High, &clock(&ALL), Preferences::default()).unwrap();
        assert!(c[0].open_loop && c[0].feedback.is_none());

        let mut adaptive = alt_v2(1, 2, 2, 16, 1024, true);
        adaptive.data_endpoint = Some(endpoint(SyncType::Adaptive, 1024, 1));
        let adaptive = config(UacVersion::V2, vec![adaptive]);
        let c = choose(&adaptive, song(48000, 16, 2), Speed::High, &clock(&ALL), Preferences::default()).unwrap();
        assert!(c[0].feedback.is_none() && !c[0].open_loop);
    }

    #[test]
    fn channel_layouts_rank_exact_first() {
        let config = config(
            UacVersion::V2,
            vec![alt_v2(1, 8, 4, 32, 1024, true), alt_v2(2, 2, 4, 32, 1024, true), alt_v2(3, 1, 2, 16, 1024, true)],
        );
        let order = |channels| {
            choose(&config, song(48000, 16, channels), Speed::High, &clock(&ALL), Preferences::default())
                .unwrap()
                .iter()
                .map(|c| (c.alt_setting, c.channel_layout))
                .collect::<Vec<_>>()
        };
        assert_eq!(order(2), [(2, ChannelLayout::Exact), (1, ChannelLayout::Padded)]);
        assert_eq!(order(1), [(3, ChannelLayout::Exact), (2, ChannelLayout::MonoToStereo), (1, ChannelLayout::MonoToStereo)]);
        let no =
            choose(&config, song(48000, 16, 10), Speed::High, &clock(&ALL), Preferences::default()).unwrap_err();
        assert_eq!(no.refused[0].1, Refusal::TooFewChannels { offered: 8 });
    }

    #[test]
    fn dsd_float_and_uac3_settings_are_never_taken_for_pcm() {
        let mut dsd = alt_v2(1, 2, 4, 32, 1024, true);
        dsd.format.as_mut().unwrap().encoding = Encoding::RawData;
        let mut float = alt_v2(2, 2, 4, 32, 1024, true);
        float.format.as_mut().unwrap().encoding = Encoding::IeeeFloat;
        let mut uac3 = alt_v2(3, 2, 4, 32, 1024, true);
        uac3.version = UacVersion::V3;
        let config = config(UacVersion::V2, vec![dsd, float, uac3]);
        let no =
            choose(&config, song(48000, 32, 2), Speed::High, &clock(&ALL), Preferences::default()).unwrap_err();
        let reasons: Vec<&Refusal> = no.refused.iter().map(|(_, why)| why).collect();
        assert_eq!(
            reasons,
            [&Refusal::NotPcm(Encoding::RawData), &Refusal::NotPcm(Encoding::IeeeFloat), &Refusal::Uac3]
        );
    }

    #[test]
    fn a_clock_that_lists_nothing_is_a_candidate_marked_unlisted() {
        let config = three_widths();
        let c = choose(&config, song(44100, 16, 2), Speed::High, &clock(&[]), Preferences::default()).unwrap();
        assert!(c.iter().all(|c| c.rate_evidence == RateEvidence::Unlisted));
        // A clock that was never asked is refused, not guessed.
        let no = choose(&config, song(44100, 16, 2), Speed::High, &ClockTable::default(), Preferences::default())
            .unwrap_err();
        assert!(matches!(no.refused[0].1, Refusal::Clock(_)));
    }

    #[test]
    fn a_device_without_playback_says_so() {
        let config = config(UacVersion::V2, vec![]);
        let no =
            choose(&config, song(44100, 16, 2), Speed::High, &clock(&ALL), Preferences::default()).unwrap_err();
        assert_eq!(
            no.to_string(),
            "no setting of this DAC carries 2 ch 16-bit 44100 Hz unchanged: it has no USB Audio playback stream"
        );
        // A song format this driver does not carry at all.
        assert!(choose(&three_widths(), song(44100, 20, 2), Speed::High, &clock(&ALL), Preferences::default()).is_err());
    }

    #[test]
    fn the_settings_of_a_device_can_be_listed() {
        let listed = playback_settings(&three_widths(), &clock(&[48000, 44100, 96000]));
        assert_eq!(listed.len(), 3);
        assert_eq!(listed[1].bit_resolution, 24);
        assert_eq!(listed[1].rates, [44100, 48000, 96000]);
        assert!(listed[1].has_feedback);
        assert_eq!(listed[1].sync, SyncType::Asynchronous);
    }
}
