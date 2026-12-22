//! An in-memory USB DAC for tests: built from real raw descriptors, it answers the control requests a UAC1 or UAC2
//! device answers, keeps track of claims and alternate settings, and records every isochronous packet it is sent.
//!
//! It is strict where a real host is strict (a transfer to an endpoint that is not in the selected alternate setting
//! fails; a packet larger than the endpoint takes fails; a request to an interface the kernel driver still holds
//! fails) and it notes what a real DAC would punish with a click or silence (changing the clock while a stream is
//! open), so the driver's ordering mistakes show up as test failures.
//!
//! It also has a clock of its own: [`FakeDevice::set_device_rate_millihz`] makes it consume samples at a rate that
//! differs from the nominal one, report that rate on its feedback endpoint, and track how full its buffer is.

use crate::descriptor::{self, AltSetting, AudioFunction, ControlAccess, Entity, FeatureControl, UacVersion, UsbDevice};
use crate::error::TransportError;
use crate::schedule::{ServiceInterval, encode_feedback_full_speed, encode_feedback_high_speed};
use crate::transport::{IsoCompletion, IsoPacket, Setup, Speed, TransferStatus, UsbTransport};
use std::collections::{BTreeMap, BTreeSet, VecDeque};
use std::time::Duration;

/// Linux's `-EXDEV`: what the host reports for an isochronous packet it could not send in its slot.
pub const PACKET_MISSED: i32 = -18;

/// One thing the driver did to the device, in order.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum Event {
    Claim { interface: u8, detach: bool },
    Release { interface: u8, reattach: bool },
    SetAlt { interface: u8, alt: u8 },
    ControlIn(Setup),
    ControlOut(Setup, Vec<u8>),
    SubmitOut { endpoint: u8, packets: usize },
    SubmitIn { endpoint: u8 },
    CancelAll,
}

#[derive(Clone, Debug)]
pub struct FakeClock {
    /// (min, max, res) sub-ranges of the RANGE reply. Empty: the clock stalls the RANGE request.
    pub ranges: Vec<(u32, u32, u32)>,
    pub current: u32,
    pub valid: bool,
    /// Take a SET_CUR for a rate that is not listed and stay where it was (as some DACs do).
    pub ignores_unlisted: bool,
}

#[derive(Clone, Copy, Debug)]
pub struct FakeVolume {
    pub min: i16,
    pub max: i16,
    pub res: i16,
    pub current: i16,
    pub muted: bool,
    /// Answers a level it is sent with a stall.
    pub refuses: bool,
    /// Reports this level whatever it is at.
    pub reports: Option<i16>,
}

impl FakeVolume {
    /// A working control, unmuted; all in 1/256 dB.
    pub fn new(min: i16, max: i16, res: i16, current: i16) -> Self {
        Self { min, max, res, current, muted: false, refuses: false, reports: None }
    }
}

struct Pending {
    tag: u64,
    endpoint: u8,
    data: Vec<u8>,
    lengths: Vec<u32>,
    cancelled: bool,
}

