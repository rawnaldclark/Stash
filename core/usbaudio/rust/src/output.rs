//! The output itself: takes a DAC over, puts it in a song's format, and keeps its endpoint fed.
//!
//! One thread owns a [`UsbOutput`] and calls [`UsbOutput::pump`] in a loop. Each call tops the endpoint's queue up to
//! [`OutputOptions::transfers_in_flight`] transfers (packet sizes from [`PacketSchedule`], bytes from [`Packer`]),
//! keeps one transfer waiting on the feedback endpoint, and collects what the host has finished. The song arrives
//! through [`PcmSource`], which the pump pulls from. When the source has less than a transfer needs, the pump waits
//! for it as long as enough is queued on the endpoint ([`OutputOptions::underrun_floor`]); below that the rest of
//! the transfer is silence. Old audio is never sent twice. An endpoint nothing comes back from any more is reported
//! ([`Error::Stalled`]): opening the stream again gives it a new queue in the host.
//!
//! The order of things on the device follows the USB Audio specifications and what DACs tolerate: claim, alternate
//! setting 0, clock (UAC2), alternate setting, endpoint rate (UAC1), volume, then data. The clock is never touched
//! while a stream is open.

use crate::clock::{self, RateCheck};
use crate::descriptor::{self, Configuration, UacVersion, UsbDevice};
use crate::error::{Error, Result, TransportError};
use crate::format::{self, Candidate, ClockEntry, ClockTable, Offered, Preferences, SourceFormat};
use crate::pcm::{Packer, SoftwareGain};
use crate::schedule::{Feedback, PacketSchedule};
use crate::transport::{
    CONTROL_TIMEOUT, IsoCompletion, Setup, Speed, TransferStatus, UsbTransport, get_exact, request_type, set, twice,
};
use crate::volume::{self, HardwareVolume, SafetyFacts, StartVolume, VolumeTarget, VolumeTopology};
use std::collections::VecDeque;
use std::time::{Duration, Instant};

/// Where the song comes from. Implemented by the queue the player writes into.
pub trait PcmSource {
    /// Copies whole frames, in the song's own layout, into `dst`; returns the bytes written. Less than `dst.len()`
    /// means there is no more right now.
    fn read(&mut self, dst: &mut [u8]) -> usize;

    /// True when no more audio will ever come: the output plays what it has and reports that it has drained.
    fn ended(&self) -> bool;
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct OutputOptions {
    /// How much audio one transfer carries, in microseconds.
    pub transfer_micros: u32,
    /// Transfers queued on the endpoint at any time. Together with `transfer_micros` this is how long the feeding
    /// thread may be held up before the DAC runs dry, and also the delay between a sample and its sound. A high-speed
    /// DAC gets a shorter queue ([`MAX_PACKETS_QUEUED`]).
    pub transfers_in_flight: usize,
    /// While more transfers than this are still queued, a source that has nothing ready is waited for instead of
    /// being covered with silence: a late producer only becomes an audible underrun once the queue has run this low.
    pub underrun_floor: usize,
    /// Take the audio interfaces away from the kernel's driver (and so from Android's audio system). Without it the
    /// claim fails on any phone that has already set the DAC up.
    pub detach_kernel_driver: bool,
    /// On close, hand the DAC back to the kernel's driver.
    pub reattach_kernel_driver: bool,
    /// Prefer the widest setting over the one closest to the song (see [`crate::format`]).
    pub widest: bool,
    /// Length of the fade-in at every start.
    pub ramp_ms: u32,
    /// How long nothing may come back from an endpoint that has transfers queued before the stream counts as stalled.
    /// Several times what the whole queue takes to play.
    pub stall_ms: u32,
}

/// The most packets queued on one endpoint, whatever [`OutputOptions`] ask for.
///
/// The host controller's ring for an endpoint is made of pieces of 255 packets. While no more than that are queued,
/// the kernel never has to make the ring longer with the stream running, and that is the moment at which high-speed
/// streams were seen to fall silent for good: on a OnePlus 15 every queue of up to 255 packets plays, whatever its
/// shape, and every one of 256 stops. At full speed, with a packet a millisecond, nothing comes near it.
pub const MAX_PACKETS_QUEUED: usize = 240;

/// How the queue on an endpoint is cut up.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Queue {
    packets_per_transfer: usize,
    transfers: usize,
    /// See [`OutputOptions::underrun_floor`].
    floor: usize,
}

impl Queue {
    /// What `options` ask for, or as much of it as [`MAX_PACKETS_QUEUED`] allows: then in transfers half as long, so
    /// that the shorter queue is topped up more often.
    fn new(options: &OutputOptions, interval_micros: u64) -> Self {
        let packets = (options.transfer_micros as u64 / interval_micros).clamp(1, 128) as usize;
        let (transfers, floor) = (options.transfers_in_flight, options.underrun_floor);
        if packets * transfers <= MAX_PACKETS_QUEUED {
            return Self { packets_per_transfer: packets, transfers, floor };
        }
        let packets = packets.div_ceil(2);
        let fit = MAX_PACKETS_QUEUED / packets;
        Self { packets_per_transfer: packets, transfers: fit, floor: fit * floor / transfers }
    }
}

impl Default for OutputOptions {
    fn default() -> Self {
        Self {
            transfer_micros: 4000,
            transfers_in_flight: 12,
            underrun_floor: 6,
            detach_kernel_driver: true,
            reattach_kernel_driver: true,
            widest: false,
            ramp_ms: volume::RAMP_MS,
            stall_ms: 400,
        }
    }
}

