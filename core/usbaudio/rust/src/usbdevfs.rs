//! The real transport: Linux usbfs (`usbdevfs`) ioctls on the file descriptor Android's
//! `UsbDeviceConnection.getFileDescriptor()` returns (or a `/dev/bus/usb/BBB/DDD` opened on a Linux PC).
//!
//! No libusb. libusb would be given the same descriptor (`libusb_wrap_sys_device`) and would make the same dozen
//! ioctls; talking to the kernel directly leaves this crate with no C code to build for four Android ABIs on Windows
//! and Linux hosts, and nothing to keep in step with an upstream. The interface used here is the kernel's stable
//! user ABI, `include/uapi/linux/usbdevice_fs.h`; the structures below are transcribed from it.
//!
//! What the kernel holds on to: a submitted URB's user structure is written to when it is reaped (and only then).
//! Each transfer therefore lives in a heap slot that never moves and is never freed while the kernel may still hand
//! it back: on drop everything is cancelled and reaped, and a slot the kernel will not return is leaked rather than
//! freed. The descriptor is duplicated, so the device file stays open for as long as this value lives even if Java
//! closes its `UsbDeviceConnection` first, and its number cannot be reused by another file underneath.
//!
//! Not run anywhere yet: there is no DAC and no phone on the machine this was written on. It compiles for Android,
//! and its structures and ioctl numbers were compared with the kernel's header on 64-bit Linux.

#![allow(unsafe_code)]

use crate::error::TransportError;
use crate::transport::{IsoCompletion, IsoPacket, Setup, Speed, TransferStatus, UsbTransport};
use libc::{c_int, c_uint, c_void};
use std::mem::size_of;
use std::ptr;
use std::time::Duration;

// The ioctl number layout below (2 direction bits on top, 14 size bits) is the generic one. MIPS, PowerPC, SPARC and
// Alpha use another; none of them is an Android ABI.
#[cfg(not(any(
    target_arch = "aarch64",
    target_arch = "arm",
    target_arch = "x86_64",
    target_arch = "x86",
    target_arch = "riscv64"
)))]
compile_error!("usbdevfs ioctl numbers are only worked out for arm, aarch64, x86, x86_64 and riscv64");

const IOC_NONE: u32 = 0;
const IOC_WRITE: u32 = 1;
const IOC_READ: u32 = 2;

const fn ioc(direction: u32, number: u32, size: usize) -> u32 {
    (direction << 30) | ((size as u32) << 16) | ((b'U' as u32) << 8) | number
}

#[repr(C)]
struct CtrlTransfer {
    request_type: u8,
    request: u8,
    value: u16,
    index: u16,
    length: u16,
    /// Milliseconds.
    timeout: u32,
    data: *mut c_void,
}

#[repr(C)]
struct SetInterface {
    interface: c_uint,
    altsetting: c_uint,
}

#[repr(C)]
struct DisconnectClaim {
    interface: c_uint,
    flags: c_uint,
    driver: [u8; 256],
}

#[repr(C)]
struct GetDriver {
    interface: c_uint,
    driver: [u8; 256],
}

#[repr(C)]
struct UsbfsIoctl {
    ifno: c_int,
    ioctl_code: c_int,
    data: *mut c_void,
}

#[repr(C)]
#[derive(Clone, Copy)]
struct IsoPacketDesc {
    length: c_uint,
    actual_length: c_uint,
    /// A negative errno, stored unsigned.
    status: c_uint,
}

/// `struct usbdevfs_urb` without its trailing `iso_frame_desc[]`.
#[repr(C)]
struct Urb {
    kind: u8,
    endpoint: u8,
    status: c_int,
    flags: c_uint,
    buffer: *mut c_void,
    buffer_length: c_int,
    actual_length: c_int,
    start_frame: c_int,
    number_of_packets: c_int,
    error_count: c_int,
    signr: c_uint,
    usercontext: *mut c_void,
}

/// The kernel takes at most 128 packets in one isochronous URB.
const MAX_PACKETS: usize = 128;