pub struct FakeDevice {
    model: UsbDevice,
    /// What [`UsbTransport::speed`] answers.
    pub reported_speed: Option<Speed>,
    /// The speed the bus really runs at.
    pub bus_speed: Speed,
    /// Whether the device answers a device qualifier request (a high-speed capable device does).
    pub answers_qualifier: bool,
    pub configuration: u8,
    kernel_bound: BTreeSet<u8>,
    claimed: BTreeSet<u8>,
    alt: BTreeMap<u8, u8>,
    clocks: BTreeMap<u8, FakeClock>,
    selectors: BTreeMap<u8, u8>,
    volumes: BTreeMap<(u8, u8), FakeVolume>,
    endpoint_rates: BTreeMap<u8, u32>,
    /// UAC1: whether the endpoint answers GET_CUR for its sampling frequency.
    pub endpoint_rate_readable: bool,
    pending: VecDeque<Pending>,
    /// Transfers finished per [`UsbTransport::reap`] call.
    pub completions_per_reap: usize,
    /// The host has lost the audio endpoint: its transfers stay queued and nobody says so. A cancel still works, and
    /// selecting the setting again cures it.
    pub stuck: bool,
    /// GET and SET requests (type, request, wValue) answered with a stall, each entry once.
    pub stall_once: Vec<(u8, u8, u16)>,
    /// The same, left unanswered: the host gives up on them after its timeout, here at once.
    pub silent_once: Vec<(u8, u8, u16)>,
    received: BTreeMap<u8, Vec<u8>>,
    packet_sizes: BTreeMap<u8, Vec<usize>>,
    pub events: Vec<Event>,
    out_packets_seen: u64,
    fail_packets: BTreeSet<u64>,
    disconnect_at_packet: Option<u64>,
    gone: bool,
    device_rate_millihz: Option<u64>,
    /// Bytes to answer on the feedback endpoint instead of the device's rate.
    pub feedback_override: Option<Vec<u8>>,
    /// The device's buffer, in thousandths of a frame, relative to where it started.
    fifo_millis: i64,
    /// What the device's clock has consumed beyond whole thousandths of a frame, in millionths of those.
    fifo_carry: u128,
    fifo_low: i64,
    fifo_high: i64,
    /// Mistakes a real DAC would answer with noise: see the module documentation.
    pub violations: Vec<String>,
}

impl FakeDevice {
    /// A device with these raw descriptors. The kernel's audio driver holds every audio interface, as on a phone
    /// that has just been handed the DAC. Clock sources start at 48 kHz offering 44.1 and 48 kHz; volume controls
    /// that the descriptors mark as settable start at 0 dB with a range of -127 dB to 0 dB in 1 dB steps.
    pub fn new(raw: &[u8]) -> Self {
        let model = descriptor::parse(raw).expect("fake device descriptors");
        let mut device = Self {
            reported_speed: Some(Speed::High),
            bus_speed: Speed::High,
            answers_qualifier: true,
            configuration: model.configurations.first().map_or(0, |c| c.value),
            kernel_bound: BTreeSet::new(),
            claimed: BTreeSet::new(),
            alt: BTreeMap::new(),
            clocks: BTreeMap::new(),
            selectors: BTreeMap::new(),
            volumes: BTreeMap::new(),
            endpoint_rates: BTreeMap::new(),
            endpoint_rate_readable: true,
            pending: VecDeque::new(),
            completions_per_reap: usize::MAX,
            stuck: false,
            stall_once: Vec::new(),
            silent_once: Vec::new(),
            received: BTreeMap::new(),
            packet_sizes: BTreeMap::new(),
            events: Vec::new(),
            out_packets_seen: 0,
            fail_packets: BTreeSet::new(),
            disconnect_at_packet: None,
            gone: false,
            device_rate_millihz: None,
            feedback_override: None,
            fifo_millis: 0,
            fifo_carry: 0,
            fifo_low: 0,
            fifo_high: 0,
            violations: Vec::new(),
            model,
        };
        for function in device.model.configurations.iter().flat_map(|c| &c.functions) {
            device.kernel_bound.insert(function.control_interface);
            device.kernel_bound.extend(function.streams.iter().map(|s| s.number));
            for entity in &function.entities {
                match entity {
                    Entity::ClockSource { id, .. } => {
                        device.clocks.insert(
                            *id,
                            FakeClock {
                                ranges: vec![(44100, 44100, 0), (48000, 48000, 0)],
                                current: 48000,
                                valid: true,
                                ignores_unlisted: false,
                            },
                        );
                    }
                    Entity::ClockSelector { id, .. } => {
                        device.selectors.insert(*id, 1);
                    }
                    Entity::FeatureUnit { id, controls, .. } => {
                        for channel in 0..controls.len() as u8 {
                            let volume = entity.feature_control(function.version, channel, FeatureControl::Volume);
                            let mute = entity.feature_control(function.version, channel, FeatureControl::Mute);
                            if volume != ControlAccess::Absent || mute != ControlAccess::Absent {
                                device.volumes.insert(
                                    (*id, channel),
                                    FakeVolume::new(-127 * 256, 0, 256, 0),
                                );
                            }
                        }
                    }
                    _ => {}
                }
            }
        }
        device
    }

