//! Sample rates: which ones the device runs at, and putting it at one.
//!
//! UAC1 writes the rates into each alternate setting's format descriptor, and the rate is set on the data endpoint
//! (a 3-byte SET_CUR to the sampling frequency control, when the endpoint has one).
//!
//! UAC2 moved all of it to clock entities. A terminal names a clock entity; that is a clock source, or a clock
//! selector or multiplier in front of one. The rates are the clock source's and are not in the descriptors: the
//! source is asked with a RANGE request, and set with SET_CUR on its sampling frequency control.
//!
//! Nothing here ever settles for another rate. A rate the clock does not list is not requested (some DACs accept the
//! request and then play silence), and after every change the rate is read back.

use crate::descriptor::{AudioFunction, ControlAccess, Entity, UacVersion};
use crate::error::{Error, Result, TransportError};
use crate::transport::{Setup, UsbTransport, get_exact, request_type, set, twice};

/// UAC2 request codes (A.14) and UAC1 ones (A.9).
pub mod request {
    pub const CUR: u8 = 0x01;
    pub const RANGE: u8 = 0x02;
    pub const UAC1_SET_CUR: u8 = 0x01;
    pub const UAC1_GET_CUR: u8 = 0x81;
    pub const UAC1_GET_MIN: u8 = 0x82;
    pub const UAC1_GET_MAX: u8 = 0x83;
    pub const UAC1_GET_RES: u8 = 0x84;
}

/// `CS_SAM_FREQ_CONTROL` of a clock source, and `SAMPLING_FREQ_CONTROL` of a UAC1 endpoint: the same number.
const SAMPLING_FREQUENCY: u16 = 0x01;
/// `CS_CLOCK_VALID_CONTROL`.
const CLOCK_VALID: u16 = 0x02;
/// `CX_CLOCK_SELECTOR_CONTROL`.
const CLOCK_SELECTOR: u16 = 0x01;

/// More sub-ranges than this in a RANGE reply is taken as a broken device.
const MAX_SUBRANGES: usize = 256;

/// One sub-range of a clock source: a single rate when `min == max`, otherwise every rate from `min` to `max` in
/// steps of `res` (any rate when `res` is 0 or 1).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct RateRange {
    pub min: u32,
    pub max: u32,
    pub res: u32,
}

impl RateRange {
    pub fn contains(&self, rate: u32) -> bool {
        (self.min..=self.max).contains(&rate) && (self.res <= 1 || (rate - self.min).is_multiple_of(self.res))
    }
}

/// How a clock source is reached from a terminal.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ClockPath {
    /// The clock entity the terminal names.
    pub terminal_clock: u8,
    /// The clock source at the end of the path: the entity the rate is read from and set on.
    pub source: u8,
    /// Each clock selector on the way, with the input pin (1-based) it was on.
    pub selectors: Vec<(u8, u8)>,
    /// A clock multiplier sits between the source and the terminal: the terminal then does not run at the source's
    /// rate, and this driver does not work out which rate it does run at.
    pub through_multiplier: bool,
}

/// What a clock source said about itself.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ClockRates {
    pub source: u8,
    /// The sub-ranges of its RANGE reply. Empty when the device did not answer or answered nonsense: the rates are
    /// then unknown, which is not the same as none.
    pub ranges: Vec<RateRange>,
    /// Whether the host may read and set the frequency (the clock source's `bmControls`).
    pub frequency_access: ControlAccess,
    /// The rate the clock was at when asked.
    pub current: Option<u32>,
}

/// Whether a clock runs at a rate.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Offer {
    /// The clock lists the rate.
    Listed,
    /// The clock lists rates and this is not one of them.
    NotListed,
    /// The clock cannot be set, and sits at this rate already.
    FixedAtIt,
    /// The clock did not say which rates it has. Only trying tells; the read-back after the attempt decides.
    Unknown,
}

impl ClockRates {
    pub fn offers(&self, rate: u32) -> Offer {
        if !self.frequency_access.writable() && self.frequency_access.readable() {
            // A fixed clock: its current rate is the only one, whatever a RANGE reply claims.
            return match self.current {
                Some(current) if current == rate => Offer::FixedAtIt,
                Some(_) => Offer::NotListed,
                None => Offer::Unknown,
            };
        }
        if self.ranges.is_empty() {
            Offer::Unknown
        } else if self.ranges.iter().any(|r| r.contains(rate)) {
            Offer::Listed
        } else {
            Offer::NotListed
        }
    }