/// A URB with room for its packet descriptors right behind it, where the kernel expects the flexible array.
#[repr(C)]
struct IsoUrb {
    urb: Urb,
    packets: [IsoPacketDesc; MAX_PACKETS],
}

// The flexible array member starts where the header ends: check that `repr(C)` put `packets` there.
const _: () = assert!(std::mem::offset_of!(IsoUrb, packets) == size_of::<Urb>());

const USBDEVFS_CONTROL: u32 = ioc(IOC_READ | IOC_WRITE, 0, size_of::<CtrlTransfer>());
const USBDEVFS_SETINTERFACE: u32 = ioc(IOC_READ, 4, size_of::<SetInterface>());
const USBDEVFS_GETDRIVER: u32 = ioc(IOC_WRITE, 8, size_of::<GetDriver>());
const USBDEVFS_SUBMITURB: u32 = ioc(IOC_READ, 10, size_of::<Urb>());
const USBDEVFS_DISCARDURB: u32 = ioc(IOC_NONE, 11, 0);
const USBDEVFS_REAPURBNDELAY: u32 = ioc(IOC_WRITE, 13, size_of::<*mut c_void>());
const USBDEVFS_CLAIMINTERFACE: u32 = ioc(IOC_READ, 15, size_of::<c_uint>());
const USBDEVFS_RELEASEINTERFACE: u32 = ioc(IOC_READ, 16, size_of::<c_uint>());
const USBDEVFS_IOCTL: u32 = ioc(IOC_READ | IOC_WRITE, 18, size_of::<UsbfsIoctl>());
const USBDEVFS_DISCONNECT: u32 = ioc(IOC_NONE, 22, 0);
const USBDEVFS_CONNECT: u32 = ioc(IOC_NONE, 23, 0);
const USBDEVFS_DISCONNECT_CLAIM: u32 = ioc(IOC_READ, 27, size_of::<DisconnectClaim>());
const USBDEVFS_GET_SPEED: u32 = ioc(IOC_NONE, 31, 0);

// Checked when the crate is built, for the target it is built for: the sizes the kernel's own headers give
// (`struct usbdevfs_urb` and friends on 64-bit; their `...32` counterparts, which the kernel's compat layer uses for
// 32-bit processes, on 32-bit).
#[cfg(target_pointer_width = "64")]
const _: () = assert!(
    size_of::<Urb>() == 56
        && size_of::<CtrlTransfer>() == 24
        && size_of::<UsbfsIoctl>() == 16
        && size_of::<DisconnectClaim>() == 264
        && USBDEVFS_SUBMITURB == 0x8038_550a
        && USBDEVFS_CONTROL == 0xc018_5500
);
#[cfg(target_pointer_width = "32")]
const _: () = assert!(
    size_of::<Urb>() == 44
        && size_of::<CtrlTransfer>() == 16
        && size_of::<UsbfsIoctl>() == 12
        && size_of::<DisconnectClaim>() == 264
        && USBDEVFS_SUBMITURB == 0x802c_550a
        && USBDEVFS_CONTROL == 0xc010_5500
);
const _: () = assert!(size_of::<IsoPacketDesc>() == 12 && size_of::<SetInterface>() == 8);
const _: () = assert!(size_of::<GetDriver>() == 260 && USBDEVFS_GETDRIVER == 0x4104_5508);

const USBDEVFS_URB_TYPE_ISO: u8 = 0;
/// Schedule the transfer in the first free (micro)frame after the ones already queued. An idle endpoint starts as
/// soon as possible either way; the flag matters once the queue is running, where a transfer submitted late is
/// moved forward as a whole and not sent with its first packets failing as missed.
const USBDEVFS_URB_ISO_ASAP: c_uint = 0x02;

/// Slots kept for reuse. More transfers than this in flight is a caller's mistake, not a need.
const MAX_SLOTS: usize = 64;

