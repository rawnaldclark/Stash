//! The description of a DAC as text: what its descriptors say, what it answered when asked (clock rates, volume
//! range), and which of its settings would carry which format. For a log, read by a person deciding what to do
//! about a DAC that does not behave. Every line is short enough for logcat.
//!
//! Nothing here changes the device: the requests made are GETs (clock ranges and rates, volume ranges and levels).

use stash_usbaudio::descriptor::{
    AltSetting, AudioFunction, ControlAccess, Encoding, Entity, FeatureControl, RateList, SyncType, UacVersion,
};
use stash_usbaudio::format::{self, ClockEntry, Offered, RateEvidence, SourceFormat};
use stash_usbaudio::output::{ActiveFormat, SpeedSource, UsbOutput};
use stash_usbaudio::transport::UsbTransport;
use stash_usbaudio::volume::{HardwareVolume, SafetyFacts, StartVolume, VolumeTopology};
use std::fmt::Write as _;

/// The rates a format table is printed for, when the DAC offers them.
const RATES: [u32; 10] = [44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000, 705600, 768000];
/// These two always get a line: a DAC that refuses one of them is the case this driver exists for.
const ALWAYS: [u32; 2] = [44100, 48000];

pub fn version_text(version: UacVersion) -> &'static str {
    match version {
        UacVersion::V1 => "UAC1",
        UacVersion::V2 => "UAC2",
        UacVersion::V3 => "UAC3",
    }
}

fn bcd(value: u16) -> String {
    format!("{:x}.{:02x}", value >> 8, value & 0xff)
}

fn access_text(access: ControlAccess) -> &'static str {
    match access {
        ControlAccess::Absent => "absent",
        ControlAccess::ReadOnly => "read-only",
        ControlAccess::ReadWrite => "read/write",
    }
}

fn terminal_text(terminal_type: u16) -> &'static str {
    match terminal_type {
        0x0101 => "USB streaming",
        0x0201 => "microphone",
        0x0301 => "speaker",
        0x0302 => "headphones",
        0x0303 => "head-mounted display audio",
        0x0304 => "desktop speaker",
        0x0305 => "room speaker",
        0x0306 => "communication speaker",
        0x0307 => "low frequency speaker",
        0x0402 => "headset",
        0x0601 => "analog connector",
        0x0602 => "digital audio interface",
        0x0603 => "line connector",
        0x0605 => "S/PDIF",
        _ => match terminal_type >> 8 {
            0x02 => "input",
            0x03 => "output",
            0x04 => "bidirectional",
            0x06 => "external",
            _ => "other",
        },
    }
}

fn entity_text(function: &AudioFunction, entity: &Entity) -> String {
    match entity {
        Entity::InputTerminal { id, terminal_type, clock, channels, .. } => format!(
            "{id}: input terminal, {} ({terminal_type:#06x}), {channels} ch{}",
            terminal_text(*terminal_type),
            clock.map(|c| format!(", clock {c}")).unwrap_or_default()
        ),
        Entity::OutputTerminal { id, terminal_type, source, clock, .. } => format!(
            "{id}: output terminal, {} ({terminal_type:#06x}), from {source}{}",
            terminal_text(*terminal_type),
            clock.map(|c| format!(", clock {c}")).unwrap_or_default()
        ),
        Entity::FeatureUnit { id, source, controls } => {
            let channel = |index: usize| {
                let volume = entity.feature_control(function.version, index as u8, FeatureControl::Volume);
                let mute = entity.feature_control(function.version, index as u8, FeatureControl::Mute);
                format!(
                    "{} volume {} mute {}",
                    if index == 0 { "master".to_string() } else { format!("ch{index}") },
                    access_text(volume),
                    access_text(mute)
                )
            };
            let channels: Vec<String> = (0..controls.len().min(9)).map(channel).collect();
            format!("{id}: feature unit, from {source}; {}", channels.join("; "))
        }
        Entity::MixerUnit { id, sources } => format!("{id}: mixer unit, from {sources:?}"),
        Entity::SelectorUnit { id, sources } => format!("{id}: selector unit, from {sources:?}"),
        Entity::OtherUnit { id, subtype, sources } => format!("{id}: unit of subtype {subtype:#04x}, from {sources:?}"),
        Entity::ClockSource { id, attributes, controls, .. } => {
            let kind = match attributes & 3 {
                0 => "external",
                1 => "internal fixed",
                2 => "internal variable",
                _ => "internal programmable",
            };
            format!(
                "{id}: clock source, {kind}{}, frequency {}, validity {}",
                if attributes & 4 != 0 { ", synchronised to SOF" } else { "" },
                access_text(ControlAccess::from_pair(*controls as u32)),
                access_text(ControlAccess::from_pair(*controls as u32 >> 2))
            )
        }
        Entity::ClockSelector { id, sources, .. } => format!("{id}: clock selector, inputs {sources:?}"),
        Entity::ClockMultiplier { id, source, .. } => format!("{id}: clock multiplier, from {source}"),
    }
}

