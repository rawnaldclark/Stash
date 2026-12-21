//! A transport that writes down what the driver did to the device and what came back.
//!
//! The driver's real transport has never met most DACs, and when one misbehaves the only evidence is what was sent
//! and how the device or the kernel answered. [`Traced`] wraps any [`UsbTransport`] and keeps:
//!
//! - a line for every control request, claim, release and alternate setting, with its outcome, and the transport's
//!   own notes (on Android: which kernel driver held an interface, and whether it came back);
//! - a line for the first few isochronous transfers each way and for the first errors, and counters for all of them:
//!   packets that went through, packets that did not and with which status, and the last raw feedback report.
//!
//! The log lives behind an `Arc`, outside the transport: `UsbOutput::open` consumes the transport, and when it fails
//! (the claim is refused, say) the log is exactly what is wanted and the transport is gone.

use stash_usbaudio::error::TransportError;
use stash_usbaudio::transport::{IsoCompletion, Setup, Speed, TransferStatus, UsbTransport};
use std::collections::VecDeque;
use std::fmt::Write as _;
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

/// Lines kept when nobody reads them; older ones make room and are counted.
const MAX_LINES: usize = 600;
/// Isochronous transfers written out in full, each way, before only errors are.
const FIRST_TRANSFERS: u64 = 3;
/// Isochronous error lines written out; the counters go on.
const MAX_ERROR_LINES: u64 = 24;
/// Distinct error statuses told apart in the counters.
const MAX_STATUSES: usize = 8;

/// What the isochronous endpoints did, in numbers.
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct IsoCounters {
    pub out_transfers_submitted: u64,
    pub out_packets_submitted: u64,
    /// Submissions the host refused, and the first reason.
    pub submit_errors: u64,
    pub first_submit_error: Option<TransportError>,
    pub out_transfers_completed: u64,
    /// Transfers that came back cancelled (a flush or a stop).
    pub out_transfers_cancelled: u64,
    /// Transfers that came back with an error of their own (not a cancel, not an unplug).
    pub out_transfers_failed: u64,
    pub out_packets_ok: u64,
    /// Packets of completed transfers with an error status.
    pub out_packets_failed: u64,
    /// Packets without an error status that carried fewer bytes than they were given.
    pub out_packets_short: u64,
    /// Error statuses of packets and transfers (negative `errno` on Linux) with how often each was seen.
    pub statuses: Vec<(i32, u64)>,
    /// The most recent error status.
    pub last_status: i32,
    pub in_transfers_submitted: u64,
    pub in_packets_ok: u64,
    pub in_packets_failed: u64,
    /// The last feedback report as it came off the bus: its bytes (up to 4) and how many there were.
    pub last_feedback: Option<([u8; 4], u8)>,
    /// The lowest and highest report seen, read as a little-endian number of that many bytes.
    pub feedback_range: Option<(u32, u32)>,
}

impl IsoCounters {
    fn count_status(&mut self, status: i32) {
        self.last_status = status;
        match self.statuses.iter_mut().find(|(s, _)| *s == status) {
            Some((_, count)) => *count += 1,
            None if self.statuses.len() < MAX_STATUSES => self.statuses.push((status, 1)),
            None => {}
        }
    }

    /// The last feedback report as one number (little-endian), for a statistics array.
    pub fn last_feedback_raw(&self) -> Option<u32> {
        self.last_feedback.map(|(bytes, _)| u32::from_le_bytes(bytes))
    }