    pub fn full_speed(mut self) -> Self {
        self.reported_speed = Some(Speed::Full);
        self.bus_speed = Speed::Full;
        self.answers_qualifier = false;
        self
    }

    /// Sets the rates clock source `id` lists, each as a single rate, and the rate it is at.
    pub fn with_clock(mut self, id: u8, rates: &[u32], current: u32) -> Self {
        let clock = self.clocks.get_mut(&id).expect("no such clock source in the descriptors");
        clock.ranges = rates.iter().map(|r| (*r, *r, 0)).collect();
        clock.current = current;
        self
    }

    pub fn clock_mut(&mut self, id: u8) -> &mut FakeClock {
        self.clocks.get_mut(&id).expect("no such clock source")
    }

    pub fn clock_rate(&self, id: u8) -> u32 {
        self.clocks[&id].current
    }

    pub fn set_selector(&mut self, id: u8, pin: u8) {
        self.selectors.insert(id, pin);
    }

    pub fn volume_mut(&mut self, unit: u8, channel: u8) -> &mut FakeVolume {
        self.volumes.get_mut(&(unit, channel)).expect("no such volume control")
    }

    pub fn volume(&self, unit: u8, channel: u8) -> FakeVolume {
        self.volumes[&(unit, channel)]
    }

    pub fn endpoint_rate(&self, endpoint: u8) -> Option<u32> {
        self.endpoint_rates.get(&endpoint).copied()
    }

    /// The DAC's own clock: it consumes this many thousandths of a frame per second, and says so on its feedback
    /// endpoint.
    pub fn set_device_rate_millihz(&mut self, millihz: u64) {
        self.device_rate_millihz = Some(millihz);
    }

    /// The `index`-th OUT packet from now on the bus (counting from the first ever sent, 0-based) is lost.
    pub fn fail_out_packet(&mut self, index: u64) {
        self.fail_packets.insert(index);
    }

    /// The device is unplugged just before OUT packet `index`.
    pub fn disconnect_at_out_packet(&mut self, index: u64) {
        self.disconnect_at_packet = Some(index);
    }

    pub fn unplug(&mut self) {
        self.gone = true;
    }

    /// Every byte delivered to `endpoint`, in bus order.
    pub fn received(&self, endpoint: u8) -> &[u8] {
        self.received.get(&endpoint).map_or(&[], Vec::as_slice)
    }

    /// The size of every packet delivered to `endpoint`, in bus order.
    pub fn packet_sizes(&self, endpoint: u8) -> &[usize] {
        self.packet_sizes.get(&endpoint).map_or(&[], Vec::as_slice)
    }

    pub fn out_packets_seen(&self) -> u64 {
        self.out_packets_seen
    }

    pub fn alt_setting(&self, interface: u8) -> u8 {
        self.alt.get(&interface).copied().unwrap_or(0)
    }

    pub fn is_claimed(&self, interface: u8) -> bool {
        self.claimed.contains(&interface)
    }

    /// True while the kernel's own driver holds the interface (Android's audio system can use the DAC).
    pub fn kernel_holds(&self, interface: u8) -> bool {
        self.kernel_bound.contains(&interface)
    }

    /// The lowest and highest fill of the device's buffer since the start, in frames relative to the start.
    pub fn fifo_range_frames(&self) -> (i64, i64) {
        (self.fifo_low / 1000, self.fifo_high / 1000)
    }

    /// Fails when this request is one the test has the device refuse or ignore.
    fn answers(&mut self, setup: Setup) -> Result<(), TransportError> {
        let asked = (setup.request_type, setup.request, setup.value);
        for (requests, error) in
            [(&mut self.stall_once, TransportError::Stall), (&mut self.silent_once, TransportError::Timeout)]
        {
            if let Some(at) = requests.iter().position(|r| *r == asked) {
                requests.remove(at);
                return Err(error);
            }
        }
        Ok(())
    }