fn clock_text(entry: &ClockEntry) -> String {
    let head = format!("the terminals' clock {}", entry.terminal_clock);
    let rates = match &entry.rates {
        Ok(rates) => rates,
        Err(why) => return format!("{head}: could not be followed to a source: {why}"),
    };
    let mut listed: Vec<String> = rates.discrete().iter().map(u32::to_string).collect();
    listed.extend(
        rates.ranges.iter().filter(|r| r.min != r.max).map(|r| format!("{} to {} step {}", r.min, r.max, r.res)),
    );
    format!(
        "{head} -> source {}{}: {}; now at {}; frequency control {}",
        rates.source,
        if entry.through_multiplier { " (through a multiplier)" } else { "" },
        if listed.is_empty() {
            "it did not list its rates (RANGE not answered)".to_string()
        } else {
            format!("lists {} Hz", listed.join(", "))
        },
        rates.current.map(|r| format!("{r} Hz")).unwrap_or_else(|| "a rate it does not report".into()),
        access_text(rates.frequency_access)
    )
}

fn sync_text(sync: SyncType) -> &'static str {
    match sync {
        SyncType::None => "no synchronisation",
        SyncType::Asynchronous => "asynchronous",
        SyncType::Adaptive => "adaptive",
        SyncType::Synchronous => "synchronous",
    }
}

fn alt_text(alt: &AltSetting) -> String {
    let Some(endpoint) = alt.data_endpoint else {
        return format!("alt {}: no data endpoint (the idle setting)", alt.number);
    };
    let format = match &alt.format {
        Some(f) => {
            let encoding = match f.encoding {
                Encoding::Pcm => "PCM".to_string(),
                other => format!("{other:?} (format {:#x})", f.raw_format),
            };
            let rates = match &f.rates {
                RateList::Discrete(rates) => format!(
                    ", descriptor rates {}",
                    rates.iter().map(u32::to_string).collect::<Vec<_>>().join("/")
                ),
                RateList::Continuous { min, max } => format!(", descriptor rates {min} to {max}"),
                RateList::FromClock => String::new(),
                RateList::Unknown => ", rates unknown".to_string(),
            };
            format!("{} ch {}-bit in {} bytes, {encoding}{rates}", f.channels, f.bit_resolution, f.subslot_bytes)
        }
        None => "no format descriptor".to_string(),
    };
    let feedback = match alt.feedback_endpoint {
        Some(f) => format!(
            "; feedback endpoint {:#04x}, {} bytes, bInterval {}",
            f.address,
            f.max_packet_bytes(),
            f.interval
        ),
        None => String::new(),
    };
    format!(
        "alt {}: {} to terminal {}: {format}; endpoint {:#04x} {}, {} bytes (raw {:#06x}), bInterval {}{}{}{feedback}",
        alt.number,
        if endpoint.is_in() { "capture" } else { "playback" },
        alt.terminal_link.map(|t| t.to_string()).unwrap_or_else(|| "?".into()),
        endpoint.address,
        sync_text(endpoint.sync),
        endpoint.max_packet_bytes(),
        endpoint.max_packet_raw,
        endpoint.interval,
        if endpoint.sampling_frequency_control { ", rate control" } else { "" },
        if endpoint.max_packets_only { ", full packets only" } else { "" },
    )
}