/// The format the DAC is in.
#[derive(Clone, Debug, PartialEq)]
pub struct ActiveFormat {
    pub source: SourceFormat,
    pub setting: Candidate,
    /// How sure the driver is that the DAC runs at the song's rate.
    pub rate_check: RateCheck,
}

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
pub struct Stats {
    /// Frames of the song the host reports as sent. The playback position, in frames, since the last
    /// [`UsbOutput::configure`].
    pub frames_played: u64,
    /// Frames of silence sent (before the start, while paused, and in underruns).
    pub silence_frames: u64,
    /// Frames of the song taken from the source and not yet reported as sent (queued on the endpoint, or waiting in
    /// a transfer that is still being filled).
    pub frames_in_flight: u64,
    /// Frames of the song that were queued and thrown away by a flush.
    pub frames_discarded: u64,
    /// Times the source had less than a transfer needed while playing, and the frames of silence that filled in.
    pub underruns: u64,
    pub underrun_frames: u64,
    /// Packets the host could not send.
    pub lost_packets: u64,
    pub transfers_completed: u64,
    pub feedback_reports: u64,
    pub feedback_ignored: u64,
}

/// What one call to [`UsbOutput::pump`] found.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Pumped {
    /// Audio transfers that came back.
    pub completed: usize,
    /// The source has ended and its last frame has been sent.
    pub drained: bool,
}

/// How the bus speed is known.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum SpeedSource {
    /// The host said so.
    Reported,
    /// The host did not say (kernels before 4.13 have no way to ask); taken from whether the device answers a
    /// device qualifier request, which only high-speed capable devices do.
    Inferred,
}

struct InFlight {
    tag: u64,
    music_frames: u64,
    total_frames: u64,
}

struct Active {
    format: ActiveFormat,
    schedule: PacketSchedule,
    packer: Packer,
    volume: std::result::Result<HardwareVolume, Error>,
    queue: Queue,
    /// The transfer being built: its packet lengths (empty when none is laid out yet), its size in frames, and how
    /// many frames of the song are packed into `wire_buf` so far.
    lengths: Vec<u32>,
    transfer_frames: usize,
    filled_frames: usize,
    wire_buf: Vec<u8>,
    source_buf: Vec<u8>,
    in_flight: VecDeque<InFlight>,
    /// A flush had to cancel transfers. They keep their place in the host's ring until new ones have gone through, and
    /// a full queue behind them is too long for it: the setting has to be selected again first.
    cancelled: bool,
    /// The mutes on the way to the outputs: the request that reads each, and the one that sets it.
    mutes: Vec<(Setup, Setup)>,
    /// When an audio transfer last came back, or the first of a new queue was sent.
    sign_of_life: Instant,
    feedback_pending: bool,
    playing: bool,
    /// The source ended and its tail has been queued: nothing more is submitted.
    finished: bool,
    /// Packets in a row that did not get through, for telling a glitch from a DAC that takes nothing.
    failed_packets_in_a_row: u64,
    /// The software gain to return to after a pause.
    gain_db: f64,
}

/// Where giving up on the DAC's own volume control stands (see [`UsbOutput::give_up_hardware_volume`]).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum PutBack {
    No,
    /// Not before the software gain has arrived where it was sent.
    AfterRamp,
    /// Not before every transfer with an earlier tag has left: they were made at the gain before.
    AfterTag(u64),
}

const FEEDBACK_TAG: u64 = u64::MAX;

pub struct UsbOutput<T: UsbTransport> {
    transport: T,
    device: UsbDevice,
    config: usize,
    options: OutputOptions,
    speed: Speed,
    speed_source: SpeedSource,
    clocks: ClockTable,
    clocks_surveyed: bool,
    claimed: Vec<u8>,
    active: Option<Active>,
    stats: Stats,
    next_tag: u64,
    closed: bool,
    /// Each volume channel as it was the first time this output saw it (the request that puts it back, the level),
    /// and whether this output has set any volume since.
    found_volume: Vec<(Setup, i16)>,
    volume_set: bool,
    /// The mutes looked at so far (the requests that read them), and those that were on (the requests that set them).
    seen_mutes: Vec<Setup>,
    found_mutes: Vec<Setup>,
    /// The volume control on the way to the DAC's output as this output knows it: its range, or why it is not used.
    /// Asked for once. A request that fails when a later song changes the format must not change what the listener's
    /// levels stand for: the control would stay where it is and the software gain start all over.
    known_volume: Option<(Vec<VolumeTarget>, std::result::Result<HardwareVolume, Error>)>,
    put_back: PutBack,
}

