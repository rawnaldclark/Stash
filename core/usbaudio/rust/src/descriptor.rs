//! USB descriptors as `UsbDeviceConnection.getRawDescriptors()` returns them: the device descriptor followed by every
//! configuration with its interfaces, endpoints and class-specific descriptors.
//!
//! What is modelled is what playback needs from USB Audio Class 1.0 (UAC1, `bInterfaceProtocol` 0x00) and 2.0 (UAC2,
//! 0x20): the audio control interface's terminals, units and clock entities, and each audio streaming interface's
//! alternate settings with their format, data endpoint and feedback endpoint. USB Audio Class 3.0 (0x30) interfaces
//! are recognised and listed as [`UacVersion::V3`], and nothing inside them is read: UAC3 is not supported.
//!
//! The bytes come from a device, so nothing here trusts them: every read is bounds-checked, a descriptor that is too
//! short for its type is skipped with a note in [`UsbDevice::notes`], and only a broken descriptor chain (a length
//! byte of 0 or 1, or one that runs past the end) is an error.
//!
//! Field layouts: "Universal Serial Bus Device Class Definition for Audio Devices" release 1.0 (1998) and 2.0 (2006),
//! with their "Data Formats" companions, and USB 2.0 chapter 9.

use crate::error::Error;

/// Standard descriptor types (USB 2.0 table 9-5) and the audio class-specific ones.
pub mod dt {
    pub const DEVICE: u8 = 0x01;
    pub const CONFIGURATION: u8 = 0x02;
    pub const INTERFACE: u8 = 0x04;
    pub const ENDPOINT: u8 = 0x05;
    pub const DEVICE_QUALIFIER: u8 = 0x06;
    pub const INTERFACE_ASSOCIATION: u8 = 0x0b;
    pub const CS_INTERFACE: u8 = 0x24;
    pub const CS_ENDPOINT: u8 = 0x25;
}

const CLASS_AUDIO: u8 = 0x01;
const SUBCLASS_CONTROL: u8 = 0x01;
const SUBCLASS_STREAMING: u8 = 0x02;

/// The USB terminal type of the host's own stream (UAC Terminal Types 2.1).
pub const TERMINAL_USB_STREAMING: u16 = 0x0101;

/// Which release of the USB Audio Class an interface speaks (`bInterfaceProtocol`).
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub enum UacVersion {
    /// USB Audio Class 1.0.
    V1,
    /// USB Audio Class 2.0.
    V2,
    /// USB Audio Class 3.0: recognised, not supported.
    V3,
}

impl UacVersion {
    fn from_protocol(protocol: u8) -> Option<Self> {
        match protocol {
            0x00 => Some(Self::V1),
            0x20 => Some(Self::V2),
            0x30 => Some(Self::V3),
            _ => None,
        }
    }
}

/// Everything read from one device's raw descriptors.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct UsbDevice {
    /// `bcdUSB`: the USB specification release the device claims, in BCD (0x0200 is 2.00).
    pub usb_version_bcd: u16,
    pub device_class: u8,
    pub device_subclass: u8,
    pub device_protocol: u8,
    pub max_packet_size0: u8,
    pub vendor_id: u16,
    pub product_id: u16,
    /// `bcdDevice`: the firmware release, in BCD.
    pub device_version_bcd: u16,
    pub num_configurations: u8,
    pub configurations: Vec<Configuration>,
    /// What was skipped or looked wrong while reading. Never fatal; meant for a log.
    pub notes: Vec<String>,
}

impl UsbDevice {
    /// The configuration with this `bConfigurationValue`.
    pub fn configuration(&self, value: u8) -> Option<&Configuration> {
        self.configurations.iter().find(|c| c.value == value)
    }
}

#[derive(Clone, Debug, Default, PartialEq)]
pub struct Configuration {
    /// `bConfigurationValue`, the number SET_CONFIGURATION takes.
    pub value: u8,
    pub total_length: u16,
    pub num_interfaces: u8,
    pub attributes: u8,
    /// `bMaxPower`, in units of 2 mA.
    pub max_power: u8,
    /// One per audio control interface.
    pub functions: Vec<AudioFunction>,
    /// The interfaces that are not audio control or audio streaming (HID media keys, MIDI, DFU, ...), one entry per
    /// interface number. The driver leaves these alone: a dongle's buttons stay with Android.
    pub other_interfaces: Vec<OtherInterface>,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct OtherInterface {
    pub number: u8,
    pub class: u8,
    pub subclass: u8,
    pub protocol: u8,
}

/// An audio function: one audio control interface and the streaming interfaces that belong to it.
#[derive(Clone, Debug, PartialEq)]
pub struct AudioFunction {
    /// `bInterfaceNumber` of the audio control interface: the low byte of `wIndex` in every control request to an
    /// entity of this function.
    pub control_interface: u8,
    pub version: UacVersion,
    /// `bcdADC` from the class-specific header (0x0100, 0x0200), 0 when there was no header.
    pub adc_version_bcd: u16,
    /// UAC1 only: the streaming interface numbers the header lists (`baInterfaceNr`).
    pub declared_interfaces: Vec<u8>,
    pub entities: Vec<Entity>,
    pub streams: Vec<StreamingInterface>,
}

impl AudioFunction {
    pub fn entity(&self, id: u8) -> Option<&Entity> {
        self.entities.iter().find(|e| e.id() == id)
    }