    /// A few lines for the end of a log.
    pub fn summary(&self) -> String {
        let mut out = String::new();
        let _ = writeln!(
            out,
            "iso out: {} transfers ({} packets) submitted, {} completed, {} cancelled, {} failed",
            self.out_transfers_submitted,
            self.out_packets_submitted,
            self.out_transfers_completed,
            self.out_transfers_cancelled,
            self.out_transfers_failed
        );
        let _ = writeln!(
            out,
            "iso out packets: {} ok, {} failed, {} short",
            self.out_packets_ok, self.out_packets_failed, self.out_packets_short
        );
        if self.submit_errors > 0 {
            let first = self.first_submit_error.map(|e| e.to_string()).unwrap_or_default();
            let _ = writeln!(out, "submissions refused: {} (first: {first})", self.submit_errors);
        }
        if !self.statuses.is_empty() {
            let list: Vec<String> = self.statuses.iter().map(|(s, n)| format!("{s} x{n}")).collect();
            let _ = writeln!(out, "error statuses seen: {}", list.join(", "));
        }
        match (self.last_feedback, self.feedback_range) {
            (Some((bytes, len)), Some((low, high))) => {
                let _ = writeln!(
                    out,
                    "feedback: {} requests, {} reports, {} failed; last {} ({} bytes); raw range {low:#x} to {high:#x}",
                    self.in_transfers_submitted,
                    self.in_packets_ok,
                    self.in_packets_failed,
                    hex(&bytes[..len as usize]),
                    len
                );
            }
            _ => {
                let _ = writeln!(
                    out,
                    "feedback: {} requests, no report received, {} failed",
                    self.in_transfers_submitted, self.in_packets_failed
                );
            }
        }
        out
    }
}

/// The log of one device.
pub struct TraceLog {
    lines: VecDeque<String>,
    dropped: u64,
    started: Instant,
    error_lines: u64,
    pub iso: IsoCounters,
}

impl TraceLog {
    fn new() -> Self {
        Self { lines: VecDeque::new(), dropped: 0, started: Instant::now(), error_lines: 0, iso: IsoCounters::default() }
    }

    pub fn line(&mut self, text: impl AsRef<str>) {
        if self.lines.len() == MAX_LINES {
            self.lines.pop_front();
            self.dropped += 1;
        }
        let at = self.started.elapsed().as_secs_f64() * 1000.0;
        self.lines.push_back(format!("{at:9.1} ms  {}", text.as_ref()));
    }

    fn error_line(&mut self, text: impl AsRef<str>) {
        self.error_lines += 1;
        if self.error_lines <= MAX_ERROR_LINES {
            self.line(text);
        } else if self.error_lines == MAX_ERROR_LINES + 1 {
            self.line("(more isochronous errors follow; see the counters)");
        }
    }

    /// Hands over the lines written since the last call.
    pub fn take_lines(&mut self) -> Vec<String> {
        let mut out = Vec::with_capacity(self.lines.len() + 1);
        if self.dropped > 0 {
            out.push(format!("({} older lines were dropped)", self.dropped));
            self.dropped = 0;
        }
        out.extend(self.lines.drain(..));
        out
    }
}

pub type SharedTrace = Arc<Mutex<TraceLog>>;

pub fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
}

/// Bytes as hex, cut after 24 of them.
pub fn hex(bytes: &[u8]) -> String {
    let mut out = String::with_capacity(bytes.len() * 3);
    for (i, byte) in bytes.iter().take(24).enumerate() {
        if i > 0 {
            out.push(' ');
        }
        let _ = write!(out, "{byte:02x}");
    }
    if bytes.len() > 24 {
        let _ = write!(out, " ... ({} bytes)", bytes.len());
    }
    out
}

fn setup_text(setup: Setup) -> String {
    format!(
        "type {:#04x} request {:#04x} value {:#06x} index {:#06x}",
        setup.request_type, setup.request, setup.value, setup.index
    )
}

pub struct Traced<T> {
    inner: T,
    log: SharedTrace,
}

impl<T: UsbTransport> Traced<T> {
    /// Wraps `inner`. The second value is the log, which outlives the transport.
    pub fn new(inner: T) -> (Self, SharedTrace) {
        let log = Arc::new(Mutex::new(TraceLog::new()));
        (Self { inner, log: log.clone() }, log)
    }

