//! Stash's USB audio driver on Android: a thin JNI layer over the driver core (`stash-usbaudio`).
//!
//! The JNI surface is the static methods of `com.stash.core.usbaudio.UsbAudioNative` (the names below must match it,
//! and the consumer ProGuard rules keep that class and `UsbAudioException`). What they do is in [`session`], plain
//! Rust that is tested on any host against the core's in-memory DAC; this file only moves arguments and answers
//! across the boundary.
//!
//! - A device is a number, not a pointer: [`open`] puts the session in a table and hands out its key, so a stale or
//!   made-up handle is an error ("closed") and never memory.
//! - Nothing lets a panic cross into the JVM: every entry runs under `catch_unwind`, and a panic becomes a
//!   `UsbAudioException` of kind "panic" (its place goes to logcat, tag `UsbAudioNative`).
//! - Every failure is a `UsbAudioException(kind, message)`; see `session::Fail` for the kinds.
//! - `write` and `stats` never wait for the pump: they touch only the queue and the last published numbers.
//!
//! HEARING SAFETY: the only way to start playing is `startFirst` (see [`session`]).

pub mod level;
pub mod report;
pub mod ring;
pub mod session;
pub mod trace;

#[cfg(test)]
#[path = "../../rust/tests/support/mod.rs"]
mod support;

use std::panic::{AssertUnwindSafe, catch_unwind};
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex, Once};
use std::time::Duration;

use jni::JNIEnv;
use jni::objects::{JByteArray, JClass, JThrowable, JValue};
use jni::sys::{jboolean, jbyte, jdouble, jint, jintArray, jlong, jlongArray, jstring};

use session::{Fail, Session, Shared};
use trace::lock;

/// The transport behind a handle: usbfs where it exists. On other hosts nothing can be opened, and the in-memory DAC
/// only stands in so that this file is type-checked by `cargo test` everywhere.
#[cfg(any(target_os = "android", target_os = "linux"))]
type Device = stash_usbaudio::usbdevfs::UsbDevFs;
#[cfg(not(any(target_os = "android", target_os = "linux")))]
type Device = stash_usbaudio::fake::FakeDevice;

const EXCEPTION: &str = "com/stash/core/usbaudio/UsbAudioException";

struct Handle {
    session: Mutex<Session<Device>>,
    shared: Arc<Shared>,
}

/// The open devices by handle. A handful at most (one DAC), so a list.
static HANDLES: Mutex<Vec<(i64, Arc<Handle>)>> = Mutex::new(Vec::new());
static NEXT_HANDLE: AtomicI64 = AtomicI64::new(1);

fn find(handle: jlong) -> Result<Arc<Handle>, Fail> {
    lock(&HANDLES)
        .iter()
        .find(|(key, _)| *key == handle)
        .map(|(_, found)| found.clone())
        .ok_or_else(|| Fail::new("closed", "the USB audio device is closed"))
}

// ---- the log -----------------------------------------------------------------------------------------------

#[cfg(target_os = "android")]
mod log {
    use std::ffi::{CString, c_char, c_int};

    #[link(name = "log")]
    unsafe extern "C" {
        fn __android_log_write(priority: c_int, tag: *const c_char, text: *const c_char) -> c_int;
    }

    /// One line to logcat (tag `UsbAudioNative`, warning).
    pub fn warn(line: &str) {
        let (Ok(tag), Ok(text)) = (CString::new("UsbAudioNative"), CString::new(line.replace('\0', " "))) else {
            return;
        };
        // SAFETY: both pointers are NUL-terminated C strings that live through the call.
        unsafe {
            __android_log_write(5, tag.as_ptr(), text.as_ptr());
        }
    }
}

#[cfg(not(target_os = "android"))]
mod log {
    pub fn warn(line: &str) {
        eprintln!("UsbAudioNative: {line}");
    }
}

/// A panic anywhere in the library is logged with its place and message. Nothing private passes through here: the
/// messages are about descriptors and packets.
fn install_panic_hook() {
    static ONCE: Once = Once::new();
    ONCE.call_once(|| {
        std::panic::set_hook(Box::new(|info| {
            let place = info
                .location()
                .map(|l| format!("{}:{}", l.file(), l.line()))
                .unwrap_or_else(|| "an unknown place".into());
            let payload = info.payload();
            let message = payload
                .downcast_ref::<&str>()
                .map(|s| s.to_string())
                .or_else(|| payload.downcast_ref::<String>().cloned())
                .unwrap_or_default();
            log::warn(&format!("panic at {place}: {message}"));
        }));
    });
}

// ---- across the boundary -----------------------------------------------------------------------------------

