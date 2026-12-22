//! The parser, the format choice and the whole output against descriptors of real DACs.
//!
//! Each `tests/fixtures/*.lsusb.txt` is the `lsusb -v` output somebody published for a device, byte for byte as
//! published; the file beside it (`*.source.txt`) says where it came from. `support::lsusb_to_raw` rebuilds the raw
//! descriptors from the text and checks them against every `bLength` and `wTotalLength` on the way.
//!
//! What these tests cannot know is how the real devices answer control requests. Where a test plays into a fake DAC
//! built from real descriptors, the rates its clock lists are an assumption written next to it.

mod support;

use stash_usbaudio::descriptor::{self, Encoding, RateList, SyncType, UacVersion, UsbDevice};
use std::path::PathBuf;
use support::lsusb_to_raw;

fn fixtures_dir() -> PathBuf {
    // USB_FIXTURES_DIR points the generic tests at another folder of dumps (for trying new ones out).
    std::env::var_os("USB_FIXTURES_DIR")
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("tests/fixtures"))
}

fn all_fixtures() -> Vec<(String, Vec<u8>)> {
    let mut out = Vec::new();
    for entry in std::fs::read_dir(fixtures_dir()).expect("fixtures folder") {
        let path = entry.unwrap().path();
        let name = path.file_name().unwrap().to_string_lossy().into_owned();
        if let Some(stem) = name.strip_suffix(".lsusb.txt") {
            let text = std::fs::read_to_string(&path).unwrap();
            out.push((stem.to_string(), lsusb_to_raw(&text)));
        }
    }
    out.sort();
    assert!(!out.is_empty(), "no fixtures in {}", fixtures_dir().display());
    out
}

fn fixture(stem: &str) -> (Vec<u8>, UsbDevice) {
    let path = fixtures_dir().join(format!("{stem}.lsusb.txt"));
    let text = std::fs::read_to_string(&path).unwrap_or_else(|e| panic!("{}: {e}", path.display()));
    let raw = lsusb_to_raw(&text);
    let device = descriptor::parse(&raw).unwrap();
    (raw, device)
}

/// One line per playback setting, for reading a fixture at a glance (`cargo test -- --nocapture summary`).
fn summarise(device: &UsbDevice) -> Vec<String> {
    let mut lines = Vec::new();
    for config in &device.configurations {
        for function in &config.functions {
            for stream in &function.streams {
                for alt in stream.alt_settings.iter().filter(|a| a.is_playback()) {
                    let format = alt.format.as_ref();
                    let endpoint = alt.data_endpoint.unwrap();
                    lines.push(format!(
                        "config {} control {} {:?} interface {} alt {}: {:?} {} ch {} bits in {} bytes, {:?}, ep {:#04x} {:?} max {} interval {}, feedback {:?}",
                        config.value,
                        function.control_interface,
                        alt.version,
                        stream.number,
                        alt.number,
                        format.map(|f| f.encoding),
                        format.map_or(0, |f| f.channels),
                        format.map_or(0, |f| f.bit_resolution),
                        format.map_or(0, |f| f.subslot_bytes),
                        format.map(|f| &f.rates),
                        endpoint.address,
                        endpoint.sync,
                        endpoint.max_packet_bytes(),
                        endpoint.interval,
                        alt.feedback_endpoint.map(|f| (f.address, f.max_packet_bytes(), f.interval)),
                    ));
                }
            }
        }
    }
    lines
}

#[test]
fn every_fixture_is_rebuilt_and_parsed_and_has_a_source() {
    for (name, raw) in all_fixtures() {
        let device = descriptor::parse(&raw).unwrap_or_else(|e| panic!("{name}: {e}"));
        assert_eq!(raw[0], 18, "{name}: starts with the device descriptor");
        assert!(device.vendor_id != 0, "{name}");
        assert_eq!(device.configurations.len(), device.num_configurations as usize, "{name}");
        // The file name starts with the IDs the dump itself holds.
        let ids = format!("{:04x}_{:04x}_", device.vendor_id, device.product_id);
        assert!(name.starts_with(&ids), "{name} holds device {ids}");
        let source = fixtures_dir().join(format!("{name}.source.txt"));
        if std::env::var_os("USB_FIXTURES_DIR").is_none() {
            let text = std::fs::read_to_string(&source).unwrap_or_else(|e| panic!("{}: {e}", source.display()));
            assert!(text.contains("http"), "{name}: the source file names no URL");
        }
        println!("{name}: {:04x}:{:04x}, {} bytes, notes {:?}", device.vendor_id, device.product_id, raw.len(), device.notes);
        for line in summarise(&device) {
            println!("    {line}");
        }
    }
}

#[test]
fn every_fixture_survives_truncation_and_corruption() {
    for (name, raw) in all_fixtures() {
        for end in 0..raw.len() {
            let _ = descriptor::parse(&raw[..end]);
        }
        for at in 0..raw.len() {
            for value in [0u8, 1, 2, 9, 0x24, 0xff] {
                let mut changed = raw.clone();
                changed[at] = value;
                let _ = descriptor::parse(&changed);
            }
        }
        // And the model of a real device never claims the impossible.
        let device = descriptor::parse(&raw).unwrap();
        for function in device.configurations.iter().flat_map(|c| &c.functions) {
            for alt in function.streams.iter().flat_map(|s| &s.alt_settings) {
                if let (Some(format), true) = (&alt.format, alt.is_playback()) {
                    if format.encoding == Encoding::Pcm && format.format_type == 1 {
                        assert!(format.bit_resolution <= format.subslot_bytes * 8, "{name}");
                        assert!(format.channels > 0, "{name}");
                        assert!(alt.version != UacVersion::V1 || format.rates != RateList::FromClock, "{name}");
                    }
                }
                if let Some(endpoint) = alt.data_endpoint {
                    assert!(endpoint.sync != SyncType::None || alt.version == UacVersion::V1, "{name}");
                }
            }
        }
    }
}

// ---- each device against what its dump says ----
//
// The numbers asserted below were read from the published text, not from the parser's output.

use stash_usbaudio::clock::RateCheck;
use stash_usbaudio::descriptor::{AltSetting, AudioFunction, ControlAccess, Entity, FeatureControl};
use stash_usbaudio::error::Error;
use stash_usbaudio::fake::{Event, FakeDevice};
use stash_usbaudio::format::{Refusal, SourceFormat};
use stash_usbaudio::output::{OutputOptions, SpeedSource, UsbOutput};
use stash_usbaudio::transport::Speed;
use stash_usbaudio::volume::{self, StartVolume, VolumeTarget, VolumeTopology};
use std::time::Duration;
use support::{MemorySource, song_bytes};

const HI_RES: [u32; 8] = [44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000];