    pub fn stream(&self, interface: u8) -> Option<&StreamingInterface> {
        self.streams.iter().find(|s| s.number == interface)
    }
}

/// A terminal, unit or clock entity of an audio control interface.
#[derive(Clone, Debug, PartialEq)]
pub enum Entity {
    InputTerminal {
        id: u8,
        terminal_type: u16,
        assoc_terminal: u8,
        /// UAC2: the clock entity this terminal runs on (`bCSourceID`).
        clock: Option<u8>,
        channels: u8,
        channel_config: u32,
    },
    OutputTerminal {
        id: u8,
        terminal_type: u16,
        assoc_terminal: u8,
        source: u8,
        /// UAC2: the clock entity this terminal runs on (`bCSourceID`).
        clock: Option<u8>,
    },
    FeatureUnit {
        id: u8,
        source: u8,
        /// `bmaControls`, index 0 for the master channel, then one per logical channel. UAC1 bitmaps (one bit per
        /// control) and UAC2 bitmaps (two bits per control) are kept as the device sent them: read them through
        /// [`Entity::feature_control`].
        controls: Vec<u32>,
    },
    MixerUnit {
        id: u8,
        sources: Vec<u8>,
    },
    SelectorUnit {
        id: u8,
        sources: Vec<u8>,
    },
    /// Effect, processing and extension units, and the UAC2 sample rate converter: audio passes through them and
    /// this driver controls nothing in them.
    OtherUnit {
        id: u8,
        /// `bDescriptorSubtype` as the device sent it.
        subtype: u8,
        sources: Vec<u8>,
    },
    ClockSource {
        id: u8,
        /// `bmAttributes`: bits 0-1 the clock type (0 external, 1 internal fixed, 2 internal variable,
        /// 3 internal programmable), bit 2 synchronised to SOF.
        attributes: u8,
        /// `bmControls`: bits 0-1 the frequency control, bits 2-3 the validity control.
        controls: u8,
        assoc_terminal: u8,
    },
    ClockSelector {
        id: u8,
        /// The clock entities on its input pins, pin 1 first.
        sources: Vec<u8>,
        /// `bmControls`: bits 0-1 the selector control.
        controls: u8,
    },
    ClockMultiplier {
        id: u8,
        source: u8,
        controls: u8,
    },
}

/// How far the host may go with a control (UAC2 4.1: two bits per control; UAC1 has one bit, read as host-programmable).
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord)]
pub enum ControlAccess {
    Absent,
    ReadOnly,
    ReadWrite,
}

impl ControlAccess {
    /// A UAC2 control pair: 0b00 absent, 0b01 read-only, 0b11 host programmable (0b10 is not allowed; read as absent).
    pub fn from_pair(bits: u32) -> Self {
        match bits & 3 {
            1 => Self::ReadOnly,
            3 => Self::ReadWrite,
            _ => Self::Absent,
        }
    }

    pub fn readable(self) -> bool {
        self != Self::Absent
    }

    pub fn writable(self) -> bool {
        self == Self::ReadWrite
    }
}

/// The Feature Unit controls this driver uses (the control selector numbers are the same in UAC1 and UAC2).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum FeatureControl {
    Mute,
    Volume,
}

impl FeatureControl {
    /// `FU_MUTE_CONTROL` 0x01, `FU_VOLUME_CONTROL` 0x02: the high byte of `wValue` in a Feature Unit request.
    pub fn selector(self) -> u8 {
        match self {
            Self::Mute => 0x01,
            Self::Volume => 0x02,
        }
    }
}

impl Entity {
    pub fn id(&self) -> u8 {
        match self {
            Self::InputTerminal { id, .. }
            | Self::OutputTerminal { id, .. }
            | Self::FeatureUnit { id, .. }
            | Self::MixerUnit { id, .. }
            | Self::SelectorUnit { id, .. }
            | Self::OtherUnit { id, .. }
            | Self::ClockSource { id, .. }
            | Self::ClockSelector { id, .. }
            | Self::ClockMultiplier { id, .. } => *id,
        }
    }

    /// The entities audio comes from (upstream), for terminals and units. Clock entities have none: their inputs are
    /// clocks, not audio.
    pub fn audio_sources(&self) -> &[u8] {
        match self {
            Self::OutputTerminal { source, .. } | Self::FeatureUnit { source, .. } => std::slice::from_ref(source),
            Self::MixerUnit { sources, .. } | Self::SelectorUnit { sources, .. } | Self::OtherUnit { sources, .. } => {
                sources
            }
            _ => &[],
        }
    }

    pub fn is_clock(&self) -> bool {
        matches!(self, Self::ClockSource { .. } | Self::ClockSelector { .. } | Self::ClockMultiplier { .. })
    }

    /// What the host may do with `control` on `channel` (0 is the master channel) of a Feature Unit.
    pub fn feature_control(&self, version: UacVersion, channel: u8, control: FeatureControl) -> ControlAccess {
        let Self::FeatureUnit { controls, .. } = self else {
            return ControlAccess::Absent;
        };
        let Some(&bits) = controls.get(channel as usize) else {
            return ControlAccess::Absent;
        };
        let position = match control {
            FeatureControl::Mute => 0,
            FeatureControl::Volume => 1,
        };
        match version {
            UacVersion::V1 if bits >> position & 1 == 1 => ControlAccess::ReadWrite,
            UacVersion::V2 => ControlAccess::from_pair(bits >> (position * 2)),
            _ => ControlAccess::Absent,
        }
    }
}

/// One audio streaming interface: all of its alternate settings, the zero-bandwidth setting 0 included.
#[derive(Clone, Debug, PartialEq)]
pub struct StreamingInterface {
    pub number: u8,
    pub alt_settings: Vec<AltSetting>,
}

impl StreamingInterface {
    pub fn alt(&self, number: u8) -> Option<&AltSetting> {
        self.alt_settings.iter().find(|a| a.number == number)
    }
}

#[derive(Clone, Debug, PartialEq)]
pub struct AltSetting {
    pub number: u8,
    pub version: UacVersion,
    pub num_endpoints: u8,
    /// The terminal of the audio control interface this stream is connected to (`bTerminalLink`).
    pub terminal_link: Option<u8>,
    pub format: Option<StreamFormat>,
    pub data_endpoint: Option<DataEndpoint>,
    pub feedback_endpoint: Option<FeedbackEndpoint>,
}

impl AltSetting {
    /// Host to device: a setting with an OUT data endpoint.
    pub fn is_playback(&self) -> bool {
        self.data_endpoint.as_ref().is_some_and(|e| !e.is_in())
    }
}

/// How the samples of a stream are coded.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Encoding {
    /// Linear PCM, signed, little-endian, left-justified in the subslot.
    Pcm,
    /// 8-bit unsigned PCM.
    Pcm8,
    IeeeFloat,
    /// UAC2 `RAW_DATA` (bit 31 of `bmFormats`): how DACs carry native DSD.
    RawData,
    /// A-law, mu-law, compressed and vendor formats.
    Other,
}