impl<T: UsbTransport> UsbOutput<T> {
    /// Reads the descriptors, finds the configuration the device is in and the speed it runs at, and takes the audio
    /// control interface of every playback function. From here on Android's audio system no longer has the DAC (with
    /// [`OutputOptions::detach_kernel_driver`]), until [`Self::close`].
    pub fn open(mut transport: T, raw_descriptors: &[u8], options: OutputOptions) -> Result<Self> {
        let device = descriptor::parse(raw_descriptors)?;
        if device.configurations.is_empty() {
            return Err(Error::NoPlayback("the device has no configuration descriptor".into()));
        }
        let mut current = [0u8; 1];
        let get_configuration =
            Setup { request_type: request_type::STANDARD_DEVICE_IN, request: 0x08, value: 0, index: 0 };
        let config = match transport.control_in(get_configuration, &mut current, CONTROL_TIMEOUT) {
            Ok(1) if current[0] != 0 => device.configurations.iter().position(|c| c.value == current[0]).ok_or_else(
                || Error::NoPlayback(format!("the device is in configuration {} and describes none", current[0])),
            )?,
            Ok(1) => return Err(Error::NoPlayback("the device is not configured".into())),
            Err(TransportError::Disconnected) => return Err(TransportError::Disconnected.into()),
            // A device that will not say is in its first configuration, as far as anyone can tell.
            _ => 0,
        };
        let playable = |c: &Configuration| {
            c.functions.iter().any(|f| {
                f.version != UacVersion::V3 && f.streams.iter().any(|s| s.alt_settings.iter().any(|a| a.is_playback()))
            })
        };
        if !playable(&device.configurations[config]) {
            let uac3 = device.configurations[config].functions.iter().any(|f| f.version == UacVersion::V3);
            let elsewhere = device.configurations.iter().find(|c| playable(c)).map(|c| c.value);
            return Err(Error::NoPlayback(match (uac3, elsewhere) {
                (true, Some(value)) => format!(
                    "the device is in a USB Audio Class 3 configuration, which is not supported; \
                     its configuration {value} is one this driver can play on"
                ),
                (true, None) => "the device only speaks USB Audio Class 3, which is not supported".into(),
                (false, _) => "the device has no USB Audio playback stream".into(),
            }));
        }
        let (speed, speed_source) = match transport.speed() {
            Some(speed) => (speed, SpeedSource::Reported),
            None => (infer_speed(&mut transport, &device)?, SpeedSource::Inferred),
        };
        let mut output = Self {
            transport,
            device,
            config,
            options,
            speed,
            speed_source,
            clocks: ClockTable::default(),
            clocks_surveyed: false,
            claimed: Vec::new(),
            active: None,
            stats: Stats::default(),
            next_tag: 1,
            found_volume: Vec::new(),
            volume_set: false,
            seen_mutes: Vec::new(),
            found_mutes: Vec::new(),
            known_volume: None,
            put_back: PutBack::No,
            closed: false,
        };
        let (mut controls, mut streams): (Vec<u8>, Vec<u8>) = Default::default();
        for function in &output.configuration().functions {
            let plays = function.streams.iter().any(|s| s.alt_settings.iter().any(|a| a.is_playback()));
            if function.version != UacVersion::V3 && plays {
                controls.push(function.control_interface);
                streams.extend(function.streams.iter().map(|s| s.number));
            }
        }
        for interface in controls {
            if let Err(e) = output.claim(interface) {
                output.release_all();
                return Err(e);
            }
        }
        // Every streaming interface as well, a microphone's too. The kernel's driver keeps the ones it is not asked for,
        // for the sound card it has just lost, and leaves them out when it sets the DAC up again: a headset's microphone
        // would be gone from Android until the DAC is plugged in again. One that can't be had is no reason not to
        // play; the one a song needs is asked for again when it is set.
        for interface in streams {
            let _ = output.claim(interface);
        }
        Ok(output)
    }

    fn claim(&mut self, interface: u8) -> Result<()> {
        if !self.claimed.contains(&interface) {
            self.transport.claim_interface(interface, self.options.detach_kernel_driver)?;
            self.claimed.push(interface);
        }
        Ok(())
    }

    fn release_all(&mut self) {
        // Streaming interfaces first, then control: the reverse of how they were taken. The kernel's driver is asked
        // back on the control interface only; it takes the function's other interfaces itself.
        let controls: Vec<u8> = self.configuration().functions.iter().map(|f| f.control_interface).collect();
        for interface in std::mem::take(&mut self.claimed).into_iter().rev() {
            let reattach = self.options.reattach_kernel_driver && controls.contains(&interface);
            let _ = self.transport.release_interface(interface, reattach);
        }
    }

    pub fn device(&self) -> &UsbDevice {
        &self.device
    }

    /// The configuration the device is in.
    pub fn configuration(&self) -> &Configuration {
        &self.device.configurations[self.config]
    }

    pub fn speed(&self) -> (Speed, SpeedSource) {
        (self.speed, self.speed_source)
    }

    pub fn transport(&self) -> &T {
        &self.transport
    }

    pub fn transport_mut(&mut self) -> &mut T {
        &mut self.transport
    }

    /// Asks every UAC2 clock behind a playback stream for its rates, once.
    fn survey_clocks(&mut self) {
        if self.clocks_surveyed {
            return;
        }
        self.clocks_surveyed = true;
        let config = &self.device.configurations[self.config];
        for function in config.functions.iter().filter(|f| f.version == UacVersion::V2) {
            for alt in function.streams.iter().flat_map(|s| &s.alt_settings).filter(|a| a.is_playback()) {
                let Some(terminal_clock) = format::terminal_clock(function, alt) else { continue };
                if self.clocks.get(function.control_interface, terminal_clock).is_some() {
                    continue;
                }
                let entry = match clock::resolve(&mut self.transport, function, terminal_clock) {
                    Ok(path) => ClockEntry {
                        control_interface: function.control_interface,
                        terminal_clock,
                        rates: Ok(clock::query(&mut self.transport, function, path.source)),
                        through_multiplier: path.through_multiplier,
                    },
                    Err(e) => ClockEntry {
                        control_interface: function.control_interface,
                        terminal_clock,
                        rates: Err(e.to_string()),
                        through_multiplier: false,
                    },
                };
                self.clocks.insert(entry);
            }
        }
    }

    /// The clocks behind the DAC's playback streams with what each said about its rates when asked (UAC2; a UAC1
    /// device has none, its rates are in its descriptors).
    pub fn clocks(&mut self) -> &ClockTable {
        self.survey_clocks();
        &self.clocks
    }

    /// Every playback setting of the DAC with the rates it runs at, for a settings screen or a log.
    pub fn settings(&mut self) -> Vec<Offered> {
        self.survey_clocks();
        format::playback_settings(self.configuration(), &self.clocks)
    }