    /// Audio transfers queued now, and the packets in them.
    pub fn queued(&self) -> (usize, usize) {
        let out = self.pending.iter().filter(|p| p.endpoint & 0x80 == 0);
        out.fold((0, 0), |(transfers, packets), p| (transfers + 1, packets + p.lengths.len()))
    }

    fn functions(&self) -> impl Iterator<Item = &AudioFunction> {
        self.model.configuration(self.configuration).into_iter().flat_map(|c| &c.functions)
    }

    /// The current alternate setting that holds `endpoint`, with its interface and function.
    fn find_endpoint(&self, endpoint: u8) -> Option<(&AudioFunction, u8, &AltSetting)> {
        for function in self.functions() {
            for stream in &function.streams {
                let Some(alt) = stream.alt(self.alt_setting(stream.number)) else { continue };
                let data = alt.data_endpoint.is_some_and(|e| e.address == endpoint);
                let feedback = alt.feedback_endpoint.is_some_and(|e| e.address == endpoint);
                if data || feedback {
                    return Some((function, stream.number, alt));
                }
            }
        }
        None
    }

    fn streaming_now(&self) -> bool {
        self.alt.values().any(|alt| *alt != 0)
    }

    /// usbfs claims an unclaimed interface for a request addressed to it, and fails when another driver holds it.
    fn reach_interface(&mut self, interface: u8) -> Result<(), TransportError> {
        if self.claimed.contains(&interface) {
            Ok(())
        } else if self.kernel_bound.contains(&interface) {
            Err(TransportError::Busy)
        } else {
            self.claimed.insert(interface);
            Ok(())
        }
    }

    fn class_interface_in(&mut self, setup: Setup, data: &mut [u8]) -> Result<usize, TransportError> {
        let (entity_id, interface) = ((setup.index >> 8) as u8, setup.index as u8);
        self.reach_interface(interface)?;
        let function =
            self.functions().find(|f| f.control_interface == interface).ok_or(TransportError::Stall)?.clone();
        let (control, channel) = ((setup.value >> 8) as u8, setup.value as u8);
        let reply: Vec<u8> = match function.entity(entity_id).ok_or(TransportError::Stall)? {
            Entity::ClockSource { .. } => {
                let clock = &self.clocks[&entity_id];
                match (setup.request, control) {
                    (0x01, 0x01) => clock.current.to_le_bytes().to_vec(),
                    (0x01, 0x02) => vec![clock.valid as u8],
                    (0x02, 0x01) if !clock.ranges.is_empty() => {
                        let mut out = (clock.ranges.len() as u16).to_le_bytes().to_vec();
                        for (min, max, res) in &clock.ranges {
                            out.extend([min, max, res].iter().flat_map(|v| v.to_le_bytes()));
                        }
                        out
                    }
                    _ => return Err(TransportError::Stall),
                }
            }
            Entity::ClockSelector { .. } if setup.request == 0x01 && control == 0x01 => {
                vec![self.selectors[&entity_id]]
            }
            Entity::FeatureUnit { .. } => {
                let volume = self.volumes.get(&(entity_id, channel)).ok_or(TransportError::Stall)?;
                let uac1 = function.version == UacVersion::V1;
                match (control, setup.request, uac1) {
                    (0x01, 0x81, true) | (0x01, 0x01, false) => vec![volume.muted as u8],
                    (0x02, 0x81, true) | (0x02, 0x01, false) => {
                        volume.reports.unwrap_or(volume.current).to_le_bytes().to_vec()
                    }
                    (0x02, 0x82, true) => volume.min.to_le_bytes().to_vec(),
                    (0x02, 0x83, true) => volume.max.to_le_bytes().to_vec(),
                    (0x02, 0x84, true) => volume.res.to_le_bytes().to_vec(),
                    (0x02, 0x02, false) => {
                        let mut out = 1u16.to_le_bytes().to_vec();
                        out.extend([volume.min, volume.max, volume.res].iter().flat_map(|v| v.to_le_bytes()));
                        out
                    }
                    _ => return Err(TransportError::Stall),
                }
            }
            _ => return Err(TransportError::Stall),
        };
        // A device sends at most what was asked for.
        let n = reply.len().min(data.len());
        data[..n].copy_from_slice(&reply[..n]);
        Ok(n)
    }

