//! One opened DAC, as the app drives it: everything the JNI layer offers, in plain Rust, over any transport. On a
//! phone the transport is usbfs; in the tests here it is the core's in-memory DAC.
//!
//! HEARING SAFETY. The driver bypasses Android's volume, so what is sent is what the DAC plays. There are two ways to
//! start playing. [`Session::start_first`] is the probe's: the core's first-start rule (`StartVolume::first`: the DAC's
//! own volume at -40 dB or lower, else software gain at -30 dB). [`Session::start`] is the player's: at the level the
//! listener last chose for this DAC on the scale of [`crate::level`], or, when there is none, at that scale's own first
//! level (software gain at -30 dB or lower, and the DAC's control down as well). Both first starts are checked once more
//! by [`quiet_enough`] before anything is started. [`Session::set_level`] is for the volume keys: whoever calls it
//! passes on what the listener asked for and nothing else.

use crate::level::{self, Scale};
use crate::report;
use crate::ring::Ring;
use crate::trace::{SharedTrace, Traced, lock};
use stash_usbaudio::error::{Error, TransportError};
use stash_usbaudio::format::SourceFormat;
use stash_usbaudio::output::{OutputOptions, PcmSource, UsbOutput};
use stash_usbaudio::transport::UsbTransport;
use stash_usbaudio::volume::{self, StartVolume};
use std::sync::{Arc, Mutex};
use std::time::Duration;

/// What went wrong, for the app: a kind it can act on and a text for a log.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Fail {
    pub kind: &'static str,
    pub message: String,
}

impl Fail {
    pub fn new(kind: &'static str, message: impl Into<String>) -> Self {
        Self { kind, message: message.into() }
    }

    fn closed() -> Self {
        Self::new("closed", "the USB audio device is closed")
    }
}

impl From<Error> for Fail {
    fn from(e: Error) -> Self {
        let kind = match &e {
            Error::Descriptor(_) => "descriptor",
            Error::Transport(TransportError::Disconnected) => "disconnected",
            Error::Transport(_) => "transport",
            Error::NoPlayback(_) => "no_playback",
            Error::NoFormat(_) => "no_format",
            Error::Clock(_) => "clock",
            Error::Volume(_) => "volume",
            Error::Safety(_) => "safety",
            Error::Unsupported(_) => "unsupported",
            Error::Stream(_) => "stream",
            Error::Stalled(_) => "stalled",
            Error::State(_) => "state",
        };
        Self::new(kind, e.to_string())
    }
}

/// Where each number of the statistics array sits. `UsbAudioStats.kt` reads the array by these positions.
pub mod stat {
    /// Frames of the song the host reports as sent, since the last configure.
    pub const FRAMES_PLAYED: usize = 0;
    pub const SILENCE_FRAMES: usize = 1;
    pub const FRAMES_IN_FLIGHT: usize = 2;
    pub const FRAMES_DISCARDED: usize = 3;
    pub const UNDERRUNS: usize = 4;
    pub const UNDERRUN_FRAMES: usize = 5;
    /// Packets the driver counts as lost (failed or short).
    pub const LOST_PACKETS: usize = 6;
    pub const TRANSFERS_COMPLETED: usize = 7;
    pub const FEEDBACK_REPORTS: usize = 8;
    pub const FEEDBACK_IGNORED: usize = 9;
    /// The rate the DAC says it runs at, in millihertz; -1 before a format is set.
    pub const DEVICE_RATE_MILLIHZ: usize = 10;
    /// Packets that went through, since the device was opened.
    pub const PACKETS_OK: usize = 11;
    /// Packets that came back with an error status, since the device was opened.
    pub const PACKETS_FAILED: usize = 12;
    /// Transfers that came back with an error of their own, plus submissions the host refused.
    pub const TRANSFER_ERRORS: usize = 13;
    /// The most recent error status of a packet or transfer (a negative errno); 0 when there was none.
    pub const LAST_ERROR_STATUS: usize = 14;
    /// The last feedback report as it came off the bus (little-endian); -1 when there was none.
    pub const LAST_FEEDBACK_RAW: usize = 15;
    /// Bytes written and not yet taken by the pump.
    pub const QUEUED_BYTES: usize = 16;
    /// 1 while every sample reaches the DAC unchanged.
    pub const BIT_PERFECT: usize = 17;
    pub const LEN: usize = 18;
}

pub type StatsArray = [i64; stat::LEN];

/// What other threads reach without waiting for the pump: the queue the song is written into, and the last
/// statistics the pump published.
pub struct Shared {
    pub ring: Mutex<Ring>,
    pub stats: Mutex<StatsArray>,
}

impl Shared {
    pub fn new() -> Arc<Self> {
        let mut stats = [0; stat::LEN];
        stats[stat::DEVICE_RATE_MILLIHZ] = -1;
        stats[stat::LAST_FEEDBACK_RAW] = -1;
        Arc::new(Self { ring: Mutex::new(Ring::new()), stats: Mutex::new(stats) })
    }

    /// Queues whole frames of the song; returns the bytes taken (see [`Ring::write`]).
    pub fn write(&self, data: &[u8]) -> usize {
        lock(&self.ring).write(data)
    }

    pub fn end_of_stream(&self) {
        lock(&self.ring).end();
    }

    pub fn stats(&self) -> StatsArray {
        let mut stats = *lock(&self.stats);
        stats[stat::QUEUED_BYTES] = lock(&self.ring).len() as i64;
        stats
    }
}

struct RingSource<'a>(&'a Shared);

impl PcmSource for RingSource<'_> {
    fn read(&mut self, dst: &mut [u8]) -> usize {
        lock(&self.0.ring).read(dst)
    }

    fn ended(&self) -> bool {
        lock(&self.0.ring).finished()
    }
}