    /// Puts the DAC in the format of `source`, or fails with why no setting carries it unchanged
    /// ([`Error::NoFormat`]). Nothing "close" is ever chosen.
    ///
    /// When the stream is already open on a setting that carries `source` at the same rate, nothing is sent to the
    /// device and the stream goes on without a gap, even in the middle of a transfer: that is how two songs of the
    /// same rate follow each other (call it when the first song's source has given its last frame, then pump with
    /// the next song's). Any other change stops the stream first (queued audio is dropped: drain before calling).
    ///
    /// After a change of setting the output sends silence until [`Self::start`].
    pub fn configure(&mut self, source: SourceFormat) -> Result<&ActiveFormat> {
        if self.closed {
            return Err(Error::State("the output is closed"));
        }
        self.survey_clocks();
        // Staying on the open setting saves a restart only while the rate stays: a change of rate stops the stream
        // whatever is chosen, so then the best setting is chosen afresh.
        let keep = self
            .active
            .as_ref()
            .filter(|a| a.format.source.sample_rate == source.sample_rate)
            .map(|a| (a.format.setting.interface, a.format.setting.alt_setting));
        let preferences = Preferences { keep, widest: self.options.widest };
        let candidates = format::choose(self.configuration(), source, self.speed, &self.clocks, preferences)
            .map_err(Error::NoFormat)?;

        // The same setting at the same rate: only the packing changes.
        if let Some(active) = self.active.as_mut()
            && !active.cancelled
            && active.format.source.sample_rate == source.sample_rate
            && Some((candidates[0].interface, candidates[0].alt_setting)) == keep
        {
            let mut packer = Packer::new(source.layout(), candidates[0].wire)?;
            packer.set_gain(active.packer.gain().cloned());
            active.packer = packer;
            // Frames already packed for the transfer being built are in the wire layout, and stay.
            let transfer_frames = active.queue.packets_per_transfer * candidates[0].capacity_frames as usize;
            active.source_buf = vec![0; transfer_frames * source.layout().frame_bytes()];
            active.format.source = source;
            active.format.setting = candidates[0].clone();
            active.finished = false;
            return Ok(&self.active.as_ref().expect("active").format);
        }

        self.stop()?;
        let mut first_error = None;
        // A UAC2 clock is set before any setting is selected: what it refuses, or leaves unanswered, for one of them it
        // would for the others on it, a second or two each time.
        let mut failed_clocks = Vec::new();
        for candidate in candidates {
            let clock = (candidate.control_interface, candidate.terminal_clock);
            if failed_clocks.contains(&clock) {
                continue;
            }
            let has_clock = candidate.version == UacVersion::V2;
            match self.activate(source, candidate) {
                Ok(active) => {
                    self.active = Some(active);
                    self.stats = Stats::default();
                    return Ok(&self.active.as_ref().expect("active").format);
                }
                Err(Error::Transport(TransportError::Disconnected)) => {
                    return Err(TransportError::Disconnected.into());
                }
                Err(e) => {
                    if has_clock && matches!(e, Error::Clock(_)) {
                        failed_clocks.push(clock);
                    }
                    first_error = first_error.or(Some(e));
                }
            }
        }
        Err(first_error.expect("choose returns at least one candidate"))
    }

    fn activate(&mut self, source: SourceFormat, setting: Candidate) -> Result<Active> {
        self.claim(setting.interface)?;
        let function = self.device.configurations[self.config]
            .functions
            .iter()
            .find(|f| f.control_interface == setting.control_interface)
            .expect("a candidate comes from a function of this configuration");
        let t = &mut self.transport;
        // The zero-bandwidth setting first: the clock must not change under an open stream.
        t.set_alt_setting(setting.interface, 0)?;
        let mut rate_check = RateCheck::FixedByDescriptor;
        if setting.version == UacVersion::V2 {
            let clock = setting.terminal_clock.expect("a UAC2 candidate has a clock");
            let entry = self.clocks.get(setting.control_interface, clock).expect("a candidate's clock was surveyed");
            let rates = entry.rates.as_ref().map_err(|e| Error::Clock(e.clone()))?;
            rate_check = clock::set_uac2(t, function, rates, source.sample_rate)?;
        }
        t.set_alt_setting(setting.interface, setting.alt_setting)?;
        let after = (|| {
            if setting.version == UacVersion::V1 {
                rate_check = clock::set_uac1(
                    t,
                    setting.endpoint.address,
                    setting.endpoint.sampling_frequency_control,
                    setting.single_rate,
                    source.sample_rate,
                )?;
            }
            let schedule = PacketSchedule::new(source.sample_rate, setting.interval, setting.capacity_frames)?;
            let packer = Packer::new(source.layout(), setting.wire)?;
            Ok((schedule, packer))
        })();
        let (schedule, packer) = match after {
            Ok(parts) => parts,
            Err(e) => {
                let _ = t.set_alt_setting(setting.interface, 0);
                return Err(e);
            }
        };
        let topology = VolumeTopology::of(function, setting.terminal_link);
        let volume = match topology.targets() {
            Some(targets) => match &self.known_volume {
                Some((known, volume)) if *known == targets => volume.clone(),
                _ => {
                    let volume = HardwareVolume::open(t, function, targets.clone());
                    self.known_volume = Some((targets, volume.clone()));
                    volume
                }
            },
            None => Err(Error::Volume("no volume control on the way to the DAC's output".into())),
        };
        if let Ok(volume) = &volume {
            // Only the first sighting counts: by the next song the level is this driver's own.
            for (put_back, level) in volume.found() {
                if !self.found_volume.iter().any(|(known, _)| known == put_back) {
                    self.found_volume.push((*put_back, *level));
                }
            }
        }
        let mutes =
            topology.mutes.iter().map(|(unit, channel)| volume::mute_requests(function, *unit, *channel)).collect();
        let queue = Queue::new(&self.options, setting.interval.micros());
        let transfer_frames = queue.packets_per_transfer * setting.capacity_frames as usize;
        Ok(Active {
            cancelled: false,
            mutes,
            wire_buf: vec![0; transfer_frames * setting.wire.frame_bytes()],
            source_buf: vec![0; transfer_frames * source.layout().frame_bytes()],
            lengths: Vec::with_capacity(queue.packets_per_transfer),
            transfer_frames: 0,
            filled_frames: 0,
            in_flight: VecDeque::with_capacity(queue.transfers),
            sign_of_life: Instant::now(),
            format: ActiveFormat { source, setting, rate_check },
            schedule,
            packer,
            volume,
            queue,
            feedback_pending: false,
            playing: false,
            finished: false,
            failed_packets_in_a_row: 0,
            gain_db: 0.0,
        })
    }