    fn class_interface_out(&mut self, setup: Setup, data: &[u8]) -> Result<usize, TransportError> {
        let (entity_id, interface) = ((setup.index >> 8) as u8, setup.index as u8);
        self.reach_interface(interface)?;
        let function =
            self.functions().find(|f| f.control_interface == interface).ok_or(TransportError::Stall)?.clone();
        let (control, channel) = ((setup.value >> 8) as u8, setup.value as u8);
        let entity = function.entity(entity_id).ok_or(TransportError::Stall)?;
        match entity {
            Entity::ClockSource { controls, .. } if setup.request == 0x01 && control == 0x01 && data.len() == 4 => {
                if !ControlAccess::from_pair(*controls as u32).writable() {
                    return Err(TransportError::Stall);
                }
                let rate = u32::from_le_bytes([data[0], data[1], data[2], data[3]]);
                let streaming = self.streaming_now();
                let clock = self.clocks.get_mut(&entity_id).expect("clock");
                let listed = clock.ranges.iter().any(|(min, max, _)| (*min..=*max).contains(&rate));
                if !listed && !clock.ignores_unlisted {
                    return Err(TransportError::Stall);
                }
                if listed {
                    if streaming && clock.current != rate {
                        self.violations.push(format!("clock {entity_id} changed to {rate} Hz while a stream was open"));
                    }
                    clock.current = rate;
                }
            }
            Entity::FeatureUnit { .. } if setup.request == 0x01 => {
                let which = if control == 0x01 { FeatureControl::Mute } else { FeatureControl::Volume };
                if !entity.feature_control(function.version, channel, which).writable() {
                    return Err(TransportError::Stall);
                }
                let volume = self.volumes.get_mut(&(entity_id, channel)).ok_or(TransportError::Stall)?;
                match (control, data.len()) {
                    (0x01, 1) => volume.muted = data[0] != 0,
                    (0x02, 2) if volume.refuses => return Err(TransportError::Stall),
                    (0x02, 2) => {
                        // A real control settles on a level it has.
                        let asked = i16::from_le_bytes([data[0], data[1]]);
                        volume.current = asked.clamp(volume.min, volume.max);
                    }
                    _ => return Err(TransportError::Stall),
                }
            }
            _ => return Err(TransportError::Stall),
        }
        Ok(data.len())
    }

    fn consume(&mut self, frames: i64, interval: ServiceInterval) {
        let Some(rate) = self.device_rate_millihz else { return };
        // millihertz * microseconds / 10^6 = thousandths of a frame; the remainder is carried, so the device's
        // clock is exact over any length of time.
        let exact = rate as u128 * interval.micros() as u128 + self.fifo_carry;
        self.fifo_carry = exact % 1_000_000;
        self.fifo_millis += frames * 1000 - (exact / 1_000_000) as i64;
        self.fifo_low = self.fifo_low.min(self.fifo_millis);
        self.fifo_high = self.fifo_high.max(self.fifo_millis);
    }
}

impl UsbTransport for FakeDevice {
    fn speed(&mut self) -> Option<Speed> {
        self.reported_speed
    }

