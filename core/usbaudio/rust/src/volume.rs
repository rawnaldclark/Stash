//! The DAC's own volume control, and the hearing-safety rule built on it.
//!
//! This driver bypasses Android's volume entirely: what it sends is what the DAC plays, at whatever level the DAC's
//! amplifier is set to. The only volume left is the DAC's own, a Feature Unit in the audio path between the stream's
//! terminal and the output terminal, set with control requests in steps of 1/256 dB. Android, which does its volume
//! in software, usually leaves that control at maximum.
//!
//! So the facts the app must know before it plays a note are here: whether this DAC has a volume control the host
//! can set ([`VolumeTopology`], [`HardwareVolume`]), and what a start is allowed to look like when it has one and
//! when it has none ([`SafetyFacts`], [`StartVolume`], [`check_start`]). What the app shows the user about it is
//! not decided here.

use crate::clock::request;
use crate::descriptor::{AudioFunction, Entity, FeatureControl, UacVersion};
use crate::error::{Error, Result, TransportError};
use crate::transport::{CONTROL_TIMEOUT, Setup, UsbTransport, get_exact, request_type, set};

/// Volume values are signed 16-bit, in 1/256 dB (UAC1 5.2.2.4.3.2, UAC2 5.2.5.7.2).
pub const DB: i16 = 256;
/// The CUR value that means silence (negative infinity).
pub const SILENCE: i16 = i16::MIN;

/// The first start on a DAC with a volume control, when the app has no level of its own for it yet: the DAC is put
/// at this level or lower. Quiet on purpose: sensitive in-ear monitors on a desktop amplifier at 0 dB are dangerous.
pub const FIRST_START_CEILING: i16 = -40 * DB;
/// The first start on a DAC without a volume control: the software gain to begin at, in dB.
pub const FIRST_START_SOFTWARE_DB: f64 = -30.0;
/// Every start fades in over this long.
pub const RAMP_MS: u32 = 50;

/// A Feature Unit that controls the volume of one output path.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct VolumeTarget {
    pub unit: u8,
    /// The channels whose volume is set: `[0]` when the unit has a master volume, otherwise every logical channel.
    pub volume_channels: Vec<u8>,
    /// The channels whose mute is set, chosen the same way. Empty when the unit cannot mute.
    pub mute_channels: Vec<u8>,
}

/// One way from the stream's terminal to an output terminal.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct OutputPath {
    pub output_terminal: u8,
    /// 0x0301 speaker, 0x0302 headphones, 0x0603 line out, ... (UAC Terminal Types).
    pub terminal_type: u16,
    /// The volume control on this path that is nearest to the output, if the path has one the host can set.
    pub target: Option<VolumeTarget>,
}

/// Where the stream's audio goes inside the device, and what controls its level on the way.
#[derive(Clone, Debug, PartialEq, Eq, Default)]
pub struct VolumeTopology {
    pub paths: Vec<OutputPath>,
    /// Every mute on these paths the host can set, as (unit, channel), in units without a volume too.
    pub mutes: Vec<(u8, u8)>,
}

impl VolumeTopology {
    /// Follows the audio from the terminal a stream is linked to (`terminal_link`) to every output terminal it
    /// reaches. Capture paths (which end in a USB streaming output terminal) are not volume paths and are left out.
    pub fn of(function: &AudioFunction, terminal_link: u8) -> Self {
        let mut paths = Vec::new();
        let mut mutes = Vec::new();
        for entity in &function.entities {
            let Entity::OutputTerminal { id, terminal_type, .. } = entity else { continue };
            if terminal_type >> 8 == 0x01 {
                continue;
            }
            let mut units = Vec::new();
            let mut visited = vec![*id];
            if !reaches(function, *id, terminal_link, &mut visited, &mut units) {
                continue;
            }
            // `units` runs from the stream's terminal towards the output: the last volume control wins.
            let target = units.iter().rev().find_map(|unit| volume_target(function, *unit));
            paths.push(OutputPath { output_terminal: *id, terminal_type: *terminal_type, target });
            for unit in units {
                let Some(entity @ Entity::FeatureUnit { controls, .. }) = function.entity(unit) else { continue };
                let writable = |c: &u8| entity.feature_control(function.version, *c, FeatureControl::Mute).writable();
                for channel in (0..controls.len() as u8).filter(writable) {
                    if !mutes.contains(&(unit, channel)) {
                        mutes.push((unit, channel));
                    }
                }
            }
        }
        Self { paths, mutes }
    }