/// The dumps of devices that run at full speed. For the three with `bcdUSB` 1.10 that is certain. The other three
/// claim USB 2.0 and are full-speed by their endpoints: each holds exactly one millisecond of its top rate (Audinst
/// 576 bytes = 96 frames of 24-bit stereo, Apple 288 = 48 frames, CSR 192 = 48 frames of 16-bit), which at high
/// speed's 125 µs would be eight times any rate they list.
const FULL_SPEED: [&str; 7] = [
    // Its dump says so: "Negotiated speed: Full Speed (12Mbps)".
    "2972_0101_jadeaudio-ja11",
    "0b05_17a0_asus-xonar-u3",
    "0d8c_0014_cmedia-unitek-y247a",
    "262a_9023_savitech-eplus-dac-audio",
    "040d_340f_audinst-hud-mx2",
    "05ac_110a_apple-usbc-35mm-a",
    "0a12_1004_csr-reiyin-wt04-bt-audio",
];

fn song(rate: u32, bits: u8) -> SourceFormat {
    SourceFormat { sample_rate: rate, bits, channels: 2 }
}

fn function(device: &UsbDevice) -> &AudioFunction {
    &device.configurations[0].functions[0]
}

fn alt(device: &UsbDevice, interface: u8, number: u8) -> &AltSetting {
    let stream = function(device).streams.iter().find(|s| s.number == interface).expect("streaming interface");
    stream.alt(number).expect("alternate setting")
}

/// (bits, subslot bytes, max packet bytes) of a playback setting.
fn shape(alt: &AltSetting) -> (u8, u8, usize) {
    let format = alt.format.as_ref().unwrap();
    (format.bit_resolution, format.subslot_bytes, alt.data_endpoint.unwrap().max_packet_bytes())
}

fn other_interfaces(device: &UsbDevice) -> Vec<(u8, u8)> {
    device.configurations[0].other_interfaces.iter().map(|i| (i.number, i.class)).collect()
}

/// A fake DAC with the fixture's descriptors. Its clock sources list `rates`, which no dump can tell: lsusb does
/// not ask a UAC2 clock for its rates.
fn fake(stem: &str, rates: &[u32]) -> (Vec<u8>, FakeDevice) {
    let (raw, model) = fixture(stem);
    let mut device = FakeDevice::new(&raw);
    if FULL_SPEED.contains(&stem) {
        device = device.full_speed();
    }
    for entity in model.configurations.iter().flat_map(|c| &c.functions).flat_map(|f| &f.entities) {
        if let Entity::ClockSource { id, .. } = entity {
            device = device.with_clock(*id, rates, rates[0]);
        }
    }
    (raw, device)
}

fn exact() -> OutputOptions {
    OutputOptions { ramp_ms: 0, ..OutputOptions::default() }
}

fn open(stem: &str, rates: &[u32]) -> UsbOutput<FakeDevice> {
    let (raw, device) = fake(stem, rates);
    UsbOutput::open(device, &raw, exact()).unwrap()
}

/// What `data` must look like on the wire: each sample at the top of its subslot, zero bytes below it.
fn on_the_wire(data: &[u8], source_bytes: usize, subslot_bytes: usize) -> Vec<u8> {
    let mut wire = Vec::with_capacity(data.len() / source_bytes * subslot_bytes);
    for sample in data.chunks_exact(source_bytes) {
        wire.extend(std::iter::repeat_n(0, subslot_bytes - source_bytes));
        wire.extend(sample);
    }
    wire
}

/// Configures, starts the way the safety rule allows, plays `millis` of a song and checks every byte that arrived.
/// Returns the packet sizes in bytes.
fn play(output: &mut UsbOutput<FakeDevice>, format: SourceFormat, millis: usize) -> Vec<usize> {
    let active = output.configure(format).unwrap_or_else(|e| panic!("{format:?}: {e}")).clone();
    let endpoint = active.setting.endpoint.address;
    // What an earlier song left queued is dropped, so that this one starts on a known byte.
    output.flush().unwrap();
    let before = output.transport().received(endpoint).len();
    let packets_before = output.transport().packet_sizes(endpoint).len();
    let played_before = output.stats().frames_played;
    // The hardware volume when there is one; otherwise this test stands in for a user who accepted full scale,
    // because only an unchanged stream can be compared byte for byte.
    let start = match output.first_start().unwrap() {
        StartVolume::Software { .. } => StartVolume::FullScale { user_accepted: true },
        hardware => hardware,
    };
    output.start(start).unwrap();
    let source_bytes = format.bits as usize / 8;
    let frames = format.sample_rate as usize * millis / 1000 + 7;
    let data = song_bytes(frames * source_bytes * 2);
    let mut source = MemorySource::new(data.clone());
    let mut drained = false;
    for _ in 0..1_000_000 {
        if output.pump(&mut source, Duration::ZERO).unwrap().drained {
            drained = true;
            break;
        }
    }
    assert!(drained, "{format:?} never drained");
    let expected = on_the_wire(&data, source_bytes, active.setting.wire.subslot_bytes as usize);
    let received = &output.transport().received(endpoint)[before..];
    assert_eq!(&received[..expected.len()], &expected[..], "{format:?} on setting {}", active.setting.alt_setting);
    assert!(received[expected.len()..].iter().all(|b| *b == 0));
    assert!(output.is_bit_perfect());
    assert!(output.transport().violations.is_empty(), "{:?}", output.transport().violations);
    assert_eq!(output.stats().frames_played - played_before, frames as u64);
    output.transport().packet_sizes(endpoint)[packets_before..].to_vec()
}

fn targets(device: &UsbDevice, terminal_link: u8) -> Option<Vec<VolumeTarget>> {
    VolumeTopology::of(function(device), terminal_link).targets()
}

fn setting_of(output: &UsbOutput<FakeDevice>) -> (u8, u8) {
    let active = output.format().unwrap();
    (active.setting.alt_setting, active.setting.padding_bits)
}