    fn control_in(&mut self, setup: Setup, data: &mut [u8], _timeout: Duration) -> Result<usize, TransportError> {
        if self.gone {
            return Err(TransportError::Disconnected);
        }
        self.events.push(Event::ControlIn(setup));
        self.answers(setup)?;
        match (setup.request_type, setup.request) {
            // GET_CONFIGURATION
            (0x80, 0x08) if !data.is_empty() => {
                data[0] = self.configuration;
                Ok(1)
            }
            // GET_DESCRIPTOR(DEVICE_QUALIFIER)
            (0x80, 0x06) if setup.value >> 8 == 0x06 => {
                if !self.answers_qualifier {
                    return Err(TransportError::Stall);
                }
                let qualifier = [10, 6, 0x00, 0x02, 0, 0, 0, 64, 1, 0];
                let n = qualifier.len().min(data.len());
                data[..n].copy_from_slice(&qualifier[..n]);
                Ok(n)
            }
            (0xa1, _) => self.class_interface_in(setup, data),
            // UAC1 GET_CUR of an endpoint's sampling frequency.
            (0xa2, 0x81) if setup.value == 0x0100 && data.len() >= 3 => {
                if !self.endpoint_rate_readable {
                    return Err(TransportError::Stall);
                }
                let rate = self.endpoint_rates.get(&(setup.index as u8)).copied().ok_or(TransportError::Stall)?;
                data[..3].copy_from_slice(&rate.to_le_bytes()[..3]);
                Ok(3)
            }
            _ => Err(TransportError::Stall),
        }
    }

    fn control_out(&mut self, setup: Setup, data: &[u8], _timeout: Duration) -> Result<usize, TransportError> {
        if self.gone {
            return Err(TransportError::Disconnected);
        }
        self.events.push(Event::ControlOut(setup, data.to_vec()));
        self.answers(setup)?;
        match (setup.request_type, setup.request) {
            (0x21, _) => self.class_interface_out(setup, data),
            // UAC1 SET_CUR of an endpoint's sampling frequency: the endpoint must be in the selected setting and
            // have the control, and the setting must list the rate.
            (0x22, 0x01) if setup.value == 0x0100 && data.len() == 3 => {
                let endpoint = setup.index as u8;
                let rate = u32::from_le_bytes([data[0], data[1], data[2], 0]);
                let (_, _, alt) = self.find_endpoint(endpoint).ok_or(TransportError::Stall)?;
                let has_control = alt.data_endpoint.is_some_and(|e| e.sampling_frequency_control);
                let listed = match alt.format.as_ref().map(|f| &f.rates) {
                    Some(descriptor::RateList::Discrete(rates)) => rates.contains(&rate),
                    Some(descriptor::RateList::Continuous { min, max }) => (*min..=*max).contains(&rate),
                    _ => false,
                };
                if !has_control || !listed {
                    return Err(TransportError::Stall);
                }
                self.endpoint_rates.insert(endpoint, rate);
                Ok(3)
            }
            _ => Err(TransportError::Stall),
        }
    }

    fn claim_interface(&mut self, interface: u8, detach_kernel_driver: bool) -> Result<(), TransportError> {
        if self.gone {
            return Err(TransportError::Disconnected);
        }
        self.events.push(Event::Claim { interface, detach: detach_kernel_driver });
        if self.kernel_bound.contains(&interface) {
            if !detach_kernel_driver {
                return Err(TransportError::Busy);
            }
            // The kernel's audio driver holds a function as a whole: unbinding one interface unbinds them all.
            let function: Vec<u8> = self
                .functions()
                .filter(|f| f.control_interface == interface || f.streams.iter().any(|s| s.number == interface))
                .flat_map(|f| std::iter::once(f.control_interface).chain(f.streams.iter().map(|s| s.number)))
                .collect();
            for number in function {
                self.kernel_bound.remove(&number);
            }
            self.kernel_bound.remove(&interface);
        }
        self.claimed.insert(interface);
        Ok(())
    }

    fn release_interface(&mut self, interface: u8, reattach_kernel_driver: bool) -> Result<(), TransportError> {
        if self.gone {
            return Err(TransportError::Disconnected);
        }
        self.events.push(Event::Release { interface, reattach: reattach_kernel_driver });
        if !self.claimed.remove(&interface) {
            return Err(TransportError::Invalid);
        }
        if self.alt_setting(interface) != 0 {
            self.violations.push(format!("interface {interface} released while its stream was open"));
        }
        if reattach_kernel_driver {
            self.kernel_bound.insert(interface);
        }
        Ok(())
    }