struct Slot {
    urb: IsoUrb,
    buffer: Vec<u8>,
    tag: u64,
    /// Submitted and not yet reaped: the kernel may still write to `urb`.
    busy: bool,
    /// The order of submission, for cancelling the newest first.
    sequence: u64,
}

/// A USB device behind a usbfs file descriptor.
pub struct UsbDevFs {
    fd: c_int,
    /// Boxed: the kernel holds the address of each `urb` between submit and reap.
    slots: Vec<Box<Slot>>,
    pending: usize,
    submitted: u64,
    scratch: Vec<IsoPacket>,
    /// What happened around claims and releases, for a log ([`UsbTransport::take_notes`]).
    notes: Vec<String>,
}

/// Notes kept when nobody collects them.
const MAX_NOTES: usize = 256;

// The raw pointers inside point into this value's own heap allocations, and the file descriptor is only used through
// `&mut self`: moving the whole thing to the streaming thread is sound.
unsafe impl Send for UsbDevFs {}

fn errno() -> i32 {
    std::io::Error::last_os_error().raw_os_error().unwrap_or(0)
}

fn map_errno(code: i32) -> TransportError {
    match code {
        libc::ENODEV | libc::ESHUTDOWN => TransportError::Disconnected,
        libc::EPIPE => TransportError::Stall,
        libc::ETIMEDOUT => TransportError::Timeout,
        libc::EBUSY => TransportError::Busy,
        libc::EINVAL | libc::ENOENT | libc::EMSGSIZE => TransportError::Invalid,
        libc::ENOMEM | libc::ENOSPC => TransportError::NoResources,
        libc::ENOTTY | libc::ENOSYS => TransportError::Unsupported,
        other => TransportError::Os(other),
    }
}

impl UsbDevFs {
    /// Wraps a usbfs device file descriptor.
    ///
    /// The descriptor is duplicated: `fd` itself still belongs to whoever opened it and is not closed here, and
    /// the device file stays open until both it and this value are gone.
    ///
    /// # Safety
    ///
    /// `fd` must be an open usbfs descriptor of a USB device (on Android, the one a `UsbDeviceConnection` returns).
    /// Nothing else may submit or reap URBs on that device file while this value lives: not through `fd`, and not
    /// through Java's `UsbRequest` on the same connection. Whoever reaps takes whatever has finished, the other
    /// side's transfers included.
    pub unsafe fn new(fd: c_int) -> Result<Self, TransportError> {
        // SAFETY: duplicating a descriptor has no memory effects; an invalid `fd` is reported as an error.
        let own = unsafe { libc::fcntl(fd, libc::F_DUPFD_CLOEXEC, 3) };
        if own < 0 {
            return Err(map_errno(errno()));
        }
        Ok(Self {
            fd: own,
            slots: Vec::new(),
            pending: 0,
            submitted: 0,
            scratch: Vec::with_capacity(MAX_PACKETS),
            notes: Vec::new(),
        })
    }

    /// The request, with the kernel's own error number when it fails.
    fn ioctl_errno<A>(&self, request: u32, argument: *mut A) -> Result<c_int, i32> {
        // SAFETY: every caller passes a pointer to a live value of the type the request is defined for (or null for
        // requests without an argument); `fd` is open per the contract of `new`.
        let result = unsafe { libc::ioctl(self.fd, request as _, argument) };
        if result < 0 { Err(errno()) } else { Ok(result) }
    }

    fn ioctl<A>(&self, request: u32, argument: *mut A) -> Result<c_int, TransportError> {
        self.ioctl_errno(request, argument).map_err(map_errno)
    }

    fn note(&mut self, text: String) {
        if self.notes.len() < MAX_NOTES {
            self.notes.push(text);
        }
    }