    /// The controls that together set the level of everything the stream reaches: one per output path. `None` when
    /// the stream reaches no output, or reaches one with no control on the way: the device then has no hardware
    /// volume as far as safety is concerned, because part of its output cannot be turned down.
    pub fn targets(&self) -> Option<Vec<VolumeTarget>> {
        if self.paths.is_empty() {
            return None;
        }
        let mut targets: Vec<VolumeTarget> = Vec::new();
        for path in &self.paths {
            let target = path.target.as_ref()?;
            if !targets.contains(target) {
                targets.push(target.clone());
            }
        }
        Some(targets)
    }
}

/// Depth-first, upstream from `from`: true when `to` is reached; `units` then holds the entities strictly between,
/// nearest to `to` first.
fn reaches(function: &AudioFunction, from: u8, to: u8, visited: &mut Vec<u8>, units: &mut Vec<u8>) -> bool {
    let Some(entity) = function.entity(from) else { return false };
    for source in entity.audio_sources() {
        if *source == to {
            return true;
        }
        if visited.contains(source) {
            continue;
        }
        visited.push(*source);
        if reaches(function, *source, to, visited, units) {
            units.push(*source);
            return true;
        }
    }
    false
}

fn volume_target(function: &AudioFunction, unit: u8) -> Option<VolumeTarget> {
    let entity = function.entity(unit)?;
    let Entity::FeatureUnit { controls, .. } = entity else { return None };
    let channels = controls.len().saturating_sub(1) as u8;
    let pick = |control| {
        if entity.feature_control(function.version, 0, control).writable() {
            vec![0]
        } else if channels > 0
            && (1..=channels).all(|c| entity.feature_control(function.version, c, control).writable())
        {
            (1..=channels).collect()
        } else {
            Vec::new()
        }
    };
    let volume_channels = pick(FeatureControl::Volume);
    if volume_channels.is_empty() {
        return None;
    }
    Some(VolumeTarget { unit, volume_channels, mute_channels: pick(FeatureControl::Mute) })
}

/// The range of the hardware volume, over all the channels it sets.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct VolumeRange {
    /// The quietest level every channel reaches, in 1/256 dB.
    pub min: i16,
    /// The loudest level every channel reaches, capped at 0 dB when the range crosses it: gain above 0 dB is
    /// amplification by the DAC, and is not offered.
    pub max: i16,
    /// The step, at least 1.
    pub res: u16,
}

impl VolumeRange {
    /// The level the device will be put at for a request of `value`: inside the range, on a step, never louder.
    pub fn quantise(&self, value: i16) -> i16 {
        let value = value.clamp(self.min, self.max) as i32;
        let steps = (value - self.min as i32) / self.res as i32;
        (self.min as i32 + steps * self.res as i32) as i16
    }

    /// The loudest level a first start may use: [`FIRST_START_CEILING`], and as far below the loudest level this DAC
    /// has. The figures are the DAC's own word, and what a start needs is a level far below its full volume, whatever
    /// number the DAC gives that.
    pub fn first_start_ceiling(&self) -> i16 {
        let below_max = (self.max as i32 + FIRST_START_CEILING as i32).max(i16::MIN as i32) as i16;
        FIRST_START_CEILING.min(below_max)
    }
}

/// A GET request, asked up to three times: a DAC in the middle of a change of format may refuse once, and what these
/// requests are for is not worth less of a control. One left unanswered took its whole time over it: that is asked again
/// only when `patient`, once, and not while the music is waiting.
fn ask<T: UsbTransport + ?Sized>(
    t: &mut T,
    setup: Setup,
    data: &mut [u8],
    patient: bool,
) -> std::result::Result<(), TransportError> {
    let started = std::time::Instant::now();
    let mut unanswered = 0;
    let mut last = TransportError::ShortReply;
    for _ in 0..3 {
        match get_exact(t, setup, data) {
            Ok(()) => return Ok(()),
            Err(TransportError::Disconnected) => return Err(TransportError::Disconnected),
            Err(e) => last = e,
        }
        unanswered += (last == TransportError::Timeout) as u32;
        if unanswered > patient as u32 || (!patient && started.elapsed() >= CONTROL_TIMEOUT / 4) {
            break;
        }
    }
    Err(last)
}

/// The requests that read the mute of a unit on one channel, and that set it.
pub fn mute_requests(function: &AudioFunction, unit: u8, channel: u8) -> (Setup, Setup) {
    let (get, set) = match function.version {
        UacVersion::V1 => (request::UAC1_GET_CUR, request::UAC1_SET_CUR),
        _ => (request::CUR, request::CUR),
    };
    let setup = |request_type, request| Setup {
        request_type,
        request,
        value: (FeatureControl::Mute.selector() as u16) << 8 | channel as u16,
        index: (unit as u16) << 8 | function.control_interface as u16,
    };
    (setup(request_type::CLASS_INTERFACE_IN, get), setup(request_type::CLASS_INTERFACE_OUT, set))
}