    /// The single rates the clock lists, in rising order, with continuous ranges left out.
    pub fn discrete(&self) -> Vec<u32> {
        let mut rates: Vec<u32> = self.ranges.iter().filter(|r| r.min == r.max).map(|r| r.min).collect();
        rates.sort_unstable();
        rates.dedup();
        rates
    }
}

fn entity_index(function: &AudioFunction, entity: u8) -> u16 {
    (entity as u16) << 8 | function.control_interface as u16
}

fn get_cur<T: UsbTransport + ?Sized>(
    t: &mut T,
    function: &AudioFunction,
    entity: u8,
    control: u16,
    data: &mut [u8],
) -> std::result::Result<(), TransportError> {
    let setup = Setup {
        request_type: request_type::CLASS_INTERFACE_IN,
        request: request::CUR,
        value: control << 8,
        index: entity_index(function, entity),
    };
    twice(|| get_exact(t, setup, data))
}

/// The rate a UAC2 clock source says it is at right now. Reads only: safe while a stream is open.
pub fn read_uac2<T: UsbTransport + ?Sized>(
    t: &mut T,
    function: &AudioFunction,
    source: u8,
) -> std::result::Result<u32, TransportError> {
    let mut current = [0u8; 4];
    get_cur(t, function, source, SAMPLING_FREQUENCY, &mut current).map(|()| u32::from_le_bytes(current))
}

/// The rate a UAC1 data endpoint says it is at right now (GET_CUR on its sampling frequency control). Plenty of
/// UAC1 devices do not answer this.
pub fn read_uac1<T: UsbTransport + ?Sized>(t: &mut T, endpoint: u8) -> std::result::Result<u32, TransportError> {
    let setup = Setup {
        request_type: request_type::CLASS_ENDPOINT_IN,
        request: request::UAC1_GET_CUR,
        value: SAMPLING_FREQUENCY << 8,
        index: endpoint as u16,
    };
    let mut current = [0u8; 3];
    get_exact(t, setup, &mut current).map(|()| u32::from_le_bytes([current[0], current[1], current[2], 0]))
}

/// Follows the clock entity a terminal names to its clock source. A selector with several inputs is asked which one
/// it is on; one with a single input is not asked.
pub fn resolve<T: UsbTransport + ?Sized>(t: &mut T, function: &AudioFunction, terminal_clock: u8) -> Result<ClockPath> {
    let mut path =
        ClockPath { terminal_clock, source: terminal_clock, selectors: Vec::new(), through_multiplier: false };
    let mut id = terminal_clock;
    // A path longer than the number of entities is a loop.
    for _ in 0..=function.entities.len() {
        match function.entity(id) {
            Some(Entity::ClockSource { .. }) => {
                path.source = id;
                return Ok(path);
            }
            Some(Entity::ClockMultiplier { source, .. }) => {
                path.through_multiplier = true;
                id = *source;
            }
            Some(Entity::ClockSelector { sources, .. }) => {
                let pin = if sources.len() == 1 {
                    1
                } else {
                    let mut pin = [0u8];
                    get_cur(t, function, id, CLOCK_SELECTOR, &mut pin)
                        .map_err(|e| Error::Clock(format!("clock selector {id} did not say which input it is on: {e}")))?;
                    pin[0]
                };
                let Some(next) = (pin as usize).checked_sub(1).and_then(|i| sources.get(i)) else {
                    return Err(Error::Clock(format!(
                        "clock selector {id} reports input {pin} and has {}",
                        sources.len()
                    )));
                };
                path.selectors.push((id, pin));
                id = *next;
            }
            _ => {
                return Err(Error::Clock(format!(
                    "clock entity {id} is not described in audio control interface {}",
                    function.control_interface
                )));
            }
        }
    }
    Err(Error::Clock(format!("the clock entities behind {terminal_clock} form a loop")))
}

/// Reads a RANGE reply for a 4-byte control: a 2-byte count, then MIN, MAX and RES of 4 bytes each.
/// Sub-ranges that cannot be (a maximum of 0, or below the minimum) are dropped.
pub fn parse_ranges(reply: &[u8]) -> Vec<RateRange> {
    let Some((count, rest)) = reply.split_first_chunk::<2>() else {
        return Vec::new();
    };
    let count = u16::from_le_bytes(*count) as usize;
    let word = |b: &[u8]| u32::from_le_bytes([b[0], b[1], b[2], b[3]]);
    rest.chunks_exact(12)
        .take(count)
        .map(|c| RateRange { min: word(&c[..4]), max: word(&c[4..8]), res: word(&c[8..]) })
        .filter(|r| r.max > 0 && r.min <= r.max)
        .collect()
}