    /// The name of the kernel driver bound to an interface ("snd-usb-audio"; "usbfs" for a claim made through a
    /// device file), `None` when it has none. Asks and changes nothing.
    fn driver_of(&self, interface: u8) -> Result<Option<String>, i32> {
        let mut request = GetDriver { interface: interface as c_uint, driver: [0; 256] };
        match self.ioctl_errno(USBDEVFS_GETDRIVER, &mut request) {
            Ok(_) => {
                let end = request.driver.iter().position(|b| *b == 0).unwrap_or(request.driver.len());
                Ok(Some(String::from_utf8_lossy(&request.driver[..end]).into_owned()))
            }
            Err(code) if code == libc::ENODATA => Ok(None),
            Err(code) => Err(code),
        }
    }

    fn driver_text(&self, interface: u8) -> String {
        match self.driver_of(interface) {
            Ok(Some(name)) => format!("driver {name:?}"),
            Ok(None) => "no driver".into(),
            Err(code) => format!("driver unknown (errno {code})"),
        }
    }

    fn control(&mut self, setup: Setup, data: *mut u8, length: usize, timeout: Duration) -> Result<usize, TransportError> {
        let length = u16::try_from(length).map_err(|_| TransportError::Invalid)?;
        let mut transfer = CtrlTransfer {
            request_type: setup.request_type,
            request: setup.request,
            value: setup.value,
            index: setup.index,
            length,
            timeout: timeout.as_millis().min(u32::MAX as u128) as u32,
            data: data.cast(),
        };
        self.ioctl(USBDEVFS_CONTROL, &mut transfer).map(|n| n as usize)
    }

    /// A free slot, with its buffer sized and its URB filled in for `lengths`.
    fn prepare(&mut self, endpoint: u8, lengths: &[u32], tag: u64) -> Result<usize, TransportError> {
        if lengths.is_empty() || lengths.len() > MAX_PACKETS {
            return Err(TransportError::Invalid);
        }
        let total: usize = lengths.iter().map(|l| *l as usize).sum();
        if total > c_int::MAX as usize {
            return Err(TransportError::Invalid);
        }
        let index = match self.slots.iter().position(|s| !s.busy) {
            Some(index) => index,
            None if self.slots.len() < MAX_SLOTS => {
                // SAFETY: `IsoUrb` is plain integers and raw pointers, for which all-zero is a valid value.
                let urb: IsoUrb = unsafe { std::mem::zeroed() };
                self.slots.push(Box::new(Slot { urb, buffer: Vec::new(), tag: 0, busy: false, sequence: 0 }));
                self.slots.len() - 1
            }
            None => return Err(TransportError::NoResources),
        };
        let slot = &mut self.slots[index];
        slot.buffer.clear();
        slot.buffer.resize(total, 0);
        slot.tag = tag;
        slot.urb.urb = Urb {
            kind: USBDEVFS_URB_TYPE_ISO,
            endpoint,
            status: 0,
            flags: USBDEVFS_URB_ISO_ASAP,
            buffer: slot.buffer.as_mut_ptr().cast(),
            buffer_length: total as c_int,
            actual_length: 0,
            start_frame: 0,
            number_of_packets: lengths.len() as c_int,
            error_count: 0,
            signr: 0,
            usercontext: ptr::null_mut(),
        };
        // Never null and never mistaken for anything else: the URB's own address. (This driver finds its slot by
        // the pointer the kernel returns, not by this field.)
        slot.urb.urb.usercontext = ptr::from_mut(&mut slot.urb).cast();
        for (descriptor, length) in slot.urb.packets.iter_mut().zip(lengths) {
            *descriptor = IsoPacketDesc { length: *length, actual_length: 0, status: 0 };
        }
        Ok(index)
    }

    fn submit(&mut self, index: usize) -> Result<(), TransportError> {
        let urb: *mut IsoUrb = &mut self.slots[index].urb;
        // The buffer and the URB stay where they are until the slot is reaped: `busy` keeps the slot from reuse, and
        // `Drop` reaps or leaks.
        loop {
            match self.ioctl(USBDEVFS_SUBMITURB, urb) {
                Ok(_) => break,
                // Interrupted by a signal before anything was queued: again.
                Err(TransportError::Os(code)) if code == libc::EINTR => {}
                Err(e) => return Err(e),
            }
        }
        self.submitted += 1;
        self.slots[index].sequence = self.submitted;
        self.slots[index].busy = true;
        self.pending += 1;
        Ok(())
    }