    pub fn format(&self) -> Option<&ActiveFormat> {
        self.active.as_ref().map(|a| &a.format)
    }

    /// Asks the DAC which rate it is at right now: the clock source of the stream in use (UAC2), or its endpoint
    /// (UAC1). `None` when the device has nothing to ask or does not answer (a UAC1 endpoint without a sampling
    /// frequency control, or one that takes the rate and will not report it). Reads only.
    pub fn read_device_rate(&mut self) -> Result<Option<u32>> {
        let active = self.active.as_ref().ok_or(Error::State("the output is not configured"))?;
        let setting = &active.format.setting;
        let answer = match setting.version {
            UacVersion::V2 => {
                let function = self.device.configurations[self.config]
                    .functions
                    .iter()
                    .find(|f| f.control_interface == setting.control_interface)
                    .expect("a candidate comes from a function of this configuration");
                let source = setting
                    .terminal_clock
                    .and_then(|clock| self.clocks.get(setting.control_interface, clock))
                    .and_then(|entry| entry.rates.as_ref().ok())
                    .map(|rates| rates.source);
                let Some(source) = source else { return Ok(None) };
                clock::read_uac2(&mut self.transport, function, source)
            }
            _ if setting.endpoint.sampling_frequency_control => {
                clock::read_uac1(&mut self.transport, setting.endpoint.address)
            }
            _ => return Ok(None),
        };
        match answer {
            Ok(rate) => Ok(Some(rate)),
            Err(TransportError::Disconnected) => Err(TransportError::Disconnected.into()),
            Err(_) => Ok(None),
        }
    }

    /// What the app must know about this DAC's volume before starting. Needs a configured output: the volume
    /// control is looked for on the path of the stream in use.
    pub fn safety(&self) -> Result<SafetyFacts> {
        let active = self.active.as_ref().ok_or(Error::State("the output is not configured"))?;
        Ok(SafetyFacts::of(active.volume.as_ref()))
    }

    pub fn hardware_volume(&self) -> Option<&HardwareVolume> {
        self.active.as_ref().and_then(|a| a.volume.as_ref().ok())
    }

    /// The start a first use of this DAC must make (see [`StartVolume::first`]).
    pub fn first_start(&self) -> Result<StartVolume> {
        Ok(StartVolume::first(&self.safety()?, self.hardware_volume()))
    }

    /// Sets the DAC's own volume, in 1/256 dB; returns the level it reports afterwards.
    pub fn set_hardware_volume(&mut self, level: i16) -> Result<i16> {
        let active = self.active.as_mut().ok_or(Error::State("the output is not configured"))?;
        match active.volume.as_mut() {
            Ok(volume) => {
                self.volume_set = true;
                volume.set(&mut self.transport, level)
            }
            Err(e) => Err(e.clone()),
        }
    }

    /// The DAC's own control can't be relied on: from now on the software gain does it all, and the control goes back to
    /// the level it was found at. Left where it is it could be anywhere, and what a software gain sounds like would
    /// change by as much once it moves.
    ///
    /// While playing, the caller has set the software gain for this first; the control only moves when that gain is
    /// reached and nothing louder is on its way to the DAC any more. `before_start`: [`Self::start`] follows, and with
    /// nothing on its way the control moves at once.
    pub fn give_up_hardware_volume(&mut self, before_start: bool) {
        if before_start && self.active.as_ref().is_none_or(|a| a.in_flight.is_empty() && a.filled_frames == 0) {
            self.put_volume_back();
        } else {
            self.put_back = PutBack::AfterRamp;
        }
    }

    /// Sends every channel's level as it was found. Best effort.
    fn put_volume_back(&mut self) {
        for (put_back, level) in &self.found_volume {
            let _ = set(&mut self.transport, *put_back, &level.to_le_bytes());
        }
    }

    /// Lifts the mutes that are on along the way to the DAC's outputs. Some DACs wait for the host to do it, Android does
    /// not, and a song nobody hears looks like a fault. Each is looked at once: one put on later, with a button on the
    /// DAC, is the listener's. One that can't be read or lifted is no reason not to play.
    fn lift_mutes(&mut self) -> Result<()> {
        let mutes = self.active.as_ref().map(|a| a.mutes.clone()).unwrap_or_default();
        for (read, write) in mutes {
            if self.seen_mutes.contains(&read) {
                continue;
            }
            self.seen_mutes.push(read);
            let mut on = [0u8];
            let answer = get_exact(&mut self.transport, read, &mut on);
            if answer == Err(TransportError::Disconnected) {
                return Err(TransportError::Disconnected.into());
            }
            if answer.is_ok() && on[0] != 0 {
                self.found_mutes.push(write);
                if twice(|| set(&mut self.transport, write, &[0])) == Err(TransportError::Disconnected) {
                    return Err(TransportError::Disconnected.into());
                }
            }
        }
        Ok(())
    }

