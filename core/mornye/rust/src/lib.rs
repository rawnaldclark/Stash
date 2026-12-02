//! Mornye extensions on Android: a thin JNI layer over the PC's `stash-mornye` crate.
//!
//! The JNI surface is four static methods of `com.stash.core.mornye.MornyeNative` (the names below must match it,
//! and the consumer ProGuard rules keep that class): `version`, `selfTest`, `call` (every other thing, by name and
//! JSON arguments; see [`facade`]) and `readAt` (the bytes of a song being played). Nothing here lets a panic cross
//! into the JVM: a panic becomes `{"failure": "..."}`, and `readAt` throws `IOException`.

pub mod facade;
pub mod fixture;

#[cfg(test)]
mod tests;

use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::PathBuf;
use std::sync::{Arc, Mutex, MutexGuard, Once};
use std::time::{Duration, Instant};

use jni::JNIEnv;
use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jint, jlong, jstring};
use serde_json::{Value, json};

use facade::{APP_VERSION, Fail, Facade, OpenOptions};

/// What `readAt` answers when no bytes came in time (the song is still downloading): not an error and not the end.
const TRY_AGAIN: jint = -2;

/// The open add-on store, once `open` has run.
static FACADE: Mutex<Option<Arc<Facade>>> = Mutex::new(None);

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

fn opened() -> Result<Arc<Facade>, Fail> {
    lock(&FACADE)
        .clone()
        .ok_or_else(|| Fail::failed("Mornye is not initialised"))
}

// ---- the log -----------------------------------------------------------------------------------------------

#[cfg(target_os = "android")]
mod log {
    use std::ffi::{CString, c_char, c_int};

    #[link(name = "log")]
    unsafe extern "C" {
        fn __android_log_write(priority: c_int, tag: *const c_char, text: *const c_char) -> c_int;
    }