#[test]
fn fiio_ka11() {
    let (_, device) = fixture("2972_0081_fiio-ka11-a");
    assert_eq!((device.vendor_id, device.product_id, device.usb_version_bcd), (0x2972, 0x0081, 0x0200));
    assert_eq!(device.configurations.len(), 1);
    // Interface 0 is the dongle's HID interface: listed, and not part of the audio function (interfaces 1 and 2).
    assert_eq!(other_interfaces(&device), [(0, 3)]);
    let f = function(&device);
    assert_eq!((f.control_interface, f.version, f.adc_version_bcd), (1, UacVersion::V2, 0x0200));
    assert_eq!(
        f.entities,
        [
            Entity::ClockSource { id: 1, attributes: 7, controls: 7, assoc_terminal: 0 },
            Entity::InputTerminal {
                id: 3,
                terminal_type: 0x0101,
                assoc_terminal: 0,
                clock: Some(1),
                channels: 2,
                channel_config: 3
            },
            Entity::OutputTerminal { id: 4, terminal_type: 0x0302, assoc_terminal: 0, source: 10, clock: Some(1) },
            Entity::FeatureUnit { id: 10, source: 3, controls: vec![0x3, 0xc, 0xc] },
        ]
    );
    // "Mute Control (read/write)" on the master channel, "Volume Control (read/write)" on channels 1 and 2.
    let unit = f.entity(10).unwrap();
    assert_eq!(unit.feature_control(f.version, 0, FeatureControl::Mute), ControlAccess::ReadWrite);
    assert_eq!(unit.feature_control(f.version, 0, FeatureControl::Volume), ControlAccess::Absent);
    assert_eq!(unit.feature_control(f.version, 2, FeatureControl::Volume), ControlAccess::ReadWrite);
    assert_eq!(
        targets(&device, 3),
        Some(vec![VolumeTarget { unit: 10, volume_channels: vec![1, 2], mute_channels: vec![0] }])
    );

    assert_eq!(f.streams.len(), 1);
    assert_eq!(f.streams[0].alt_settings.iter().map(|a| a.number).collect::<Vec<_>>(), [0, 1, 2, 3, 4]);
    assert_eq!(shape(alt(&device, 2, 1)), (16, 2, 200));
    assert_eq!(shape(alt(&device, 2, 2)), (24, 3, 300));
    assert_eq!(shape(alt(&device, 2, 3)), (32, 4, 400));
    for number in 1..=4 {
        let setting = alt(&device, 2, number);
        assert_eq!(setting.terminal_link, Some(3));
        let endpoint = setting.data_endpoint.unwrap();
        assert_eq!((endpoint.address, endpoint.sync, endpoint.interval), (0x03, SyncType::Asynchronous, 1));
        let feedback = setting.feedback_endpoint.unwrap();
        assert_eq!((feedback.address, feedback.max_packet_bytes(), feedback.interval), (0x84, 4, 4));
        let format = setting.format.as_ref().unwrap();
        // Setting 4 is bmFormats 0x80000000, raw data: the DSD setting, never PCM.
        assert_eq!(format.encoding, if number == 4 { Encoding::RawData } else { Encoding::Pcm });
        assert_eq!((format.channels, &format.rates), (2, &RateList::FromClock));
    }
}

#[test]
fn fiio_ka11_plays_every_rate_its_endpoints_hold() {
    // Assumed: the clock lists the usual eight rates and 705.6 kHz. The descriptors say what fits: 50 frames a
    // microframe on every setting, which is 384 kHz and no more.
    let mut rates = HI_RES.to_vec();
    rates.push(705_600);
    let mut output = open("2972_0081_fiio-ka11-a", &rates);
    assert_eq!(output.speed(), (Speed::High, SpeedSource::Reported));
    for (bits, setting, frame) in [(16u8, 1u8, 4usize), (24, 2, 6), (32, 3, 8)] {
        for rate in HI_RES {
            // Long enough for more than the first batch of transfers: the feedback endpoint is read from then on.
            let sizes = play(&mut output, song(rate, bits), 100);
            let active = output.format().unwrap();
            assert_eq!((active.setting.interface, active.setting.alt_setting), (2, setting));
            assert_eq!(active.rate_check, RateCheck::Confirmed);
            assert_eq!(output.transport().clock_rate(1), rate);
            assert!(sizes.iter().all(|s| *s <= 50 * frame && s % frame == 0));
            assert!(output.stats().feedback_reports > 0);
        }
    }
    let error = output.configure(song(705_600, 16)).unwrap_err();
    let Error::NoFormat(no) = &error else { panic!("{error:?}") };
    assert_eq!(no.refused[0].1, Refusal::EndpointTooSmall { holds_frames: 50, needs_frames: 89 });
    assert_eq!(no.refused[3].1, Refusal::NotPcm(Encoding::RawData));

    // The safety rule on this dongle: mute is the master's, volume is per channel, so both channels go to the
    // first-start ceiling. And the HID interface (the buttons) was never touched.
    output.configure(song(44100, 16)).unwrap();
    let facts = output.safety().unwrap();
    assert!(facts.hardware_volume && facts.hardware_mute);
    output.start(StartVolume::Hardware { level: volume::FIRST_START_CEILING }).unwrap();
    assert_eq!(output.transport().volume(10, 1).current, volume::FIRST_START_CEILING);
    assert_eq!(output.transport().volume(10, 2).current, volume::FIRST_START_CEILING);
    let claimed: Vec<u8> = output
        .transport()
        .events
        .iter()
        .filter_map(|e| if let Event::Claim { interface, .. } = e { Some(*interface) } else { None })
        .collect();
    assert_eq!(claimed, [1, 2]);
}

#[test]
fn parasound_halo_via_with_its_published_rates() {
    let stem = "040d_3410_parasound-halo-hint-via";
    let (_, device) = fixture(stem);
    assert_eq!((device.vendor_id, device.product_id), (0x040d, 0x3410));
    let f = function(&device);
    assert_eq!((f.control_interface, f.version), (0, UacVersion::V2));
    assert!(f.entities.contains(&Entity::ClockSource { id: 128, attributes: 6, controls: 3, assoc_terminal: 0 }));
    assert!(f.entities.contains(&Entity::OutputTerminal {
        id: 23,
        terminal_type: 0x0605,
        assoc_terminal: 0,
        source: 12,
        clock: Some(128)
    }));
    assert!(f.entities.contains(&Entity::FeatureUnit { id: 12, source: 1, controls: vec![0x3, 0xc, 0xc] }));
    assert_eq!(shape(alt(&device, 1, 1)), (16, 2, 356));
    assert_eq!(shape(alt(&device, 1, 2)), (24, 3, 535));
    assert_eq!(shape(alt(&device, 1, 3)), (32, 4, 713));
    let endpoint = alt(&device, 1, 1).data_endpoint.unwrap();
    assert_eq!((endpoint.address, endpoint.sync), (0x04, SyncType::Asynchronous));
    assert_eq!((endpoint.lock_delay_units, endpoint.lock_delay), (1, 1));
    let feedback = alt(&device, 1, 1).feedback_endpoint.unwrap();
    assert_eq!((feedback.address, feedback.max_packet_bytes(), feedback.interval), (0x84, 4, 4));

    // The same poster published what Linux read from this DAC's clock (/proc/asound/cardN/stream0): real rates.
    let stream0 = std::fs::read_to_string(fixtures_dir().join(format!("{stem}.stream0.txt"))).unwrap();
    let line = stream0.lines().find_map(|l| l.trim().strip_prefix("Rates: ")).expect("a Rates line");
    let rates: Vec<u32> = line.split(", ").map(|r| r.trim().parse().unwrap()).collect();
    assert_eq!(rates, [44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000, 705600]);
    assert!(stream0.contains("Data packet interval: 125 us"));

    let mut output = open(stem, &rates);
    assert_eq!(
        output.settings().iter().map(|s| (s.bit_resolution, s.rates.clone())).collect::<Vec<_>>(),
        [(16, rates.clone()), (24, rates.clone()), (32, rates.clone())]
    );
    // 705.6 kHz is 88.2 frames a microframe, and the endpoints hold exactly 89: nothing to spare, and it fits.
    for (bits, frame) in [(16u8, 4usize), (24, 6), (32, 8)] {
        let sizes = play(&mut output, song(705_600, bits), 30);
        assert_eq!(output.format().unwrap().setting.capacity_frames, 89);
        assert_eq!(output.format().unwrap().setting.interval.micros(), 125);
        assert!(sizes.iter().all(|s| *s == 88 * frame || *s == 89 * frame));
    }
    for rate in rates {
        play(&mut output, song(rate, 24), 20);
        assert_eq!(output.transport().clock_rate(128), rate);
    }
}

