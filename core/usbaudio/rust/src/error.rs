//! One error type for the crate. Every message is written to be shown in a log as it is.

use crate::format::NoFormat;
use std::fmt;

/// What went wrong between the host and the device, as the transport saw it.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum TransportError {
    /// The device is gone (unplugged, or Android took the connection away).
    Disconnected,
    /// The device refused the request (a STALL handshake): the usual answer to a request it does not implement.
    Stall,
    Timeout,
    /// The interface or endpoint is in use (another driver holds it, or a transfer is still pending).
    Busy,
    /// The request made no sense to the host: an interface that is not claimed, an endpoint that does not exist in
    /// the current alternate setting, a packet larger than the endpoint takes.
    Invalid,
    /// The device answered a request with fewer bytes than the request's reply has.
    ShortReply,
    /// The kernel has no memory or no bandwidth left for the transfer.
    NoResources,
    /// This transport or this kernel cannot do it.
    Unsupported,
    /// Any other operating system error (`errno`).
    Os(i32),
}

impl fmt::Display for TransportError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Disconnected => f.write_str("the USB device is gone"),
            Self::Stall => f.write_str("the USB device refused the request (stall)"),
            Self::Timeout => f.write_str("the USB device did not answer in time"),
            Self::Busy => f.write_str("the USB interface or endpoint is busy"),
            Self::Invalid => f.write_str("the USB request is not valid in the device's current state"),
            Self::ShortReply => f.write_str("the USB device answered with fewer bytes than asked for"),
            Self::NoResources => f.write_str("no memory or USB bandwidth left for the transfer"),
            Self::Unsupported => f.write_str("not supported by this USB transport"),
            Self::Os(code) => write!(f, "USB error {code}"),
        }
    }
}

#[derive(Clone, Debug, PartialEq)]
pub enum Error {
    /// The raw descriptors are not a descriptor chain.
    Descriptor(String),
    Transport(TransportError),
    /// The device has nothing this driver can play on (no UAC1/UAC2 playback stream, or only UAC3).
    NoPlayback(String),
    /// No alternate setting carries the song as it is. Holds why, setting by setting.
    NoFormat(Box<NoFormat>),
    /// The clock or the endpoint could not be put at the song's rate.
    Clock(String),
    Volume(String),
    /// The hearing-safety rule forbids what was asked (see [`crate::volume`]).
    Safety(String),
    /// The device did something outside the USB Audio specification that this driver does not work around.
    Unsupported(String),
    /// The stream stopped working while the device is still there.
    Stream(String),
    /// The host no longer finishes what is queued on the endpoint. Opened again, the stream has a new queue there.
    Stalled(String),
    /// A call that makes no sense in the output's current state.
    State(&'static str),
}

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Descriptor(m) => write!(f, "bad USB descriptors: {m}"),
            Self::Transport(e) => e.fmt(f),
            Self::NoPlayback(m)
            | Self::Clock(m)
            | Self::Volume(m)
            | Self::Safety(m)
            | Self::Unsupported(m)
            | Self::Stream(m)
            | Self::Stalled(m) => {
                f.write_str(m)
            }
            Self::NoFormat(n) => n.fmt(f),
            Self::State(m) => f.write_str(m),
        }
    }
}

impl std::error::Error for Error {}

impl From<TransportError> for Error {
    fn from(e: TransportError) -> Self {
        Self::Transport(e)
    }
}

pub type Result<T> = std::result::Result<T, Error>;