#[derive(Clone, Debug, PartialEq)]
pub struct StreamFormat {
    /// `bFormatType`: 1 is Type I (uncompressed, one subslot per channel), the only one this driver plays.
    pub format_type: u8,
    pub encoding: Encoding,
    /// UAC1 `wFormatTag`, or UAC2 `bmFormats`, as the device sent it.
    pub raw_format: u32,
    pub channels: u8,
    /// UAC1 has it in the terminal, not the stream: 0 there.
    pub channel_config: u32,
    /// Bytes one sample of one channel takes on the wire (`bSubframeSize` / `bSubslotSize`).
    pub subslot_bytes: u8,
    /// The bits of a subslot that carry the sample, counted from the most significant end (`bBitResolution`).
    pub bit_resolution: u8,
    pub rates: RateList,
}

/// Where a stream's sample rates are written down.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum RateList {
    /// UAC1: the rates the format descriptor lists.
    Discrete(Vec<u32>),
    /// UAC1: any rate from `min` to `max` (`bSamFreqType` 0).
    Continuous { min: u32, max: u32 },
    /// UAC2: nothing in the descriptors. The rates are the clock source's, and it has to be asked (a RANGE request).
    FromClock,
    /// The format descriptor was missing or not Type I.
    Unknown,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SyncType {
    None,
    /// The device runs on its own clock and tells the host how fast, through a feedback endpoint.
    Asynchronous,
    /// The device follows the rate the host sends at.
    Adaptive,
    /// The device is locked to the USB start-of-frame.
    Synchronous,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum UsageType {
    Data,
    Feedback,
    /// A data endpoint the host may also read the device's rate from.
    ImplicitFeedback,
    Reserved,
}

/// The isochronous endpoint that carries the samples.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct DataEndpoint {
    /// `bEndpointAddress`: bit 7 set for IN (device to host).
    pub address: u8,
    pub sync: SyncType,
    pub usage: UsageType,
    /// `wMaxPacketSize` as sent: bits 0-10 the bytes per transaction, bits 11-12 the extra transactions per microframe.
    pub max_packet_raw: u16,
    pub interval: u8,
    /// UAC1 nine-byte endpoint descriptors only.
    pub refresh: Option<u8>,
    /// UAC1 nine-byte endpoint descriptors only: the address of the feedback endpoint, or 0.
    pub synch_address: Option<u8>,
    /// UAC1: the endpoint has a sampling frequency control (class-specific endpoint `bmAttributes` bit 0).
    pub sampling_frequency_control: bool,
    pub pitch_control: bool,
    /// Every packet must be `wMaxPacketSize` long (class-specific endpoint `bmAttributes` bit 7).
    pub max_packets_only: bool,
    pub lock_delay_units: u8,
    pub lock_delay: u16,
}

impl DataEndpoint {
    pub fn is_in(&self) -> bool {
        self.address & 0x80 != 0
    }

    /// The most bytes one packet (one service interval) can carry: high-speed high-bandwidth endpoints send up to
    /// three transactions per microframe.
    pub fn max_packet_bytes(&self) -> usize {
        max_packet_bytes(self.max_packet_raw)
    }
}

/// An explicit feedback endpoint: an isochronous IN endpoint on which an asynchronous device reports its real rate.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct FeedbackEndpoint {
    pub address: u8,
    pub max_packet_raw: u16,
    pub interval: u8,
    /// UAC1: the device updates the value every 2^`refresh` ms.
    pub refresh: Option<u8>,
}

impl FeedbackEndpoint {
    pub fn max_packet_bytes(&self) -> usize {
        max_packet_bytes(self.max_packet_raw)
    }
}

fn max_packet_bytes(raw: u16) -> usize {
    (raw & 0x7ff) as usize * (1 + (raw >> 11 & 3) as usize)
}

/// One descriptor of the chain: `bytes[0]` is its length, `bytes[1]` its type.
#[derive(Clone, Copy, Debug)]
pub struct RawDescriptor<'a> {
    pub offset: usize,
    pub bytes: &'a [u8],
}

impl RawDescriptor<'_> {
    pub fn kind(&self) -> u8 {
        self.bytes[1]
    }

    fn u8(&self, at: usize) -> u8 {
        self.bytes[at]
    }

    fn u16(&self, at: usize) -> u16 {
        u16::from_le_bytes([self.bytes[at], self.bytes[at + 1]])
    }

    fn u24(&self, at: usize) -> u32 {
        u32::from_le_bytes([self.bytes[at], self.bytes[at + 1], self.bytes[at + 2], 0])
    }

    fn u32(&self, at: usize) -> u32 {
        u32::from_le_bytes([self.bytes[at], self.bytes[at + 1], self.bytes[at + 2], self.bytes[at + 3]])
    }

    fn len(&self) -> usize {
        self.bytes.len()
    }
}

/// Splits raw descriptors into the chain of descriptors. Fails on a length byte under 2 or one that runs past the end.
pub fn walk(raw: &[u8]) -> Result<Vec<RawDescriptor<'_>>, Error> {
    let mut out = Vec::new();
    let mut offset = 0;
    while offset < raw.len() {
        let length = raw[offset] as usize;
        if length < 2 {
            return Err(Error::Descriptor(format!("descriptor at byte {offset} has length {length}")));
        }
        if offset + length > raw.len() {
            return Err(Error::Descriptor(format!(
                "descriptor at byte {offset} is {length} bytes long and only {} are left",
                raw.len() - offset
            )));
        }
        out.push(RawDescriptor { offset, bytes: &raw[offset..offset + length] });
        offset += length;
    }
    Ok(out)
}

/// Where the walk is: which kind of interface the next class-specific descriptor belongs to.
enum Scope {
    None,
    /// Index into the configuration's functions.
    Control(usize),
    /// Function index, stream index, alternate setting index.
    Streaming(usize, usize, usize),
}

