//! The facade the JNI layer calls: one JSON-in, JSON-out method per thing the app does with Mornye extensions, over
//! the PC crate's [`Packages`] (the store) and [`Player`] (songs: downloads as jobs, the cache, reading the bytes). Kept
//! free of JNI so the host can test every shape (`cargo test`).
//!
//! Every answer is a JSON object. A failure is always `{"failure": "words", "trouble": kind, "seconds"?, "url"?}`
//! where `kind` is one of `failed`, `unavailable`, `rate_limited`, `verify`, `missing`: the kinds
//! `stash_mornye::Trouble` has, which the Kotlin side turns into its own `MornyeTrouble`.

use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;

use serde_json::{Value, json};
use stash_mornye::Trouble;
use stash_mornye::packages::Packages;
use stash_mornye::play::{PlayConfig, PlayStatus, Player, StartOptions};

/// What the host reports as Stash's version to extensions that ask.
pub const APP_VERSION: &str = env!("CARGO_PKG_VERSION");

// ---- failures ----------------------------------------------------------------------------------------------

/// Why a call failed, in the shape the app reads.
#[derive(Debug, Clone, PartialEq)]
pub struct Fail {
    pub message: String,
    pub kind: &'static str,
    pub seconds: Option<u64>,
    pub url: Option<String>,
}

impl Fail {
    pub fn failed(message: impl Into<String>) -> Fail {
        Fail {
            message: message.into(),
            kind: "failed",
            seconds: None,
            url: None,
        }
    }

    pub fn to_json(&self) -> Value {
        let mut out = json!({ "failure": self.message, "trouble": self.kind });
        if let Some(seconds) = self.seconds {
            out["seconds"] = json!(seconds);
        }
        if let Some(url) = &self.url {
            out["url"] = json!(url);
        }
        out
    }
}

impl From<String> for Fail {
    fn from(message: String) -> Fail {
        Fail::failed(message)
    }
}

impl From<&str> for Fail {
    fn from(message: &str) -> Fail {
        Fail::failed(message)
    }
}

impl From<Trouble> for Fail {
    fn from(trouble: Trouble) -> Fail {
        let message = trouble.message().to_string();
        let plain = |kind| Fail {
            message: message.clone(),
            kind,
            seconds: None,
            url: None,
        };
        match &trouble {
            Trouble::Failed(_) => plain("failed"),
            Trouble::Unavailable(_) => plain("unavailable"),
            Trouble::Missing(_) => plain("missing"),
            Trouble::RateLimited { seconds, .. } => Fail {
                seconds: Some(*seconds),
                ..plain("rate_limited")
            },
            Trouble::Verify { url, .. } => Fail {
                url: url.clone(),
                ..plain("verify")
            },
        }
    }
}

type Answer = Result<Value, Fail>;

fn text<'a>(args: &'a Value, name: &str) -> Result<&'a str, Fail> {
    args.get(name)
        .and_then(Value::as_str)
        .ok_or_else(|| Fail::failed(format!("Missing {name}")))
}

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

fn to_value<T: serde::Serialize>(value: &T) -> Answer {
    serde_json::to_value(value).map_err(|e| Fail::failed(e.to_string()))
}

/// A job's status as the app reads it.
pub fn status_json(status: &PlayStatus) -> Value {
    let mut out = json!({
        "token": status.token,
        "key": status.key,
        "id": status.id,
        "stage": status.stage,
        "percent": status.percent,
        "message": status.message,
        "playable": status.playable,
        "finished": status.finished,
        "done": status.done,
        "written": status.written,
        "total": status.total,
        "codec": status.codec,
        "content_type": status.content_type,
        "container": status.container,
        "sample_rate": status.sample_rate,
        "bit_depth": status.bit_depth,
        "duration_ms": status.duration_ms,
        "bitrate": status.bitrate,
        "file": status.file,
        "quality": status.quality,
    });
    if let Some(trouble) = &status.failure {
        let failure = Fail::from(trouble.clone()).to_json();
        for field in ["failure", "trouble", "seconds", "url"] {
            if let Some(value) = failure.get(field) {
                out[field] = value.clone();
            }
        }
    }
    out
}

// ---- the facade --------------------------------------------------------------------------------------------