    pub fn set_hardware_mute(&mut self, mute: bool) -> Result<()> {
        let active = self.active.as_mut().ok_or(Error::State("the output is not configured"))?;
        match active.volume.as_mut() {
            Ok(volume) => volume.set_mute(&mut self.transport, mute),
            Err(e) => Err(e.clone()),
        }
    }

    /// Moves the software gain to `gain_db` (0 or less) over `ramp_ms`. Not bit-perfect unless it ends at 0 dB.
    pub fn set_software_gain(&mut self, gain_db: f64, ramp_ms: u32) -> Result<()> {
        let active = self.active.as_mut().ok_or(Error::State("the output is not configured"))?;
        if gain_db.is_nan() || gain_db > 0.0 {
            return Err(Error::Safety("software gain above 0 dB is not offered".into()));
        }
        let frames = (active.format.source.sample_rate as u64 * ramp_ms as u64 / 1000) as u32;
        active.gain_db = gain_db;
        match active.packer.gain_mut() {
            Some(gain) => gain.ramp_to_db(gain_db, frames),
            None => {
                let mut gain = SoftwareGain::silent();
                gain.set_db(0.0);
                gain.ramp_to_db(gain_db, frames);
                active.packer.set_gain(Some(gain));
            }
        }
        Ok(())
    }

    /// Starts playing the source, at the level `start` describes, fading in from silence. Refused when `start`
    /// breaks the safety rule ([`volume::check_start`]), when the DAC does not take the volume it is given, or when
    /// its volume cannot go as low as asked: in every case not one sample of the song has been sent.
    pub fn start(&mut self, start: StartVolume) -> Result<()> {
        let facts = self.safety()?;
        volume::check_start(&facts, &start)?;
        let active = self.active.as_mut().expect("safety() checked that the output is configured");
        let gain_db = match start {
            StartVolume::Hardware { level } => {
                let volume = active.volume.as_mut().map_err(|e| e.clone())?;
                self.volume_set = true;
                let now = volume.set(&mut self.transport, level)?;
                // A level below the DAC's range was brought up to its quietest: louder than this start was allowed.
                if now as i32 > level as i32 + volume.range().res as i32 {
                    return Err(Error::Safety(format!(
                        "the DAC's quietest level is {:.1} dB, above the {:.1} dB this start asked for",
                        now as f64 / volume::DB as f64,
                        level as f64 / volume::DB as f64
                    )));
                }
                0.0
            }
            StartVolume::Software { gain_db } => gain_db,
            StartVolume::FullScale { .. } => 0.0,
        };
        self.lift_mutes()?; // now that the level is set
        let active = self.active.as_mut().expect("as above");
        active.gain_db = gain_db;
        active.fade_in(self.options.ramp_ms);
        active.playing = true;
        active.finished = false;
        Ok(())
    }

    /// Stops pulling from the source and sends silence instead, which keeps the DAC's clock and its feedback
    /// running. What is already queued (a few tens of milliseconds) still plays.
    pub fn pause(&mut self) {
        if let Some(active) = self.active.as_mut() {
            active.playing = false;
            active.finished = false;
        }
    }

    /// Plays on after [`Self::pause`], at the level it was at, fading in again.
    pub fn resume(&mut self) -> Result<()> {
        let ramp_ms = self.options.ramp_ms;
        let active = self.active.as_mut().ok_or(Error::State("the output is not configured"))?;
        if active.packer.gain().is_none() {
            return Err(Error::State("resume before the first start"));
        }
        active.fade_in(ramp_ms);
        active.playing = true;
        Ok(())
    }

    /// True while every sample reaches the DAC exactly as the source gave it (no software gain, no fade running).
    pub fn is_bit_perfect(&self) -> bool {
        self.active.as_ref().is_some_and(|a| a.playing && a.packer.is_bit_perfect())
    }

    pub fn stats(&self) -> Stats {
        let mut stats = self.stats;
        if let Some(active) = &self.active {
            stats.frames_in_flight =
                active.in_flight.iter().map(|t| t.music_frames).sum::<u64>() + active.filled_frames as u64;
            (stats.feedback_reports, stats.feedback_ignored) = active.schedule.feedback_counts();
        }
        stats
    }

    /// The rate the DAC says it really runs at, in millihertz (the nominal rate until it has reported).
    pub fn device_rate_millihz(&self) -> Option<u64> {
        self.active.as_ref().map(|a| a.schedule.effective_rate_millihz())
    }