#[test]
fn savitech_uac1_asynchronous_at_full_speed() {
    let stem = "262a_9023_savitech-eplus-dac-audio";
    let (_, device) = fixture(stem);
    assert_eq!((device.vendor_id, device.product_id, device.usb_version_bcd), (0x262a, 0x9023, 0x0110));
    let f = function(&device);
    assert_eq!((f.control_interface, f.version, f.adc_version_bcd), (1, UacVersion::V1, 0x0100));
    assert_eq!(
        f.entities,
        [
            Entity::InputTerminal {
                id: 6,
                terminal_type: 0x0101,
                assoc_terminal: 0,
                clock: None,
                channels: 2,
                channel_config: 3
            },
            Entity::FeatureUnit { id: 9, source: 6, controls: vec![0x01, 0x02, 0x02] },
            Entity::OutputTerminal { id: 2, terminal_type: 0x0301, assoc_terminal: 0, source: 9, clock: None },
        ]
    );
    assert_eq!(
        targets(&device, 6),
        Some(vec![VolumeTarget { unit: 9, volume_channels: vec![1, 2], mute_channels: vec![0] }])
    );
    assert_eq!(shape(alt(&device, 3, 1)), (16, 2, 400));
    assert_eq!(shape(alt(&device, 3, 2)), (24, 3, 600));
    for number in [1, 2] {
        let setting = alt(&device, 3, number);
        // The rates in the order the device lists them.
        let rates = &setting.format.as_ref().unwrap().rates;
        assert_eq!(rates, &RateList::Discrete(vec![96000, 88200, 48000, 44100, 32000]));
        let endpoint = setting.data_endpoint.unwrap();
        assert_eq!((endpoint.address, endpoint.sync), (0x03, SyncType::Asynchronous));
        assert_eq!(endpoint.synch_address, Some(0x83));
        assert!(endpoint.sampling_frequency_control);
        // A UAC1 feedback endpoint: three bytes (10.14), named by the data endpoint's bSynchAddress, bRefresh 3.
        let feedback = setting.feedback_endpoint.unwrap();
        assert_eq!((feedback.address, feedback.max_packet_bytes(), feedback.interval), (0x83, 3, 1));
        assert_eq!(feedback.refresh, Some(3));
    }

    // The DAC's crystal runs 150 ppm fast; the three-byte reports are followed.
    let (raw, mut dac) = fake(stem, &[]);
    dac.set_device_rate_millihz(44_106_615);
    let mut output = UsbOutput::open(dac, &raw, exact()).unwrap();
    assert_eq!(output.speed().0, Speed::Full);
    let sizes = play(&mut output, song(44100, 24), 20_000);
    assert_eq!(setting_of(&output), (2, 0));
    assert_eq!(output.transport().endpoint_rate(0x03), Some(44100));
    assert!(sizes.iter().all(|s| *s == 44 * 6 || *s == 45 * 6));
    let rate = output.device_rate_millihz().unwrap();
    assert!((44_106_000..=44_106_615).contains(&rate), "{rate}");
    let (low, high) = output.transport().fifo_range_frames();
    assert!(low > -20 && high < 20, "the DAC's buffer moved between {low} and {high} frames");
    // 16-bit and every listed rate.
    for rate in [32000, 44100, 48000, 88200, 96000] {
        play(&mut output, song(rate, 16), 50);
        assert_eq!(setting_of(&output), (1, 0));
    }
    assert!(matches!(output.configure(song(176_400, 24)), Err(Error::NoFormat(_))));
}

#[test]
fn apple_usb_c_headphone_adapter() {
    let stem = "05ac_110a_apple-usbc-35mm-a";
    let (raw, device) = fixture(stem);
    assert_eq!((device.vendor_id, device.product_id), (0x05ac, 0x110a));
    assert_eq!((device.usb_version_bcd, device.device_version_bcd), (0x0201, 0x2611));
    // Three configurations: 1 is USB Audio Class 2, 2 and 3 are Class 3 (bInterfaceProtocol 48), whose contents
    // this driver does not read.
    assert_eq!(
        device.configurations.iter().map(|c| (c.value, c.total_length)).collect::<Vec<_>>(),
        [(1, 0x00f8), (2, 0x007c), (3, 0x011b)]
    );
    assert_eq!(
        device.configurations.iter().map(|c| c.functions[0].version).collect::<Vec<_>>(),
        [UacVersion::V2, UacVersion::V3, UacVersion::V3]
    );
    assert!(device.configurations[1].functions[0].entities.is_empty());
    let f = function(&device);
    assert_eq!(
        f.entities,
        [
            Entity::InputTerminal {
                id: 1,
                terminal_type: 0x0101,
                assoc_terminal: 0,
                clock: Some(9),
                channels: 2,
                channel_config: 3
            },
            Entity::FeatureUnit { id: 2, source: 1, controls: vec![0x3, 0xc, 0xc] },
            Entity::OutputTerminal { id: 3, terminal_type: 0x0302, assoc_terminal: 0, source: 2, clock: Some(9) },
            Entity::ClockSource { id: 9, attributes: 7, controls: 7, assoc_terminal: 0 },
        ]
    );
    // Two HID interfaces (2 and 3) beside the audio function.
    assert_eq!(other_interfaces(&device), [(2, 3), (3, 3)]);
    // 24-bit first, then 16-bit; a synchronous endpoint, so no feedback endpoint.
    assert_eq!(shape(alt(&device, 1, 1)), (24, 3, 288));
    assert_eq!(shape(alt(&device, 1, 2)), (16, 2, 192));
    for number in [1, 2] {
        let setting = alt(&device, 1, number);
        let endpoint = setting.data_endpoint.unwrap();
        assert_eq!((endpoint.address, endpoint.sync, endpoint.interval), (0x02, SyncType::Synchronous, 1));
        assert!(setting.feedback_endpoint.is_none());
    }

    // Assumed: the clock lists 44.1 and 48 kHz (the endpoints hold 48 frames a millisecond, so nothing higher).
    let mut output = open(stem, &[44100, 48000]);
    let sizes = play(&mut output, song(48000, 24), 500);
    assert_eq!(setting_of(&output), (1, 0));
    assert!(sizes.iter().all(|s| *s == 288));
    let sizes = play(&mut output, song(44100, 16), 500);
    assert_eq!(setting_of(&output), (2, 0));
    assert!(sizes.chunks_exact(10).all(|c| c == [176, 176, 176, 176, 176, 176, 176, 176, 176, 180]));
    assert_eq!(output.stats().feedback_reports, 0);
    let error = output.configure(song(96000, 24)).unwrap_err();
    assert!(error.to_string().contains("rate not offered (offers 44100/48000 Hz)"), "{error}");

    // Found in one of its Class 3 configurations (Linux picks one when it can), the adapter cannot be played, and
    // the error says which configuration can.
    let mut dac = FakeDevice::new(&raw).full_speed();
    dac.configuration = 3;
    let error = UsbOutput::open(dac, &raw, OutputOptions::default()).err().expect("no playback in configuration 3");
    assert_eq!(
        error,
        Error::NoPlayback(
            "the device is in a USB Audio Class 3 configuration, which is not supported; \
             its configuration 1 is one this driver can play on"
                .into()
        )
    );
}