    fn set_alt_setting(&mut self, interface: u8, alt_setting: u8) -> Result<(), TransportError> {
        if self.gone {
            return Err(TransportError::Disconnected);
        }
        self.events.push(Event::SetAlt { interface, alt: alt_setting });
        if !self.claimed.contains(&interface) {
            return Err(TransportError::Invalid);
        }
        let exists = self
            .functions()
            .flat_map(|f| &f.streams)
            .any(|s| s.number == interface && s.alt(alt_setting).is_some());
        if !exists {
            return Err(TransportError::Invalid);
        }
        if !self.pending.is_empty() {
            // The host kills queued transfers on SET_INTERFACE; a driver that relies on that loses audio silently.
            return Err(TransportError::Busy);
        }
        self.alt.insert(interface, alt_setting);
        self.stuck = false;
        Ok(())
    }

    fn submit_iso_out(
        &mut self,
        endpoint: u8,
        data: &[u8],
        packet_lengths: &[u32],
        tag: u64,
    ) -> Result<(), TransportError> {
        if self.gone {
            return Err(TransportError::Disconnected);
        }
        self.events.push(Event::SubmitOut { endpoint, packets: packet_lengths.len() });
        let (_, interface, alt) = self.find_endpoint(endpoint).ok_or(TransportError::Invalid)?;
        let data_endpoint = alt.data_endpoint.filter(|e| e.address == endpoint && !e.is_in());
        let Some(data_endpoint) = data_endpoint else { return Err(TransportError::Invalid) };
        if !self.claimed.contains(&interface)
            || packet_lengths.is_empty()
            || packet_lengths.len() > 128
            || packet_lengths.iter().any(|l| *l as usize > data_endpoint.max_packet_bytes())
            || packet_lengths.iter().map(|l| *l as usize).sum::<usize>() != data.len()
        {
            return Err(TransportError::Invalid);
        }
        self.pending.push_back(Pending {
            tag,
            endpoint,
            data: data.to_vec(),
            lengths: packet_lengths.to_vec(),
            cancelled: false,
        });
        Ok(())
    }

    fn submit_iso_in(&mut self, endpoint: u8, packet_lengths: &[u32], tag: u64) -> Result<(), TransportError> {
        if self.gone {
            return Err(TransportError::Disconnected);
        }
        self.events.push(Event::SubmitIn { endpoint });
        let (_, interface, alt) = self.find_endpoint(endpoint).ok_or(TransportError::Invalid)?;
        let Some(feedback) = alt.feedback_endpoint.filter(|e| e.address == endpoint) else {
            return Err(TransportError::Invalid);
        };
        // The kernel refuses a packet longer than the endpoint's wMaxPacketSize (EMSGSIZE).
        if !self.claimed.contains(&interface)
            || packet_lengths.is_empty()
            || packet_lengths.iter().any(|l| *l as usize > feedback.max_packet_bytes())
        {
            return Err(TransportError::Invalid);
        }
        self.pending.push_back(Pending {
            tag,
            endpoint,
            data: Vec::new(),
            lengths: packet_lengths.to_vec(),
            cancelled: false,
        });
        Ok(())
    }