/// What `open` is told.
pub struct OpenOptions<'a> {
    /// The store: index, packages, what extensions keep sealed, downloads in progress (under `no_backup/`).
    pub root: &'a str,
    /// Where songs kept to play again live (the cache directory: Android may clear it).
    pub ready_dir: &'a str,
    /// The sealing key, 64 hex digits.
    pub master_hex: &'a str,
    pub app_version: &'a str,
    pub ffmpeg: Option<&'a str>,
    pub ffmpeg_env: Vec<(String, String)>,
    /// The most bytes the song cache and the kept files may hold; 0 for the default.
    pub ready_bytes: u64,
    /// How many songs download at once; 0 for the default.
    pub max_downloads: usize,
}

/// The open add-on store and what is being downloaded from it.
pub struct Facade {
    root: PathBuf,
    packages: Arc<Packages>,
    player: Arc<Player>,
}

impl Facade {
    /// Opens the add-on store, sealed with the master key; `ffmpeg` is the binary a download may use to open or join
    /// what an add-on hands over, started with `ffmpeg_env` besides the process's own variables.
    pub fn open(options: OpenOptions) -> Result<Facade, Fail> {
        let master = master_from_hex(options.master_hex)?;
        let root = PathBuf::from(options.root);
        let packages = Packages::open(root.clone(), master, options.app_version)?;
        packages.set_ffmpeg(options.ffmpeg.filter(|p| !p.is_empty()).map(PathBuf::from));
        packages.set_ffmpeg_env(options.ffmpeg_env);
        let mut config = PlayConfig::new(PathBuf::from(options.ready_dir));
        if options.ready_bytes > 0 {
            config.ready_bytes = options.ready_bytes;
        }
        if options.max_downloads > 0 {
            config.max_downloads = options.max_downloads;
        }
        let player = Player::new(Arc::clone(&packages), config);
        Ok(Facade {
            root,
            packages,
            player,
        })
    }

    /// The store's folder.
    pub fn root(&self) -> &PathBuf {
        &self.root
    }

    /// Answers one call: `method` with its JSON `args`; the reply is always a JSON object (see the module notes).
    pub fn call(&self, method: &str, args: &Value) -> Value {
        match self.dispatch(method, args) {
            Ok(value) => value,
            Err(fail) => fail.to_json(),
        }
    }