#[test]
fn apple_adapter_with_no_audio_function_is_reported_plainly() {
    // The same adapter as another poster's machine saw it: three configurations with a HID interface each and no
    // audio at all.
    let (raw, device) = fixture("05ac_110a_apple-usbc-35mm-nojack-freebsd");
    assert_eq!(device.configurations.len(), 3);
    assert!(device.configurations.iter().all(|c| c.functions.is_empty() && c.total_length == 34));
    let result = UsbOutput::open(FakeDevice::new(&raw), &raw, OutputOptions::default());
    assert!(matches!(result, Err(Error::NoPlayback(_))), "{:?}", result.err());
}

#[test]
fn ifi_zen_dac_xmos() {
    let stem = "20b1_3008_ifi-zen-dac-xmos";
    let (_, device) = fixture(stem);
    assert_eq!((device.vendor_id, device.product_id), (0x20b1, 0x3008));
    // Two configuration descriptors, both numbered 1 and identical: what this device answers.
    assert_eq!(device.num_configurations, 2);
    assert_eq!(
        device.configurations.iter().map(|c| (c.value, c.total_length)).collect::<Vec<_>>(),
        [(1, 0x0135), (1, 0x0135)]
    );
    assert_eq!(device.configurations[0], device.configurations[1]);
    let f = function(&device);
    assert_eq!(
        f.entities,
        [
            Entity::ClockSource { id: 41, attributes: 3, controls: 7, assoc_terminal: 0 },
            Entity::ClockSelector { id: 40, sources: vec![41], controls: 3 },
            Entity::InputTerminal {
                id: 2,
                terminal_type: 0x0101,
                assoc_terminal: 0,
                clock: Some(40),
                channels: 2,
                channel_config: 0
            },
            Entity::FeatureUnit { id: 10, source: 2, controls: vec![0xf, 0xf, 0xf] },
            Entity::OutputTerminal { id: 20, terminal_type: 0x0301, assoc_terminal: 0, source: 10, clock: Some(40) },
        ]
    );
    // Master volume and mute.
    assert_eq!(
        targets(&device, 2),
        Some(vec![VolumeTarget { unit: 10, volume_channels: vec![0], mute_channels: vec![0] }])
    );
    // 32-bit first, then 16-bit, then the raw (DSD) setting; firmware update (class 254) and HID beside them.
    assert_eq!(shape(alt(&device, 1, 1)), (32, 4, 776));
    assert_eq!(shape(alt(&device, 1, 2)), (16, 2, 388));
    assert_eq!(alt(&device, 1, 3).format.as_ref().unwrap().encoding, Encoding::RawData);
    assert_eq!(other_interfaces(&device), [(2, 254), (3, 3)]);

    // Assumed rates. A 24-bit song has no setting of its own: it rides in the 32-bit one over a zero byte.
    let mut output = open(stem, &HI_RES);
    for rate in HI_RES {
        play(&mut output, song(rate, 16), 30);
        assert_eq!(setting_of(&output), (2, 0));
        // The clock source behind the selector was the one set.
        assert_eq!(output.transport().clock_rate(41), rate);
        play(&mut output, song(rate, 24), 30);
        assert_eq!(setting_of(&output), (1, 8));
    }
    output.start(StartVolume::Hardware { level: volume::FIRST_START_CEILING }).unwrap();
    assert_eq!(output.transport().volume(10, 0).current, volume::FIRST_START_CEILING);
}

#[test]
fn khadas_tone2_pro_has_no_volume_control() {
    let stem = "3353_a002_khadas-tone2-pro";
    let (_, device) = fixture(stem);
    assert_eq!((device.vendor_id, device.product_id), (0x3353, 0xa002));
    let f = function(&device);
    // No Feature Unit at all: the output terminal takes the USB stream directly.
    assert!(!f.entities.iter().any(|e| matches!(e, Entity::FeatureUnit { .. })));
    assert!(f.entities.contains(&Entity::OutputTerminal {
        id: 20,
        terminal_type: 0x0301,
        assoc_terminal: 0,
        source: 2,
        clock: Some(40)
    }));
    assert_eq!(targets(&device, 2), None);
    // 32-bit, then 24 bits in four bytes, then raw.
    assert_eq!(shape(alt(&device, 1, 1)), (32, 4, 776));
    assert_eq!(shape(alt(&device, 1, 2)), (24, 4, 776));
    assert_eq!(alt(&device, 1, 3).format.as_ref().unwrap().encoding, Encoding::RawData);

    let mut output = open(stem, &HI_RES);
    // A 24-bit song goes to the 24-bit setting (in four-byte slots); a 16-bit song to the same one, the nearest.
    play(&mut output, song(96000, 24), 30);
    assert_eq!(setting_of(&output), (2, 0));
    play(&mut output, song(44100, 16), 30);
    assert_eq!(setting_of(&output), (2, 8));
    play(&mut output, song(384_000, 32), 30);
    assert_eq!(setting_of(&output), (1, 0));

    // The safety rule for a DAC like this one: no hardware volume, so the first start is a low software gain.
    output.configure(song(44100, 16)).unwrap();
    output.flush().unwrap();
    let facts = output.safety().unwrap();
    assert!(!facts.hardware_volume && !facts.hardware_mute);
    assert!(facts.why_not.is_some());
    assert_eq!(output.first_start().unwrap(), StartVolume::Software { gain_db: volume::FIRST_START_SOFTWARE_DB });
    let hardware = StartVolume::Hardware { level: volume::FIRST_START_CEILING };
    assert!(matches!(output.start(hardware), Err(Error::Safety(_))));
    output.start(output.first_start().unwrap()).unwrap();
    let mut source = MemorySource::new(song_bytes(44100 * 4 / 10));
    while !output.pump(&mut source, Duration::ZERO).unwrap().drained {}
    assert!(!output.is_bit_perfect());
}

#[test]
fn moondrop_dawn_pro_2() {
    let stem = "35d8_011d_moondrop-dawn-pro2";
    let (_, device) = fixture(stem);
    assert_eq!((device.vendor_id, device.product_id), (0x35d8, 0x011d));
    let f = function(&device);
    assert_eq!((f.control_interface, f.version), (1, UacVersion::V2));
    // Volume per channel and no mute anywhere.
    assert!(f.entities.contains(&Entity::FeatureUnit { id: 10, source: 3, controls: vec![0x0, 0xc, 0xc] }));
    assert_eq!(
        targets(&device, 3),
        Some(vec![VolumeTarget { unit: 10, volume_channels: vec![1, 2], mute_channels: vec![] }])
    );
    // Every setting has the same 776-byte endpoint.
    assert_eq!(shape(alt(&device, 2, 1)), (16, 2, 776));
    assert_eq!(shape(alt(&device, 2, 2)), (24, 3, 776));
    assert_eq!(shape(alt(&device, 2, 3)), (32, 4, 776));
    assert_eq!(alt(&device, 2, 4).format.as_ref().unwrap().encoding, Encoding::RawData);
    let feedback = alt(&device, 2, 1).feedback_endpoint.unwrap();
    assert_eq!((alt(&device, 2, 1).data_endpoint.unwrap().address, feedback.address), (0x07, 0x83));

    let mut output = open(stem, &HI_RES);
    for (bits, setting) in [(16, 1), (24, 2), (32, 3)] {
        play(&mut output, song(352_800, bits), 30);
        assert_eq!(setting_of(&output), (setting, 0));
    }
    let facts = output.safety().unwrap();
    assert!(facts.hardware_volume && !facts.hardware_mute);
    assert!(output.set_hardware_mute(true).is_err());
}