    fn reap(
        &mut self,
        _wait: Duration,
        on_complete: &mut dyn FnMut(IsoCompletion<'_>),
    ) -> Result<usize, TransportError> {
        let mut done = 0;
        while done < self.completions_per_reap {
            let next = self.pending.iter().position(|p| !self.stuck || p.cancelled || p.endpoint & 0x80 != 0);
            let Some(transfer) = next.and_then(|i| self.pending.remove(i)) else { break };
            done += 1;
            let mut packets: Vec<IsoPacket> =
                transfer.lengths.iter().map(|l| IsoPacket { length: *l, actual_length: 0, status: 0 }).collect();
            if transfer.cancelled {
                on_complete(IsoCompletion {
                    tag: transfer.tag,
                    endpoint: transfer.endpoint,
                    status: TransferStatus::Cancelled,
                    packets: &packets,
                    data: &[],
                });
                continue;
            }
            if transfer.endpoint & 0x80 != 0 {
                // Feedback: the device's rate in the format of the bus speed.
                let rate = self.device_rate_millihz.or_else(|| {
                    let (function, _, alt) = self.find_endpoint(transfer.endpoint)?;
                    nominal_millihz(self, function, alt)
                });
                let report = match (&self.feedback_override, rate, self.gone) {
                    (_, _, true) => Vec::new(),
                    (Some(bytes), _, _) => bytes.clone(),
                    (None, Some(rate), _) if self.bus_speed == Speed::Full => encode_feedback_full_speed(rate).to_vec(),
                    (None, Some(rate), _) => encode_feedback_high_speed(rate).to_vec(),
                    (None, None, _) => Vec::new(),
                };
                let n = report.len().min(packets[0].length as usize);
                packets[0].actual_length = n as u32;
                on_complete(IsoCompletion {
                    tag: transfer.tag,
                    endpoint: transfer.endpoint,
                    status: if self.gone { TransferStatus::Disconnected } else { TransferStatus::Completed },
                    packets: &packets,
                    data: &report[..n],
                });
                continue;
            }
            let layout = self.find_endpoint(transfer.endpoint).map(|(_, _, alt)| {
                let format = alt.format.as_ref().expect("a data endpoint has a format");
                let frame = format.subslot_bytes as usize * format.channels as usize;
                let interval = ServiceInterval::new(self.bus_speed, alt.data_endpoint.expect("data").interval);
                (frame.max(1), interval.expect("fake interval"))
            });
            let mut offset = 0;
            for packet in &mut packets {
                let bytes = &transfer.data[offset..offset + packet.length as usize];
                offset += packet.length as usize;
                if self.disconnect_at_packet == Some(self.out_packets_seen) {
                    self.gone = true;
                }
                if self.gone {
                    packet.status = -19; // -ENODEV
                    continue;
                }
                let index = self.out_packets_seen;
                self.out_packets_seen += 1;
                if self.fail_packets.contains(&index) {
                    packet.status = PACKET_MISSED;
                    if let Some((_, interval)) = layout {
                        self.consume(0, interval);
                    }
                    continue;
                }
                packet.actual_length = packet.length;
                self.received.entry(transfer.endpoint).or_default().extend_from_slice(bytes);
                self.packet_sizes.entry(transfer.endpoint).or_default().push(bytes.len());
                if let Some((frame, interval)) = layout {
                    self.consume((bytes.len() / frame) as i64, interval);
                }
            }
            on_complete(IsoCompletion {
                tag: transfer.tag,
                endpoint: transfer.endpoint,
                status: if self.gone { TransferStatus::Disconnected } else { TransferStatus::Completed },
                packets: &packets,
                data: &[],
            });
        }
        if done == 0 && self.gone {
            return Err(TransportError::Disconnected);
        }
        Ok(done)
    }

    fn cancel_all(&mut self) -> Result<(), TransportError> {
        self.events.push(Event::CancelAll);
        for transfer in &mut self.pending {
            transfer.cancelled = true;
        }
        Ok(())
    }

    fn pending(&self) -> usize {
        self.pending.len()
    }
}

/// The rate the stream of `alt` is nominally at: its clock's, or its endpoint's.
fn nominal_millihz(device: &FakeDevice, function: &AudioFunction, alt: &AltSetting) -> Option<u64> {
    let rate = match crate::format::terminal_clock(function, alt) {
        Some(mut id) => {
            // Follow selectors and multipliers to the source.
            for _ in 0..8 {
                match function.entity(id)? {
                    Entity::ClockSelector { sources, .. } => {
                        id = *sources.get(device.selectors.get(&id).copied()? as usize - 1)?;
                    }
                    Entity::ClockMultiplier { source, .. } => id = *source,
                    _ => break,
                }
            }
            device.clocks.get(&id)?.current
        }
        None => device.endpoint_rates.get(&alt.data_endpoint?.address).copied()?,
    };
    Some(rate as u64 * 1000)
}