/// The DAC's volume control, opened: its range is known and its level can be set.
#[derive(Clone, Debug)]
pub struct HardwareVolume {
    control_interface: u8,
    version: UacVersion,
    targets: Vec<VolumeTarget>,
    range: VolumeRange,
    /// The loudest channel, as last read from the device.
    current: i16,
    at_open: i16,
    /// The request that puts each channel back at the level it was found at, and that level.
    found: Vec<(Setup, i16)>,
}

impl HardwareVolume {
    /// Reads the range and the current level of every channel of every target. Fails when a control does not answer
    /// or its range is impossible: a volume that cannot be read cannot be trusted with anybody's hearing.
    ///
    /// Also fails when the DAC's loudest level is at or below [`FIRST_START_CEILING`]. No DAC is that quiet at full
    /// volume: such a control counts steps in the wrong place on the scale (a USB-C adapter was found whose 256 steps
    /// run from "-128 dB" to "-127 dB", the last one being full volume), so its levels say nothing about loudness.
    pub fn open<T: UsbTransport + ?Sized>(
        t: &mut T,
        function: &AudioFunction,
        targets: Vec<VolumeTarget>,
    ) -> Result<Self> {
        if targets.is_empty() {
            return Err(Error::Volume("the device has no volume control on its output path".into()));
        }
        let mut volume = Self {
            control_interface: function.control_interface,
            version: function.version,
            targets,
            range: VolumeRange { min: i16::MIN, max: i16::MAX, res: 1 },
            current: SILENCE,
            at_open: SILENCE,
            found: Vec::new(),
        };
        let (mut min, mut max, mut res) = (i16::MIN, i16::MAX, 1u16);
        for target in volume.targets.clone() {
            for channel in &target.volume_channels {
                let (lo, hi, step) = volume
                    .read_range(t, target.unit, *channel)
                    .map_err(|e| Error::Volume(format!("volume range of unit {}: {e}", target.unit)))?;
                if lo >= hi {
                    return Err(Error::Volume(format!(
                        "unit {} reports an impossible volume range ({lo} to {hi})",
                        target.unit
                    )));
                }
                min = min.max(lo);
                max = max.min(hi);
                res = res.max(step);
            }
        }
        if max > 0 && min < 0 {
            max = 0;
        }
        if min >= max {
            return Err(Error::Volume("the channels' volume ranges do not overlap".into()));
        }
        if max <= FIRST_START_CEILING {
            let db = |level: i16| level as f64 / DB as f64;
            return Err(Error::Volume(format!(
                "the DAC calls its loudest level {:.1} dB (range {:.1} to {:.1} dB): its volume figures cannot be believed",
                db(max),
                db(min),
                db(max)
            )));
        }
        volume.range = VolumeRange { min, max, res };
        for target in volume.targets.clone() {
            for channel in &target.volume_channels {
                let level = volume.read_channel(t, target.unit, *channel, true)?;
                let put_back =
                    volume.setup(false, volume.cur_request(false), FeatureControl::Volume, target.unit, *channel);
                volume.found.push((put_back, level));
                volume.current = volume.current.max(level);
            }
        }
        volume.at_open = volume.current;
        Ok(volume)
    }

    fn setup(&self, input: bool, request: u8, control: FeatureControl, unit: u8, channel: u8) -> Setup {
        Setup {
            request_type: if input { request_type::CLASS_INTERFACE_IN } else { request_type::CLASS_INTERFACE_OUT },
            request,
            value: (control.selector() as u16) << 8 | channel as u16,
            index: (unit as u16) << 8 | self.control_interface as u16,
        }
    }