/// Reads raw descriptors into the model. See the module documentation for what is and is not an error.
pub fn parse(raw: &[u8]) -> Result<UsbDevice, Error> {
    let descriptors = walk(raw)?;
    let mut device = UsbDevice::default();
    let mut notes = Vec::new();
    let mut scope = Scope::None;
    // Interface association descriptors of the configuration being read: (first interface, count, function class).
    let mut associations: Vec<(u8, u8, u8)> = Vec::new();
    // The endpoint a class-specific endpoint descriptor describes: true when it is the data endpoint of the current
    // alternate setting.
    let mut last_endpoint_is_data = false;
    // A class endpoint descriptor met before the endpoint it belongs to (some devices order them so).
    let mut early_class_endpoint: Option<RawDescriptor<'_>> = None;
    let mut seen_device = false;

    for d in &descriptors {
        match d.kind() {
            dt::DEVICE if d.len() >= 18 && !seen_device => {
                seen_device = true;
                device.usb_version_bcd = d.u16(2);
                device.device_class = d.u8(4);
                device.device_subclass = d.u8(5);
                device.device_protocol = d.u8(6);
                device.max_packet_size0 = d.u8(7);
                device.vendor_id = d.u16(8);
                device.product_id = d.u16(10);
                device.device_version_bcd = d.u16(12);
                device.num_configurations = d.u8(17);
            }
            dt::CONFIGURATION if d.len() >= 9 => {
                device.configurations.push(Configuration {
                    total_length: d.u16(2),
                    num_interfaces: d.u8(4),
                    value: d.u8(5),
                    attributes: d.u8(7),
                    max_power: d.u8(8),
                    ..Default::default()
                });
                associations.clear();
                scope = Scope::None;
            }
            dt::INTERFACE_ASSOCIATION if d.len() >= 8 => {
                associations.push((d.u8(2), d.u8(3), d.u8(4)));
            }
            dt::INTERFACE if d.len() >= 9 => {
                last_endpoint_is_data = false;
                early_class_endpoint = None;
                let Some(config) = device.configurations.last_mut() else {
                    notes.push(format!("interface descriptor at byte {} before any configuration", d.offset));
                    scope = Scope::None;
                    continue;
                };
                scope = interface(d, config, &associations, &mut notes);
            }
            dt::CS_INTERFACE if d.len() >= 3 => {
                let Some(config) = device.configurations.last_mut() else { continue };
                match scope {
                    Scope::Control(f) => control_descriptor(d, &mut config.functions[f], &mut notes),
                    Scope::Streaming(f, s, a) => {
                        let function = &mut config.functions[f];
                        let alt = &mut function.streams[s].alt_settings[a];
                        streaming_descriptor(d, alt, &mut notes);
                    }
                    Scope::None => {}
                }
            }
            dt::ENDPOINT if d.len() >= 7 => {
                last_endpoint_is_data = false;
                if let (Scope::Streaming(f, s, a), Some(config)) = (&scope, device.configurations.last_mut()) {
                    let alt = &mut config.functions[*f].streams[*s].alt_settings[*a];
                    last_endpoint_is_data = endpoint(d, alt, &mut notes);
                    if let (true, Some(early)) = (last_endpoint_is_data, early_class_endpoint.take()) {
                        notes.push(format!(
                            "the class endpoint descriptor at byte {} comes before its endpoint {:#04x}",
                            early.offset,
                            d.u8(2)
                        ));
                        class_endpoint(&early, alt);
                    }
                }
            }
            dt::CS_ENDPOINT if d.len() >= 4 && d.u8(2) == 0x01 => {
                if let (Scope::Streaming(f, s, a), Some(config)) = (&scope, device.configurations.last_mut()) {
                    let alt = &mut config.functions[*f].streams[*s].alt_settings[*a];
                    if last_endpoint_is_data {
                        class_endpoint(d, alt);
                    } else if alt.data_endpoint.is_none() {
                        early_class_endpoint = Some(*d);
                    }
                }
            }
            dt::DEVICE if d.len() >= 18 => {
                notes.push(format!("second device descriptor at byte {}, ignored", d.offset));
            }
            dt::DEVICE | dt::CONFIGURATION | dt::INTERFACE | dt::ENDPOINT => {
                notes.push(format!(
                    "descriptor of type {:#04x} at byte {} is too short ({} bytes), skipped",
                    d.kind(),
                    d.offset,
                    d.len()
                ));
                if d.kind() == dt::INTERFACE {
                    scope = Scope::None;
                }
            }
            _ => {}
        }
    }
    if !seen_device {
        notes.push("no device descriptor".to_string());
    }
    device.notes = notes;
    Ok(device)
}

fn interface(
    d: &RawDescriptor<'_>,
    config: &mut Configuration,
    associations: &[(u8, u8, u8)],
    notes: &mut Vec<String>,
) -> Scope {
    let number = d.u8(2);
    let alternate = d.u8(3);
    let (class, subclass, protocol) = (d.u8(5), d.u8(6), d.u8(7));
    if class != CLASS_AUDIO || !matches!(subclass, SUBCLASS_CONTROL | SUBCLASS_STREAMING) {
        if !config.other_interfaces.iter().any(|i| i.number == number) {
            config.other_interfaces.push(OtherInterface { number, class, subclass, protocol });
        }
        return Scope::None;
    }
    let Some(version) = UacVersion::from_protocol(protocol) else {
        notes.push(format!("audio interface {number} has unknown protocol {protocol:#04x}, skipped"));
        return Scope::None;
    };
    if subclass == SUBCLASS_CONTROL {
        if let Some(index) = config.functions.iter().position(|f| f.control_interface == number) {
            // A second alternate setting of the control interface: nothing new to read.
            let _ = alternate;
            return Scope::Control(index);
        }
        config.functions.push(AudioFunction {
            control_interface: number,
            version,
            adc_version_bcd: 0,
            declared_interfaces: Vec::new(),
            entities: Vec::new(),
            streams: Vec::new(),
        });
        return Scope::Control(config.functions.len() - 1);
    }
    // A streaming interface belongs to the function whose header lists it (UAC1) or whose interface association
    // holds both (UAC2); failing both, to the audio control interface before it.
    let by_header = config.functions.iter().position(|f| f.declared_interfaces.contains(&number));
    let by_association = associations
        .iter()
        .find(|(first, count, class)| {
            *class == CLASS_AUDIO && number >= *first && (number as u16) < *first as u16 + *count as u16
        })
        .and_then(|(first, count, _)| {
            config.functions.iter().position(|f| {
                f.control_interface >= *first && (f.control_interface as u16) < *first as u16 + *count as u16
            })
        });
    let Some(f) = by_header.or(by_association).or(config.functions.len().checked_sub(1)) else {
        notes.push(format!("audio streaming interface {number} has no audio control interface, skipped"));
        return Scope::None;
    };
    let function = &mut config.functions[f];
    let s = match function.streams.iter().position(|s| s.number == number) {
        Some(s) => s,
        None => {
            function.streams.push(StreamingInterface { number, alt_settings: Vec::new() });
            function.streams.len() - 1
        }
    };
    let stream = &mut function.streams[s];
    if stream.alt_settings.iter().any(|a| a.number == alternate) {
        notes.push(format!("interface {number} lists alternate setting {alternate} twice, the second is skipped"));
        return Scope::None;
    }
    stream.alt_settings.push(AltSetting {
        number: alternate,
        version,
        num_endpoints: d.u8(4),
        terminal_link: None,
        format: None,
        data_endpoint: None,
        feedback_endpoint: None,
    });
    Scope::Streaming(f, s, stream.alt_settings.len() - 1)
}