    fn dispatch(&self, method: &str, args: &Value) -> Answer {
        let p = &self.packages;
        match method {
            // What the settings screen shows. Local: no network.
            "state" => Ok(json!({
                "installed": to_value(&p.installed())?,
                "catalogue": to_value(&p.catalogue())?,
                "repositories": to_value(&p.repositories())?,
            })),
            "refresh" => {
                let id = args.get("repository").and_then(Value::as_str);
                Ok(json!({ "repositories": to_value(&p.refresh(id))? }))
            }
            "addRepository" => Ok(json!({ "repository": to_value(&p.add_repository(text(args, "url")?)?)? })),
            "removeRepository" => {
                p.remove_repository(text(args, "id")?)?;
                Ok(json!({ "ok": true }))
            }
            "install" => Ok(json!({
                "installed": to_value(&p.install(text(args, "repository")?, text(args, "id")?)?)?
            })),
            "installFile" => {
                let path = text(args, "path")?;
                let bytes = std::fs::read(path)
                    .map_err(|e| Fail::failed(format!("Cannot read the package: {e}")))?;
                Ok(json!({ "installed": to_value(&p.install_file(&bytes)?)? }))
            }
            "remove" => {
                let key = text(args, "key")?;
                p.remove(key)?;
                self.player.forget_ready(key);
                Ok(json!({ "ok": true }))
            }
            "setEnabled" => {
                let key = text(args, "key")?;
                let on = args.get("enabled").and_then(Value::as_bool).unwrap_or(false);
                p.set_enabled(key, on)?;
                if !on {
                    self.player.forget_ready(key);
                }
                Ok(json!({ "ok": true }))
            }
            "settings" => Ok(json!({ "settings": p.settings(text(args, "key")?)? })),
            "setSettings" => {
                let key = text(args, "key")?;
                let values = args.get("values").cloned().unwrap_or(Value::Null);
                let settings = p.set_settings(key, &values)?;
                // A quality or a region may change what a song is: what was kept of it is no longer right.
                self.player.forget_ready(key);
                Ok(json!({ "settings": settings }))
            }
            "access" => Ok(json!({ "access": to_value(&p.access(text(args, "key")?)?)? })),
            "authStatus" => Ok(json!({ "status": p.auth_status(text(args, "key")?)? })),
            "verify" => Ok(json!({ "url": p.verify(text(args, "key")?)? })),
            "logout" => {
                let key = text(args, "key")?;
                p.logout(key)?;
                self.player.forget_ready(key);
                Ok(json!({ "ok": true }))
            }
            "isCallback" => Ok(json!({
                "callback": p.is_callback(text(args, "key")?, text(args, "url")?)
            })),
            "callback" => {
                let key = text(args, "key")?;
                let result = p.callback(key, text(args, "url")?)?;
                // Signing in may change which songs the extension gives.
                self.player.forget_ready(key);
                Ok(json!({ "result": result }))
            }
            "action" => {
                let input = args.get("input").cloned();
                let token = args.get("token").and_then(Value::as_str);
                Ok(json!({
                    "result": p.invoke_action(text(args, "key")?, text(args, "action")?, input, token)?
                }))
            }
            "search" => {
                let limit = args.get("limit").and_then(Value::as_u64).unwrap_or(0) as usize;
                let tracks = p.search(text(args, "key")?, text(args, "query")?, limit)?;
                Ok(json!({ "tracks": to_value(&tracks)? }))
            }
            // One song as the extension describes it when asked for it alone; `track` is null when it says nothing of it.
            "details" => {
                let track = p.details(text(args, "key")?, text(args, "id")?)?;
                Ok(json!({ "track": to_value(&track)? }))
            }
            "setFfmpeg" => {
                let path = args.get("path").and_then(Value::as_str).filter(|p| !p.is_empty());
                p.set_ffmpeg(path.map(PathBuf::from));
                p.set_ffmpeg_env(env_of(args.get("env")));
                Ok(json!({ "ok": true }))
            }
            "startDownload" => {
                let options = StartOptions {
                    quality: args.get("quality").and_then(Value::as_str).map(str::to_string),
                    for_playback: args.get("forPlayback").and_then(Value::as_bool).unwrap_or(true),
                };
                Ok(status_json(&self.player.start(text(args, "key")?, text(args, "id")?, options)?))
            }
            "status" => Ok(status_json(&self.player.status(text(args, "token")?)?)),
            "awaitReady" => {
                let wait = args.get("timeoutMs").and_then(Value::as_u64).unwrap_or(0);
                let wait = Duration::from_millis(wait.min(60_000));
                Ok(status_json(&self.player.await_ready(text(args, "token")?, wait)?))
            }
            "cancel" => {
                self.player.cancel(text(args, "token")?);
                Ok(json!({ "ok": true }))
            }
            "release" => {
                self.player.release(text(args, "token")?);
                Ok(json!({ "ok": true }))
            }
            other => Err(Fail::failed(format!("Unknown call {other}"))),
        }
    }

    /// Reads up to `buf.len()` bytes of the song `token` from `offset`, waiting at most `wait` for bytes still coming
    /// in: the count (0 at the end), `None` when none came in time, or why it cannot be read.
    pub fn read_at(
        &self,
        token: &str,
        offset: u64,
        buf: &mut [u8],
        wait: Duration,
    ) -> Result<Option<usize>, String> {
        self.player.read_at(token, offset, buf, wait)
    }

    /// Stops everything: the open downloads are cancelled and their work folders and the song cache removed.
    pub fn close(&self) {
        self.player.close();
    }
}

/// `{"NAME": "value", ...}` as pairs; anything else is nothing.
fn env_of(value: Option<&Value>) -> Vec<(String, String)> {
    value
        .and_then(Value::as_object)
        .map(|map| {
            map.iter()
                .filter_map(|(name, value)| Some((name.clone(), value.as_str()?.to_string())))
                .collect()
        })
        .unwrap_or_default()
}

/// Reads `open`'s arguments.
pub fn open_from(args: &Value) -> Result<Facade, Fail> {
    let text = |name: &str| args.get(name).and_then(Value::as_str);
    let root = text("root").ok_or_else(|| Fail::failed("Missing root"))?;
    let ready_dir = text("readyDir").ok_or_else(|| Fail::failed("Missing readyDir"))?;
    let master = text("masterKey").ok_or_else(|| Fail::failed("Missing masterKey"))?;
    Facade::open(OpenOptions {
        root,
        ready_dir,
        master_hex: master,
        app_version: text("appVersion").unwrap_or(APP_VERSION),
        ffmpeg: text("ffmpeg"),
        ffmpeg_env: env_of(args.get("ffmpegEnv")),
        ready_bytes: args.get("readyBytes").and_then(Value::as_u64).unwrap_or(0),
        max_downloads: args.get("maxDownloads").and_then(Value::as_u64).unwrap_or(0) as usize,
    })
}