    /// One line to logcat (tag `MornyeNative`, warning).
    pub fn warn(line: &str) {
        let (Ok(tag), Ok(text)) = (CString::new("MornyeNative"), CString::new(line.replace('\0', " "))) else {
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
        eprintln!("MornyeNative: {line}");
    }
}

/// A panic anywhere in the library is logged as a line with its place and nothing else: the message of a panic can
/// carry what an extension handed over (a URL, a token), and logs get shared.
fn install_panic_hook() {
    static ONCE: Once = Once::new();
    ONCE.call_once(|| {
        std::panic::set_hook(Box::new(|info| {
            let place = info
                .location()
                .map(|l| format!("{}:{}", l.file(), l.line()))
                .unwrap_or_else(|| "an unknown place".into());
            let thread = std::thread::current();
            log::warn(&format!("panic in thread {} at {place}", thread.name().unwrap_or("unnamed")));
        }));
    });
}

// ---- calls -------------------------------------------------------------------------------------------------

/// Answers one `call` from the app: `open` here (it makes the facade), everything else by the facade.
pub fn call(method: &str, args_json: &str) -> String {
    let args: Value = serde_json::from_str(args_json).unwrap_or(Value::Null);
    let answer = match method {
        "open" => open(&args),
        "version" => Ok(json!({ "version": version() })),
        "close" => {
            if let Some(old) = lock(&FACADE).take() {
                old.close();
            }
            Ok(json!({ "ok": true }))
        }
        other => opened().map(|facade| facade.call(other, &args)),
    };
    match answer {
        Ok(value) => value,
        Err(fail) => fail.to_json(),
    }
    .to_string()
}

/// Opens the store. One store per process: opening the folder that is already open changes nothing (its downloads
/// go on), so every part of the app may ask; a different folder replaces the old store, whose downloads stop.
fn open(args: &Value) -> Result<Value, Fail> {
    install_panic_hook();
    let root = args.get("root").and_then(Value::as_str).map(PathBuf::from);
    if let (Some(root), Some(open)) = (&root, lock(&FACADE).as_ref())
        && open.root() == root
    {
        return Ok(json!({ "ok": true }));
    }
    let opened = facade::open_from(args)?;
    if let Some(old) = lock(&FACADE).replace(Arc::new(opened)) {
        old.close();
    }
    Ok(json!({ "ok": true }))
}

fn version() -> String {
    format!(
        "stash-mornye-android {APP_VERSION} (Mornye {})",
        stash_mornye::COMPAT_VERSION
    )
}

/// Opens a scratch store under `dir`, installs the self-test package, searches it, and checks what came back.
/// The JSON says what ran and how long each step took.
pub fn self_test(dir: &str) -> String {
    install_panic_hook();
    let run = || -> Result<Value, Fail> {
        let root = PathBuf::from(dir).join("selftest");
        let _ = std::fs::remove_dir_all(&root);
        let started = Instant::now();
        let ready = root.join("ready");
        let store = root.join("store");
        let facade = Facade::open(OpenOptions {
            root: store.to_str().unwrap_or_default(),
            ready_dir: ready.to_str().unwrap_or_default(),
            master_hex: &"07".repeat(32),
            app_version: APP_VERSION,
            ffmpeg: None,
            ffmpeg_env: Vec::new(),
            ready_bytes: 0,
            max_downloads: 0,
        })?;
        let opened_ms = started.elapsed().as_millis();

        let step = Instant::now();
        let package = root.join("selftest.sflx");
        std::fs::write(&package, fixture::self_test_package()).map_err(|e| Fail::failed(e.to_string()))?;
        let installed = facade.call("installFile", &json!({ "path": package.to_string_lossy() }));
        let key = installed["installed"]["key"]
            .as_str()
            .ok_or_else(|| Fail::failed(format!("The self-test package did not install: {installed}")))?
            .to_string();
        let installed_ms = step.elapsed().as_millis();

        let step = Instant::now();
        let found = facade.call("search", &json!({ "key": key, "query": "hello", "limit": 5 }));
        let searched_ms = step.elapsed().as_millis();
        let title = found["tracks"][0]["name"].as_str().unwrap_or_default().to_string();
        let want = fixture::self_test_title("hello");
        facade.close();
        let _ = std::fs::remove_dir_all(&root);
        if title != want {
            return Err(Fail::failed(format!("The extension answered {found}, not {want:?}")));
        }
        Ok(json!({
            "ok": true,
            "key": key,
            "title": title,
            "openMs": opened_ms,
            "installMs": installed_ms,
            "searchMs": searched_ms,
            "totalMs": started.elapsed().as_millis(),
        }))
    };
    match run() {
        Ok(report) => report.to_string(),
        Err(fail) => fail.to_json().to_string(),
    }
}

/// `readAt`'s work: the bytes, `None` for try again.
fn read(
    token: &str,
    offset: i64,
    capacity: usize,
    buffer_offset: i32,
    length: i32,
    wait_ms: i32,
) -> Result<Option<Vec<u8>>, String> {
    if offset < 0 {
        return Err("A negative offset cannot be read".into());
    }
    if buffer_offset < 0 || length < 0 || (buffer_offset as usize).saturating_add(length as usize) > capacity {
        return Err("The buffer cannot hold that read".into());
    }
    let facade = opened().map_err(|f| f.message)?;
    let mut bytes = vec![0u8; length as usize];
    let wait = Duration::from_millis(wait_ms.max(0) as u64);
    Ok(facade
        .read_at(token, offset as u64, &mut bytes, wait)?
        .map(|read| {
            bytes.truncate(read);
            bytes
        }))
}

// ---- JNI entries -------------------------------------------------------------------------------------------

/// Reads a Java string, or an empty one when the reference is null or not readable.
fn text(env: &mut JNIEnv, value: &JString) -> String {
    env.get_string(value).map(String::from).unwrap_or_default()
}

/// Runs `body` without letting a panic reach the JVM, and hands its answer back as a Java string.
fn answer(env: &mut JNIEnv, body: impl FnOnce() -> String) -> jstring {
    let text = catch_unwind(AssertUnwindSafe(body))
        .unwrap_or_else(|_| Fail::failed("Mornye hit an unexpected error").to_json().to_string());
    env.new_string(text)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_mornye_MornyeNative_version(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    answer(&mut env, version)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_mornye_MornyeNative_selfTest(
    mut env: JNIEnv,
    _class: JClass,
    dir: JString,
) -> jstring {
    let dir = text(&mut env, &dir);
    answer(&mut env, || self_test(&dir))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_mornye_MornyeNative_call(
    mut env: JNIEnv,
    _class: JClass,
    method: JString,
    args: JString,
) -> jstring {
    let method = text(&mut env, &method);
    let args = text(&mut env, &args);
    answer(&mut env, || call(&method, &args))
}

/// `readAt(token, offset, buffer, bufferOffset, length, waitMs)`: fills `buffer` from `bufferOffset` with up to `length`
/// bytes of the song from `offset`, waiting at most `waitMs` for bytes still coming in. The count, 0 at the end, -2
/// when none came in time. Throws `IOException` for a bad argument (a negative offset, a null or too small buffer) and
/// when the song cannot be read.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_mornye_MornyeNative_readAt(
    mut env: JNIEnv,
    _class: JClass,
    token: JString,
    offset: jlong,
    buffer: JByteArray,
    buffer_offset: jint,
    length: jint,
    wait_ms: jint,
) -> jint {
    let throw = |env: &mut JNIEnv, message: &str| -> jint {
        let _ = env.throw_new("java/io/IOException", message);
        -1
    };
    if buffer.as_raw().is_null() {
        return throw(&mut env, "A read needs a buffer");
    }
    let token = text(&mut env, &token);
    let capacity = env.get_array_length(&buffer).unwrap_or(0).max(0) as usize;
    let outcome = catch_unwind(AssertUnwindSafe(|| read(&token, offset, capacity, buffer_offset, length, wait_ms)))
        .unwrap_or_else(|_| Err("Mornye hit an unexpected error".into()));
    match outcome {
        Ok(Some(bytes)) => {
            let signed: Vec<i8> = bytes.iter().map(|b| *b as i8).collect();
            if env.set_byte_array_region(&buffer, buffer_offset, &signed).is_err() {
                return -1;
            }
            bytes.len() as jint
        }
        Ok(None) => TRY_AGAIN,
        Err(message) => throw(&mut env, &message),
    }
}