    /// Takes one finished URB from the kernel without waiting. `None` when there is none.
    fn reap_one(&mut self, on_complete: &mut dyn FnMut(IsoCompletion<'_>)) -> Result<Option<()>, TransportError> {
        let mut reaped: *mut c_void = ptr::null_mut();
        match self.ioctl(USBDEVFS_REAPURBNDELAY, &mut reaped) {
            Ok(_) => {}
            Err(TransportError::Os(code)) if code == libc::EAGAIN => return Ok(None),
            Err(e) => return Err(e),
        }
        // The kernel returns the pointer that was submitted. Find the slot it belongs to rather than trust it.
        let Some(index) = self.slots.iter().position(|s| ptr::eq(&s.urb, reaped.cast::<IsoUrb>().cast_const())) else {
            return Ok(Some(()));
        };
        let slot = &mut self.slots[index];
        if !slot.busy {
            return Ok(Some(()));
        }
        slot.busy = false;
        self.pending -= 1;
        let count = (slot.urb.urb.number_of_packets.max(0) as usize).min(MAX_PACKETS);
        self.scratch.clear();
        self.scratch.extend(slot.urb.packets[..count].iter().map(|p| IsoPacket {
            length: p.length,
            actual_length: p.actual_length,
            status: p.status as i32,
        }));
        let status = match slot.urb.urb.status {
            0 => TransferStatus::Completed,
            s if s == -libc::ENOENT || s == -libc::ECONNRESET => TransferStatus::Cancelled,
            s if s == -libc::ENODEV || s == -libc::ESHUTDOWN => TransferStatus::Disconnected,
            s => TransferStatus::Error(s),
        };
        let is_in = slot.urb.urb.endpoint & 0x80 != 0;
        on_complete(IsoCompletion {
            tag: slot.tag,
            endpoint: slot.urb.urb.endpoint,
            status,
            packets: &self.scratch,
            data: if is_in { &slot.buffer } else { &[] },
        });
        Ok(Some(()))
    }
}

impl UsbTransport for UsbDevFs {
    fn speed(&mut self) -> Option<Speed> {
        // Linux 4.13 and later; older kernels answer ENOTTY and the caller works the speed out another way.
        match self.ioctl::<c_void>(USBDEVFS_GET_SPEED, ptr::null_mut()).ok()? {
            1 => Some(Speed::Low),
            2 => Some(Speed::Full),
            3 => Some(Speed::High),
            5 => Some(Speed::Super),
            6 => Some(Speed::SuperPlus),
            _ => None,
        }
    }

    fn control_in(&mut self, setup: Setup, data: &mut [u8], timeout: Duration) -> Result<usize, TransportError> {
        self.control(setup, data.as_mut_ptr(), data.len(), timeout)
    }

    fn control_out(&mut self, setup: Setup, data: &[u8], timeout: Duration) -> Result<usize, TransportError> {
        // The kernel only reads through the pointer when the request's direction bit says host-to-device.
        if setup.request_type & 0x80 != 0 {
            return Err(TransportError::Invalid);
        }
        self.control(setup, data.as_ptr().cast_mut(), data.len(), timeout)
    }