/// Raises `UsbAudioException(kind, message)` in the calling Java thread; a plain `RuntimeException` when that class
/// cannot be made (which would be a packaging mistake, and must still not be silence).
fn throw(env: &mut JNIEnv, fail: &Fail) {
    if env.exception_check().unwrap_or(false) {
        return;
    }
    let raised = (|| -> jni::errors::Result<()> {
        let kind = env.new_string(fail.kind)?;
        let message = env.new_string(&fail.message)?;
        let exception = env.new_object(
            EXCEPTION,
            "(Ljava/lang/String;Ljava/lang/String;)V",
            &[JValue::Object(kind.as_ref()), JValue::Object(message.as_ref())],
        )?;
        env.throw(JThrowable::from(exception))
    })();
    if raised.is_err() {
        let _ = env.exception_clear();
        let _ = env.throw_new("java/lang/RuntimeException", format!("{}: {}", fail.kind, fail.message));
    }
}

/// Runs `body` without letting a panic reach the JVM. A failure or a panic is thrown as a Java exception and
/// `fallback` is returned (the JVM ignores it once an exception is pending).
fn guard<R>(env: &mut JNIEnv, fallback: R, body: impl FnOnce(&mut JNIEnv) -> Result<R, Fail>) -> R {
    install_panic_hook();
    match catch_unwind(AssertUnwindSafe(|| body(&mut *env))) {
        Ok(Ok(value)) => value,
        Ok(Err(fail)) => {
            throw(env, &fail);
            fallback
        }
        Err(_) => {
            let fail = Fail::new("panic", "the USB audio driver hit an unexpected error (logcat, tag UsbAudioNative)");
            throw(env, &fail);
            fallback
        }
    }
}

fn java_string(env: &mut JNIEnv, text: &str) -> Result<jstring, Fail> {
    env.new_string(text).map(|s| s.into_raw()).map_err(|e| Fail::new("jni", e.to_string()))
}

fn jni_fail(e: jni::errors::Error) -> Fail {
    Fail::new("jni", e.to_string())
}

/// The PCM settings a DAC declares, from its raw descriptors alone (nothing is asked of the device, nothing taken).
/// Flat, for the way through JNI: for each setting the bits the DAC reads, its channels, 1 when its rates are not in
/// the descriptors (a UAC2 clock has to be asked), how many single rates follow and those, how many ranges follow and
/// each one's minimum and maximum. `UsbAudioOffer.kt` reads it.
fn offers(raw_descriptors: &[u8]) -> Result<Vec<i32>, Fail> {
    let device = stash_usbaudio::descriptor::parse(raw_descriptors).map_err(Fail::from)?;
    let settings = device.configurations.iter().map(stash_usbaudio::format::pcm_settings).find(|s| !s.is_empty());
    let mut out = Vec::new();
    for setting in settings.unwrap_or_default() {
        out.extend([setting.bit_resolution as i32, setting.channels as i32, setting.rates_unknown as i32]);
        out.push(setting.rates.len() as i32);
        out.extend(setting.rates.iter().map(|rate| *rate as i32));
        out.push(setting.rate_ranges.len() as i32);
        out.extend(setting.rate_ranges.iter().flat_map(|(min, max)| [*min as i32, *max as i32]));
    }
    Ok(out)
}

#[cfg(any(target_os = "android", target_os = "linux"))]
fn open_transport(fd: jint) -> Result<Device, Fail> {
    // SAFETY: the Kotlin side passes the descriptor of a `UsbDeviceConnection` it keeps open and does not use for
    // transfers of its own while this handle lives (`UsbAudioDevice` documents that contract to its callers). An
    // invalid number is reported by the duplication inside, not used.
    unsafe { stash_usbaudio::usbdevfs::UsbDevFs::new(fd) }
        .map_err(|e| Fail::new("transport", format!("the USB file descriptor cannot be used: {e}")))
}

#[cfg(not(any(target_os = "android", target_os = "linux")))]
fn open_transport(_fd: jint) -> Result<Device, Fail> {
    Err(Fail::new("unsupported", "USB audio output needs usbfs (Android or Linux)"))
}

/// Opens a session on a usbfs descriptor and returns its handle.
fn open(fd: jint, raw_descriptors: &[u8]) -> Result<jlong, Fail> {
    let transport = open_transport(fd)?;
    let shared = Shared::new();
    let session = Session::open(transport, raw_descriptors, shared.clone())?;
    let handle = NEXT_HANDLE.fetch_add(1, Ordering::Relaxed);
    lock(&HANDLES).push((handle, Arc::new(Handle { session: Mutex::new(session), shared })));
    Ok(handle)
}

/// Takes the handle out of the table and closes its session. Waits for a pump in progress on another thread (at
/// most its wait); that thread's next call finds the handle gone.
fn close(handle: jlong) -> String {
    let taken = {
        let mut handles = lock(&HANDLES);
        handles.iter().position(|(key, _)| *key == handle).map(|index| handles.swap_remove(index).1)
    };
    match taken {
        Some(found) => lock(&found.session).close(),
        None => String::new(),
    }
}