/// The input pins of a unit: `count` IDs starting at `at`, or none when the descriptor is too short for them.
fn pins(d: &RawDescriptor<'_>, at: usize, count: usize) -> Option<Vec<u8>> {
    d.bytes.get(at..at + count).map(<[u8]>::to_vec)
}

fn control_descriptor(d: &RawDescriptor<'_>, function: &mut AudioFunction, notes: &mut Vec<String>) {
    if function.version == UacVersion::V3 {
        return;
    }
    let v2 = function.version == UacVersion::V2;
    let subtype = d.u8(2);
    let len = d.len();
    let short = |notes: &mut Vec<String>| {
        notes.push(format!(
            "audio control descriptor subtype {subtype:#04x} at byte {} is too short ({len} bytes), skipped",
            d.offset
        ));
    };
    let entity = match (subtype, v2) {
        // HEADER
        (0x01, false) => {
            if len < 8 {
                return short(notes);
            }
            function.adc_version_bcd = d.u16(3);
            let count = d.u8(7) as usize;
            function.declared_interfaces = pins(d, 8, count).unwrap_or_default();
            return;
        }
        (0x01, true) => {
            if len < 5 {
                return short(notes);
            }
            function.adc_version_bcd = d.u16(3);
            return;
        }
        // INPUT_TERMINAL
        (0x02, false) if len >= 12 => Entity::InputTerminal {
            id: d.u8(3),
            terminal_type: d.u16(4),
            assoc_terminal: d.u8(6),
            clock: None,
            channels: d.u8(7),
            channel_config: d.u16(8) as u32,
        },
        (0x02, true) if len >= 17 => Entity::InputTerminal {
            id: d.u8(3),
            terminal_type: d.u16(4),
            assoc_terminal: d.u8(6),
            clock: Some(d.u8(7)),
            channels: d.u8(8),
            channel_config: d.u32(9),
        },
        // OUTPUT_TERMINAL
        (0x03, false) if len >= 9 => Entity::OutputTerminal {
            id: d.u8(3),
            terminal_type: d.u16(4),
            assoc_terminal: d.u8(6),
            source: d.u8(7),
            clock: None,
        },
        (0x03, true) if len >= 12 => Entity::OutputTerminal {
            id: d.u8(3),
            terminal_type: d.u16(4),
            assoc_terminal: d.u8(6),
            source: d.u8(7),
            clock: Some(d.u8(8)),
        },
        // MIXER_UNIT and SELECTOR_UNIT: bUnitID, bNrInPins, baSourceID in both releases.
        (0x04 | 0x05, _) if len >= 5 => {
            let Some(sources) = pins(d, 5, d.u8(4) as usize) else { return short(notes) };
            if subtype == 0x04 {
                Entity::MixerUnit { id: d.u8(3), sources }
            } else {
                Entity::SelectorUnit { id: d.u8(3), sources }
            }
        }
        // FEATURE_UNIT
        (0x06, false) if len >= 7 => {
            let size = d.u8(5) as usize;
            if size == 0 {
                Entity::FeatureUnit { id: d.u8(3), source: d.u8(4), controls: Vec::new() }
            } else {
                // bLength = 7 + (channels + 1) * bControlSize; the last byte is iFeature.
                let controls = d.bytes[6..len - 1]
                    .chunks_exact(size)
                    .map(|c| c.iter().take(4).rev().fold(0u32, |acc, b| acc << 8 | *b as u32))
                    .collect();
                Entity::FeatureUnit { id: d.u8(3), source: d.u8(4), controls }
            }
        }
        (0x06, true) if len >= 6 => {
            // bLength = 6 + (channels + 1) * 4; the last byte is iFeature.
            let controls = d.bytes[5..len - 1]
                .chunks_exact(4)
                .map(|c| u32::from_le_bytes([c[0], c[1], c[2], c[3]]))
                .collect();
            Entity::FeatureUnit { id: d.u8(3), source: d.u8(4), controls }
        }
        // UAC1 PROCESSING_UNIT (7) and EXTENSION_UNIT (8); UAC2 PROCESSING_UNIT (8) and EXTENSION_UNIT (9):
        // bUnitID, a 16-bit type, bNrInPins, baSourceID.
        (0x07 | 0x08, false) | (0x08 | 0x09, true) if len >= 7 => {
            let Some(sources) = pins(d, 7, d.u8(6) as usize) else { return short(notes) };
            Entity::OtherUnit { id: d.u8(3), subtype, sources }
        }
        // UAC2 EFFECT_UNIT: bUnitID, wEffectType, bSourceID.
        (0x07, true) if len >= 7 => Entity::OtherUnit { id: d.u8(3), subtype, sources: vec![d.u8(6)] },
        // UAC2 SAMPLE_RATE_CONVERTER: bUnitID, bSourceID, two clock IDs.
        (0x0d, true) if len >= 7 => Entity::OtherUnit { id: d.u8(3), subtype, sources: vec![d.u8(4)] },
        // UAC2 CLOCK_SOURCE
        (0x0a, true) if len >= 7 => {
            Entity::ClockSource { id: d.u8(3), attributes: d.u8(4), controls: d.u8(5), assoc_terminal: d.u8(6) }
        }
        // UAC2 CLOCK_SELECTOR: bClockID, bNrInPins, baCSourceID, bmControls.
        (0x0b, true) if len >= 5 => {
            let count = d.u8(4) as usize;
            let Some(sources) = pins(d, 5, count) else { return short(notes) };
            let controls = d.bytes.get(5 + count).copied().unwrap_or(0);
            Entity::ClockSelector { id: d.u8(3), sources, controls }
        }
        // UAC2 CLOCK_MULTIPLIER
        (0x0c, true) if len >= 6 => Entity::ClockMultiplier { id: d.u8(3), source: d.u8(4), controls: d.u8(5) },
        (0x02..=0x08, false) | (0x02..=0x0d, true) => return short(notes),
        _ => return,
    };
    if function.entities.iter().any(|e| e.id() == entity.id()) {
        notes.push(format!("entity ID {} is used twice in audio control interface {}", entity.id(), function.control_interface));
        return;
    }
    function.entities.push(entity);
}