#[test]
fn corda_daccord_cmedia_uac2() {
    let stem = "0d8c_0309_corda-daccord-cmedia";
    let (_, device) = fixture(stem);
    assert_eq!((device.vendor_id, device.product_id), (0x0d8c, 0x0309));
    let f = function(&device);
    // The clock source comes last in this device's descriptors, after the units that name it.
    let clock = Entity::ClockSource { id: 15, attributes: 3, controls: 7, assoc_terminal: 0 };
    assert_eq!(f.entities.last(), Some(&clock));
    // The Feature Unit can mute and nothing else: no hardware volume.
    assert!(f.entities.contains(&Entity::FeatureUnit { id: 11, source: 1, controls: vec![0x3, 0x0, 0x0] }));
    assert_eq!(targets(&device, 1), None);
    assert_eq!(shape(alt(&device, 1, 1)), (16, 2, 104));
    assert_eq!(shape(alt(&device, 1, 2)), (24, 4, 208));
    assert_eq!(shape(alt(&device, 1, 3)), (32, 4, 208));
    // Setting 4 is Format Type III (compressed audio over IEC 61937): never a PCM setting.
    let compressed = alt(&device, 1, 4).format.as_ref().unwrap();
    assert_eq!((compressed.format_type, compressed.encoding), (3, Encoding::Other));

    let mut output = open(stem, &HI_RES);
    // 26 frames a microframe: 192 kHz is the top, whatever the clock lists.
    play(&mut output, song(192_000, 24), 30);
    assert_eq!(setting_of(&output), (2, 0));
    // A 16-bit song at the same rate stays on the open 24-bit setting (bit-exact over zero bits, and no restart)...
    play(&mut output, song(192_000, 16), 30);
    assert_eq!(setting_of(&output), (2, 8));
    // ...and at another rate, where the stream restarts anyway, it gets the 16-bit setting.
    play(&mut output, song(96000, 16), 30);
    assert_eq!(setting_of(&output), (1, 0));
    let error = output.configure(song(352_800, 16)).unwrap_err();
    let Error::NoFormat(no) = &error else { panic!("{error:?}") };
    assert_eq!(no.refused[0].1, Refusal::EndpointTooSmall { holds_frames: 26, needs_frames: 45 });
    assert_eq!(no.refused[3].1, Refusal::NoFormat);
    output.configure(song(44100, 16)).unwrap();
    assert!(!output.safety().unwrap().hardware_volume);
}

#[test]
fn rme_babyface_pro_class_compliant() {
    let stem = "2a39_3fb0_rme-babyface-pro-cc";
    let (_, device) = fixture(stem);
    assert_eq!((device.vendor_id, device.product_id), (0x2a39, 0x3fb0));
    let f = function(&device);
    // The speaker terminal names a source (2) that no descriptor defines, and there is no Feature Unit: the walk
    // from the output ends nowhere, and the answer is "no hardware volume", not a panic.
    assert!(f.entities.contains(&Entity::OutputTerminal {
        id: 4,
        terminal_type: 0x0301,
        assoc_terminal: 0,
        source: 2,
        clock: Some(1)
    }));
    assert!(f.entity(2).is_none());
    assert_eq!(targets(&device, 3), None);
    // A stereo setting and a 12-channel one, both 24-bit; capture on interface 2.
    assert_eq!(shape(alt(&device, 1, 1)), (24, 3, 150));
    assert_eq!(shape(alt(&device, 1, 2)), (24, 3, 900));
    assert_eq!(alt(&device, 1, 2).format.as_ref().unwrap().channels, 12);
    assert!(!alt(&device, 2, 1).is_playback());

    let mut output = open(stem, &[44100, 48000, 88200, 96000, 176400, 192000]);
    // Stereo goes to the stereo setting, not into two of the twelve channels.
    for rate in [44100, 96000, 192_000] {
        play(&mut output, song(rate, 24), 30);
        assert_eq!(setting_of(&output), (1, 0));
        play(&mut output, song(rate, 16), 30);
        assert_eq!(setting_of(&output), (1, 8));
    }
    assert!(matches!(output.configure(song(44100, 32)), Err(Error::NoFormat(_))));
}

#[test]
fn asus_xonar_u3_uac1_with_two_byte_controls() {
    let stem = "0b05_17a0_asus-xonar-u3";
    let (raw, device) = fixture(stem);
    assert_eq!((device.vendor_id, device.product_id, device.usb_version_bcd), (0x0b05, 0x17a0, 0x0110));
    let f = function(&device);
    assert_eq!((f.version, f.adc_version_bcd), (UacVersion::V1, 0x0100));
    // bControlSize 2: "Mute Control" and "Loudness Control" on the master (0x0201), "Volume Control" per channel.
    let unit = f.entity(9).unwrap();
    assert_eq!(unit, &Entity::FeatureUnit { id: 9, source: 1, controls: vec![0x0201, 0x0002, 0x0002] });
    assert_eq!(unit.feature_control(f.version, 0, FeatureControl::Mute), ControlAccess::ReadWrite);
    assert_eq!(unit.feature_control(f.version, 0, FeatureControl::Volume), ControlAccess::Absent);
    assert_eq!(unit.feature_control(f.version, 1, FeatureControl::Volume), ControlAccess::ReadWrite);
    assert!(f.entities.contains(&Entity::SelectorUnit { id: 8, sources: vec![10, 11, 12] }));
    // Playback reaches the speaker terminal through unit 9; the capture side's units are not volume paths.
    assert_eq!(
        targets(&device, 1),
        Some(vec![VolumeTarget { unit: 9, volume_channels: vec![1, 2], mute_channels: vec![0] }])
    );
    let setting = alt(&device, 1, 1);
    assert_eq!(shape(setting), (16, 2, 200));
    assert_eq!(setting.format.as_ref().unwrap().rates, RateList::Discrete(vec![8000, 16000, 44100, 48000]));
    let endpoint = setting.data_endpoint.unwrap();
    assert_eq!((endpoint.address, endpoint.sync), (0x01, SyncType::Adaptive));
    assert!(endpoint.sampling_frequency_control);
    assert_eq!((endpoint.lock_delay_units, endpoint.lock_delay), (1, 1));
    assert!(setting.feedback_endpoint.is_none());
    // Interface 2 is the capture stream.
    assert!(!alt(&device, 2, 1).is_playback());

    // A USB 1.1 device is at full speed even when the host will not say.
    let mut dac = FakeDevice::new(&raw).full_speed();
    dac.reported_speed = None;
    let mut output = UsbOutput::open(dac, &raw, exact()).unwrap();
    assert_eq!(output.speed(), (Speed::Full, SpeedSource::Inferred));
    let sizes = play(&mut output, song(44100, 16), 500);
    assert!(sizes.chunks_exact(10).all(|c| c == [176, 176, 176, 176, 176, 176, 176, 176, 176, 180]));
    assert_eq!(output.transport().endpoint_rate(0x01), Some(44100));
    play(&mut output, song(48000, 16), 200);
    assert!(matches!(output.configure(song(96000, 16)), Err(Error::NoFormat(_))));
    assert!(matches!(output.configure(song(44100, 24)), Err(Error::NoFormat(_))));
}