    pub fn inner(&self) -> &T {
        &self.inner
    }

    pub fn inner_mut(&mut self) -> &mut T {
        &mut self.inner
    }

    /// Moves the transport's own notes into the log, in the place they belong.
    fn collect_notes(&mut self) {
        let notes = self.inner.take_notes();
        if !notes.is_empty() {
            let mut log = lock(&self.log);
            for note in notes {
                log.line(format!("host: {note}"));
            }
        }
    }
}

fn outcome<V>(result: &Result<V, TransportError>) -> String {
    match result {
        Ok(_) => "ok".into(),
        Err(e) => format!("FAILED: {e}"),
    }
}

impl<T: UsbTransport> UsbTransport for Traced<T> {
    fn speed(&mut self) -> Option<Speed> {
        let speed = self.inner.speed();
        lock(&self.log).line(match speed {
            Some(speed) => format!("speed: the host reports {speed:?}"),
            None => "speed: the host does not report it".into(),
        });
        speed
    }

    fn control_in(&mut self, setup: Setup, data: &mut [u8], timeout: Duration) -> Result<usize, TransportError> {
        let result = self.inner.control_in(setup, data, timeout);
        let asked = data.len();
        lock(&self.log).line(match &result {
            Ok(n) => {
                format!("control in  {} asked {asked} -> {n} bytes [{}]", setup_text(setup), hex(&data[..(*n).min(asked)]))
            }
            Err(e) => format!("control in  {} asked {asked} -> FAILED: {e}", setup_text(setup)),
        });
        result
    }

    fn control_out(&mut self, setup: Setup, data: &[u8], timeout: Duration) -> Result<usize, TransportError> {
        let result = self.inner.control_out(setup, data, timeout);
        lock(&self.log).line(format!("control out {} [{}] -> {}", setup_text(setup), hex(data), outcome(&result)));
        result
    }

    fn claim_interface(&mut self, interface: u8, detach_kernel_driver: bool) -> Result<(), TransportError> {
        let result = self.inner.claim_interface(interface, detach_kernel_driver);
        self.collect_notes();
        lock(&self.log).line(format!(
            "claim interface {interface}{} -> {}",
            if detach_kernel_driver { " (taking it from the kernel's driver)" } else { "" },
            outcome(&result)
        ));
        result
    }

    fn release_interface(&mut self, interface: u8, reattach_kernel_driver: bool) -> Result<(), TransportError> {
        let result = self.inner.release_interface(interface, reattach_kernel_driver);
        self.collect_notes();
        lock(&self.log).line(format!(
            "release interface {interface}{} -> {}",
            if reattach_kernel_driver { " (asking the kernel's driver back)" } else { "" },
            outcome(&result)
        ));
        result
    }

    fn set_alt_setting(&mut self, interface: u8, alt_setting: u8) -> Result<(), TransportError> {
        let result = self.inner.set_alt_setting(interface, alt_setting);
        lock(&self.log).line(format!("interface {interface} alternate setting {alt_setting} -> {}", outcome(&result)));
        result
    }

    fn submit_iso_out(
        &mut self,
        endpoint: u8,
        data: &[u8],
        packet_lengths: &[u32],
        tag: u64,
    ) -> Result<(), TransportError> {
        let result = self.inner.submit_iso_out(endpoint, data, packet_lengths, tag);
        let mut log = lock(&self.log);
        match &result {
            Ok(()) => {
                log.iso.out_transfers_submitted += 1;
                log.iso.out_packets_submitted += packet_lengths.len() as u64;
                if log.iso.out_transfers_submitted <= FIRST_TRANSFERS {
                    let (low, high) = packet_lengths.iter().fold((u32::MAX, 0), |(l, h), p| (l.min(*p), h.max(*p)));
                    log.line(format!(
                        "iso out {endpoint:#04x}: transfer {tag}, {} packets of {low} to {high} bytes, {} bytes",
                        packet_lengths.len(),
                        data.len()
                    ));
                }
            }
            Err(e) => {
                log.iso.submit_errors += 1;
                log.iso.first_submit_error.get_or_insert(*e);
                log.error_line(format!(
                    "iso out {endpoint:#04x}: transfer {tag} ({} packets, {} bytes) REFUSED: {e}",
                    packet_lengths.len(),
                    data.len()
                ));
            }
        }
        result
    }