fn streaming_descriptor(d: &RawDescriptor<'_>, alt: &mut AltSetting, notes: &mut Vec<String>) {
    let subtype = d.u8(2);
    let len = d.len();
    match (alt.version, subtype) {
        // AS_GENERAL: bTerminalLink, bDelay, wFormatTag.
        (UacVersion::V1, 0x01) if len >= 7 => {
            alt.terminal_link = Some(d.u8(3));
            let tag = d.u16(5);
            let format = alt.format.get_or_insert_with(empty_format);
            format.raw_format = tag as u32;
            format.encoding = match tag {
                0x0001 => Encoding::Pcm,
                0x0002 => Encoding::Pcm8,
                0x0003 => Encoding::IeeeFloat,
                _ => Encoding::Other,
            };
        }
        // FORMAT_TYPE, Type I: bNrChannels, bSubframeSize, bBitResolution, bSamFreqType, then the rates.
        (UacVersion::V1, 0x02) if len >= 8 => {
            let format = alt.format.get_or_insert_with(empty_format);
            format.format_type = d.u8(3);
            if format.format_type != 1 {
                return;
            }
            format.channels = d.u8(4);
            format.subslot_bytes = d.u8(5);
            format.bit_resolution = d.u8(6);
            let count = d.u8(7) as usize;
            format.rates = if count == 0 {
                if len >= 14 {
                    RateList::Continuous { min: d.u24(8), max: d.u24(11) }
                } else {
                    notes.push(format!("format descriptor at byte {} has a continuous rate and no range", d.offset));
                    RateList::Unknown
                }
            } else {
                // A count larger than the descriptor holds: take the rates that are there.
                let listed: Vec<u32> = d.bytes[8..].chunks_exact(3).take(count).map(|c| {
                    u32::from_le_bytes([c[0], c[1], c[2], 0])
                }).collect();
                if listed.len() < count {
                    notes.push(format!(
                        "format descriptor at byte {} announces {count} rates and holds {}",
                        d.offset,
                        listed.len()
                    ));
                }
                RateList::Discrete(listed)
            };
        }
        // AS_GENERAL: bTerminalLink, bmControls, bFormatType, bmFormats, bNrChannels, bmChannelConfig.
        (UacVersion::V2, 0x01) if len >= 16 => {
            alt.terminal_link = Some(d.u8(3));
            let formats = d.u32(6);
            let format = alt.format.get_or_insert_with(empty_format);
            format.format_type = d.u8(5);
            format.raw_format = formats;
            // The bits of bmFormats mean these encodings in Type I only (in Type III bit 0 is AC-3, and so on).
            // RAW_DATA first: a DSD setting that also sets the PCM bit must not be taken for PCM.
            format.encoding = if format.format_type != 1 {
                Encoding::Other
            } else if formats & 0x8000_0000 != 0 {
                Encoding::RawData
            } else if formats & 0x1 != 0 {
                Encoding::Pcm
            } else if formats & 0x2 != 0 {
                Encoding::Pcm8
            } else if formats & 0x4 != 0 {
                Encoding::IeeeFloat
            } else {
                Encoding::Other
            };
            format.channels = d.u8(10);
            format.channel_config = d.u32(11);
            format.rates = RateList::FromClock;
        }
        // FORMAT_TYPE, Type I: bSubslotSize, bBitResolution.
        (UacVersion::V2, 0x02) if len >= 6 => {
            let format = alt.format.get_or_insert_with(empty_format);
            if d.u8(3) != 1 {
                format.format_type = d.u8(3);
                return;
            }
            format.subslot_bytes = d.u8(4);
            format.bit_resolution = d.u8(5);
        }
        (UacVersion::V1 | UacVersion::V2, 0x01 | 0x02) => notes.push(format!(
            "audio streaming descriptor subtype {subtype:#04x} at byte {} is too short ({len} bytes), skipped",
            d.offset
        )),
        _ => {}
    }
}

fn empty_format() -> StreamFormat {
    StreamFormat {
        format_type: 0,
        encoding: Encoding::Other,
        raw_format: 0,
        channels: 0,
        channel_config: 0,
        subslot_bytes: 0,
        bit_resolution: 0,
        rates: RateList::Unknown,
    }
}