#[test]
fn cmedia_dongle_with_a_mixer_on_the_way() {
    let stem = "0d8c_0014_cmedia-unitek-y247a";
    let (_, device) = fixture(stem);
    assert_eq!((device.vendor_id, device.product_id, device.usb_version_bcd), (0x0d8c, 0x0014, 0x0110));
    let f = function(&device);
    // USB stream (1) and the microphone's sidetone (13) meet in mixer 15; unit 9 after it has the volume.
    assert!(f.entities.contains(&Entity::MixerUnit { id: 15, sources: vec![1, 13] }));
    assert!(f.entities.contains(&Entity::FeatureUnit { id: 9, source: 15, controls: vec![0x01, 0x02, 0x02] }));
    assert!(f.entities.contains(&Entity::FeatureUnit { id: 10, source: 2, controls: vec![0x43, 0x00] }));
    assert_eq!(
        targets(&device, 1),
        Some(vec![VolumeTarget { unit: 9, volume_channels: vec![1, 2], mute_channels: vec![0] }])
    );
    let setting = alt(&device, 1, 1);
    assert_eq!(shape(setting), (16, 2, 200));
    assert_eq!(setting.format.as_ref().unwrap().rates, RateList::Discrete(vec![48000, 44100]));
    assert_eq!(setting.data_endpoint.unwrap().sync, SyncType::Adaptive);

    let mut output = open(stem, &[]);
    assert_eq!(output.settings()[0].rates, [44100, 48000]);
    play(&mut output, song(44100, 16), 300);
    play(&mut output, song(48000, 16), 300);
    assert_eq!(output.transport().volume(9, 1).current, volume::FIRST_START_CEILING);
    assert_eq!(output.transport().volume(9, 2).current, volume::FIRST_START_CEILING);
}

#[test]
fn csr_bluetooth_transmitter_with_its_descriptors_out_of_order() {
    let stem = "0a12_1004_csr-reiyin-wt04-bt-audio";
    let (_, device) = fixture(stem);
    assert_eq!((device.vendor_id, device.product_id), (0x0a12, 0x1004));
    // This device sends each class endpoint descriptor before the endpoint it describes. It is read all the same,
    // and noted.
    assert_eq!(device.notes.len(), 2, "{:?}", device.notes);
    assert!(device.notes.iter().all(|n| n.contains("comes before its endpoint")));
    let f = function(&device);
    // Master mute and volume (0x03).
    assert_eq!(
        targets(&device, 1),
        Some(vec![VolumeTarget { unit: 2, volume_channels: vec![0], mute_channels: vec![0] }])
    );
    let setting = alt(&device, 2, 1);
    assert_eq!(shape(setting), (16, 2, 192));
    assert_eq!(setting.format.as_ref().unwrap().rates, RateList::Discrete(vec![48000]));
    let endpoint = setting.data_endpoint.unwrap();
    assert_eq!((endpoint.address, endpoint.sync), (0x03, SyncType::None));
    // bmAttributes 0x81 of its class endpoint descriptor: sampling frequency control, and "MaxPacketsOnly".
    assert!(endpoint.sampling_frequency_control && endpoint.max_packets_only);
    assert_eq!(endpoint.lock_delay_units, 2);
    // The capture endpoint's own (0x00) stayed with the capture endpoint.
    assert!(!alt(&device, 1, 1).data_endpoint.unwrap().max_packets_only);
    assert_eq!(f.streams.iter().map(|s| s.number).collect::<Vec<_>>(), [1, 2]);

    // 48 kHz fills every 192-byte packet exactly, so "only full packets" is what it gets.
    let mut output = open(stem, &[]);
    let sizes = play(&mut output, song(48000, 16), 500);
    assert!(sizes.iter().all(|s| *s == 192));
    let error = output.configure(song(44100, 16)).unwrap_err();
    assert!(error.to_string().contains("rate not offered (offers 48000 Hz)"), "{error}");
}

#[test]
fn audinst_hud_mx2_with_a_compressed_setting_and_an_optical_output() {
    let stem = "040d_340f_audinst-hud-mx2";
    let (_, device) = fixture(stem);
    assert_eq!((device.vendor_id, device.product_id), (0x040d, 0x340f));
    // Setting 1 is AC-3 (wFormatTag 0x2001, Format Type III); 2 and 3 are PCM.
    let compressed = alt(&device, 1, 1).format.as_ref().unwrap();
    assert_eq!((compressed.format_type, compressed.encoding), (3, Encoding::Other));
    assert_eq!(shape(alt(&device, 1, 2)), (16, 2, 384));
    assert_eq!(shape(alt(&device, 1, 3)), (24, 3, 576));
    let rates = &alt(&device, 1, 3).format.as_ref().unwrap().rates;
    assert_eq!(rates, &RateList::Discrete(vec![44100, 48000, 88200, 96000]));

    // Two outputs: the headphone side (terminal 3) behind unit 5 with a volume, and the optical output
    // (terminal 12, S/PDIF) behind unit 11, which can only mute.
    let topology = VolumeTopology::of(function(&device), 1);
    let paths: Vec<_> =
        topology.paths.iter().map(|p| (p.output_terminal, p.terminal_type, p.target.clone())).collect();
    assert_eq!(
        paths,
        [
            (12, 0x0605, None),
            (3, 0x0301, Some(VolumeTarget { unit: 5, volume_channels: vec![1, 2], mute_channels: vec![0] })),
        ]
    );
    // The rule as written: one output that cannot be turned down means no hardware volume for the device.
    assert_eq!(topology.targets(), None);

    let mut output = open(stem, &[]);
    for rate in [44100, 48000, 88200, 96000] {
        play(&mut output, song(rate, 16), 100);
        assert_eq!(setting_of(&output), (2, 0));
        play(&mut output, song(rate, 24), 100);
        assert_eq!(setting_of(&output), (3, 0));
    }
    assert!(!output.safety().unwrap().hardware_volume);
}

