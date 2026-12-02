//! Mornye extensions on Android: a thin JNI layer over the PC's `stash-mornye` crate.
//!
//! Spike surface (PR 1 of the Mornye-on-Android plan): enough to prove the crate builds for every Android ABI,
//! loads in the app and runs an extension on a phone. Every entry takes and returns plain strings (JSON for
//! anything structured) and never lets a panic cross into the JVM: a panic becomes `{"failure": "..."}`.
//!
//! Kotlin side: `com.stash.core.mornye.MornyeNative` (static methods; the names below must match it, and the
//! consumer ProGuard rules keep that class).

use std::io::Write;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::PathBuf;
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::Instant;

use jni::JNIEnv;
use jni::objects::{JClass, JString};
use jni::sys::{jint, jstring};
use serde_json::{Value, json};
use stash_mornye::packages::Packages;

/// What the host reports as Stash's version to extensions that ask (`utils.appVersion` is Mornye's own).
const APP_VERSION: &str = env!("CARGO_PKG_VERSION");

/// The open add-on store, once [`init`] has run.
static PACKAGES: Mutex<Option<Arc<Packages>>> = Mutex::new(None);

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

fn failure(message: impl Into<String>) -> String {
    json!({ "failure": message.into() }).to_string()
}

/// The 32-byte master key the sealed store draws its keys from, as 64 hex digits.
fn master_from_hex(hex: &str) -> Result<[u8; 32], String> {
    let hex = hex.trim();
    if hex.len() != 64 || !hex.is_ascii() {
        return Err("The master key must be 64 hex digits".into());
    }
    let mut key = [0u8; 32];
    for (i, byte) in key.iter_mut().enumerate() {
        *byte = u8::from_str_radix(&hex[i * 2..i * 2 + 2], 16)
            .map_err(|_| "The master key must be 64 hex digits".to_string())?;
    }
    Ok(key)
}

fn open_packages(root: &str, master_hex: &str) -> Result<Arc<Packages>, String> {
    let master = master_from_hex(master_hex)?;
    Packages::open(PathBuf::from(root), master, APP_VERSION)
}

/// Opens (or reopens) the add-on store under `root`.
pub fn init(root: &str, master_hex: &str) -> String {
    match open_packages(root, master_hex) {
        Ok(packages) => {
            *lock(&PACKAGES) = Some(packages);
            json!({ "ok": true }).to_string()
        }
        Err(error) => failure(error),
    }
}

fn opened() -> Result<Arc<Packages>, String> {
    lock(&PACKAGES)
        .clone()
        .ok_or_else(|| "Mornye is not initialised".to_string())
}

fn installed_json(packages: &Packages) -> Value {
    Value::Array(
        packages
            .installed()
            .iter()
            .map(|view| serde_json::to_value(view).unwrap_or(Value::Null))
            .collect(),
    )
}

/// Installs the package file at `path`.
pub fn install_file(path: &str) -> String {
    let run = || -> Result<Value, String> {
        let packages = opened()?;
        let bytes = std::fs::read(path).map_err(|e| format!("Cannot read the package: {e}"))?;
        let view = packages.install_file(&bytes)?;
        serde_json::to_value(view).map_err(|e| e.to_string())
    };
    match run() {
        Ok(view) => json!({ "installed": view }).to_string(),
        Err(error) => failure(error),
    }
}

/// The installed extensions.
pub fn list() -> String {
    match opened() {
        Ok(packages) => json!({ "installed": installed_json(&packages) }).to_string(),
        Err(error) => failure(error),
    }
}

/// Asks the extension `key` for songs matching `query`.
pub fn search(key: &str, query: &str, limit: usize) -> String {
    let run = || -> Result<Value, String> {
        let packages = opened()?;
        let tracks = packages
            .search(key, query, limit)
            .map_err(|trouble| trouble.message().to_string())?;
        serde_json::to_value(tracks).map_err(|e| e.to_string())
    };
    match run() {
        Ok(tracks) => json!({ "tracks": tracks }).to_string(),
        Err(error) => failure(error),
    }
}

/// The self-test extension: no network, no storage. It answers `searchTracks` with one song whose title carries
/// digests computed through the host (so the engine, the prelude and the host bridge all ran).
const SELF_TEST_CODE: &str = r#"
registerExtension({
  // A download provider must have one; the self test never asks for it.
  download() { return { success: false, error: 'not used' }; },
  searchTracks(query, limit) {
    return {
      success: true,
      tracks: [{
        id: 'selftest-1',
        name: String(query) + '|' + utils.md5('abc') + '|' + utils.sha256('abc'),
        artists: 'Stash',
        album: 'Self test',
        duration_ms: 1000,
      }],
    };
  },
});
"#;

