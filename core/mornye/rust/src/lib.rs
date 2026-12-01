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
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::Instant;

use jni::JNIEnv;
use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jint, jlong, jstring};
use serde_json::{Value, json};

use facade::{APP_VERSION, Fail, Facade};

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

fn open(args: &Value) -> Result<Value, Fail> {
    let text = |name: &str| args.get(name).and_then(Value::as_str);
    let root = text("root").ok_or_else(|| Fail::failed("Missing root"))?;
    let master = text("masterKey").ok_or_else(|| Fail::failed("Missing masterKey"))?;
    let opened = Facade::open(
        root,
        master,
        text("appVersion").unwrap_or(APP_VERSION),
        text("ffmpeg"),
    )?;
    // The old store's downloads stop; its work folders were removed when the new one opened.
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
    let run = || -> Result<Value, Fail> {
        let root = PathBuf::from(dir).join("selftest");
        let _ = std::fs::remove_dir_all(&root);
        let started = Instant::now();
        let facade = Facade::open(root.to_str().unwrap_or_default(), &"07".repeat(32), APP_VERSION, None)?;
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

// ---- JNI entries -------------------------------------------------------------------------------------------

/// Reads a Java string, or an empty one when the reference is null or not readable.
fn read(env: &mut JNIEnv, value: &JString) -> String {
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
    let dir = read(&mut env, &dir);
    answer(&mut env, || self_test(&dir))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_mornye_MornyeNative_call(
    mut env: JNIEnv,
    _class: JClass,
    method: JString,
    args: JString,
) -> jstring {
    let method = read(&mut env, &method);
    let args = read(&mut env, &args);
    answer(&mut env, || call(&method, &args))
}

/// `readAt(token, offset, buffer, length)`: fills `buffer` with up to `length` bytes of the song from `offset`
/// (waiting for bytes still coming in); the count, 0 at the end. Throws `IOException` when the song cannot be read.
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_mornye_MornyeNative_readAt(
    mut env: JNIEnv,
    _class: JClass,
    token: JString,
    offset: jlong,
    buffer: JByteArray,
    length: jint,
) -> jint {
    let token = read(&mut env, &token);
    let capacity = env.get_array_length(&buffer).unwrap_or(0).max(0) as usize;
    let wanted = (length.max(0) as usize).min(capacity);
    let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<Vec<u8>, String> {
        let facade = opened().map_err(|f| f.message)?;
        let mut bytes = vec![0u8; wanted];
        let read = facade.read_at(&token, offset.max(0) as u64, &mut bytes)?;
        bytes.truncate(read);
        Ok(bytes)
    }))
    .unwrap_or_else(|_| Err("Mornye hit an unexpected error".into()));
    match outcome {
        Ok(bytes) => {
            let signed: Vec<i8> = bytes.iter().map(|b| *b as i8).collect();
            if env.set_byte_array_region(&buffer, 0, &signed).is_err() {
                return -1;
            }
            bytes.len() as jint
        }
        Err(message) => {
            let _ = env.throw_new("java/io/IOException", message);
            -1
        }
    }
}