    fn claim_interface(&mut self, interface: u8, detach_kernel_driver: bool) -> Result<(), TransportError> {
        let mut number = interface as c_uint;
        let before = self.driver_text(interface);
        if !detach_kernel_driver {
            let claimed = self.ioctl_errno(USBDEVFS_CLAIMINTERFACE, &mut number);
            self.note(format!("interface {interface}: {before}; CLAIMINTERFACE {}", outcome(&claimed)));
            return claimed.map(|_| ()).map_err(map_errno);
        }
        // Disconnect whatever driver holds the interface and claim it, in one step (Linux 3.7 and later).
        let mut request = DisconnectClaim { interface: number, flags: 0, driver: [0; 256] };
        let claimed = self.ioctl_errno(USBDEVFS_DISCONNECT_CLAIM, &mut request);
        self.note(format!("interface {interface}: {before}; DISCONNECT_CLAIM {}", outcome(&claimed)));
        match claimed.map_err(map_errno) {
            Ok(_) => Ok(()),
            Err(TransportError::Unsupported) => {
                // The two-step way, as Android's own `claimInterface(force = true)` does it. No driver bound is not
                // an error here (ENODATA).
                let mut disconnect =
                    UsbfsIoctl { ifno: interface as c_int, ioctl_code: USBDEVFS_DISCONNECT as c_int, data: ptr::null_mut() };
                let disconnected = self.ioctl_errno(USBDEVFS_IOCTL, &mut disconnect);
                let claimed = self.ioctl_errno(USBDEVFS_CLAIMINTERFACE, &mut number);
                self.note(format!(
                    "interface {interface}: DISCONNECT {}, CLAIMINTERFACE {}",
                    outcome(&disconnected),
                    outcome(&claimed)
                ));
                claimed.map(|_| ()).map_err(map_errno)
            }
            Err(e) => Err(e),
        }
    }

    fn release_interface(&mut self, interface: u8, reattach_kernel_driver: bool) -> Result<(), TransportError> {
        let mut number = interface as c_uint;
        let released = self.ioctl_errno(USBDEVFS_RELEASEINTERFACE, &mut number);
        self.note(format!("interface {interface}: RELEASEINTERFACE {}", outcome(&released)));
        released.map_err(map_errno)?;
        if reattach_kernel_driver {
            // Asks the kernel to probe drivers for the interface again. An interface another driver already took
            // (the audio driver binds a whole function from its control interface) answers with an error that
            // means nothing here.
            let mut connect =
                UsbfsIoctl { ifno: interface as c_int, ioctl_code: USBDEVFS_CONNECT as c_int, data: ptr::null_mut() };
            let connected = self.ioctl_errno(USBDEVFS_IOCTL, &mut connect);
            let after = self.driver_text(interface);
            self.note(format!("interface {interface}: CONNECT {}; now {after}", outcome(&connected)));
        }
        Ok(())
    }

    fn set_alt_setting(&mut self, interface: u8, alt_setting: u8) -> Result<(), TransportError> {
        let mut request = SetInterface { interface: interface as c_uint, altsetting: alt_setting as c_uint };
        self.ioctl(USBDEVFS_SETINTERFACE, &mut request).map(|_| ())
    }

    fn submit_iso_out(
        &mut self,
        endpoint: u8,
        data: &[u8],
        packet_lengths: &[u32],
        tag: u64,
    ) -> Result<(), TransportError> {
        if endpoint & 0x80 != 0 || packet_lengths.iter().map(|l| *l as usize).sum::<usize>() != data.len() {
            return Err(TransportError::Invalid);
        }
        let index = self.prepare(endpoint, packet_lengths, tag)?;
        self.slots[index].buffer.copy_from_slice(data);
        self.submit(index)
    }

    fn submit_iso_in(&mut self, endpoint: u8, packet_lengths: &[u32], tag: u64) -> Result<(), TransportError> {
        if endpoint & 0x80 == 0 {
            return Err(TransportError::Invalid);
        }
        let index = self.prepare(endpoint, packet_lengths, tag)?;
        self.submit(index)
    }