    /// Queues transfers until [`OutputOptions::transfers_in_flight`] are on the endpoint, then collects finished
    /// ones, waiting up to `wait` when none has finished yet. [`Error::Stalled`]: none has for
    /// [`OutputOptions::stall_ms`], or [`Self::flush`] had to cancel some; after [`Self::stop`] the stream can be
    /// configured again.
    pub fn pump(&mut self, source: &mut dyn PcmSource, wait: Duration) -> Result<Pumped> {
        let Self { transport, active, stats, options, next_tag, put_back, .. } = self;
        let active = active.as_mut().ok_or(Error::State("the output is not configured"))?;
        if active.cancelled {
            return Err(Error::Stalled("what was queued did not play out and was cancelled".into()));
        }
        let endpoint = active.format.setting.endpoint.address;
        let wire_frame = active.format.setting.wire.frame_bytes();
        let source_frame = active.format.source.layout().frame_bytes();

        if active.in_flight.is_empty() {
            active.sign_of_life = Instant::now(); // what is queued now can't have come back yet
        }
        while !active.finished && active.in_flight.len() < active.queue.transfers {
            if active.lengths.is_empty() {
                // Lay the next transfer out: the packet sizes are fixed now, whenever it gets filled.
                active.transfer_frames = 0;
                for _ in 0..active.queue.packets_per_transfer {
                    let frames = active.schedule.next_packet() as usize;
                    active.lengths.push((frames * wire_frame) as u32);
                    active.transfer_frames += frames;
                }
            }
            let total = active.transfer_frames;
            if active.playing && active.filled_frames < total {
                let want = &mut active.source_buf[..(total - active.filled_frames) * source_frame];
                let read = source.read(want);
                let got = read.min(want.len()) / source_frame * source_frame;
                let room = &mut active.wire_buf[active.filled_frames * wire_frame..total * wire_frame];
                active.filled_frames += active.packer.pack(&want[..got], room);
            }
            if active.filled_frames < total {
                if active.playing {
                    if source.ended() {
                        active.finished = true;
                        if active.filled_frames == 0 {
                            break;
                        }
                    } else if active.in_flight.len() > active.queue.floor {
                        // The producer is late and the endpoint still has plenty queued: wait for it, the frames
                        // packed so far keep their place.
                        break;
                    } else {
                        stats.underruns += 1;
                        stats.underrun_frames += (total - active.filled_frames) as u64;
                    }
                }
                // Whatever the song did not fill is silence, written now: this buffer held an earlier transfer.
                active.wire_buf[active.filled_frames * wire_frame..total * wire_frame].fill(0);
            }
            let tag = *next_tag;
            *next_tag += 1;
            transport.submit_iso_out(endpoint, &active.wire_buf[..total * wire_frame], &active.lengths, tag)?;
            active.in_flight.push_back(InFlight {
                tag,
                music_frames: active.filled_frames as u64,
                total_frames: total as u64,
            });
            active.filled_frames = 0;
            active.lengths.clear();
        }

        // A feedback endpoint too small for a report (fewer than three bytes) has nothing to say: the packets then
        // stay at the nominal rate.
        if let Some(feedback) = active.format.setting.feedback.filter(|f| f.max_packet_bytes() >= 3)
            && !active.feedback_pending
            && !active.finished
        {
            // The device sends 3 bytes at full speed and 4 at high speed. Asked for: exactly what the endpoint
            // declares. The kernel refuses a longer packet (EMSGSIZE), and a shorter one could cut a report off.
            let length = feedback.max_packet_bytes().min(64) as u32;
            transport.submit_iso_in(feedback.address, &[length], FEEDBACK_TAG)?;
            active.feedback_pending = true;
        }

        let mut gone = false;
        let completed = transport.reap(wait, &mut |c| gone |= active.completed(&c, stats))?;
        if gone {
            return Err(TransportError::Disconnected.into());
        }
        // A second without one packet getting through is not a glitch.
        let packet_micros = active.format.setting.interval.micros();
        if active.failed_packets_in_a_row * packet_micros >= 1_000_000 {
            return Err(Error::Stream("the DAC has taken no audio for a second".into()));
        }
        // Transfers come back whether their packets got through or not. When none does the host has lost the endpoint,
        // and would never say so.
        let silent_for = active.sign_of_life.elapsed();
        if !active.in_flight.is_empty() && silent_for >= Duration::from_millis(options.stall_ms as u64) {
            return Err(Error::Stalled(format!(
                "nothing has come back from the DAC's endpoint for {} ms, {} transfers are queued",
                silent_for.as_millis(),
                active.in_flight.len()
            )));
        }
        let pumped = Pumped { completed, drained: active.finished && active.in_flight.is_empty() };
        if *put_back == PutBack::AfterRamp
            && !(active.playing && active.packer.gain().is_some_and(|g| g.is_ramping()))
        {
            // One more: the transfer being filled may hold frames from before the ramp's end.
            *put_back = PutBack::AfterTag(*next_tag + 1);
        }
        if let PutBack::AfterTag(tag) = *put_back
            && *next_tag >= tag
            && active.in_flight.iter().all(|t| t.tag >= tag)
        {
            *put_back = PutBack::No;
            self.put_volume_back();
        }
        Ok(pumped)
    }

    /// Empties the endpoint's queue (a seek, or a stop): nothing more is sent, and what is queued plays out, which takes
    /// a few tens of milliseconds. Only what has not played by then, on an endpoint that no longer runs, is cancelled.
    /// Cancelled transfers keep their place in the host controller's ring for a while, and a queue filled up again
    /// right behind them can be too long for it (see [`MAX_PACKETS_QUEUED`]): then the stream has to be set up again,
    /// which [`Self::configure`] does.
    ///
    /// Returns the frames of the song that were taken from the source and not played. The output goes on sending as
    /// before on the next [`Self::pump`], unless something had to be cancelled ([`Error::Stalled`]).
    pub fn flush(&mut self) -> Result<u64> {
        let Self { transport, active, stats, .. } = self;
        let Some(active) = active.as_mut() else { return Ok(0) };
        let before = stats.frames_discarded;
        let queued = active.queue.packets_per_transfer as u64 * active.format.setting.interval.micros();
        let queued = Duration::from_micros(queued * active.in_flight.len() as u64);
        let mut gone = false;
        // Collects what comes back until nothing is queued any more or the time is up.
        let mut collect = |transport: &mut T, limit: Duration| -> Result<()> {
            let until = Instant::now() + limit;
            while transport.pending() > 0 && !gone {
                match transport.reap(Duration::from_millis(10), &mut |c| gone |= active.completed(&c, stats)) {
                    Ok(_) => {}
                    Err(TransportError::Disconnected) => gone = true,
                    Err(e) => return Err(e.into()),
                }
                if Instant::now() >= until {
                    break;
                }
            }
            if gone { Err(TransportError::Disconnected.into()) } else { Ok(()) }
        };
        collect(transport, queued + Duration::from_millis(50))?;
        let cancelled = transport.pending() > 0;
        if cancelled {
            transport.cancel_all()?;
            // The host confirms a cancelled transfer within a frame or two; a second is a dead device.
            collect(transport, Duration::from_secs(1))?;
        }
        if transport.pending() > 0 {
            return Err(Error::Stream("the host did not return the cancelled transfers".into()));
        }
        active.cancelled |= cancelled;
        active.in_flight.clear();
        stats.frames_discarded += active.filled_frames as u64;
        active.filled_frames = 0;
        active.lengths.clear();
        active.feedback_pending = false;
        active.finished = false;
        active.failed_packets_in_a_row = 0;
        Ok(stats.frames_discarded - before)
    }