/// The second lock on the first start: whatever the rule in the core returns, nothing louder than the first-start
/// levels gets past here, and full scale never does. `loudest` is the loudest level of the DAC's own volume control,
/// when it has one: a level counts as quiet only when it is far below that as well.
pub fn quiet_enough(start: &StartVolume, loudest: Option<i16>) -> Result<(), Error> {
    let far_below = |level: i16| {
        loudest.is_some_and(|loudest| loudest as i32 - level as i32 >= -(volume::FIRST_START_CEILING as i32))
    };
    match *start {
        StartVolume::Hardware { level } if level <= volume::FIRST_START_CEILING && far_below(level) => Ok(()),
        StartVolume::Software { gain_db } if gain_db <= volume::FIRST_START_SOFTWARE_DB => Ok(()),
        StartVolume::Hardware { level } => Err(Error::Safety(format!(
            "a first start with the DAC's volume at {:.1} dB is louder than allowed: at most {:.0} dB, and as far below \
             the DAC's loudest level ({})",
            level as f64 / volume::DB as f64,
            volume::FIRST_START_CEILING as f64 / volume::DB as f64,
            loudest.map_or("not known".to_string(), |l| format!("{:.1} dB", l as f64 / volume::DB as f64))
        ))),
        StartVolume::Software { gain_db } => Err(Error::Safety(format!(
            "a first start with software gain at {gain_db:.1} dB is louder than the {:.0} dB allowed",
            volume::FIRST_START_SOFTWARE_DB
        ))),
        StartVolume::FullScale { .. } => Err(Error::Safety("a first start is never at full scale".into())),
    }
}

/// How long the software gain takes from one level to the next.
const LEVEL_RAMP_MS: u32 = 30;

/// How much audio the queue holds, in milliseconds: what a writer can be ahead of the pump.
const QUEUE_MS: u64 = 250;

pub struct Session<T: UsbTransport> {
    output: UsbOutput<Traced<T>>,
    trace: SharedTrace,
    shared: Arc<Shared>,
    closed: bool,
    /// The DAC did not take a level on its own control: it is not used again, the software gain does it all.
    control_refused: bool,
}

/// What the levels 0 to [`level::TOP`] move on this DAC. The Kotlin side has the same numbers (`UsbAudioDevice`).
///
/// HEARING SAFETY: a level is only the same loudness again on the scale it was chosen on, so it is kept together with
/// this, and one chosen on [`REFUSED`] is not kept at all: where the control stood then is not known.
pub mod scale_kind {
    /// The DAC's own control with the software gain below it.
    pub const DAC: i32 = 0;
    /// The software gain alone: the DAC has no control to use.
    pub const SOFTWARE: i32 = 1;
    /// The software gain alone, because the DAC did not do as told.
    pub const REFUSED: i32 = 2;
}

impl<T: UsbTransport> Session<T> {
    /// Takes the DAC over (see `UsbOutput::open`). When that fails, the failure carries what was tried and how
    /// each step ended.
    pub fn open(transport: T, raw_descriptors: &[u8], shared: Arc<Shared>) -> Result<Self, Fail> {
        let (traced, trace) = Traced::new(transport);
        match UsbOutput::open(traced, raw_descriptors, OutputOptions::default()) {
            Ok(output) => Ok(Self { output, trace, shared, closed: false, control_refused: false }),
            Err(e) => {
                let mut fail = Fail::from(e);
                let lines = lock(&trace).take_lines();
                if !lines.is_empty() {
                    fail.message.push_str("\nwhat was done:\n");
                    fail.message.push_str(&lines.join("\n"));
                }
                Err(fail)
            }
        }
    }

    fn open_only(&self) -> Result<(), Fail> {
        if self.closed { Err(Fail::closed()) } else { Ok(()) }
    }

    /// The DAC in words (see [`report::describe`]). Asks the device; changes nothing.
    pub fn describe(&mut self) -> Result<String, Fail> {
        self.open_only()?;
        Ok(report::describe(&mut self.output))
    }

    /// Puts the DAC in a format, or fails with why no setting carries it. Returns what was set and what the DAC
    /// said about it. The queue is emptied. Nothing plays until [`Self::start_first`].
    pub fn configure(&mut self, sample_rate: u32, bits: u8, channels: u8) -> Result<String, Fail> {
        self.open_only()?;
        let source = SourceFormat { sample_rate, bits, channels };
        let format = self.output.configure(source)?.clone();
        let capacity_frames = (sample_rate as u64 * QUEUE_MS / 1000).max(4096) as usize;
        lock(&self.shared.ring).reset(source.layout().frame_bytes(), capacity_frames);
        let device_rate = self.output.read_device_rate().map_err(|e| e.to_string());
        let mut lines = report::format_lines(&format, device_rate);
        let facts = self.output.safety()?;
        lines.extend(report::volume_lines(&facts, self.output.hardware_volume()));
        self.publish();
        Ok(lines.join("\n"))
    }

    /// Starts playing what is written, at the level a first use of a DAC must start at, fading in. The only start
    /// there is (see the module's note on safety). Returns what was done; when it is refused, nothing was played.
    pub fn start_first(&mut self) -> Result<String, Fail> {
        self.open_only()?;
        let start = self.output.first_start()?;
        quiet_enough(&start, self.output.hardware_volume().map(|v| v.range().max))?;
        self.output.start(start)?;
        let mut text = format!("started with {}", report::start_text(&start));
        if let (StartVolume::Hardware { .. }, Some(volume)) = (start, self.output.hardware_volume()) {
            text.push_str(&format!(
                "; the DAC reports {:.1} dB (it was at {:.1} dB)",
                volume.current() as f64 / volume::DB as f64,
                volume.at_open() as f64 / volume::DB as f64
            ));
        }
        text.push_str(&format!("; fade-in {} ms", volume::RAMP_MS));
        Ok(text)
    }

    /// The volume scale of this DAC as it is configured now.
    fn scale(&self) -> Scale {
        let volume = self.output.hardware_volume().filter(|_| !self.control_refused);
        Scale::new(volume.map(|v| v.range()))
    }

    /// Which of [`scale_kind`] the levels are on, in the format configured now.
    pub fn scale_kind(&self) -> Result<i32, Fail> {
        self.open_only()?;
        Ok(match self.scale().at(0).hardware {
            _ if self.control_refused => scale_kind::REFUSED,
            Some(_) => scale_kind::DAC,
            None => scale_kind::SOFTWARE,
        })
    }