/// Asks a clock source for its rates and its current rate. Never fails: a clock that does not answer has unknown
/// rates.
pub fn query<T: UsbTransport + ?Sized>(t: &mut T, function: &AudioFunction, source: u8) -> ClockRates {
    let frequency_access = match function.entity(source) {
        Some(Entity::ClockSource { controls, .. }) => ControlAccess::from_pair(*controls as u32),
        _ => ControlAccess::Absent,
    };
    let setup = Setup {
        request_type: request_type::CLASS_INTERFACE_IN,
        request: request::RANGE,
        value: SAMPLING_FREQUENCY << 8,
        index: entity_index(function, source),
    };
    // The count first, then the whole list: a device may stall a request for more than it has.
    let mut count = [0u8; 2];
    let ranges = match twice(|| get_exact(t, setup, &mut count)) {
        Ok(()) => {
            let count = u16::from_le_bytes(count) as usize;
            if count == 0 || count > MAX_SUBRANGES {
                Vec::new()
            } else {
                let mut reply = vec![0u8; 2 + 12 * count];
                match twice(|| get_exact(t, setup, &mut reply)) {
                    Ok(()) => parse_ranges(&reply),
                    Err(_) => Vec::new(),
                }
            }
        }
        Err(_) => Vec::new(),
    };
    let mut current = [0u8; 4];
    let current =
        get_cur(t, function, source, SAMPLING_FREQUENCY, &mut current).ok().map(|()| u32::from_le_bytes(current));
    ClockRates { source, ranges, frequency_access, current }
}

/// How sure the driver is that the device runs at the rate.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum RateCheck {
    /// The device was asked and answered with the rate.
    Confirmed,
    /// The setting has exactly one rate and no control to change it: there is nothing to ask.
    FixedByDescriptor,
    /// The rate was set and the device would not say what it is at (UAC1 devices without GET_CUR on the endpoint).
    SetNotReadBack,
    /// The setting lists several rates and has no sampling frequency control: an adaptive device is expected to
    /// follow the data it is sent, and nothing can confirm that it does.
    NoControl,
}

/// Puts a UAC2 clock source at `rate` and reads it back.
///
/// With an unreadable validity control this trusts the frequency read-back alone.
pub fn set_uac2<T: UsbTransport + ?Sized>(
    t: &mut T,
    function: &AudioFunction,
    rates: &ClockRates,
    rate: u32,
) -> Result<RateCheck> {
    debug_assert_eq!(function.version, UacVersion::V2);
    let source = rates.source;
    let read = |t: &mut T| read_uac2(t, function, source);
    let already = read(t).ok();
    if already != Some(rate) {
        match rates.offers(rate) {
            Offer::NotListed => {
                return Err(Error::Clock(format!("clock source {source} does not run at {rate} Hz")));
            }
            Offer::FixedAtIt | Offer::Listed | Offer::Unknown => {}
        }
        let setup = Setup {
            request_type: request_type::CLASS_INTERFACE_OUT,
            request: request::CUR,
            value: SAMPLING_FREQUENCY << 8,
            index: entity_index(function, source),
        };
        twice(|| set(t, setup, &rate.to_le_bytes()))
            .map_err(|e| Error::Clock(format!("clock source {source} refused {rate} Hz: {e}")))?;
    }
    match read(t) {
        Ok(now) if now == rate => {}
        Ok(now) => {
            return Err(Error::Clock(format!("clock source {source} was set to {rate} Hz and reports {now} Hz")));
        }
        Err(e) => return Err(Error::Clock(format!("clock source {source} does not report its rate: {e}"))),
    }
    // An external clock without a signal says it is not valid, and plays nothing. A clock the DAC makes itself isn't
    // asked: it could only be settling, and a JA11 has been seen not to answer.
    if let Some(Entity::ClockSource { attributes, controls, .. }) = function.entity(source)
        && attributes & 0x03 == 0
        && ControlAccess::from_pair(*controls as u32 >> 2).readable()
    {
        let mut valid = [0u8];
        if get_cur(t, function, source, CLOCK_VALID, &mut valid).is_ok() && valid[0] == 0 {
            return Err(Error::Clock(format!("clock source {source} reports that it is not valid at {rate} Hz")));
        }
    }
    Ok(RateCheck::Confirmed)
}