    /// Stops the stream: empties the queue and returns the interface to its zero-bandwidth setting. The DAC stays
    /// claimed. [`Self::configure`] opens a stream again.
    pub fn stop(&mut self) -> Result<()> {
        if self.active.is_none() {
            return Ok(());
        }
        let flushed = self.flush();
        let active = self.active.take().expect("checked above");
        // Where the control is now, for the next format.
        if let (Ok(volume), Some((targets, known))) = (&active.volume, &mut self.known_volume)
            && volume.targets() == targets.as_slice()
        {
            *known = Ok(volume.clone());
        }
        flushed?;
        self.transport.set_alt_setting(active.format.setting.interface, 0)?;
        Ok(())
    }

    /// Stops the stream and gives the DAC back: every interface is released and, with
    /// [`OutputOptions::reattach_kernel_driver`], the kernel's driver is asked to take the DAC again, which returns
    /// it to Android's audio system. A volume this output has set goes back to the level it was found at, once the
    /// stream has stopped: left at a first start's level the DAC would be nearly silent in every other app, for good
    /// on one that remembers it. Best effort and safe to call twice; an unplugged device needs none of it.
    pub fn close(&mut self) {
        if self.closed {
            return;
        }
        self.closed = true;
        let stopped = self.stop();
        self.active = None;
        for mute in &self.found_mutes {
            let _ = set(&mut self.transport, *mute, &[1]);
        }
        // With the stream still open the level found could be heard with the song on it: then it stays quiet.
        if stopped.is_ok() && self.volume_set {
            self.put_volume_back();
        }
        self.release_all();
    }
}

impl<T: UsbTransport> Drop for UsbOutput<T> {
    fn drop(&mut self) {
        self.close();
    }
}

impl Active {
    /// Puts the gain stage at silence and ramps it to the level in force.
    fn fade_in(&mut self, ramp_ms: u32) {
        let frames = (self.format.source.sample_rate as u64 * ramp_ms as u64 / 1000) as u32;
        let mut gain = SoftwareGain::silent();
        gain.ramp_to_db(self.gain_db, frames);
        self.packer.set_gain(Some(gain));
    }

    /// Books one finished transfer. True when it says the device is gone.
    fn completed(&mut self, c: &IsoCompletion<'_>, stats: &mut Stats) -> bool {
        if c.tag == FEEDBACK_TAG {
            self.feedback_pending = false;
            if c.status == TransferStatus::Completed
                && let Some(packet) = c.packets.first()
                && packet.status == 0
            {
                let report = &c.data[..(packet.actual_length as usize).min(c.data.len())];
                // Counted inside the schedule; nothing to do with the outcome here.
                let _: Feedback = self.schedule.on_feedback(report);
            }
            return c.status == TransferStatus::Disconnected;
        }
        let Some(index) = self.in_flight.iter().position(|t| t.tag == c.tag) else {
            return c.status == TransferStatus::Disconnected;
        };
        let transfer = self.in_flight.remove(index).expect("position");
        self.sign_of_life = Instant::now();
        match c.status {
            TransferStatus::Completed => {
                let lost = c.packets.iter().filter(|p| p.status != 0 || p.actual_length != p.length).count() as u64;
                stats.lost_packets += lost;
                if lost == c.packets.len() as u64 {
                    self.failed_packets_in_a_row += lost;
                } else {
                    self.failed_packets_in_a_row = 0;
                }
                // The position moves on over a lost packet: it was a gap in the sound, not a pause in the song.
                stats.frames_played += transfer.music_frames;
                stats.silence_frames += transfer.total_frames - transfer.music_frames;
                stats.transfers_completed += 1;
                false
            }
            TransferStatus::Cancelled => {
                stats.frames_discarded += transfer.music_frames;
                false
            }
            TransferStatus::Disconnected => true,
            TransferStatus::Error(_) => {
                stats.lost_packets += c.packets.len() as u64;
                self.failed_packets_in_a_row += c.packets.len() as u64;
                stats.frames_played += transfer.music_frames;
                false
            }
        }
    }
}

/// The speed of a device whose host will not tell: full speed when the device predates USB 2.0 or refuses a device
/// qualifier request (USB 2.0 9.6.2: only a high-speed capable device has that descriptor), high speed when it
/// answers. A high-speed capable device on a full-speed-only port would be misjudged; phones have no such ports.
fn infer_speed<T: UsbTransport>(t: &mut T, device: &UsbDevice) -> Result<Speed> {
    if device.usb_version_bcd < 0x0200 {
        return Ok(Speed::Full);
    }
    let mut qualifier = [0u8; 10];
    let setup = Setup { request_type: request_type::STANDARD_DEVICE_IN, request: 0x06, value: 0x0600, index: 0 };
    match t.control_in(setup, &mut qualifier, CONTROL_TIMEOUT) {
        Ok(n) if n >= 2 && qualifier[1] == descriptor::dt::DEVICE_QUALIFIER => Ok(Speed::High),
        Ok(_) | Err(TransportError::Stall) => Ok(Speed::Full),
        Err(TransportError::Disconnected) => Err(TransportError::Disconnected.into()),
        Err(e) => Err(Error::Unsupported(format!("the USB speed of the device cannot be told: {e}"))),
    }
}