    /// The level a start with none chosen starts at, on the scale of [`Self::scale_kind`].
    pub fn first_level(&self) -> Result<u8, Fail> {
        self.open_only()?;
        Ok(self.scale().first())
    }

    /// See [`Scale::below_full_db`].
    pub fn below_full_db(&self, level: u8) -> Result<f64, Fail> {
        self.open_only()?;
        Ok(self.scale().below_full_db(level))
    }

    /// Puts the DAC's own control at `control`. False when it did not take it, twice: it isn't used again then.
    fn move_control(&mut self, control: i16) -> bool {
        let taken = (0..2).any(|_| self.output.set_hardware_volume(control).is_ok());
        self.control_refused |= !taken;
        taken
    }

    /// Starts playing what is written, fading in, at `level` (0 to [`level::TOP`]): the one the listener last chose for
    /// this DAC. None when they have not: then at the scale's first level, which is quiet whatever the DAC is like.
    /// Returns the level it started at. When it fails, nothing was played.
    pub fn start(&mut self, level: Option<u8>) -> Result<u8, Fail> {
        self.open_only()?;
        if let Some(control) = self.scale().at(level.unwrap_or(0)).hardware
            && !self.move_control(control)
        {
            // Refused, or reported back louder than it was set: not a control to rely on.
            self.output.give_up_hardware_volume(true);
        }
        let scale = self.scale();
        let at = level.map_or(scale.first(), |chosen| chosen.min(level::TOP));
        let setting = scale.at(at);
        let start = StartVolume::Software { gain_db: setting.software_db };
        if level.is_none() {
            quiet_enough(&start, None)?;
        }
        // 0 dB with no control of the DAC's in use is the top of the scale: only the listener turns it up that far.
        let full = setting.software_db == 0.0 && setting.hardware.is_none();
        self.output.start(if full { StartVolume::FullScale { user_accepted: true } } else { start })?;
        Ok(at)
    }

    /// Moves to `level` while playing or paused: the listener pressed a volume key.
    pub fn set_level(&mut self, level: u8) -> Result<(), Fail> {
        self.open_only()?;
        let mut setting = self.scale().at(level);
        if let Some(control) = setting.hardware
            && self.output.hardware_volume().is_some_and(|v| v.current() != control)
            && !self.move_control(control)
        {
            setting = self.scale().at(level);
            self.output.set_software_gain(setting.software_db, LEVEL_RAMP_MS)?;
            self.output.give_up_hardware_volume(false);
            return Ok(());
        }
        Ok(self.output.set_software_gain(setting.software_db, LEVEL_RAMP_MS)?)
    }

    /// Feeds the endpoint from the queue and collects what the host has finished, waiting up to `wait` (see
    /// `UsbOutput::pump`). True once the end of the stream was marked and its last frame has been sent.
    pub fn pump(&mut self, wait: Duration) -> Result<bool, Fail> {
        self.open_only()?;
        let shared = self.shared.clone();
        let result = self.output.pump(&mut RingSource(&shared), wait);
        self.publish();
        Ok(result?.drained)
    }

    /// Silence instead of the song, with the stream kept running.
    pub fn pause(&mut self) -> Result<(), Fail> {
        self.open_only()?;
        self.output.pause();
        Ok(())
    }

    /// Plays on after a pause, at the level it was at, fading in.
    pub fn resume(&mut self) -> Result<(), Fail> {
        self.open_only()?;
        Ok(self.output.resume()?)
    }

    /// Drops what is queued here and empties the endpoint's queue (a seek; see `UsbOutput::flush`). Returns the frames of
    /// the song the endpoint was given and did not play.
    pub fn flush(&mut self) -> Result<u64, Fail> {
        self.open_only()?;
        lock(&self.shared.ring).clear();
        let dropped = self.output.flush();
        self.publish();
        Ok(dropped?)
    }

    /// Stops the stream; the DAC stays taken. [`Self::configure`] opens a stream again.
    pub fn stop(&mut self) -> Result<(), Fail> {
        self.open_only()?;
        let stopped = self.output.stop();
        lock(&self.shared.ring).clear();
        self.publish();
        Ok(stopped?)
    }

    /// The lines logged since the last call, and the isochronous counters once anything was streamed.
    pub fn trace(&mut self) -> String {
        let mut log = lock(&self.trace);
        let mut text = log.take_lines().join("\n");
        if log.iso.out_transfers_submitted + log.iso.submit_errors > 0 {
            if !text.is_empty() {
                text.push('\n');
            }
            text.push_str(log.iso.summary().trim_end());
        }
        text
    }

    /// Stops, releases every interface and asks the kernel's driver back, which returns the DAC to Android. Safe to
    /// call twice and on an unplugged device. Returns the log of how it went.
    pub fn close(&mut self) -> String {
        if self.closed {
            return String::new();
        }
        self.closed = true;
        self.output.close();
        self.publish();
        self.trace()
    }

    pub fn is_closed(&self) -> bool {
        self.closed
    }