#[test]
fn every_pcm_setting_of_every_fixture_carries_a_song_unchanged() {
    for (name, raw) in all_fixtures() {
        let model = descriptor::parse(&raw).unwrap();
        let plays = model.configurations[0]
            .functions
            .iter()
            .any(|f| f.streams.iter().any(|s| s.alt_settings.iter().any(AltSetting::is_playback)));
        if !plays {
            continue;
        }
        // UAC2 clocks are assumed to list the usual rates; UAC1 settings list their own.
        let mut output = open(&name, &HI_RES);
        let mut rates: Vec<u32> = output.settings().iter().flat_map(|s| s.rates.clone()).collect();
        rates.sort_unstable();
        rates.dedup();
        let mut played = 0;
        for bits in [16u8, 24, 32] {
            for rate in &rates {
                match output.configure(song(*rate, bits)) {
                    Ok(_) => {
                        play(&mut output, song(*rate, bits), 20);
                        played += 1;
                    }
                    Err(Error::NoFormat(_)) => {}
                    Err(other) => panic!("{name} {rate} Hz {bits}-bit: {other}"),
                }
            }
        }
        assert!(played > 0, "{name}: nothing could be played");
        output.close();
        assert!(output.transport().violations.is_empty(), "{name}: {:?}", output.transport().violations);
        println!("{name}: {played} formats played bit-exact");
    }
}

#[test]
fn jade_audio_ja11_in_its_uac1_mode() {
    let stem = "2972_0101_jadeaudio-ja11";
    let (_, device) = fixture(stem);
    assert_eq!((device.vendor_id, device.product_id, device.usb_version_bcd), (0x2972, 0x0101, 0x0200));
    let f = function(&device);
    assert_eq!((f.control_interface, f.version, f.adc_version_bcd), (0, UacVersion::V1, 0x0100));
    assert_eq!(
        f.entities,
        [
            Entity::InputTerminal {
                id: 5,
                terminal_type: 0x0101,
                assoc_terminal: 0,
                clock: None,
                channels: 2,
                channel_config: 3
            },
            Entity::FeatureUnit { id: 7, source: 5, controls: vec![0x01, 0x02, 0x02] },
            Entity::OutputTerminal { id: 8, terminal_type: 0x0302, assoc_terminal: 0, source: 7, clock: None },
        ]
    );
    assert_eq!(other_interfaces(&device), [(2, 3)]);
    assert_eq!(shape(alt(&device, 1, 1)), (16, 2, 388));
    assert_eq!(shape(alt(&device, 1, 2)), (24, 3, 582));
    // The rates as listed, the second setting's out of order.
    let rates = |number| alt(&device, 1, number).format.as_ref().unwrap().rates.clone();
    assert_eq!(rates(1), RateList::Discrete(vec![44100, 48000, 88200, 96000]));
    assert_eq!(rates(2), RateList::Discrete(vec![44100, 88200, 48000, 96000]));
    // An asynchronous endpoint that names no feedback endpoint (bSynchAddress 0), in a setting with one endpoint,
    // in a function with no capture stream: there is nothing the host could follow.
    for number in [1, 2] {
        let setting = alt(&device, 1, number);
        let endpoint = setting.data_endpoint.unwrap();
        assert_eq!((endpoint.address, endpoint.sync), (0x04, SyncType::Asynchronous));
        assert_eq!(endpoint.synch_address, Some(0));
        assert!(endpoint.sampling_frequency_control);
        assert_eq!(setting.num_endpoints, 1);
        assert!(setting.feedback_endpoint.is_none());
    }

    // It is played open loop, at the nominal rate.
    let mut output = open(stem, &[]);
    assert_eq!(output.settings().iter().map(|s| s.rates.clone()).collect::<Vec<_>>(), [
        vec![44100, 48000, 88200, 96000],
        vec![44100, 48000, 88200, 96000]
    ]);
    let sizes = play(&mut output, song(44100, 24), 500);
    let active = output.format().unwrap();
    assert!(active.setting.open_loop && active.setting.feedback.is_none());
    assert_eq!(active.setting.alt_setting, 2);
    assert!(sizes.chunks_exact(10).all(|c| c == [264, 264, 264, 264, 264, 264, 264, 264, 264, 270]));
    assert_eq!(output.transport().endpoint_rate(0x04), Some(44100));
    assert_eq!(output.stats().feedback_reports, 0);
    for rate in [48000, 88200, 96000, 44100] {
        play(&mut output, song(rate, 16), 100);
        assert_eq!(setting_of(&output), (1, 0));
    }
    assert_eq!(output.transport().volume(7, 1).current, volume::FIRST_START_CEILING);
}

/// The mode it is in when an Android phone lists 32-bit samples for it: its full-speed mode has none.
#[test]
fn jade_audio_ja11_in_its_high_speed_mode() {
    for (stem, playback) in [("2972_0102_jadeaudio-ja11", 1u8), ("2972_0102_jadeaudio-ja11-mic", 2)] {
        let (_, device) = fixture(stem);
        assert_eq!((device.vendor_id, device.product_id, device.usb_version_bcd), (0x2972, 0x0102, 0x0201));
        let f = function(&device);
        assert_eq!((f.control_interface, f.version, f.adc_version_bcd), (0, UacVersion::V2, 0x0200));
        // "Internal programmable clock (synchronized to SOF)", its rate and validity readable, its rate settable.
        assert_eq!(
            f.entity(6),
            Some(&Entity::ClockSource { id: 6, attributes: 7, controls: 7, assoc_terminal: 0 }),
            "{stem}"
        );
        assert_eq!(
            targets(&device, 5),
            Some(vec![VolumeTarget { unit: 7, volume_channels: vec![1, 2], mute_channels: vec![0] }])
        );
        assert_eq!(f.streams.iter().map(|s| s.number).collect::<Vec<_>>(), (1..=playback).collect::<Vec<_>>());
        for (number, wanted) in [(1, (16, 2, 196)), (2, (24, 3, 294)), (3, (32, 4, 392))] {
            let setting = alt(&device, playback, number);
            assert_eq!(shape(setting), wanted, "{stem} {number}");
            let endpoint = setting.data_endpoint.unwrap();
            assert_eq!((endpoint.address, endpoint.sync, endpoint.interval), (0x04, SyncType::Asynchronous, 1));
            let feedback = setting.feedback_endpoint.unwrap();
            assert_eq!((feedback.address, feedback.max_packet_bytes(), feedback.interval), (0x85, 4, 4));
        }

        // Assumed: the clock lists the usual eight rates.
        let mut output = open(stem, &HI_RES);
        for rate in HI_RES {
            for (bits, number) in [(16u8, 1u8), (24, 2)] {
                play(&mut output, song(rate, bits), 100);
                let active = output.format().unwrap();
                assert_eq!((active.setting.interface, active.setting.alt_setting), (playback, number));
                assert_eq!(active.rate_check, RateCheck::Confirmed);
                assert!(output.stats().feedback_reports > 0);
            }
        }
        // 125 us packets: five or six frames of 44.1 kHz in 24 bits, 30 ms of them queued.
        let sizes = play(&mut output, song(44100, 24), 200);
        assert!(sizes.iter().all(|s| *s == 30 || *s == 36), "{stem}");
        output.close();
        assert!(!output.transport().is_claimed(1) && !output.transport().is_claimed(playback));
        assert!(output.transport().kernel_holds(0));
    }
}