/// Puts a UAC1 data endpoint at `rate`. The alternate setting must already be selected: the request goes to the
/// endpoint. `has_control` is the endpoint's sampling frequency control; `single_rate` says the setting lists one rate.
pub fn set_uac1<T: UsbTransport + ?Sized>(
    t: &mut T,
    endpoint: u8,
    has_control: bool,
    single_rate: bool,
    rate: u32,
) -> Result<RateCheck> {
    if !has_control {
        return Ok(if single_rate { RateCheck::FixedByDescriptor } else { RateCheck::NoControl });
    }
    let bytes = rate.to_le_bytes();
    let setup = |request_type, request| Setup {
        request_type,
        request,
        value: SAMPLING_FREQUENCY << 8,
        index: endpoint as u16,
    };
    twice(|| set(t, setup(request_type::CLASS_ENDPOINT_OUT, request::UAC1_SET_CUR), &bytes[..3]))
        .map_err(|e| Error::Clock(format!("endpoint {endpoint:#04x} refused {rate} Hz: {e}")))?;
    match read_uac1(t, endpoint) {
        Ok(now) => {
            if now == rate {
                Ok(RateCheck::Confirmed)
            } else {
                Err(Error::Clock(format!("endpoint {endpoint:#04x} was set to {rate} Hz and reports {now} Hz")))
            }
        }
        Err(TransportError::Disconnected) => Err(TransportError::Disconnected.into()),
        // Plenty of UAC1 devices implement SET_CUR and not GET_CUR.
        Err(_) => Ok(RateCheck::SetNotReadBack),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn reply(count: u16, ranges: &[(u32, u32, u32)]) -> Vec<u8> {
        let mut out = count.to_le_bytes().to_vec();
        for (min, max, res) in ranges {
            for v in [min, max, res] {
                out.extend(v.to_le_bytes());
            }
        }
        out
    }

    fn rates(ranges: &[(u32, u32, u32)], access: ControlAccess, current: Option<u32>) -> ClockRates {
        ClockRates {
            source: 1,
            ranges: ranges.iter().map(|&(min, max, res)| RateRange { min, max, res }).collect(),
            frequency_access: access,
            current,
        }
    }

    #[test]
    fn range_replies_are_read_and_impossible_ranges_dropped() {
        let listed = [(44100, 44100, 0), (48000, 48000, 0), (96000, 96000, 0)];
        let parsed = parse_ranges(&reply(3, &listed));
        assert_eq!(parsed.len(), 3);
        assert_eq!(parsed[2], RateRange { min: 96000, max: 96000, res: 0 });
        // Bytes past the counted ranges are ignored; a count larger than the reply takes what is there.
        assert_eq!(parse_ranges(&reply(1, &listed)).len(), 1);
        assert_eq!(parse_ranges(&reply(9, &listed)).len(), 3);
        // Nothing, a torn reply, a zero range, an inverted range.
        assert!(parse_ranges(&[]).is_empty());
        assert!(parse_ranges(&[1]).is_empty());
        assert!(parse_ranges(&reply(1, &listed)[..10]).is_empty());
        assert!(parse_ranges(&reply(2, &[(0, 0, 0), (96000, 48000, 0)])).is_empty());
    }

    #[test]
    fn a_rate_is_offered_only_when_listed() {
        let dac = rates(&[(44100, 44100, 0), (48000, 48000, 0)], ControlAccess::ReadWrite, Some(48000));
        assert_eq!(dac.offers(44100), Offer::Listed);
        assert_eq!(dac.offers(48000), Offer::Listed);
        assert_eq!(dac.offers(88200), Offer::NotListed);
        assert_eq!(dac.offers(47999), Offer::NotListed);
        assert_eq!(dac.discrete(), [44100, 48000]);
        // A continuous range, and one whose step skips rates.
        let any = rates(&[(8000, 96000, 1)], ControlAccess::ReadWrite, None);
        assert_eq!(any.offers(44100), Offer::Listed);
        assert_eq!(any.offers(192000), Offer::NotListed);
        let stepped = rates(&[(44100, 176400, 44100)], ControlAccess::ReadWrite, None);
        assert_eq!(stepped.offers(88200), Offer::Listed);
        assert_eq!(stepped.offers(96000), Offer::NotListed);
    }

    #[test]
    fn a_clock_that_does_not_say_is_unknown_and_a_fixed_clock_has_one_rate() {
        let silent = rates(&[], ControlAccess::ReadWrite, Some(48000));
        assert_eq!(silent.offers(44100), Offer::Unknown);
        let fixed = rates(&[(44100, 44100, 0), (48000, 48000, 0)], ControlAccess::ReadOnly, Some(48000));
        assert_eq!(fixed.offers(48000), Offer::FixedAtIt);
        assert_eq!(fixed.offers(44100), Offer::NotListed);
    }
}