fn self_test_package() -> Result<Vec<u8>, String> {
    let manifest = json!({
        "name": "stash-selftest",
        "displayName": "Stash self test",
        "version": "1.0.0",
        "description": "Runs once to prove the extension engine works on this phone.",
        "type": ["download_provider"],
        "permissions": { "network": [], "storage": false, "file": false }
    });
    let mut writer = zip::ZipWriter::new(std::io::Cursor::new(Vec::new()));
    let options = zip::write::SimpleFileOptions::default();
    for (name, bytes) in [
        ("manifest.json", manifest.to_string().into_bytes()),
        ("index.js", SELF_TEST_CODE.as_bytes().to_vec()),
    ] {
        writer
            .start_file(name, options)
            .map_err(|e| e.to_string())?;
        writer.write_all(&bytes).map_err(|e| e.to_string())?;
    }
    writer
        .finish()
        .map(|cursor| cursor.into_inner())
        .map_err(|e| e.to_string())
}

/// Opens a scratch store under `dir`, installs the self-test package from memory, searches it, and checks
/// what came back. The JSON says what ran and how long each step took.
pub fn self_test(dir: &str) -> String {
    let run = || -> Result<Value, String> {
        let root = PathBuf::from(dir).join("selftest");
        let _ = std::fs::remove_dir_all(&root);
        let started = Instant::now();
        let packages = Packages::open(root.clone(), [7u8; 32], APP_VERSION)?;
        let opened_ms = started.elapsed().as_millis();

        let step = Instant::now();
        let bytes = self_test_package()?;
        let view = packages.install_file(&bytes)?;
        let installed_ms = step.elapsed().as_millis();

        let step = Instant::now();
        let tracks = packages
            .search(&view.key, "hello", 5)
            .map_err(|trouble| trouble.message().to_string())?;
        let searched_ms = step.elapsed().as_millis();

        let title = tracks.first().map(|t| t.name.clone()).unwrap_or_default();
        let want = format!(
            "hello|900150983cd24fb0d6963f7d28e17f72|{}",
            stash_mornye::hex(&stash_mornye::crypto::sha256(b"abc"))
        );
        let _ = std::fs::remove_dir_all(&root);
        if title != want {
            return Err(format!("The extension answered {title:?}, not {want:?}"));
        }
        Ok(json!({
            "ok": true,
            "key": view.key,
            "methods": view.methods,
            "title": title,
            "openMs": opened_ms,
            "installMs": installed_ms,
            "searchMs": searched_ms,
            "totalMs": started.elapsed().as_millis(),
        }))
    };
    match run() {
        Ok(report) => report.to_string(),
        Err(error) => failure(error),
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
        .unwrap_or_else(|_| failure("Mornye hit an unexpected error"));
    env.new_string(text)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_mornye_MornyeNative_version(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    answer(&mut env, || {
        format!("stash-mornye-android {APP_VERSION} (Mornye {})", stash_mornye::COMPAT_VERSION)
    })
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
pub extern "system" fn Java_com_stash_core_mornye_MornyeNative_init(
    mut env: JNIEnv,
    _class: JClass,
    root: JString,
    master_hex: JString,
) -> jstring {
    let root = read(&mut env, &root);
    let master = read(&mut env, &master_hex);
    answer(&mut env, || init(&root, &master))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_mornye_MornyeNative_installFile(
    mut env: JNIEnv,
    _class: JClass,
    path: JString,
) -> jstring {
    let path = read(&mut env, &path);
    answer(&mut env, || install_file(&path))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_mornye_MornyeNative_list(
    mut env: JNIEnv,
    _class: JClass,
) -> jstring {
    answer(&mut env, list)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_stash_core_mornye_MornyeNative_search(
    mut env: JNIEnv,
    _class: JClass,
    key: JString,
    query: JString,
    limit: jint,
) -> jstring {
    let key = read(&mut env, &key);
    let query = read(&mut env, &query);
    answer(&mut env, || search(&key, &query, limit.max(0) as usize))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_master_key_is_read_from_hex() {
        assert_eq!(master_from_hex(&"ab".repeat(32)).unwrap(), [0xab; 32]);
        assert!(master_from_hex("abc").is_err());
        assert!(master_from_hex(&"zz".repeat(32)).is_err());
    }

    #[test]
    fn the_self_test_extension_runs() {
        let dir = std::env::temp_dir().join(format!("mornye-jni-test-{}", std::process::id()));
        let report: Value = serde_json::from_str(&self_test(dir.to_str().unwrap())).unwrap();
        assert_eq!(report["ok"], json!(true), "{report}");
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn nothing_works_before_init() {
        let said: Value = serde_json::from_str(&search("x", "y", 3)).unwrap();
        assert!(said["failure"].is_string());
    }
}