    fn read_range<T: UsbTransport + ?Sized>(
        &self,
        t: &mut T,
        unit: u8,
        channel: u8,
    ) -> std::result::Result<(i16, i16, u16), TransportError> {
        let word = |b: &[u8]| i16::from_le_bytes([b[0], b[1]]);
        if self.version == UacVersion::V1 {
            let setup = |request| self.setup(true, request, FeatureControl::Volume, unit, channel);
            let (mut lo, mut hi, mut step) = ([0u8; 2], [0u8; 2], [0u8; 2]);
            ask(t, setup(request::UAC1_GET_MIN), &mut lo, true)?;
            ask(t, setup(request::UAC1_GET_MAX), &mut hi, true)?;
            // Devices that do not implement GET_RES are common: a step of 1 then.
            let step = get_exact(t, setup(request::UAC1_GET_RES), &mut step).map_or(1, |()| word(&step));
            let (lo, hi) = (word(&lo), word(&hi));
            return Ok((lo, hi, step.max(1) as u16));
        }
        // UAC2 RANGE for a 2-byte control: a count, then MIN, MAX and RES of 2 bytes each.
        let setup = self.setup(true, request::RANGE, FeatureControl::Volume, unit, channel);
        let mut count = [0u8; 2];
        ask(t, setup, &mut count, true)?;
        let count = u16::from_le_bytes(count) as usize;
        if count == 0 || count > 64 {
            return Err(TransportError::ShortReply);
        }
        let mut reply = vec![0u8; 2 + 6 * count];
        ask(t, setup, &mut reply, true)?;
        // Several sub-ranges are taken as one range from the lowest minimum to the highest maximum, with the
        // coarsest step.
        let (mut lo, mut hi, mut step) = (i16::MAX, i16::MIN, 1i16);
        for sub in reply[2..].chunks_exact(6) {
            lo = lo.min(word(&sub[..2]));
            hi = hi.max(word(&sub[2..4]));
            step = step.max(word(&sub[4..]));
        }
        Ok((lo, hi, step.max(1) as u16))
    }

    fn cur_request(&self, input: bool) -> u8 {
        match (self.version, input) {
            (UacVersion::V1, true) => request::UAC1_GET_CUR,
            (UacVersion::V1, false) => request::UAC1_SET_CUR,
            _ => request::CUR,
        }
    }

    /// Reads the level back from the device: the loudest of the channels.
    pub fn read<T: UsbTransport + ?Sized>(&mut self, t: &mut T) -> Result<i16> {
        let mut loudest = SILENCE;
        for target in &self.targets {
            for channel in &target.volume_channels {
                loudest = loudest.max(self.read_channel(t, target.unit, *channel, false)?);
            }
        }
        self.current = loudest;
        Ok(loudest)
    }

    fn read_channel<T: UsbTransport + ?Sized>(
        &self,
        t: &mut T,
        unit: u8,
        channel: u8,
        patient: bool,
    ) -> Result<i16> {
        let mut data = [0u8; 2];
        let setup = self.setup(true, self.cur_request(true), FeatureControl::Volume, unit, channel);
        ask(t, setup, &mut data, patient)
            .map_err(|e| Error::Volume(format!("unit {unit} does not report its volume: {e}")))?;
        Ok(i16::from_le_bytes(data))
    }

    /// Puts every channel at `value` (1/256 dB), brought into the range and onto a step, never louder than asked.
    /// The level is read back, and a device that ends up louder than it was told is an error.
    pub fn set<T: UsbTransport + ?Sized>(&mut self, t: &mut T, value: i16) -> Result<i16> {
        let level = self.range.quantise(value);
        for target in &self.targets {
            for channel in &target.volume_channels {
                let setup = self.setup(false, self.cur_request(false), FeatureControl::Volume, target.unit, *channel);
                set(t, setup, &level.to_le_bytes())
                    .map_err(|e| Error::Volume(format!("unit {} refused the volume: {e}", target.unit)))?;
            }
        }
        let now = self.read(t)?;
        if now as i32 > level as i32 + self.range.res as i32 {
            return Err(Error::Volume(format!(
                "the DAC was set to {:.1} dB and reports {:.1} dB",
                level as f64 / DB as f64,
                now as f64 / DB as f64
            )));
        }
        Ok(now)
    }

    pub fn can_mute(&self) -> bool {
        self.targets.iter().all(|t| !t.mute_channels.is_empty())
    }

    pub fn set_mute<T: UsbTransport + ?Sized>(&mut self, t: &mut T, mute: bool) -> Result<()> {
        if !self.can_mute() {
            return Err(Error::Volume("the DAC has no mute control".into()));
        }
        for target in &self.targets {
            for channel in &target.mute_channels {
                let setup = self.setup(false, self.cur_request(false), FeatureControl::Mute, target.unit, *channel);
                set(t, setup, &[mute as u8])
                    .map_err(|e| Error::Volume(format!("unit {} refused the mute: {e}", target.unit)))?;
            }
        }
        Ok(())
    }

    pub fn range(&self) -> VolumeRange {
        self.range
    }

    /// The level last read from the device, 1/256 dB.
    pub fn current(&self) -> i16 {
        self.current
    }

    /// The level the DAC was at when this driver took it over (what Android, or the DAC's own memory, left).
    pub fn at_open(&self) -> i16 {
        self.at_open
    }

