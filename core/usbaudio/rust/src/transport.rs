//! Everything the driver needs from the device, behind one trait: control transfers, interface claims, alternate
//! settings, and isochronous packets out (audio) and in (feedback).
//!
//! Two implementations: [`crate::fake::FakeDevice`], an in-memory DAC the tests play into, and
//! [`crate::usbdevfs::UsbDevFs`], the real one over the file descriptor of an Android `UsbDeviceConnection`.

use crate::error::TransportError;
use std::time::Duration;

/// The speed the device is connected at. It decides what one service interval is: a 1 ms frame at full speed, a
/// 125 µs microframe from high speed up.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Speed {
    Low,
    Full,
    High,
    Super,
    SuperPlus,
}

impl Speed {
    /// The length of the bus's time unit in microseconds.
    pub fn unit_us(self) -> u32 {
        match self {
            Self::Low | Self::Full => 1000,
            Self::High | Self::Super | Self::SuperPlus => 125,
        }
    }
}

/// The setup stage of a control transfer (USB 2.0 9.3), without its length: that is the data's.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub struct Setup {
    pub request_type: u8,
    pub request: u8,
    pub value: u16,
    pub index: u16,
}

/// `bmRequestType` values the driver uses.
pub mod request_type {
    /// Device to host, standard, device.
    pub const STANDARD_DEVICE_IN: u8 = 0x80;
    /// Device to host, class, interface: a GET request to an entity of the audio control interface.
    pub const CLASS_INTERFACE_IN: u8 = 0xa1;
    /// Host to device, class, interface: a SET request to an entity.
    pub const CLASS_INTERFACE_OUT: u8 = 0x21;
    /// Device to host, class, endpoint (UAC1 sampling frequency).
    pub const CLASS_ENDPOINT_IN: u8 = 0xa2;
    /// Host to device, class, endpoint.
    pub const CLASS_ENDPOINT_OUT: u8 = 0x22;
}

/// One isochronous packet of a finished transfer.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct IsoPacket {
    /// The bytes asked for (OUT: the bytes handed over).
    pub length: u32,
    /// The bytes that went over the bus.
    pub actual_length: u32,
    /// 0 when the packet went through; otherwise the host's error for it (a negative `errno` on Linux).
    pub status: i32,
}

/// How a whole transfer ended.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum TransferStatus {
    /// The transfer ran. Single packets may still have failed: see [`IsoPacket::status`].
    Completed,
    /// The transfer was cancelled; packets that had already gone out say so in their own status.
    Cancelled,
    /// The device left.
    Disconnected,
    /// Any other error (a negative `errno` on Linux).
    Error(i32),
}

/// A finished isochronous transfer, handed to the callback of [`UsbTransport::reap`].
#[derive(Debug)]
pub struct IsoCompletion<'a> {
    /// The tag given at submission.
    pub tag: u64,
    pub endpoint: u8,
    pub status: TransferStatus,
    pub packets: &'a [IsoPacket],
    /// IN transfers: the buffer, each packet at the offset the requested lengths before it add up to.
    /// OUT transfers: empty.
    pub data: &'a [u8],
}

/// The device, as the driver sees it. One caller at a time: the streaming thread owns it.
pub trait UsbTransport {
    /// The connection speed, when the host can tell.
    fn speed(&mut self) -> Option<Speed>;

    /// A control transfer with a data stage towards the host. Returns the bytes received.
    fn control_in(&mut self, setup: Setup, data: &mut [u8], timeout: Duration) -> Result<usize, TransportError>;

    /// A control transfer with a data stage towards the device (or none). Returns the bytes sent.
    fn control_out(&mut self, setup: Setup, data: &[u8], timeout: Duration) -> Result<usize, TransportError>;

    /// Takes the interface for this driver. With `detach_kernel_driver` the kernel's own driver (Android's audio
    /// system reaches the DAC through it) is disconnected from that interface first, in one step where the kernel
    /// can do that.
    fn claim_interface(&mut self, interface: u8, detach_kernel_driver: bool) -> Result<(), TransportError>;

    /// Gives the interface back. With `reattach_kernel_driver` the kernel is asked to bind its own driver again, so
    /// the DAC returns to Android's audio system.
    fn release_interface(&mut self, interface: u8, reattach_kernel_driver: bool) -> Result<(), TransportError>;

    /// SET_INTERFACE: selects an alternate setting of a claimed interface.
    fn set_alt_setting(&mut self, interface: u8, alt_setting: u8) -> Result<(), TransportError>;

    /// Queues one isochronous OUT transfer: `data` cut into packets of `packet_lengths`, one per service interval,
    /// to follow the transfers already queued on the endpoint without a gap. The bytes are copied before this returns.
    fn submit_iso_out(
        &mut self,
        endpoint: u8,
        data: &[u8],
        packet_lengths: &[u32],
        tag: u64,
    ) -> Result<(), TransportError>;

    /// Queues one isochronous IN transfer of `packet_lengths` (the feedback endpoint).
    fn submit_iso_in(&mut self, endpoint: u8, packet_lengths: &[u32], tag: u64) -> Result<(), TransportError>;

    /// Hands every finished transfer to `on_complete`, waiting up to `wait` for the first one when none is finished
    /// yet. Returns how many were handed over.
    fn reap(
        &mut self,
        wait: Duration,
        on_complete: &mut dyn FnMut(IsoCompletion<'_>),
    ) -> Result<usize, TransportError>;

    /// Asks the host to drop every transfer still queued. They still come back through [`Self::reap`], as
    /// [`TransferStatus::Cancelled`] unless they had finished already.
    fn cancel_all(&mut self) -> Result<(), TransportError>;

    /// The transfers submitted and not yet reaped.
    fn pending(&self) -> usize;

    /// What the transport noticed about the host on the way, for a log: which driver held an interface, how a claim
    /// was made, whether the kernel's driver took the device back. Each call hands over the notes made since the
    /// last one. Nothing the driver's decisions depend on.
    fn take_notes(&mut self) -> Vec<String> {
        Vec::new()
    }
}

/// How long a control request may take. USB allows a device 500 ms for the data stage of a standard request; class
/// requests to a DAC that is relocking its clock can take longer, as the kernel's audio driver also allows.
pub const CONTROL_TIMEOUT: Duration = Duration::from_millis(1000);

/// A GET request that must fill `data` completely.
pub fn get_exact<T: UsbTransport + ?Sized>(t: &mut T, setup: Setup, data: &mut [u8]) -> Result<(), TransportError> {
    let n = t.control_in(setup, data, CONTROL_TIMEOUT)?;
    if n == data.len() { Ok(()) } else { Err(TransportError::ShortReply) }
}

/// Sends a request once more when the first came to nothing: a DAC that is busy with itself leaves one unanswered now
/// and then, and answers the next. (A JadeAudio JA11 was seen to, on a question about its clock.)
pub fn twice<R>(mut request: impl FnMut() -> Result<R, TransportError>) -> Result<R, TransportError> {
    match request() {
        Err(e) if e != TransportError::Disconnected => request(),
        answer => answer,
    }
}

/// A SET request.
pub fn set<T: UsbTransport + ?Sized>(t: &mut T, setup: Setup, data: &[u8]) -> Result<(), TransportError> {
    t.control_out(setup, data, CONTROL_TIMEOUT).map(|_| ())
}