/// Reads an endpoint of a streaming alternate setting. True when it became the setting's data endpoint.
fn endpoint(d: &RawDescriptor<'_>, alt: &mut AltSetting, notes: &mut Vec<String>) -> bool {
    if alt.version == UacVersion::V3 {
        return false;
    }
    let address = d.u8(2);
    let attributes = d.u8(3);
    if attributes & 0x03 != 0x01 {
        // Not isochronous: an interrupt endpoint has no part in streaming.
        return false;
    }
    let max_packet_raw = d.u16(4);
    let interval = d.u8(6);
    let refresh = (d.len() >= 9).then(|| d.u8(7));
    let synch_address = (d.len() >= 9).then(|| d.u8(8));
    let sync = match attributes >> 2 & 3 {
        0 => SyncType::None,
        1 => SyncType::Asynchronous,
        2 => SyncType::Adaptive,
        _ => SyncType::Synchronous,
    };
    let usage = match attributes >> 4 & 3 {
        0 => UsageType::Data,
        1 => UsageType::Feedback,
        2 => UsageType::ImplicitFeedback,
        _ => UsageType::Reserved,
    };
    // A feedback endpoint says so in its usage bits (UAC2, and USB 2.0 devices speaking UAC1), or is the endpoint the
    // data endpoint names in bSynchAddress (UAC1), and always runs against the data direction.
    let is_feedback = match &alt.data_endpoint {
        Some(data) => {
            (address ^ data.address) & 0x80 != 0
                && (usage == UsageType::Feedback || data.synch_address == Some(address))
        }
        None => usage == UsageType::Feedback,
    };
    if is_feedback {
        if alt.feedback_endpoint.is_none() {
            alt.feedback_endpoint = Some(FeedbackEndpoint { address, max_packet_raw, interval, refresh });
        }
        return false;
    }
    if alt.data_endpoint.is_some() {
        notes.push(format!(
            "alternate setting {} has a second isochronous data endpoint {address:#04x}, ignored",
            alt.number
        ));
        return false;
    }
    alt.data_endpoint = Some(DataEndpoint {
        address,
        sync,
        usage,
        max_packet_raw,
        interval,
        refresh,
        synch_address,
        sampling_frequency_control: false,
        pitch_control: false,
        max_packets_only: false,
        lock_delay_units: 0,
        lock_delay: 0,
    });
    true
}