fn version() -> String {
    format!("stash-usbaudio-android {} (core {})", env!("CARGO_PKG_VERSION"), stash_usbaudio_version())
}

fn stash_usbaudio_version() -> &'static str {
    // The core has no version constant of its own; both crates are built from one tree.
    env!("CARGO_PKG_VERSION")
}

// ---- JNI entries -------------------------------------------------------------------------------------------

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_usbaudio_UsbAudioNative_version(mut env: JNIEnv, _class: JClass) -> jstring {
    guard(&mut env, std::ptr::null_mut(), |env| java_string(env, &version()))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_usbaudio_UsbAudioNative_open(
    mut env: JNIEnv,
    _class: JClass,
    fd: jint,
    raw_descriptors: JByteArray,
) -> jlong {
    guard(&mut env, 0, |env| {
        if raw_descriptors.is_null() {
            return Err(Fail::new("argument", "no raw descriptors"));
        }
        let raw = env.convert_byte_array(&raw_descriptors).map_err(jni_fail)?;
        open(fd, &raw)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_usbaudio_UsbAudioNative_describe(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jstring {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let found = find(handle)?;
        let text = lock(&found.session).describe()?;
        java_string(env, &text)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_usbaudio_UsbAudioNative_configure(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    sample_rate: jint,
    bits: jint,
    channels: jint,
) -> jstring {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let (Ok(sample_rate), Ok(bits), Ok(channels)) =
            (u32::try_from(sample_rate), u8::try_from(bits), u8::try_from(channels))
        else {
            return Err(Fail::new("argument", format!("not a format: {sample_rate} Hz, {bits} bits, {channels} ch")));
        };
        let found = find(handle)?;
        let text = lock(&found.session).configure(sample_rate, bits, channels)?;
        java_string(env, &text)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_usbaudio_UsbAudioNative_startFirst(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jstring {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let found = find(handle)?;
        let text = lock(&found.session).start_first()?;
        java_string(env, &text)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_usbaudio_UsbAudioNative_offers(
    mut env: JNIEnv,
    _class: JClass,
    raw_descriptors: JByteArray,
) -> jintArray {
    guard(&mut env, std::ptr::null_mut(), |env| {
        if raw_descriptors.is_null() {
            return Err(Fail::new("argument", "no raw descriptors"));
        }
        let raw = env.convert_byte_array(&raw_descriptors).map_err(jni_fail)?;
        let numbers = offers(&raw)?;
        let array = env.new_int_array(numbers.len() as jint).map_err(jni_fail)?;
        env.set_int_array_region(&array, 0, &numbers).map_err(jni_fail)?;
        Ok(array.into_raw())
    })
}

/// `level` below 0: the listener has chosen none for this DAC yet.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_usbaudio_UsbAudioNative_start(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    level: jint,
) -> jint {
    guard(&mut env, 0, |_| {
        let chosen = (level >= 0).then(|| level.min(level::TOP as jint) as u8);
        Ok(lock(&find(handle)?.session).start(chosen)? as jint)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_usbaudio_UsbAudioNative_levelScale(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jint {
    guard(&mut env, 0, |_| lock(&find(handle)?.session).scale_kind())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_usbaudio_UsbAudioNative_firstLevel(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jint {
    guard(&mut env, 0, |_| Ok(lock(&find(handle)?.session).first_level()? as jint))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_usbaudio_UsbAudioNative_levelDb(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    level: jint,
) -> jdouble {
    guard(&mut env, 0.0, |_| {
        lock(&find(handle)?.session).below_full_db(level.clamp(0, level::TOP as jint) as u8)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_usbaudio_UsbAudioNative_setLevel(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    level: jint,
) {
    guard(&mut env, (), |_| {
        lock(&find(handle)?.session).set_level(level.clamp(0, level::TOP as jint) as u8)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_usbaudio_UsbAudioNative_write(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    data: JByteArray,
    offset: jint,
    length: jint,
) -> jint {
    guard(&mut env, 0, |env| {
        let found = find(handle)?;
        if data.is_null() {
            return Err(Fail::new("argument", "no data"));
        }
        let capacity = env.get_array_length(&data).map_err(jni_fail)?;
        if offset < 0 || length < 0 || offset.checked_add(length).is_none_or(|end| end > capacity) {
            return Err(Fail::new("argument", format!("bytes {offset}+{length} of an array of {capacity}")));
        }
        // Only what the queue will take is copied out of the Java array. One writer at a time is assumed (the
        // queue's free space can only grow between the two looks at it).
        let take = lock(&found.shared.ring).accepts(length as usize);
        if take == 0 {
            return Ok(0);
        }
        let mut bytes = vec![0 as jbyte; take];
        env.get_byte_array_region(&data, offset, &mut bytes).map_err(jni_fail)?;
        // SAFETY: `i8` and `u8` have the same size and alignment and every bit pattern is valid for both; the slice
        // covers exactly the vector's initialised elements and is dropped before the vector.
        let bytes = unsafe { std::slice::from_raw_parts(bytes.as_ptr().cast::<u8>(), bytes.len()) };
        Ok(found.shared.write(bytes) as jint)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_usbaudio_UsbAudioNative_endOfStream(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    guard(&mut env, (), |_| {
        find(handle)?.shared.end_of_stream();
        Ok(())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_usbaudio_UsbAudioNative_pump(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    wait_ms: jint,
) -> jboolean {
    guard(&mut env, 0, |_| {
        let found = find(handle)?;
        let wait = Duration::from_millis(wait_ms.clamp(0, 1000) as u64);
        let drained = lock(&found.session).pump(wait)?;
        Ok(drained as jboolean)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_usbaudio_UsbAudioNative_stats(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jlongArray {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let stats = find(handle)?.shared.stats();
        let array = env.new_long_array(stats.len() as jint).map_err(jni_fail)?;
        env.set_long_array_region(&array, 0, &stats).map_err(jni_fail)?;
        Ok(array.into_raw())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_usbaudio_UsbAudioNative_pause(mut env: JNIEnv, _class: JClass, handle: jlong) {
    guard(&mut env, (), |_| lock(&find(handle)?.session).pause())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_usbaudio_UsbAudioNative_resume(mut env: JNIEnv, _class: JClass, handle: jlong) {
    guard(&mut env, (), |_| lock(&find(handle)?.session).resume())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_usbaudio_UsbAudioNative_flush(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jlong {
    guard(&mut env, 0, |_| Ok(lock(&find(handle)?.session).flush()? as jlong))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_usbaudio_UsbAudioNative_stop(mut env: JNIEnv, _class: JClass, handle: jlong) {
    guard(&mut env, (), |_| lock(&find(handle)?.session).stop())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_usbaudio_UsbAudioNative_trace(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jstring {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let found = find(handle)?;
        let text = lock(&found.session).trace();
        java_string(env, &text)
    })
}

/// Never fails for want of a handle: closing what is closed returns an empty report.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_usbaudio_UsbAudioNative_close(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jstring {
    guard(&mut env, std::ptr::null_mut(), |env| {
        let report = close(handle);
        java_string(env, &report)
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_handle_that_was_never_given_out_is_closed_not_memory() {
        for handle in [0, -1, 7, i64::MAX] {
            assert_eq!(find(handle).err().map(|f| f.kind), Some("closed"));
            assert_eq!(close(handle), "");
        }
    }

    /// On Linux the real transport is used: a descriptor that is not a USB device is refused in words, with what
    /// was tried, and leaves no handle behind.
    #[cfg(target_os = "linux")]
    #[test]
    fn a_descriptor_that_is_not_a_usb_device_does_not_open() {
        use std::os::fd::AsRawFd;
        let raw = crate::support::uac2_dac(true);
        let file = std::fs::File::open("/dev/null").unwrap();
        // The kernel answers every usbfs request on it with ENOTTY; the driver gives up at the first thing it
        // cannot do without (the bus speed), before it claims anything.
        let fail = open(file.as_raw_fd(), &raw).unwrap_err();
        assert_eq!(fail.kind, "unsupported", "{}", fail.message);
        assert!(fail.message.contains("what was done:"), "{}", fail.message);
        assert!(fail.message.contains("FAILED: not supported by this USB transport"), "{}", fail.message);
        assert!(!fail.message.contains("claim interface"), "{}", fail.message);
        assert_eq!(open(-1, &raw).unwrap_err().kind, "transport");
        assert!(lock(&HANDLES).is_empty());
    }

    #[cfg(not(any(target_os = "android", target_os = "linux")))]
    #[test]
    fn nothing_opens_on_a_host_without_usbfs() {
        assert_eq!(open(3, &[]).unwrap_err().kind, "unsupported");
    }

    #[test]
    fn what_a_dac_declares_is_read_without_taking_it() {
        // The UAC1 dongle: 16 and 24 bits, two channels, its rates in the descriptors.
        let dongle = offers(&crate::support::uac1_dongle()).unwrap();
        assert_eq!(dongle[..5], [16, 2, 0, dongle[3], 44100], "{dongle:?}");
        // The UAC2 DAC: only its clock knows the rates.
        let dac = offers(&crate::support::uac2_dac(true)).unwrap();
        assert_eq!(dac[2..5], [1, 0, 0], "{dac:?}");
        assert!(offers(&[1, 2, 3]).is_err() || offers(&[1, 2, 3]).unwrap().is_empty());
    }

    #[test]
    fn the_version_names_the_library() {
        assert!(version().starts_with("stash-usbaudio-android 0."));
    }
}