    fn submit_iso_in(&mut self, endpoint: u8, packet_lengths: &[u32], tag: u64) -> Result<(), TransportError> {
        let result = self.inner.submit_iso_in(endpoint, packet_lengths, tag);
        let mut log = lock(&self.log);
        match &result {
            Ok(()) => {
                log.iso.in_transfers_submitted += 1;
                if log.iso.in_transfers_submitted <= FIRST_TRANSFERS {
                    log.line(format!("iso in  {endpoint:#04x}: asked for {packet_lengths:?} bytes"));
                }
            }
            Err(e) => {
                log.iso.submit_errors += 1;
                log.iso.first_submit_error.get_or_insert(*e);
                log.error_line(format!("iso in  {endpoint:#04x}: asking for {packet_lengths:?} bytes REFUSED: {e}"));
            }
        }
        result
    }

    fn reap(
        &mut self,
        wait: Duration,
        on_complete: &mut dyn FnMut(IsoCompletion<'_>),
    ) -> Result<usize, TransportError> {
        let log = &self.log;
        let result = self.inner.reap(wait, &mut |completion| {
            record(&mut lock(log), &completion);
            on_complete(completion);
        });
        if let Err(e) = &result {
            lock(log).error_line(format!("collecting finished transfers FAILED: {e}"));
        }
        result
    }

    fn cancel_all(&mut self) -> Result<(), TransportError> {
        let pending = self.inner.pending();
        let result = self.inner.cancel_all();
        lock(&self.log).line(format!("cancel {pending} queued transfers -> {}", outcome(&result)));
        result
    }

    fn pending(&self) -> usize {
        self.inner.pending()
    }

    fn take_notes(&mut self) -> Vec<String> {
        self.inner.take_notes()
    }
}

/// Books one finished transfer.
fn record(log: &mut TraceLog, c: &IsoCompletion<'_>) {
    let is_in = c.endpoint & 0x80 != 0;
    match c.status {
        TransferStatus::Completed => {}
        TransferStatus::Cancelled => {
            if !is_in {
                log.iso.out_transfers_cancelled += 1;
            }
            return;
        }
        TransferStatus::Disconnected => {
            log.error_line(format!("iso {:#04x}: transfer {} came back: the device is gone", c.endpoint, c.tag));
            return;
        }
        TransferStatus::Error(status) => {
            log.iso.count_status(status);
            if is_in {
                log.iso.in_packets_failed += 1;
            } else {
                log.iso.out_transfers_failed += 1;
            }
            log.error_line(format!("iso {:#04x}: transfer {} came back with status {status}", c.endpoint, c.tag));
            return;
        }
    }
    if is_in {
        let Some(packet) = c.packets.first() else { return };
        if packet.status != 0 {
            log.iso.in_packets_failed += 1;
            log.iso.count_status(packet.status);
            log.error_line(format!("iso in  {:#04x}: feedback packet status {}", c.endpoint, packet.status));
            return;
        }
        let len = (packet.actual_length as usize).min(c.data.len()).min(4);
        let mut bytes = [0u8; 4];
        bytes[..len].copy_from_slice(&c.data[..len]);
        let value = u32::from_le_bytes(bytes);
        log.iso.in_packets_ok += 1;
        log.iso.last_feedback = Some((bytes, len as u8));
        log.iso.feedback_range = Some(match log.iso.feedback_range {
            Some((low, high)) => (low.min(value), high.max(value)),
            None => (value, value),
        });
        if log.iso.in_packets_ok <= FIRST_TRANSFERS {
            log.line(format!(
                "iso in  {:#04x}: feedback report [{}] ({} bytes)",
                c.endpoint,
                hex(&bytes[..len]),
                packet.actual_length
            ));
        }
        return;
    }
    log.iso.out_transfers_completed += 1;
    let (mut ok, mut failed, mut short) = (0u64, 0u64, 0u64);
    let mut first_bad = None;
    for (index, packet) in c.packets.iter().enumerate() {
        if packet.status != 0 {
            failed += 1;
            log.iso.count_status(packet.status);
            first_bad.get_or_insert((index, packet.status));
        } else if packet.actual_length != packet.length {
            short += 1;
        } else {
            ok += 1;
        }
    }
    log.iso.out_packets_ok += ok;
    log.iso.out_packets_failed += failed;
    log.iso.out_packets_short += short;
    if let Some((index, status)) = first_bad {
        log.error_line(format!(
            "iso out {:#04x}: transfer {}: {failed} of {} packets failed (packet {index}: status {status})",
            c.endpoint,
            c.tag,
            c.packets.len()
        ));
    } else if short > 0 {
        log.error_line(format!(
            "iso out {:#04x}: transfer {}: {short} of {} packets went out short",
            c.endpoint,
            c.tag,
            c.packets.len()
        ));
    } else if log.iso.out_transfers_completed <= FIRST_TRANSFERS {
        log.line(format!("iso out {:#04x}: transfer {} done, {ok} packets ok", c.endpoint, c.tag));
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::support::{MemorySource, song_bytes, uac2_dac};
    use stash_usbaudio::fake::FakeDevice;
    use stash_usbaudio::format::SourceFormat;
    use stash_usbaudio::output::{OutputOptions, UsbOutput};
    use stash_usbaudio::volume::{self, StartVolume};

    const RATES: [u32; 4] = [44100, 48000, 88200, 96000];

    fn text(log: &SharedTrace) -> String {
        lock(log).take_lines().join("\n")
    }

    #[test]
    fn the_log_tells_what_was_asked_and_what_came_back() {
        let raw = uac2_dac(true);
        let (device, log) = Traced::new(FakeDevice::new(&raw).with_clock(41, &RATES, 48000));
        let mut output = UsbOutput::open(device, &raw, OutputOptions::default()).unwrap();
        let opened = text(&log);
        assert!(opened.contains("speed: the host reports High"), "{opened}");
        // GET_CONFIGURATION, with the byte the device answered.
        assert!(opened.contains("control in  type 0x80 request 0x08 value 0x0000 index 0x0000 asked 1 -> 1 bytes [01]"));
        assert!(opened.contains("claim interface 0 (taking it from the kernel's driver) -> ok"), "{opened}");
        assert!(text(&log).is_empty(), "lines are handed over once");

        output.configure(SourceFormat { sample_rate: 44100, bits: 16, channels: 2 }).unwrap();
        let configured = text(&log);
        // SET_CUR of the clock source: 44100 as four bytes, to entity 41 of interface 0.
        assert!(
            configured.contains("control out type 0x21 request 0x01 value 0x0100 index 0x2900 [44 ac 00 00] -> ok"),
            "{configured}"
        );
        assert!(configured.contains("interface 1 alternate setting 1 -> ok"), "{configured}");

        output.start(StartVolume::Hardware { level: volume::FIRST_START_CEILING }).unwrap();
        let mut source = MemorySource::new(song_bytes(44100 * 4));
        for _ in 0..100_000 {
            if output.pump(&mut source, Duration::ZERO).unwrap().drained {
                break;
            }
        }
        let iso = lock(&log).iso.clone();
        assert!(iso.out_transfers_submitted > 200, "{iso:?}");
        assert_eq!(iso.out_transfers_completed, iso.out_transfers_submitted);
        assert_eq!(iso.out_packets_ok, iso.out_packets_submitted);
        assert_eq!((iso.out_packets_failed, iso.out_packets_short, iso.submit_errors), (0, 0, 0));
        // High speed: four bytes of 16.16, around 44.1 kHz / 8000 = 5.5125 frames a microframe.
        let (bytes, len) = iso.last_feedback.expect("the DAC reported its rate");
        assert_eq!(len, 4);
        assert_eq!(u32::from_le_bytes(bytes) >> 16, 5);
        assert!(iso.in_packets_ok > 0 && iso.in_packets_failed == 0);
        let played = text(&log);
        // The first transfers are written out, the thousands after them are only counted.
        assert_eq!(played.matches("iso out 0x01: transfer").count(), 2 * FIRST_TRANSFERS as usize, "{played}");
        assert!(played.contains("feedback report ["), "{played}");
        let summary = iso.summary();
        assert!(summary.contains("0 failed, 0 short"), "{summary}");
        assert!(summary.contains("feedback: "), "{summary}");

        output.close();
        let closed = text(&log);
        assert!(closed.contains("release interface 0 (asking the kernel's driver back) -> ok"), "{closed}");
    }

    #[test]
    fn the_log_outlives_an_open_that_failed() {
        let raw = uac2_dac(true);
        let (device, log) = Traced::new(FakeDevice::new(&raw));
        // Without detaching, the kernel's driver still holds the DAC and the claim fails.
        let options = OutputOptions { detach_kernel_driver: false, ..OutputOptions::default() };
        assert!(UsbOutput::open(device, &raw, options).is_err());
        let lines = text(&log);
        assert!(lines.contains("claim interface 0 -> FAILED: the USB interface or endpoint is busy"), "{lines}");
    }

    #[test]
    fn failed_packets_are_counted_by_status_and_an_unplug_is_written_down() {
        let raw = uac2_dac(true);
        let mut fake = FakeDevice::new(&raw).with_clock(41, &RATES, 48000);
        fake.fail_out_packet(40);
        fake.fail_out_packet(41);
        fake.disconnect_at_out_packet(2000);
        let (device, log) = Traced::new(fake);
        let mut output = UsbOutput::open(device, &raw, OutputOptions::default()).unwrap();
        output.configure(SourceFormat { sample_rate: 48000, bits: 16, channels: 2 }).unwrap();
        output.start(StartVolume::Hardware { level: volume::FIRST_START_CEILING }).unwrap();
        let mut source = MemorySource::new(song_bytes(48000 * 4));
        let mut ended = None;
        for _ in 0..100_000 {
            if let Err(e) = output.pump(&mut source, Duration::ZERO) {
                ended = Some(e);
                break;
            }
        }
        assert!(ended.is_some(), "the unplug ends the pump");
        let iso = lock(&log).iso.clone();
        assert_eq!(iso.out_packets_failed, 2);
        assert_eq!(iso.statuses.iter().map(|(_, n)| n).sum::<u64>(), 2);
        assert_ne!(iso.last_status, 0);
        let lines = text(&log);
        assert!(lines.contains("2 of 32 packets failed (packet 8: status"), "{lines}");
        assert!(lines.contains("the device is gone") || lines.contains("FAILED: the USB device is gone"), "{lines}");
    }

    #[test]
    fn old_lines_make_room_and_are_counted() {
        let mut log = TraceLog::new();
        for i in 0..MAX_LINES + 10 {
            log.line(format!("line {i}"));
        }
        let lines = log.take_lines();
        assert_eq!(lines.len(), MAX_LINES + 1);
        assert_eq!(lines[0], "(10 older lines were dropped)");
        assert!(lines[1].ends_with("line 10"));
        assert_eq!(hex(&[0u8; 30]), format!("{} ... (30 bytes)", ["00"; 24].join(" ")));
    }
}