fn offered_text(o: &Offered) -> String {
    let mut rates: Vec<String> = o.rates.iter().map(u32::to_string).collect();
    rates.extend(o.rate_ranges.iter().map(|(min, max)| format!("{min}-{max}")));
    format!(
        "interface {} alt {}: {}, {} ch {}-bit in {} bytes, {}{}; rates: {}",
        o.interface,
        o.alt_setting,
        version_text(o.version),
        o.channels,
        o.bit_resolution,
        o.subslot_bytes,
        sync_text(o.sync),
        if o.has_feedback { " with feedback" } else { "" },
        if rates.is_empty() {
            if o.rates_unknown { "unknown".to_string() } else { "none".to_string() }
        } else {
            format!("{} Hz", rates.join("/"))
        }
    )
}

fn evidence_text(evidence: RateEvidence) -> &'static str {
    match evidence {
        RateEvidence::Listed => "rate listed",
        RateEvidence::FixedClock => "the clock is fixed at this rate",
        RateEvidence::Unlisted => "rate not listed: only setting the clock will tell",
    }
}

/// What a start would use, in words.
pub fn start_text(start: &StartVolume) -> String {
    match *start {
        StartVolume::Hardware { level } => format!("the DAC's own volume at {:.1} dB, samples unchanged", level as f64 / 256.0),
        StartVolume::Software { gain_db } => format!("software gain at {gain_db:.1} dB (not bit-perfect)"),
        StartVolume::FullScale { .. } => "FULL SCALE".to_string(),
    }
}

/// What is known about the volume of a stream, in lines.
pub fn volume_lines(facts: &SafetyFacts, volume: Option<&HardwareVolume>) -> Vec<String> {
    let mut lines = Vec::new();
    match (facts.hardware_volume, facts.range_db, facts.step_db, facts.level_at_open_db) {
        (true, Some((min, max)), Some(step), Some(found)) => {
            lines.push(format!(
                "hardware volume: yes, {min:.1} to {max:.1} dB in steps of {step:.2} dB, found at {found:.1} dB, mute control: {}",
                if facts.hardware_mute { "yes" } else { "no" }
            ));
            if let Some(volume) = volume {
                let targets: Vec<String> = volume
                    .targets()
                    .iter()
                    .map(|t| format!("unit {} channels {:?}", t.unit, t.volume_channels))
                    .collect();
                lines.push(format!("set on: {}; now reports {:.1} dB", targets.join(", "), volume.current() as f64 / 256.0));
            }
        }
        _ => lines.push(format!(
            "hardware volume: no ({})",
            facts.why_not.clone().unwrap_or_else(|| "no reason recorded".into())
        )),
    }
    lines.push(format!("a first start uses: {}", start_text(&StartVolume::first(facts, volume))));
    lines
}

/// The format the DAC was put in, in lines. `device_rate` is what it answered when asked for its rate afterwards.
pub fn format_lines(format: &ActiveFormat, device_rate: Result<Option<u32>, String>) -> Vec<String> {
    let s = &format.setting;
    let mut lines = vec![
        format!("configured for {}", format.source),
        format!(
            "setting: interface {} alt {}, {}, {} ch {}-bit in {} bytes ({} zero bits below each sample, channels {:?})",
            s.interface,
            s.alt_setting,
            version_text(s.version),
            s.wire.channels,
            s.wire.bit_resolution,
            s.wire.subslot_bytes,
            s.padding_bits,
            s.channel_layout
        ),
        format!(
            "endpoint {:#04x} {}, {} bytes a packet = {} frames, one packet every {} us",
            s.endpoint.address,
            sync_text(s.endpoint.sync),
            s.endpoint.max_packet_bytes(),
            s.capacity_frames,
            s.interval.micros()
        ),
        match (s.feedback, s.open_loop) {
            (Some(f), _) => format!("feedback: endpoint {:#04x}, {} bytes", f.address, f.max_packet_bytes()),
            (None, true) => "feedback: none on an asynchronous endpoint: packets go at the nominal rate".to_string(),
            (None, false) => "feedback: not needed (the DAC follows the host)".to_string(),
        },
        format!("rate: asked for {} Hz ({}); the driver's check: {:?}", format.source.sample_rate, evidence_text(s.rate_evidence), format.rate_check),
    ];
    lines.push(match device_rate {
        Ok(Some(rate)) if rate == format.source.sample_rate => format!("rate read back from the DAC: {rate} Hz (as asked)"),
        Ok(Some(rate)) => format!("rate read back from the DAC: {rate} Hz, NOT the {} Hz asked for", format.source.sample_rate),
        Ok(None) => "rate read back from the DAC: it has nothing to ask or does not answer".to_string(),
        Err(why) => format!("rate read back from the DAC: failed: {why}"),
    });
    lines
}