    fn reap(
        &mut self,
        wait: Duration,
        on_complete: &mut dyn FnMut(IsoCompletion<'_>),
    ) -> Result<usize, TransportError> {
        let mut done = 0;
        let mut waited = false;
        loop {
            match self.reap_one(on_complete) {
                Ok(Some(())) => done += 1,
                Ok(None) => {
                    if done > 0 || waited || self.pending == 0 || wait.is_zero() {
                        return Ok(done);
                    }
                    // usbfs signals a reapable URB as writable, and a device that left as hang-up or error.
                    let mut poll = libc::pollfd { fd: self.fd, events: libc::POLLOUT, revents: 0 };
                    let millis = wait.as_millis().clamp(1, c_int::MAX as u128) as c_int;
                    // SAFETY: `poll` points to one valid pollfd for the duration of the call.
                    let ready = unsafe { libc::poll(&mut poll, 1, millis) };
                    if ready < 0 && errno() != libc::EINTR {
                        return Err(map_errno(errno()));
                    }
                    waited = true;
                }
                // A device that left still hands back the URBs it held; the error comes once there are none.
                Err(TransportError::Disconnected) if done > 0 => return Ok(done),
                Err(e) => return Err(e),
            }
        }
    }

    fn cancel_all(&mut self) -> Result<(), TransportError> {
        // Newest first. Cancelling takes a moment per transfer and the others keep playing meanwhile: taken from the
        // back, what the DAC still gets is an unbroken run from the front of the queue, then nothing. From the front
        // it would get the queue with holes in it.
        let mut order: Vec<usize> = (0..self.slots.len()).filter(|i| self.slots[*i].busy).collect();
        order.sort_by_key(|i| std::cmp::Reverse(self.slots[*i].sequence));
        let mut gone = false;
        for index in order {
            let urb: *mut IsoUrb = &mut self.slots[index].urb;
            // EINVAL: the URB has finished already and waits to be reaped. Nothing to cancel.
            if let Err(TransportError::Disconnected) = self.ioctl(USBDEVFS_DISCARDURB, urb) {
                gone = true;
            }
        }
        if gone { Err(TransportError::Disconnected) } else { Ok(()) }
    }

    fn pending(&self) -> usize {
        self.pending
    }

    fn take_notes(&mut self) -> Vec<String> {
        std::mem::take(&mut self.notes)
    }
}

/// How a request ended, for a note: "ok", or the kernel's error number with what this driver takes it to mean.
fn outcome(result: &Result<c_int, i32>) -> String {
    match result {
        Ok(_) => "ok".into(),
        Err(code) => format!("failed, errno {code} ({})", map_errno(*code)),
    }
}

impl Drop for UsbDevFs {
    fn drop(&mut self) {
        if self.pending > 0 {
            let _ = self.cancel_all();
            // The kernel confirms a cancelled URB within a frame or two.
            for _ in 0..50 {
                if self.pending == 0 || self.reap(Duration::from_millis(10), &mut |_| {}).is_err() {
                    break;
                }
            }
        }
        if self.pending > 0 {
            // The kernel still knows these addresses, and a later reap on the same device file (the caller's
            // descriptor may still be open) would write to them: they must outlive this value. Leaked on purpose.
            for slot in std::mem::take(&mut self.slots) {
                if slot.busy {
                    std::mem::forget(slot);
                }
            }
        }
        // SAFETY: `fd` is this value's own duplicate, made in `new` and closed nowhere else.
        unsafe { libc::close(self.fd) };
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// The numbers the kernel headers give on a 64-bit little-endian Linux, from `linux/usbdevice_fs.h`.
    #[cfg(target_pointer_width = "64")]
    #[test]
    fn ioctl_numbers_match_the_kernel_headers() {
        assert_eq!(USBDEVFS_CONTROL, 0xc018_5500);
        assert_eq!(USBDEVFS_SETINTERFACE, 0x8008_5504);
        assert_eq!(USBDEVFS_GETDRIVER, 0x4104_5508);
        assert_eq!(USBDEVFS_SUBMITURB, 0x8038_550a);
        assert_eq!(USBDEVFS_DISCARDURB, 0x0000_550b);
        assert_eq!(USBDEVFS_REAPURBNDELAY, 0x4008_550d);
        assert_eq!(USBDEVFS_CLAIMINTERFACE, 0x8004_550f);
        assert_eq!(USBDEVFS_RELEASEINTERFACE, 0x8004_5510);
        assert_eq!(USBDEVFS_IOCTL, 0xc010_5512);
        assert_eq!(USBDEVFS_DISCONNECT, 0x0000_5516);
        assert_eq!(USBDEVFS_CONNECT, 0x0000_5517);
        assert_eq!(USBDEVFS_DISCONNECT_CLAIM, 0x8108_551b);
        assert_eq!(USBDEVFS_GET_SPEED, 0x0000_551f);
    }

    #[cfg(target_pointer_width = "64")]
    #[test]
    fn structures_have_the_kernel_layout() {
        assert_eq!(size_of::<Urb>(), 56);
        assert_eq!(size_of::<IsoPacketDesc>(), 12);
        assert_eq!(size_of::<CtrlTransfer>(), 24);
        assert_eq!(std::mem::offset_of!(Urb, buffer), 16);
        assert_eq!(std::mem::offset_of!(Urb, number_of_packets), 36);
        assert_eq!(std::mem::offset_of!(Urb, usercontext), 48);
    }

    /// The plumbing against a real kernel, as far as it goes without a USB device: a file that is not usbfs answers
    /// every request with ENOTTY. Nothing here may crash, hang, or close the caller's descriptor.
    #[test]
    fn a_descriptor_that_is_not_usbfs_is_refused_cleanly() {
        use std::os::fd::AsRawFd;
        let file = std::fs::File::open("/dev/null").unwrap();
        // SAFETY: an open descriptor; it is not a USB device, which is what this test is about.
        let mut device = unsafe { UsbDevFs::new(file.as_raw_fd()) }.unwrap();
        assert_ne!(device.fd, file.as_raw_fd(), "it works on its own duplicate");
        assert_eq!(device.speed(), None);
        let get_descriptor = Setup { request_type: 0x80, request: 6, value: 0x0100, index: 0 };
        let mut data = [0u8; 18];
        let wait = Duration::from_millis(10);
        assert_eq!(device.control_in(get_descriptor, &mut data, wait), Err(TransportError::Unsupported));
        assert_eq!(device.control_out(get_descriptor, &data, wait), Err(TransportError::Invalid));
        assert_eq!(device.claim_interface(0, true), Err(TransportError::Unsupported));
        assert_eq!(device.claim_interface(0, false), Err(TransportError::Unsupported));
        assert_eq!(device.set_alt_setting(0, 1), Err(TransportError::Unsupported));
        assert_eq!(device.submit_iso_out(0x01, &[0; 8], &[4, 4], 1), Err(TransportError::Unsupported));
        assert_eq!(device.submit_iso_out(0x01, &[0; 8], &[4, 5], 1), Err(TransportError::Invalid));
        assert_eq!(device.submit_iso_out(0x81, &[0; 8], &[4, 4], 1), Err(TransportError::Invalid));
        assert_eq!(device.submit_iso_in(0x81, &[4], 2), Err(TransportError::Unsupported));
        assert_eq!(device.submit_iso_in(0x81, &[4; 129], 2), Err(TransportError::Invalid));
        assert_eq!(device.pending(), 0, "a refused transfer is not counted as in flight");
        assert_eq!(device.reap(wait, &mut |_| panic!("nothing to reap")), Err(TransportError::Unsupported));
        assert_eq!(device.cancel_all(), Ok(()));
        assert_eq!(device.release_interface(0, true), Err(TransportError::Unsupported));
        // Every claim and release left a note with the kernel's own error number, and they are handed over once.
        let notes = device.take_notes();
        assert_eq!(notes.len(), 4, "{notes:?}");
        assert!(notes[0].contains("DISCONNECT_CLAIM failed, errno 25"), "{notes:?}");
        assert!(notes[1].contains("DISCONNECT failed, errno 25"), "{notes:?}");
        assert!(notes[3].contains("RELEASEINTERFACE failed, errno 25"), "{notes:?}");
        assert!(device.take_notes().is_empty());
        drop(device);
        // The caller's descriptor was left open.
        assert!(file.metadata().is_ok());
        // SAFETY: -1 is no descriptor at all, and is reported as such.
        assert!(unsafe { UsbDevFs::new(-1) }.is_err());
    }
}