/// The class-specific descriptor (EP_GENERAL) of the data endpoint.
fn class_endpoint(d: &RawDescriptor<'_>, alt: &mut AltSetting) {
    let version = alt.version;
    let Some(ep) = alt.data_endpoint.as_mut() else { return };
    let attributes = d.u8(3);
    ep.max_packets_only = attributes & 0x80 != 0;
    match version {
        // bmAttributes, bLockDelayUnits, wLockDelay.
        UacVersion::V1 => {
            ep.sampling_frequency_control = attributes & 0x01 != 0;
            ep.pitch_control = attributes & 0x02 != 0;
            if d.len() >= 7 {
                ep.lock_delay_units = d.u8(4);
                ep.lock_delay = d.u16(5);
            }
        }
        // bmAttributes, bmControls, bLockDelayUnits, wLockDelay.
        UacVersion::V2 => {
            if d.len() >= 8 {
                ep.pitch_control = ControlAccess::from_pair(d.u8(4) as u32).writable();
                ep.lock_delay_units = d.u8(5);
                ep.lock_delay = d.u16(6);
            }
        }
        UacVersion::V3 => {}
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A minimal UAC1 device: one control interface, one stereo 16-bit stream at 44.1 and 48 kHz with an adaptive
    /// endpoint that has a sampling frequency control.
    pub(crate) fn uac1_minimal() -> Vec<u8> {
        let mut raw = vec![
            18, 1, 0x10, 0x01, 0, 0, 0, 8, 0x8c, 0x0d, 0x0e, 0x01, 0x00, 0x01, 1, 2, 0, 1, // device
            9, 2, 0, 0, 2, 1, 0, 0x80, 50, // configuration (total length patched below)
            9, 4, 0, 0, 0, 1, 1, 0, 0, // AC interface 0
            9, 0x24, 1, 0x00, 0x01, 40, 0, 1, 1, // header, bcdADC 1.00, one streaming interface: 1
            12, 0x24, 2, 1, 0x01, 0x01, 0, 2, 0x03, 0x00, 0, 0, // IT 1, USB streaming, 2 channels
            10, 0x24, 6, 2, 1, 1, 0x01, 0x02, 0x02, 0, // FU 2 from 1: master mute, volume on channels 1 and 2
            9, 0x24, 3, 3, 0x02, 0x03, 0, 2, 0, // OT 3, headphones, from FU 2
            9, 4, 1, 0, 0, 1, 2, 0, 0, // AS interface 1 alt 0
            9, 4, 1, 1, 1, 1, 2, 0, 0, // AS interface 1 alt 1
            7, 0x24, 1, 1, 1, 0x01, 0x00, // AS general: terminal 1, PCM
            14, 0x24, 2, 1, 2, 2, 16, 2, 0x44, 0xac, 0x00, 0x80, 0xbb, 0x00, // format: 2 ch, 2 bytes, 16 bits, 2 rates
            9, 5, 0x01, 0x09, 0xc8, 0x00, 1, 0, 0, // EP 1 OUT, iso adaptive, 200 bytes
            7, 0x25, 1, 0x01, 0, 0, 0, // class endpoint: sampling frequency control
        ];
        let total = (raw.len() - 18) as u16;
        raw[20..22].copy_from_slice(&total.to_le_bytes());
        raw
    }

    #[test]
    fn reads_a_uac1_function_with_its_stream() {
        let device = parse(&uac1_minimal()).unwrap();
        assert!(device.notes.is_empty(), "{:?}", device.notes);
        assert_eq!((device.vendor_id, device.product_id), (0x0d8c, 0x010e));
        assert_eq!(device.usb_version_bcd, 0x0110);
        assert_eq!(device.configurations.len(), 1);
        let config = &device.configurations[0];
        assert_eq!(config.value, 1);
        assert_eq!(config.total_length as usize, uac1_minimal().len() - 18);
        let function = &config.functions[0];
        assert_eq!(function.version, UacVersion::V1);
        assert_eq!(function.adc_version_bcd, 0x0100);
        assert_eq!(function.declared_interfaces, [1]);
        assert_eq!(function.entities.len(), 3);
        let unit = function.entity(2).unwrap();
        assert_eq!(unit.audio_sources(), [1]);
        assert_eq!(unit.feature_control(UacVersion::V1, 0, FeatureControl::Mute), ControlAccess::ReadWrite);
        assert_eq!(unit.feature_control(UacVersion::V1, 0, FeatureControl::Volume), ControlAccess::Absent);
        assert_eq!(unit.feature_control(UacVersion::V1, 1, FeatureControl::Volume), ControlAccess::ReadWrite);
        assert_eq!(unit.feature_control(UacVersion::V1, 2, FeatureControl::Volume), ControlAccess::ReadWrite);
        assert_eq!(unit.feature_control(UacVersion::V1, 3, FeatureControl::Volume), ControlAccess::Absent);

        let stream = function.stream(1).unwrap();
        assert_eq!(stream.alt_settings.len(), 2);
        assert!(stream.alt(0).unwrap().data_endpoint.is_none());
        let alt = stream.alt(1).unwrap();
        assert!(alt.is_playback());
        assert_eq!(alt.terminal_link, Some(1));
        let format = alt.format.as_ref().unwrap();
        assert_eq!(format.encoding, Encoding::Pcm);
        assert_eq!((format.channels, format.subslot_bytes, format.bit_resolution), (2, 2, 16));
        assert_eq!(format.rates, RateList::Discrete(vec![44100, 48000]));
        let ep = alt.data_endpoint.unwrap();
        assert_eq!(ep.address, 0x01);
        assert_eq!(ep.sync, SyncType::Adaptive);
        assert_eq!(ep.max_packet_bytes(), 200);
        assert_eq!(ep.interval, 1);
        assert!(ep.sampling_frequency_control);
        assert!(alt.feedback_endpoint.is_none());
    }

    #[test]
    fn a_uac1_continuous_rate_is_a_range() {
        let mut raw = uac1_minimal();
        // Replace the 14-byte discrete format descriptor by a continuous one of the same length.
        let at = raw.windows(4).position(|w| w == [14, 0x24, 2, 1]).unwrap();
        raw[at + 7] = 0;
        raw[at + 8..at + 14].copy_from_slice(&[0x40, 0x1f, 0x00, 0x80, 0xbb, 0x00]);
        let device = parse(&raw).unwrap();
        let format = device.configurations[0].functions[0].streams[0].alt(1).unwrap().format.clone().unwrap();
        assert_eq!(format.rates, RateList::Continuous { min: 8000, max: 48000 });
    }

    #[test]
    fn high_bandwidth_packet_sizes_count_every_transaction() {
        assert_eq!(max_packet_bytes(0x0400), 1024);
        assert_eq!(max_packet_bytes(0x0c00), 2048);
        assert_eq!(max_packet_bytes(0x1400), 3072);
        assert_eq!(max_packet_bytes(0x00c4), 196);
    }

    #[test]
    fn a_broken_chain_is_an_error_and_never_a_panic() {
        for raw in [vec![0u8, 4], vec![1], vec![9, 4, 0], vec![255; 18], vec![2, 1, 0]] {
            assert!(parse(&raw).is_err(), "{raw:?}");
        }
        assert!(parse(&[]).unwrap().configurations.is_empty());
    }

    #[test]
    fn every_truncation_and_every_single_byte_change_is_survived() {
        let raw = uac1_minimal();
        for end in 0..raw.len() {
            let _ = parse(&raw[..end]);
        }
        // Any one byte replaced by a few hostile values: an error or a model, never a panic.
        for at in 0..raw.len() {
            for value in [0u8, 1, 2, 3, 7, 0x24, 0x7f, 0xff] {
                let mut changed = raw.clone();
                changed[at] = value;
                let _ = parse(&changed);
            }
        }
    }

    #[test]
    fn short_class_descriptors_are_skipped_with_a_note() {
        let mut raw = uac1_minimal();
        // Cut the feature unit down to 5 bytes and close the gap.
        let at = raw.windows(3).position(|w| w == [10, 0x24, 6]).unwrap();
        raw[at] = 5;
        raw.drain(at + 5..at + 10);
        let device = parse(&raw).unwrap();
        assert!(device.notes.iter().any(|n| n.contains("too short")), "{:?}", device.notes);
        assert!(device.configurations[0].functions[0].entity(2).is_none());
    }

    #[test]
    fn uac3_interfaces_are_listed_and_not_read() {
        let raw = vec![
            18, 1, 0x00, 0x02, 0, 0, 0, 64, 0xd1, 0x18, 0x25, 0x50, 0x00, 0x01, 1, 2, 0, 1, //
            9, 2, 45, 0, 2, 1, 0, 0x80, 50, //
            9, 4, 0, 0, 0, 1, 1, 0x30, 0, // AC, UAC3
            10, 0x24, 1, 0x01, 0, 0, 0, 0, 0, 0, // UAC3 header (not read)
            9, 4, 1, 0, 0, 1, 2, 0x30, 0, //
            9, 4, 1, 1, 1, 1, 2, 0x30, 0, //
            7, 5, 0x01, 0x0d, 0xc0, 0x00, 1, //
        ];
        let device = parse(&raw).unwrap();
        let function = &device.configurations[0].functions[0];
        assert_eq!(function.version, UacVersion::V3);
        assert!(function.entities.is_empty());
        let alt = function.stream(1).unwrap().alt(1).unwrap();
        assert_eq!(alt.version, UacVersion::V3);
        assert!(alt.format.is_none());
        assert!(alt.data_endpoint.is_none());
    }

    #[test]
    fn interfaces_that_are_not_audio_are_listed_once() {
        let mut raw = uac1_minimal();
        raw.extend([9, 4, 2, 0, 1, 3, 0, 0, 0]); // HID interface 2
        raw.extend([7, 5, 0x83, 3, 8, 0, 10]); // its interrupt endpoint
        let device = parse(&raw).unwrap();
        assert_eq!(
            device.configurations[0].other_interfaces,
            [OtherInterface { number: 2, class: 3, subclass: 0, protocol: 0 }]
        );
        // The interrupt endpoint did not land in the audio stream.
        assert!(device.configurations[0].functions[0].stream(1).unwrap().alt(1).unwrap().feedback_endpoint.is_none());
    }
}