/// The whole description. Asks the clocks and the volume controls; changes nothing.
pub fn describe<T: UsbTransport>(output: &mut UsbOutput<T>) -> String {
    let mut out = String::new();
    let device = output.device().clone();
    let config = output.configuration().clone();
    let (speed, speed_source) = output.speed();
    let _ = writeln!(
        out,
        "device {:04x}:{:04x}, USB {}, class {:02x}/{:02x}/{:02x}, device version {}, {} configuration(s)",
        device.vendor_id,
        device.product_id,
        bcd(device.usb_version_bcd),
        device.device_class,
        device.device_subclass,
        device.device_protocol,
        bcd(device.device_version_bcd),
        device.num_configurations
    );
    let _ = writeln!(
        out,
        "speed: {speed:?} ({})",
        match speed_source {
            SpeedSource::Reported => "the host reported it",
            SpeedSource::Inferred => "the host did not say; worked out from the device",
        }
    );
    let others: Vec<String> = config
        .other_interfaces
        .iter()
        .map(|i| format!("{} (class {:02x}/{:02x})", i.number, i.class, i.subclass))
        .collect();
    let _ = writeln!(
        out,
        "in configuration {}: {} interfaces, {} mA, other interfaces: {}",
        config.value,
        config.num_interfaces,
        config.max_power as u32 * 2,
        if others.is_empty() { "none".to_string() } else { others.join(", ") }
    );
    for note in &device.notes {
        let _ = writeln!(out, "parser note: {note}");
    }

    let clocks = output.clocks().clone();
    for function in &config.functions {
        let _ = writeln!(
            out,
            "== audio function on control interface {}: {} (bcdADC {}), interfaces {:?} ==",
            function.control_interface,
            version_text(function.version),
            bcd(function.adc_version_bcd),
            function.declared_interfaces
        );
        for entity in &function.entities {
            let _ = writeln!(out, "  entity {}", entity_text(function, entity));
        }
        for entry in clocks.entries().iter().filter(|e| e.control_interface == function.control_interface) {
            let _ = writeln!(out, "  clock, as the device answered: {}", clock_text(entry));
        }
        for stream in &function.streams {
            let _ = writeln!(out, "  streaming interface {}:", stream.number);
            for alt in stream.alt_settings.iter().filter(|a| a.number != 0 || a.data_endpoint.is_some()) {
                let _ = writeln!(out, "    {}", alt_text(alt));
            }
        }
        if function.version == UacVersion::V3 {
            continue;
        }
        // The volume on the way from each terminal a playback stream feeds.
        let mut links: Vec<u8> = function
            .streams
            .iter()
            .flat_map(|s| &s.alt_settings)
            .filter(|a| a.is_playback())
            .filter_map(|a| a.terminal_link)
            .collect();
        links.sort_unstable();
        links.dedup();
        for link in links {
            let _ = writeln!(out, "  volume of what plays into terminal {link}:");
            let topology = VolumeTopology::of(function, link);
            if topology.paths.is_empty() {
                let _ = writeln!(out, "    the terminal reaches no output terminal");
            }
            for path in &topology.paths {
                let _ = writeln!(
                    out,
                    "    reaches output terminal {} ({}, {:#06x}): {}",
                    path.output_terminal,
                    terminal_text(path.terminal_type),
                    path.terminal_type,
                    match &path.target {
                        Some(t) => format!(
                            "volume in unit {} channels {:?}, mute channels {:?}",
                            t.unit, t.volume_channels, t.mute_channels
                        ),
                        None => "no volume control on the way".to_string(),
                    }
                );
            }
            let volume = match topology.targets() {
                Some(targets) => HardwareVolume::open(output.transport_mut(), function, targets),
                None => Err(stash_usbaudio::Error::Volume("no volume control on the way to the DAC's output".into())),
            };
            let facts = SafetyFacts::of(volume.as_ref());
            for line in volume_lines(&facts, volume.as_ref().ok()) {
                let _ = writeln!(out, "    {line}");
            }
        }
    }

    let _ = writeln!(out, "== playback settings ==");
    let settings = output.settings();
    if settings.is_empty() {
        let _ = writeln!(out, "  none");
    }
    for offered in &settings {
        let _ = writeln!(out, "  {}", offered_text(offered));
    }

    let _ = writeln!(out, "== which setting carries which stereo format (first is the one used) ==");
    let offers = |rate: u32| {
        settings.iter().any(|o| o.rates.contains(&rate) || o.rate_ranges.iter().any(|(min, max)| (*min..=*max).contains(&rate)))
    };
    for rate in RATES.into_iter().filter(|r| ALWAYS.contains(r) || offers(*r)) {
        for bits in [16u8, 24, 32] {
            let source = SourceFormat { sample_rate: rate, bits, channels: 2 };
            let verdicts = format::survey(&config, source, speed, &clocks);
            let chosen = format::choose(&config, source, speed, &clocks, Default::default()).ok();
            match chosen.as_ref().and_then(|c| c.first()) {
                Some(c) => {
                    let _ = writeln!(
                        out,
                        "  {rate} Hz {bits}-bit: interface {} alt {} ({}-bit in {} bytes, {}{}, {})",
                        c.interface,
                        c.alt_setting,
                        c.wire.bit_resolution,
                        c.wire.subslot_bytes,
                        sync_text(c.endpoint.sync),
                        match (c.feedback, c.open_loop) {
                            (Some(_), _) => " following feedback",
                            (None, true) => " with nothing to follow",
                            (None, false) => "",
                        },
                        evidence_text(c.rate_evidence)
                    );
                }
                None => {
                    let _ = writeln!(out, "  {rate} Hz {bits}-bit: NO SETTING carries it");
                }
            }
            for (offered, verdict) in &verdicts {
                if let Err(why) = verdict {
                    let _ = writeln!(out, "      not interface {} alt {}: {why}", offered.interface, offered.alt_setting);
                }
            }
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::support::{lsusb_to_raw, uac1_dongle, uac2_dac};
    use stash_usbaudio::fake::FakeDevice;
    use stash_usbaudio::output::OutputOptions;
    use std::path::PathBuf;

    fn described(raw: &[u8], device: FakeDevice) -> String {
        let mut output = UsbOutput::open(device, raw, OutputOptions::default()).unwrap();
        describe(&mut output)
    }

    #[test]
    fn a_uac2_dac_is_described_with_what_it_answered() {
        let raw = uac2_dac(true);
        let text = described(&raw, FakeDevice::new(&raw).with_clock(41, &[44100, 48000, 96000], 48000));
        let has = |needle: &str| assert!(text.contains(needle), "missing {needle:?} in:\n{text}");
        has("device 20b1:3008, USB 2.00, class ef/02/01");
        has("speed: High (the host reported it)");
        has("== audio function on control interface 0: UAC2 (bcdADC 2.00)");
        has("entity 41: clock source, internal programmable, frequency read/write, validity read-only");
        // The rates are the ones the fake clock answered with, not anything from the descriptors.
        has("the terminals' clock 40 -> source 41: lists 44100, 48000, 96000 Hz; now at 48000 Hz; frequency control read/write");
        has("alt 2: playback to terminal 2: 2 ch 24-bit in 3 bytes, PCM; endpoint 0x01 asynchronous, 1024 bytes");
        has("feedback endpoint 0x81, 4 bytes, bInterval 4");
        has("reaches output terminal 20 (headphones, 0x0302): volume in unit 10 channels [0], mute channels [0]");
        has("hardware volume: yes, -127.0 to 0.0 dB in steps of 1.00 dB, found at 0.0 dB, mute control: yes");
        has("a first start uses: the DAC's own volume at -40.0 dB, samples unchanged");
        has("interface 1 alt 1: UAC2, 2 ch 16-bit in 2 bytes, asynchronous with feedback; rates: 44100/48000/96000 Hz");
        has("  44100 Hz 16-bit: interface 1 alt 1 (16-bit in 2 bytes, asynchronous following feedback, rate listed)");
        has("  96000 Hz 24-bit: interface 1 alt 2 (24-bit in 3 bytes");
        has("      not interface 1 alt 1: only 16-bit");
        // A rate the clock did not list gets no line; 88.2 kHz is not offered here.
        assert!(!text.contains("88200 Hz 16-bit"), "{text}");
    }

    #[test]
    fn a_dac_that_refuses_44100_says_so_setting_by_setting() {
        // The case the driver exists for, from the DAC's side: a clock that only lists 48 kHz.
        let raw = uac2_dac(false);
        let text = described(&raw, FakeDevice::new(&raw).with_clock(41, &[48000], 48000));
        assert!(text.contains("  44100 Hz 16-bit: NO SETTING carries it"), "{text}");
        assert!(text.contains("      not interface 1 alt 1: rate not offered (offers 48000 Hz)"), "{text}");
        assert!(text.contains("hardware volume: no (no volume control on the way to the DAC's output)"), "{text}");
        assert!(text.contains("a first start uses: software gain at -30.0 dB (not bit-perfect)"), "{text}");
    }

    #[test]
    fn a_uac1_dongle_is_described_from_its_descriptors() {
        let raw = uac1_dongle();
        let text = described(&raw, FakeDevice::new(&raw).full_speed());
        assert!(text.contains("UAC1 (bcdADC 1.00)"), "{text}");
        assert!(text.contains("descriptor rates 44100/48000; endpoint 0x01 adaptive, 196 bytes"), "{text}");
        assert!(text.contains(", rate control"), "{text}");
        assert!(text.contains("  44100 Hz 24-bit: NO SETTING carries it"), "{text}");
        assert!(text.contains("  96000 Hz 24-bit: interface 1 alt 2 (24-bit in 3 bytes, adaptive, rate listed)"), "{text}");
        assert!(text.contains("volume in unit 2 channels [1, 2], mute channels [0]"), "{text}");
    }

    /// The debug app's hardware probe reads the format table at the end of this text to choose the tones of its
    /// unattended run (app/src/debug, `ProbePlan.carried`). The descriptions of two in-memory DACs are kept in
    /// `tests/fixtures/`, and the probe's own test (app/src/testDebug, `ProbePlanTest`) reads the same files. When
    /// this test fails because the description changed on purpose, write the files again with
    /// `UPDATE_DESCRIBE_FIXTURES=1 cargo test the_descriptions_the_probe` and run `ProbePlanTest`: it says whether
    /// the probe still reads the table.
    #[test]
    fn the_descriptions_the_probe_is_tested_with_are_these() {
        let with_volume = uac2_dac(true);
        let without = uac2_dac(false);
        let cases = [
            ("describe-uac2-fake.txt", described(&with_volume, FakeDevice::new(&with_volume).with_clock(41, &[44100, 48000, 96000], 48000))),
            ("describe-uac2-fake-48k-only.txt", described(&without, FakeDevice::new(&without).with_clock(41, &[48000], 48000))),
        ];
        let dir = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures");
        for (name, text) in cases {
            let path = dir.join(name);
            if std::env::var_os("UPDATE_DESCRIBE_FIXTURES").is_some() {
                std::fs::create_dir_all(&dir).unwrap();
                std::fs::write(&path, &text).unwrap();
            }
            let on_file = std::fs::read_to_string(&path).unwrap_or_else(|e| panic!("{}: {e}", path.display()));
            assert_eq!(text, on_file.replace("\r\n", "\n"), "{name}: the description changed (see this test's note)");
        }
    }

    /// Every published descriptor dump the core is tested with: described without a panic, in lines a log takes.
    #[test]
    fn every_real_dac_on_file_is_described_in_short_lines() {
        let dir = PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../rust/tests/fixtures");
        let mut seen = 0;
        for entry in std::fs::read_dir(&dir).expect("the core's fixtures") {
            let path = entry.unwrap().path();
            let name = path.file_name().unwrap().to_string_lossy().into_owned();
            if !name.ends_with(".lsusb.txt") {
                continue;
            }
            let raw = lsusb_to_raw(&std::fs::read_to_string(&path).unwrap());
            let Ok(mut output) = UsbOutput::open(FakeDevice::new(&raw), &raw, OutputOptions::default()) else {
                // A dump with no playback stream this driver can open has nothing to describe.
                continue;
            };
            let text = describe(&mut output);
            seen += 1;
            assert!(text.contains("== playback settings =="), "{name}");
            assert!(text.contains("a first start uses: "), "{name}:\n{text}");
            assert!(!text.contains("FULL SCALE"), "{name}: a first start is never full scale");
            for line in text.lines() {
                assert!(line.len() <= 400, "{name}: a line of {} characters: {line}", line.len());
            }
        }
        assert!(seen >= 10, "only {seen} fixtures were described");
    }
}
