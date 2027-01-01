//! Stash's own USB audio output: a userspace USB Audio Class 1.0/2.0 playback driver.
//!
//! Android's audio system decides what a USB DAC is sent: it mixes, resamples to a rate the phone's audio HAL
//! picked, and applies its own volume. This crate talks to the DAC directly, over the file descriptor of an Android
//! `UsbDeviceConnection`, so a song arrives at the DAC at its own rate and bit depth, sample for sample.
//!
//! - [`descriptor`]: the raw descriptors, read into a model of the device's audio functions.
//! - [`clock`]: which sample rates the device runs at, and setting one.
//! - [`format`]: which alternate setting carries a song unchanged, or why none does.
//! - [`schedule`]: how many frames go in each packet, exactly, and following an asynchronous DAC's feedback.
//! - [`pcm`]: samples into the wire layout, bit for bit; and the one software gain stage, flagged as not bit-perfect.
//! - [`volume`]: the DAC's own volume control, and the hearing-safety rule for starting playback.
//! - [`transport`]: what is needed from the device, as a trait; [`fake`] is a DAC in memory for tests and
//!   [`usbdevfs`] the real thing on Android and Linux.
//! - [`output`]: all of it together: open, configure, start, pump.
//!
//! USB Audio Class 3.0 is recognised and not supported. Not implemented: implicit feedback, DSD, capture.

#![deny(unsafe_code)]

pub mod clock;
pub mod descriptor;
pub mod error;
pub mod fake;
pub mod format;
pub mod output;
pub mod pcm;
pub mod schedule;
pub mod transport;
#[cfg(any(target_os = "android", target_os = "linux"))]
pub mod usbdevfs;
pub mod volume;

pub use error::{Error, Result, TransportError};