    /// Puts the numbers where other threads read them.
    fn publish(&mut self) {
        let stats = self.output.stats();
        let iso = lock(&self.trace).iso.clone();
        let mut out = [0i64; stat::LEN];
        out[stat::FRAMES_PLAYED] = stats.frames_played as i64;
        out[stat::SILENCE_FRAMES] = stats.silence_frames as i64;
        out[stat::FRAMES_IN_FLIGHT] = stats.frames_in_flight as i64;
        out[stat::FRAMES_DISCARDED] = stats.frames_discarded as i64;
        out[stat::UNDERRUNS] = stats.underruns as i64;
        out[stat::UNDERRUN_FRAMES] = stats.underrun_frames as i64;
        out[stat::LOST_PACKETS] = stats.lost_packets as i64;
        out[stat::TRANSFERS_COMPLETED] = stats.transfers_completed as i64;
        out[stat::FEEDBACK_REPORTS] = stats.feedback_reports as i64;
        out[stat::FEEDBACK_IGNORED] = stats.feedback_ignored as i64;
        out[stat::DEVICE_RATE_MILLIHZ] = self.output.device_rate_millihz().map_or(-1, |r| r as i64);
        out[stat::PACKETS_OK] = iso.out_packets_ok as i64;
        out[stat::PACKETS_FAILED] = iso.out_packets_failed as i64;
        out[stat::TRANSFER_ERRORS] = (iso.out_transfers_failed + iso.submit_errors) as i64;
        out[stat::LAST_ERROR_STATUS] = iso.last_status as i64;
        out[stat::LAST_FEEDBACK_RAW] = iso.last_feedback_raw().map_or(-1, |r| r as i64);
        out[stat::BIT_PERFECT] = self.output.is_bit_perfect() as i64;
        *lock(&self.shared.stats) = out;
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::support::{lsusb_to_raw, song_bytes, uac1_dongle, uac2_dac};
    use stash_usbaudio::fake::{Event, FakeDevice, FakeVolume};

    const RATES: [u32; 4] = [44100, 48000, 88200, 96000];
    const OUT: u8 = 0x01;

    fn session(device: FakeDevice, raw: &[u8]) -> (Session<FakeDevice>, Arc<Shared>) {
        let shared = Shared::new();
        (Session::open(device, raw, shared.clone()).unwrap(), shared)
    }

    fn uac2(with_volume: bool) -> (Session<FakeDevice>, Arc<Shared>) {
        let raw = uac2_dac(with_volume);
        session(FakeDevice::new(&raw).with_clock(41, &RATES, 48000), &raw)
    }

    fn fake(session: &Session<FakeDevice>) -> &FakeDevice {
        session.output.transport().inner()
    }

    /// Writes all of `song` and pumps until the output has drained, as a writer thread and a pump thread would.
    fn play(session: &mut Session<FakeDevice>, shared: &Shared, song: &[u8]) {
        let mut written = 0;
        for _ in 0..1_000_000 {
            if written < song.len() {
                written += shared.write(&song[written..]);
                if written == song.len() {
                    shared.end_of_stream();
                }
            }
            if session.pump(Duration::ZERO).unwrap() {
                return;
            }
        }
        panic!("the output never drained");
    }

    /// The loudest 16-bit sample in what the DAC received.
    fn peak_16(received: &[u8]) -> i32 {
        received.chunks_exact(2).map(|s| (i16::from_le_bytes([s[0], s[1]]) as i32).abs()).max().unwrap_or(0)
    }

    /// A full-scale 16-bit square wave: the loudest thing a song can be.
    fn full_scale(frames: usize) -> Vec<u8> {
        (0..frames * 2).flat_map(|i| if i / 2 % 64 < 32 { i16::MAX } else { i16::MIN }.to_le_bytes()).collect()
    }

    #[test]
    fn the_only_start_puts_a_dac_with_a_volume_control_at_minus_40_db_before_any_sample() {
        let (mut session, shared) = uac2(true);
        let configured = session.configure(44100, 16, 2).unwrap();
        assert!(configured.contains("hardware volume: yes"), "{configured}");
        assert!(configured.contains("a first start uses: the DAC's own volume at -40.0 dB"), "{configured}");
        assert!(configured.contains("rate read back from the DAC: 44100 Hz (as asked)"), "{configured}");
        assert_eq!(fake(&session).volume(10, 0).current, 0, "the DAC was found at 0 dB, as Android leaves it");

        let started = session.start_first().unwrap();
        assert_eq!(
            started,
            "started with the DAC's own volume at -40.0 dB, samples unchanged; \
             the DAC reports -40.0 dB (it was at 0.0 dB); fade-in 50 ms"
        );
        assert_eq!(fake(&session).volume(10, 0).current, -40 * 256);
        assert_eq!(fake(&session).out_packets_seen(), 0, "the volume was down before one packet went out");

        let song = full_scale(44100);
        play(&mut session, &shared, &song);
        let stats = shared.stats();
        assert_eq!(stats[stat::FRAMES_PLAYED], 44100);
        assert_eq!(stats[stat::UNDERRUNS], 0);
        assert_eq!(fake(&session).volume(10, 0).current, -40 * 256, "and nothing raised it since");
    }

    #[test]
    fn the_only_start_on_a_dac_without_a_volume_control_is_software_gain_at_minus_30_db() {
        let (mut session, shared) = uac2(false);
        let configured = session.configure(48000, 16, 2).unwrap();
        assert!(configured.contains("hardware volume: no"), "{configured}");
        let started = session.start_first().unwrap();
        assert_eq!(started, "started with software gain at -30.0 dB (not bit-perfect); fade-in 50 ms");

        play(&mut session, &shared, &full_scale(48000));
        // -30 dB of full scale is 32767 * 10^(-30/20) = 1036: not one sample on the wire is above that.
        let peak = peak_16(fake(&session).received(OUT));
        assert!((1000..=1037).contains(&peak), "the loudest sample sent was {peak}");
        assert_eq!(shared.stats()[stat::BIT_PERFECT], 0);
    }

    #[test]
    fn a_volume_control_that_cannot_reach_minus_40_db_is_not_trusted_with_a_first_start() {
        let raw = uac2_dac(true);
        let mut device = FakeDevice::new(&raw).with_clock(41, &RATES, 48000);
        *device.volume_mut(10, 0) = FakeVolume::new(-20 * 256, 0, 256, 0);
        let (mut session, shared) = session(device, &raw);
        session.configure(48000, 16, 2).unwrap();
        assert!(session.start_first().unwrap().starts_with("started with software gain at -30.0 dB"));
        play(&mut session, &shared, &full_scale(4800));
        assert!(peak_16(fake(&session).received(OUT)) <= 1037);
        assert_eq!(fake(&session).volume(10, 0).current, 0, "its volume control was left alone");
    }

    #[test]
    fn a_uac1_dongle_starts_the_same_way() {
        let raw = uac1_dongle();
        let (mut session, shared) = session(FakeDevice::new(&raw).full_speed(), &raw);
        let configured = session.configure(44100, 16, 2).unwrap();
        assert!(configured.contains("UAC1"), "{configured}");
        assert!(session.start_first().unwrap().contains("the DAC's own volume at -40.0 dB"));
        // Per-channel volume: both channels are down.
        assert_eq!(fake(&session).volume(2, 1).current, -40 * 256);
        assert_eq!(fake(&session).volume(2, 2).current, -40 * 256);
        play(&mut session, &shared, &song_bytes(44100 * 4 / 2));
        assert_eq!(shared.stats()[stat::FRAMES_PLAYED], 22050);
    }

    /// Pumps `frames` of full scale through a stream that goes on, and returns the loudest 16-bit sample of the last
    /// quarter of them (past every fade).
    fn play_on(session: &mut Session<FakeDevice>, shared: &Shared, frames: usize) -> i32 {
        let song = full_scale(frames);
        let mut written = 0;
        for _ in 0..1_000_000 {
            written += shared.write(&song[written..]);
            session.pump(Duration::ZERO).unwrap();
            if written == song.len() && shared.stats()[stat::QUEUED_BYTES] == 0 {
                let received = fake(session).received(OUT);
                return peak_16(&received[received.len() - frames / 4 * 4..]);
            }
        }
        panic!("the song was never taken");
    }

    #[test]
    fn a_dac_never_used_before_starts_quiet_twice_over() {
        let (mut session, shared) = uac2(true);
        session.configure(48000, 16, 2).unwrap();
        assert_eq!(session.first_level().unwrap(), 4, "told before it starts, too");
        assert_eq!(session.start(None).unwrap(), 4);
        // The DAC's own control down, and the samples as well: a control that does nothing is still quiet.
        assert_eq!(fake(&session).volume(10, 0).current, -40 * 256);
        assert_eq!(fake(&session).out_packets_seen(), 0, "the volume was down before one packet went out");
        assert!(play_on(&mut session, &shared, 24000) <= 1037);
    }

    #[test]
    fn a_level_chosen_before_starts_there_with_the_samples_untouched() {
        let (mut session, shared) = uac2(true);
        session.configure(48000, 16, 2).unwrap();
        assert_eq!(session.start(Some(30)).unwrap(), 30);
        assert_eq!(fake(&session).volume(10, 0).current, -15 * 256);
        play_on(&mut session, &shared, 24000);
        assert_eq!(shared.stats()[stat::BIT_PERFECT], 1);
    }

    #[test]
    fn the_volume_keys_move_the_software_gain_first_and_then_the_dacs_control() {
        let (mut session, shared) = uac2(true);
        session.configure(48000, 16, 2).unwrap();
        session.start(None).unwrap();
        let mut last = play_on(&mut session, &shared, 12000);
        for level in 5..=14 {
            session.set_level(level).unwrap();
            let now = play_on(&mut session, &shared, 12000);
            assert!(now > last, "level {level}: {now} after {last}");
            last = now;
        }
        assert_eq!(shared.stats()[stat::BIT_PERFECT], 1, "from here on the DAC does it");
        assert_eq!(fake(&session).volume(10, 0).current, -39 * 256);
        session.set_level(40).unwrap();
        assert_eq!(fake(&session).volume(10, 0).current, 0);
        session.set_level(0).unwrap();
        assert_eq!(play_on(&mut session, &shared, 12000), 0, "level 0 is silence");
    }

    #[test]
    fn a_dac_without_a_control_reaches_full_scale_only_when_the_listener_turns_it_all_the_way_up() {
        let (mut session, shared) = uac2(false);
        session.configure(48000, 16, 2).unwrap();
        assert_eq!(session.start(None).unwrap(), 20);
        assert!(play_on(&mut session, &shared, 12000) <= 1037);
        session.set_level(40).unwrap();
        assert_eq!(play_on(&mut session, &shared, 12000), 32768);
        assert_eq!(shared.stats()[stat::BIT_PERFECT], 1);
        // And a song of another rate goes on at the level it was at.
        session.configure(44100, 16, 2).unwrap();
        assert_eq!(session.start(Some(40)).unwrap(), 40);
    }

    /// The levels of the first evening on a real adapter (48 kHz, 16 bit, no volume control it can be believed about),
    /// one step at a time as the player's side moves them: what goes out is as loud as each level says.
    #[test]
    fn on_a_dac_without_a_control_every_level_is_heard_as_the_decibels_it_stands_for() {
        let (mut session, shared) = uac2(false);
        session.configure(48000, 16, 2).unwrap();
        let mut at = session.start(None).unwrap();
        assert_eq!(at, 20);
        for (goal, decibels) in [(20u8, -30.0), (26, -21.0), (29, -16.5), (11, -43.5)] {
            while at != goal {
                at = if goal > at { at + 1 } else { goal };
                session.set_level(at).unwrap();
                play_on(&mut session, &shared, 1200);
            }
            let heard = 20.0 * (play_on(&mut session, &shared, 12000) as f64 / 32768.0).log10();
            println!("level {goal}: {heard:.1} dB");
            assert!((heard - decibels).abs() < 0.2, "level {goal}: {heard:.2} dB, not {decibels}");
            assert!((session.below_full_db(goal).unwrap() - decibels).abs() < 0.01);
        }
    }

    fn volume_events(session: &Session<FakeDevice>) -> Vec<i16> {
        let level = |e: &Event| match e {
            Event::ControlOut(s, data) if s.value >> 8 == 0x02 && s.index >> 8 == 10 => {
                Some(i16::from_le_bytes([data[0], data[1]]))
            }
            _ => None,
        };
        fake(session).events.iter().filter_map(level).collect()
    }

    #[test]
    fn a_control_refused_at_the_start_goes_back_before_a_sample_and_the_software_gain_does_the_level() {
        let (mut session, shared) = uac2(true);
        session.configure(48000, 16, 2).unwrap();
        assert_eq!(session.scale_kind().unwrap(), scale_kind::DAC);
        // It does as told and says it did not.
        session.output.transport_mut().inner_mut().volume_mut(10, 0).reports = Some(0);
        assert_eq!(session.start(Some(20)).unwrap(), 20);
        assert_eq!(session.scale_kind().unwrap(), scale_kind::REFUSED);
        assert_eq!(fake(&session).volume(10, 0).current, 0, "back where it was found");
        assert_eq!(fake(&session).out_packets_seen(), 0);
        assert!(play_on(&mut session, &shared, 24000) <= 1037, "level 20 is -30 dB, in software now");
    }

    #[test]
    fn a_control_refused_while_playing_never_lets_a_louder_moment_through() {
        let (mut session, shared) = uac2(true);
        session.configure(48000, 16, 2).unwrap();
        session.start(Some(20)).unwrap();
        play_on(&mut session, &shared, 24000);
        assert_eq!(shared.stats()[stat::BIT_PERFECT], 1, "the control does it: full-scale samples are on their way");
        assert_eq!(fake(&session).volume(10, 0).current, -30 * 256);
        session.output.transport_mut().inner_mut().volume_mut(10, 0).reports = Some(0);
        session.set_level(19).unwrap();
        // Told twice, and not moved back yet: what is on its way was made for the control where it is.
        assert_eq!(volume_events(&session).len(), 3);
        shared.write(&full_scale(9600));
        let mut before = 0;
        for _ in 0..10_000 {
            before = fake(&session).received(OUT).len();
            session.pump(Duration::ZERO).unwrap();
            if fake(&session).volume(10, 0).current == 0 {
                break;
            }
        }
        assert_eq!(fake(&session).volume(10, 0).current, 0, "back where it was found");
        // Whatever the DAC gets from here on is at the software gain.
        let quiet = (32768.0 * 10f64.powf(-31.5 / 20.0)) as i32 + 2;
        for _ in 0..200 {
            session.pump(Duration::ZERO).unwrap();
        }
        let after = &fake(&session).received(OUT)[before..];
        assert!(after.len() > 4800 && peak_16(after) > quiet / 2 && peak_16(after) <= quiet, "{}", peak_16(after));
        assert_eq!(session.scale_kind().unwrap(), scale_kind::REFUSED);
    }

    #[test]
    fn a_control_that_refuses_once_is_asked_again_and_one_that_never_moved_is_left_alone() {
        let (mut session, _) = uac2(true);
        session.configure(48000, 16, 2).unwrap();
        session.output.transport_mut().inner_mut().volume_mut(10, 0).refuses = true;
        assert_eq!(session.start(None).unwrap(), 20, "the software scale's own first level");
        assert_eq!(session.first_level().unwrap(), 20);
        assert_eq!(session.scale_kind().unwrap(), scale_kind::REFUSED);
        assert_eq!(fake(&session).volume(10, 0).current, 0);
        assert_eq!(uac2(false).0.scale_kind().unwrap(), scale_kind::SOFTWARE);
    }

    #[test]
    fn started_at_level_0_not_a_sample_is_heard_until_it_is_turned_up() {
        for has_control in [true, false] {
            let (mut session, shared) = uac2(has_control);
            session.configure(48000, 16, 2).unwrap();
            assert_eq!(session.start(Some(0)).unwrap(), 0);
            shared.write(&full_scale(9600));
            for _ in 0..2_000 {
                session.pump(Duration::ZERO).unwrap();
            }
            let received = fake(&session).received(OUT);
            assert!(received.len() >= 9600 * 4 && received.iter().all(|b| *b == 0), "from the very first one");
            session.set_level(20).unwrap();
            assert!(play_on(&mut session, &shared, 24000) > 0);
        }
    }

    #[test]
    fn a_level_survives_a_pause_and_a_change_while_paused_counts() {
        let (mut session, shared) = uac2(false);
        session.configure(48000, 16, 2).unwrap();
        session.start(Some(30)).unwrap();
        play_on(&mut session, &shared, 12000);
        session.pause().unwrap();
        session.set_level(20).unwrap();
        session.resume().unwrap();
        assert!(play_on(&mut session, &shared, 12000) <= 1037, "level 20 is -30 dB here");
    }

    #[test]
    fn nothing_louder_than_a_first_start_gets_past_the_second_lock() {
        let db = |d: i16| d * volume::DB;
        for quiet in [
            StartVolume::Hardware { level: db(-40) },
            StartVolume::Hardware { level: db(-127) },
            StartVolume::Hardware { level: volume::SILENCE },
            StartVolume::Software { gain_db: -30.0 },
            StartVolume::Software { gain_db: -96.0 },
        ] {
            assert_eq!(quiet_enough(&quiet, Some(0)), Ok(()), "{quiet:?}");
        }
        for loud in [
            StartVolume::Hardware { level: db(-40) + 1 },
            StartVolume::Hardware { level: db(-20) },
            StartVolume::Hardware { level: 0 },
            StartVolume::Hardware { level: i16::MAX },
            StartVolume::Software { gain_db: -29.9 },
            StartVolume::Software { gain_db: 0.0 },
            StartVolume::Software { gain_db: 6.0 },
            StartVolume::Software { gain_db: f64::NAN },
            StartVolume::FullScale { user_accepted: false },
            StartVolume::FullScale { user_accepted: true },
        ] {
            assert!(matches!(quiet_enough(&loud, Some(0)), Err(Error::Safety(_))), "{loud:?}");
        }
        // A level is quiet only next to the DAC's loudest one, and that has to be known. The first line is a real
        // adapter (001f:0b21): it calls its full volume -127 dB.
        for (level, loudest) in [(-32513, Some(-32513)), (db(-50), Some(db(-20))), (db(-127), None)] {
            let start = StartVolume::Hardware { level };
            assert!(matches!(quiet_enough(&start, loudest), Err(Error::Safety(_))), "{level} of {loudest:?}");
        }
        assert_eq!(quiet_enough(&StartVolume::Hardware { level: db(-60) }, Some(db(-20))), Ok(()));
    }

    #[test]
    fn a_dac_that_does_not_take_its_volume_plays_nothing() {
        let raw = uac2_dac(true);
        let mut device = FakeDevice::new(&raw).with_clock(41, &RATES, 48000);
        // Its quietest level is -10 dB while it claims a range down to -127 dB.
        device.volume_mut(10, 0).min = -127 * 256;
        let (mut session, shared) = session(device, &raw);
        session.configure(48000, 16, 2).unwrap();
        // The DAC now ignores what it is told and stays at 0 dB.
        session.output.transport_mut().inner_mut().volume_mut(10, 0).min = 0;
        session.output.transport_mut().inner_mut().volume_mut(10, 0).max = 0;
        let refused = session.start_first().unwrap_err();
        assert!(refused.kind == "volume" || refused.kind == "safety", "{refused:?}");
        // Pumping after a refused start sends silence only.
        shared.write(&full_scale(4800));
        for _ in 0..200 {
            session.pump(Duration::ZERO).unwrap();
        }
        assert_eq!(peak_16(fake(&session).received(OUT)), 0);
        assert_eq!(shared.stats()[stat::FRAMES_PLAYED], 0);
    }

    #[test]
    fn a_format_the_dac_lacks_is_refused_with_the_reason_and_nothing_starts() {
        let raw = uac2_dac(true);
        let (mut session, _) = session(FakeDevice::new(&raw).with_clock(41, &[48000], 48000), &raw);
        let refused = session.configure(44100, 16, 2).unwrap_err();
        assert_eq!(refused.kind, "no_format");
        assert!(refused.message.contains("rate not offered (offers 48000 Hz)"), "{}", refused.message);
        assert_eq!(session.start_first().unwrap_err().kind, "state");
        assert_eq!(session.pump(Duration::ZERO).unwrap_err().kind, "state");
        assert_eq!(fake(&session).out_packets_seen(), 0);
    }

    #[test]
    fn an_unplug_mid_song_ends_the_pump_with_a_reason_and_closing_is_safe() {
        let raw = uac2_dac(true);
        let mut device = FakeDevice::new(&raw).with_clock(41, &RATES, 48000);
        device.disconnect_at_out_packet(3000);
        let (mut session, shared) = session(device, &raw);
        session.configure(48000, 16, 2).unwrap();
        session.start_first().unwrap();
        let song = song_bytes(48000 * 4);
        let mut written = 0;
        let mut ended = None;
        for _ in 0..1_000_000 {
            written += shared.write(&song[written..]);
            if let Err(fail) = session.pump(Duration::ZERO) {
                ended = Some(fail);
                break;
            }
        }
        let fail = ended.expect("the pump ends when the DAC is gone");
        assert_eq!(fail.kind, "disconnected");
        assert_eq!(fail.message, "the USB device is gone");
        assert!(shared.stats()[stat::FRAMES_PLAYED] > 0);
        let report = session.close();
        assert!(report.contains("iso out:"), "{report}");
        assert!(session.is_closed());
        // Closed is closed: every call says so, none panics, and closing again is nothing.
        assert_eq!(session.pump(Duration::ZERO).unwrap_err().kind, "closed");
        assert_eq!(session.configure(48000, 16, 2).unwrap_err().kind, "closed");
        assert_eq!(session.start_first().unwrap_err().kind, "closed");
        assert_eq!(session.describe().unwrap_err().kind, "closed");
        assert_eq!(session.stop().unwrap_err().kind, "closed");
        assert_eq!(session.close(), "");
    }

    #[test]
    fn closing_hands_the_dac_back_and_the_report_says_how() {
        let (mut session, shared) = uac2(true);
        assert!(fake(&session).is_claimed(0) && !fake(&session).kernel_holds(0));
        session.configure(96000, 24, 2).unwrap();
        session.start_first().unwrap();
        shared.write(&song_bytes(96000 * 6 / 10));
        for _ in 0..50 {
            session.pump(Duration::ZERO).unwrap();
        }
        session.stop().unwrap();
        assert_eq!(fake(&session).alt_setting(1), 0, "the stream is closed");
        let report = session.close();
        assert!(report.contains("release interface 1 -> ok"), "{report}");
        assert!(report.contains("release interface 0 (asking the kernel's driver back) -> ok"), "{report}");
        assert!(fake(&session).kernel_holds(0), "the kernel's driver has the DAC again");
        assert!(!fake(&session).is_claimed(0) && !fake(&session).is_claimed(1));
    }

    #[test]
    fn an_open_that_fails_says_what_was_tried() {
        let raw = uac2_dac(true);
        let mut device = FakeDevice::new(&raw);
        device.unplug();
        let Err(fail) = Session::open(device, &raw, Shared::new()) else { panic!("an unplugged DAC opened") };
        assert_eq!(fail.kind, "disconnected");
        assert!(fail.message.contains("what was done:"), "{}", fail.message);
        assert!(fail.message.contains("control in  type 0x80 request 0x08"), "{}", fail.message);

        let Err(fail) = Session::open(FakeDevice::new(&raw), &[1, 2, 3], Shared::new()) else { panic!() };
        assert_eq!(fail.kind, "descriptor");
    }

    #[test]
    fn pause_flush_and_the_published_numbers() {
        let (mut session, shared) = uac2(true);
        assert_eq!(shared.stats()[stat::DEVICE_RATE_MILLIHZ], -1);
        assert_eq!(session.resume().unwrap_err().kind, "state");
        session.configure(48000, 16, 2).unwrap();
        assert_eq!(shared.stats()[stat::DEVICE_RATE_MILLIHZ], 48_000_000);
        session.start_first().unwrap();
        let song = song_bytes(48000 * 4 * 10);
        let mut written = shared.write(&song);
        assert!(written > 0 && written < song.len(), "the queue takes a quarter of a second");
        assert_eq!(shared.stats()[stat::QUEUED_BYTES], written as i64);
        for _ in 0..40 {
            session.pump(Duration::ZERO).unwrap();
            written += shared.write(&song[written..]);
        }
        let stats = shared.stats();
        assert!(stats[stat::FRAMES_PLAYED] > 0 && stats[stat::PACKETS_OK] > 0, "{stats:?}");
        assert_eq!((stats[stat::PACKETS_FAILED], stats[stat::TRANSFER_ERRORS], stats[stat::LAST_ERROR_STATUS]), (0, 0, 0));
        assert!(stats[stat::LAST_FEEDBACK_RAW] > 0, "the fake DAC reports its rate: {stats:?}");

        session.pause().unwrap();
        session.resume().unwrap();
        // More is queued than the endpoint takes at once, so the flush has something to drop here and there.
        written += shared.write(&song[written..]);
        assert!(written > 0 && shared.stats()[stat::QUEUED_BYTES] > 0);
        let dropped = session.flush().unwrap();
        let stats = shared.stats();
        assert_eq!(dropped, 0, "what the endpoint was given has been played");
        assert_eq!(stats[stat::QUEUED_BYTES], 0, "a flush empties the queue too");
        assert_eq!(stats[stat::FRAMES_DISCARDED], dropped as i64);
        assert_eq!(stats[stat::FRAMES_IN_FLIGHT], 0);
    }

    fn ja11_at_high_speed() -> (Session<FakeDevice>, Arc<Shared>) {
        let path = concat!(env!("CARGO_MANIFEST_DIR"), "/../rust/tests/fixtures/2972_0102_jadeaudio-ja11.lsusb.txt");
        let raw = lsusb_to_raw(&std::fs::read_to_string(path).unwrap());
        let mut device = FakeDevice::new(&raw).with_clock(6, &RATES, 48000);
        // The range a real one has under Linux: -50 to 0 dB in half decibels.
        for channel in [1, 2] {
            *device.volume_mut(7, channel) = FakeVolume::new(-50 * 256, 0, 128, 0);
        }
        session(device, &raw)
    }

    /// How far below full scale a full-scale song leaves this DAC: its samples and its own control together.
    fn heard_db(session: &mut Session<FakeDevice>, shared: &Shared, rate: u32) -> f64 {
        let frames = rate as usize / 5;
        let song: Vec<u8> = (0..frames)
            .flat_map(|i| {
                let b = if i % 64 < 32 { 0x7f_ffffi32 } else { -0x80_0000 }.to_le_bytes();
                [b[0], b[1], b[2], b[0], b[1], b[2]]
            })
            .collect();
        let mut written = 0;
        while written < song.len() || shared.stats()[stat::QUEUED_BYTES] > 0 {
            written += shared.write(&song[written..]);
            session.pump(Duration::ZERO).unwrap();
        }
        let received = fake(session).received(0x04);
        let peak = received[received.len() - frames / 4 * 6..]
            .chunks_exact(3)
            .map(|c| (i32::from_le_bytes([0, c[0], c[1], c[2]]) >> 8).unsigned_abs())
            .max()
            .unwrap();
        let control = fake(session).volume(7, 1).current.max(fake(session).volume(7, 2).current);
        20.0 * (peak as f64 / 8_388_608.0).log10() + control as f64 / 256.0
    }

    #[test]
    fn an_evening_on_the_ja11_at_high_speed_is_never_louder_than_its_level() {
        let (mut session, shared) = ja11_at_high_speed();
        session.configure(44100, 24, 2).unwrap();
        assert_eq!(session.scale_kind().unwrap(), scale_kind::DAC);
        let first = session.start(None).unwrap();
        assert!((heard_db(&mut session, &shared, 44100) - -70.0).abs() < 1.0);
        for level in first..=24 {
            session.set_level(level).unwrap();
            let heard = heard_db(&mut session, &shared, 44100);
            assert!((heard - session.below_full_db(level).unwrap()).abs() < 0.6, "level {level}: {heard}");
        }
        // A new rate, with every question about the volume refused: still the same loudness, on the same scale.
        for rate in [96000, 48000, 88200, 44100] {
            for (request, channel) in [(0x02, 1), (0x02, 2)] {
                let device = session.output.transport_mut().inner_mut();
                device.stall_once.extend([(0xa1, request, 0x0200 | channel); 5]);
            }
            session.flush().unwrap();
            session.configure(rate, 24, 2).unwrap();
            assert_eq!(session.scale_kind().unwrap(), scale_kind::DAC, "{rate}");
            session.start(Some(24)).unwrap();
            let heard = heard_db(&mut session, &shared, rate);
            assert!((heard - session.below_full_db(24).unwrap()).abs() < 0.6, "{rate}: {heard}");
        }
        assert!(fake(&session).violations.is_empty(), "{:?}", fake(&session).violations);
        session.close();
        assert_eq!(fake(&session).volume(7, 1).current, 0, "Android gets the control as it was");
    }

    #[test]
    fn a_stall_says_so_by_its_kind() {
        let (mut session, shared) = ja11_at_high_speed();
        session.configure(44100, 24, 2).unwrap();
        session.start(None).unwrap();
        shared.write(&vec![1; 44100 * 6]);
        session.pump(Duration::ZERO).unwrap();
        session.output.transport_mut().inner_mut().stuck = true;
        let fail = (0..100).find_map(|_| {
            std::thread::sleep(Duration::from_millis(10));
            session.pump(Duration::ZERO).err()
        });
        assert_eq!(fail.expect("the stall is noticed").kind, "stalled");
        session.stop().unwrap();
        session.configure(44100, 24, 2).unwrap();
        session.start(Some(10)).unwrap();
        assert!(session.pump(Duration::ZERO).is_ok());
    }

    #[test]
    fn the_description_comes_through_the_session_and_leaves_the_dac_alone() {
        let (mut session, _) = uac2(true);
        let text = session.describe().unwrap();
        assert!(text.contains("== playback settings =="), "{text}");
        assert_eq!(fake(&session).clock_rate(41), 48000, "describing sets no clock");
        assert_eq!(fake(&session).volume(10, 0).current, 0, "and no volume");
        assert_eq!(fake(&session).alt_setting(1), 0);
        let trace = session.trace();
        assert!(trace.contains("claim interface 0"), "{trace}");
        assert!(!trace.contains("control out"), "describing only asks: {trace}");
    }
}