    pub fn targets(&self) -> &[VolumeTarget] {
        &self.targets
    }

    /// Every channel as it was found: the request that puts it back, and the level to send with it.
    pub fn found(&self) -> &[(Setup, i16)] {
        &self.found
    }
}

/// What the app needs to know about a DAC's volume before it starts playing.
#[derive(Clone, Debug, PartialEq)]
pub struct SafetyFacts {
    /// The DAC has a volume control this driver can set and read back, on every output the stream reaches.
    pub hardware_volume: bool,
    pub hardware_mute: bool,
    /// The hardware range in dB, when there is one.
    pub range_db: Option<(f64, f64)>,
    pub step_db: Option<f64>,
    /// The level the DAC was found at, in dB.
    pub level_at_open_db: Option<f64>,
    /// When there is no hardware volume: why, for a log.
    pub why_not: Option<String>,
}

impl SafetyFacts {
    pub fn of(volume: std::result::Result<&HardwareVolume, &Error>) -> Self {
        match volume {
            Ok(v) => Self {
                hardware_volume: true,
                hardware_mute: v.can_mute(),
                range_db: Some((v.range.min as f64 / DB as f64, v.range.max as f64 / DB as f64)),
                step_db: Some(v.range.res as f64 / DB as f64),
                level_at_open_db: Some(v.at_open as f64 / DB as f64),
                why_not: None,
            },
            Err(e) => Self {
                hardware_volume: false,
                hardware_mute: false,
                range_db: None,
                step_db: None,
                level_at_open_db: None,
                why_not: Some(e.to_string()),
            },
        }
    }
}

/// How loud a start may be.
#[derive(Clone, Copy, Debug, PartialEq)]
pub enum StartVolume {
    /// Set the DAC's own volume to this level (1/256 dB) before the first sample, and send the song unchanged.
    /// Bit-perfect once the fade-in is over.
    Hardware { level: i16 },
    /// Attenuate in software by `gain_db` (0 or less). Not bit-perfect.
    Software { gain_db: f64 },
    /// Send the song at full scale and touch no volume control. Only for a user who has said, for this DAC, that
    /// its level is set somewhere this driver cannot see (a knob, an amplifier behind a line-out DAC).
    FullScale { user_accepted: bool },
}

impl StartVolume {
    /// What a first start must use on this DAC, when the app holds no level the user chose for it before: the DAC's
    /// own volume at [`VolumeRange::first_start_ceiling`] or lower when it can go that low, otherwise software gain at
    /// [`FIRST_START_SOFTWARE_DB`].
    pub fn first(facts: &SafetyFacts, volume: Option<&HardwareVolume>) -> Self {
        match volume {
            // A volume control whose quietest level is above the ceiling cannot make a first start safe by itself:
            // such a DAC starts like one without a control.
            Some(v) if facts.hardware_volume && v.range.min <= v.range.first_start_ceiling() => {
                // Never louder than the DAC already was, and never louder than the ceiling.
                Self::Hardware { level: v.range.quantise(v.range.first_start_ceiling().min(v.at_open)) }
            }
            _ => Self::Software { gain_db: FIRST_START_SOFTWARE_DB },
        }
    }
}

/// The safety rule. A start is refused when:
///
/// - it asks for the DAC's volume control and the DAC has none;
/// - it asks for software gain above 0 dB, or for exactly 0 dB (full scale by another name) on a DAC without a
///   volume control;
/// - it asks for full scale without the user's explicit acceptance, whether or not the DAC has a volume control
///   (Android leaves most DACs' own volume at maximum, so "do not touch it" means full scale too).
pub fn check_start(facts: &SafetyFacts, start: &StartVolume) -> Result<()> {
    match *start {
        StartVolume::Hardware { .. } if !facts.hardware_volume => {
            Err(Error::Safety("this DAC has no volume control the driver can set".into()))
        }
        StartVolume::Hardware { .. } => Ok(()),
        StartVolume::Software { gain_db } if gain_db.is_nan() || gain_db > 0.0 => {
            Err(Error::Safety("software gain above 0 dB is not offered".into()))
        }
        StartVolume::Software { gain_db } if gain_db == 0.0 && !facts.hardware_volume => Err(Error::Safety(
            "0 dB on a DAC without a volume control is full scale: it needs the user's explicit acceptance".into(),
        )),
        StartVolume::Software { .. } => Ok(()),
        StartVolume::FullScale { user_accepted: true } => Ok(()),
        StartVolume::FullScale { user_accepted: false } => {
            Err(Error::Safety("full-scale output needs the user's explicit acceptance".into()))
        }
    }
}
