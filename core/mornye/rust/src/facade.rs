//! The facade the JNI layer calls: one JSON-in, JSON-out method per thing the app does with Mornye extensions, over
//! the PC crate's [`Packages`]. Kept free of JNI so the host can test every shape (`cargo test`).
//!
//! Every answer is a JSON object. A failure is always `{"failure": "words", "trouble": kind, "seconds"?, "url"?}`
//! where `kind` is one of `failed`, `unavailable`, `rate_limited`, `verify`, `missing`: the kinds
//! `stash_mornye::Trouble` has, which the Kotlin side turns into its own `MornyeTrouble`.
//!
//! Playing a song (`startDownload` .. `readAt`) ports `Mornye::prepare` and its ready cache from stash-desktop's
//! `crates/stashd/src/mornye.rs` (the lines from `READY_MOST` to the end of `prepare`, at revision dd43575), with
//! one change: the PC answers over a loopback HTTP address, the phone reads the file through `readAt` and the
//! download is a job the caller asks about (`status`, `awaitReady`) instead of one blocking call. Until that glue
//! moves into the crate, the two copies must be kept in step by hand.

use std::collections::{HashMap, VecDeque};
use std::fs::File;
use std::io::{Read, Seek, SeekFrom};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex, MutexGuard};
use std::time::{Duration, Instant};

use serde_json::{Value, json};
use stash_mornye::live::{self, Growing, Playable};
use stash_mornye::packages::{Downloaded, DownloadRequest, Packages, Progress};
use stash_mornye::{Trouble, hex, random_bytes};

/// The songs kept downloaded, to play again without asking (the oldest go first).
const READY_MOST: usize = 24;
/// The downloads a phone keeps at once (finished ones the app forgot to release go first).
const JOBS_MOST: usize = 32;
/// How long a song may take to download before playing gives up.
const PREPARE_MOST: Duration = Duration::from_secs(15 * 60);
/// What the host reports as Stash's version to extensions that ask.
pub const APP_VERSION: &str = env!("CARGO_PKG_VERSION");

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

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
        match trouble {
            Trouble::Failed(_) => Fail {
                message,
                kind: "failed",
                seconds: None,
                url: None,
            },
            Trouble::Unavailable(_) => Fail {
                message,
                kind: "unavailable",
                seconds: None,
                url: None,
            },
            Trouble::RateLimited { seconds, .. } => Fail {
                message,
                kind: "rate_limited",
                seconds: Some(seconds),
                url: None,
            },
            Trouble::Verify { url, .. } => Fail {
                message,
                kind: "verify",
                seconds: None,
                url,
            },
            Trouble::Missing(_) => Fail {
                message,
                kind: "missing",
                seconds: None,
                url: None,
            },
        }
    }
}

type Answer = Result<Value, Fail>;

// ---- what a downloaded file is -----------------------------------------------------------------------------

/// The codec Stash calls a probed one.
fn codec_of(probed: &str) -> &'static str {
    match probed {
        "flac" | "wavpack" => "flac",
        "alac" => "alac",
        "aac" => "aac",
        "mp3" => "mp3",
        "opus" => "opus",
        "vorbis" => "vorbis",
        p if p.starts_with("pcm") => "pcm",
        _ => "other",
    }
}

fn content_type_of(path: &Path) -> &'static str {
    match path
        .extension()
        .and_then(|e| e.to_str())
        .unwrap_or_default()
        .to_ascii_lowercase()
        .as_str()
    {
        "flac" => "audio/flac",
        "m4a" | "mp4" => "audio/mp4",
        "mp3" => "audio/mpeg",
        "ogg" | "opus" => "audio/ogg",
        "webm" => "audio/webm",
        "wav" => "audio/wav",
        "aac" => "audio/aac",
        _ => "application/octet-stream",
    }
}

/// The container a file names, when it is one a saved song is not kept in (WebM).
fn container_of(path: &Path) -> Option<&'static str> {
    (content_type_of(path) == "audio/webm").then_some("webm")
}

// ---- downloads ---------------------------------------------------------------------------------------------

/// A song downloaded whole, kept to be played again.
struct Ready {
    /// `<key>\n<id>`.
    song: String,
    downloaded: Downloaded,
}

/// A finished file: where it is, and what it is.
struct Whole {
    file: PathBuf,
    info: Value,
    /// The ready cache owns the work folder (else the job does, and cleans it up on release).
    cached: bool,
    downloaded: Option<Downloaded>,
}

#[derive(Default)]
struct JobState {
    stage: Option<String>,
    percent: Option<f64>,
    message: Option<String>,
    /// A single-file download that can be played as it comes in.
    growing: Option<(Arc<Growing>, Playable)>,
    whole: Option<Whole>,
    failure: Option<Fail>,
    finished: bool,
    written: u64,
    total: u64,
}

/// One song being downloaded, asked about by its token.
struct Job {
    key: String,
    id: String,
    for_playback: bool,
    known_ms: Option<u64>,
    cancel: Arc<AtomicBool>,
    released: AtomicBool,
    made: Instant,
    state: Mutex<JobState>,
    changed: Condvar,
}

impl Job {
    fn new(key: &str, id: &str, for_playback: bool, known_ms: Option<u64>) -> Arc<Job> {
        Arc::new(Job {
            key: key.to_string(),
            id: id.to_string(),
            for_playback,
            known_ms,
            cancel: Arc::new(AtomicBool::new(false)),
            released: AtomicBool::new(false),
            made: Instant::now(),
            state: Mutex::new(JobState::default()),
            changed: Condvar::new(),
        })
    }

    fn update(&self, change: impl FnOnce(&mut JobState)) {
        change(&mut lock(&self.state));
        self.changed.notify_all();
    }

    /// The job as the app reads it. `playable`: a read will be answered; `done`: the file is whole.
    fn status(&self, token: &str) -> Value {
        let state = lock(&self.state);
        let playable = state.growing.is_some() || state.whole.is_some();
        let mut out = json!({
            "token": token,
            "key": self.key,
            "id": self.id,
            "stage": state.stage,
            "percent": state.percent,
            "message": state.message,
            "playable": playable,
            "finished": state.finished,
            "done": state.finished && state.whole.is_some(),
            "written": state.written,
        });
        let number = |info: &Value, name: &str| info.get(name).and_then(Value::as_u64);
        if let Some(whole) = &state.whole {
            let info = &whole.info;
            let total = std::fs::metadata(&whole.file).map(|m| m.len()).unwrap_or(0);
            let duration = number(info, "duration_ms").filter(|d| *d > 0);
            let bitrate = number(info, "bitrate")
                .filter(|b| *b > 0)
                .or_else(|| duration.map(|ms| total.saturating_mul(8_000) / ms.max(1)));
            out["total"] = json!(total);
            out["codec"] = json!(codec_of(
                info.get("codec").and_then(Value::as_str).unwrap_or("other")
            ));
            out["content_type"] = json!(content_type_of(&whole.file));
            out["container"] = json!(container_of(&whole.file));
            out["sample_rate"] = json!(number(info, "sample_rate").filter(|r| *r > 0));
            out["bit_depth"] = json!(number(info, "bit_depth").filter(|b| *b > 0));
            out["duration_ms"] = json!(duration);
            out["bitrate"] = json!(bitrate);
            out["file"] = json!(whole.file.to_string_lossy());
            out["quality"] = json!(whole.info.get("quality"));
        } else if let Some((growing, playable)) = &state.growing {
            let (codec, rate, depth) = match playable {
                Playable::Flac {
                    sample_rate,
                    bit_depth,
                } => ("flac", Some(*sample_rate), Some(*bit_depth)),
                // A fast-start MP4: AAC or ALAC; told apart once it is whole.
                Playable::Mp4 => ("aac", None, None),
            };
            out["total"] = json!(growing.total());
            out["codec"] = json!(codec);
            out["content_type"] = json!(playable.content_type());
            out["container"] = Value::Null;
            out["sample_rate"] = json!(rate);
            out["bit_depth"] = json!(depth);
            out["duration_ms"] = json!(self.known_ms);
        }
        if let Some(fail) = &state.failure {
            let failure = fail.to_json();
            out["failure"] = failure["failure"].clone();
            out["trouble"] = failure["trouble"].clone();
            if let Some(seconds) = failure.get("seconds") {
                out["seconds"] = seconds.clone();
            }
            if let Some(url) = failure.get("url") {
                out["url"] = url.clone();
            }
        }
        out
    }

    /// Releases what the job owns (not what the ready cache owns).
    fn cleanup(&self) {
        let state = lock(&self.state);
        if let Some(whole) = &state.whole
            && !whole.cached
            && let Some(downloaded) = &whole.downloaded
        {
            downloaded.cleanup();
        }
    }
}

// ---- the facade --------------------------------------------------------------------------------------------

/// The open add-on store and what is being downloaded from it.
pub struct Facade {
    packages: Arc<Packages>,
    jobs: Mutex<HashMap<String, Arc<Job>>>,
    ready: Arc<Mutex<VecDeque<Ready>>>,
    made: AtomicU64,
}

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

impl Facade {
    /// Opens the add-on store under `root`, sealed with `master_hex` (64 hex digits); `ffmpeg` is the binary a
    /// download may use to open or join what an add-on hands over.
    pub fn open(
        root: &str,
        master_hex: &str,
        app_version: &str,
        ffmpeg: Option<&str>,
    ) -> Result<Facade, Fail> {
        let master = master_from_hex(master_hex)?;
        let packages = Packages::open(PathBuf::from(root), master, app_version)?;
        packages.set_ffmpeg(ffmpeg.filter(|p| !p.is_empty()).map(PathBuf::from));
        Ok(Facade {
            packages,
            jobs: Mutex::default(),
            ready: Arc::default(),
            made: AtomicU64::new(0),
        })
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
                self.forget_ready(key);
                Ok(json!({ "ok": true }))
            }
            "setEnabled" => {
                let key = text(args, "key")?;
                let on = args.get("enabled").and_then(Value::as_bool).unwrap_or(false);
                p.set_enabled(key, on)?;
                if !on {
                    self.forget_ready(key);
                }
                Ok(json!({ "ok": true }))
            }
            "settings" => Ok(json!({ "settings": p.settings(text(args, "key")?)? })),
            "setSettings" => {
                let values = args.get("values").cloned().unwrap_or(Value::Null);
                Ok(json!({ "settings": p.set_settings(text(args, "key")?, &values)? }))
            }
            "access" => Ok(json!({ "access": to_value(&p.access(text(args, "key")?)?)? })),
            "authStatus" => Ok(json!({ "status": p.auth_status(text(args, "key")?)? })),
            "verify" => Ok(json!({ "url": p.verify(text(args, "key")?)? })),
            "logout" => {
                p.logout(text(args, "key")?)?;
                Ok(json!({ "ok": true }))
            }
            "isCallback" => Ok(json!({
                "callback": p.is_callback(text(args, "key")?, text(args, "url")?)
            })),
            "callback" => Ok(json!({ "result": p.callback(text(args, "key")?, text(args, "url")?)? })),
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
            "setFfmpeg" => {
                let path = args.get("path").and_then(Value::as_str).filter(|p| !p.is_empty());
                p.set_ffmpeg(path.map(PathBuf::from));
                Ok(json!({ "ok": true }))
            }
            "startDownload" => self.start_download(args),
            "status" => Ok(self.job(text(args, "token")?)?.status(text(args, "token")?)),
            "awaitReady" => {
                let token = text(args, "token")?;
                let wait = args.get("timeoutMs").and_then(Value::as_u64).unwrap_or(0);
                Ok(self.await_ready(token, Duration::from_millis(wait.min(60_000)))?)
            }
            "cancel" => {
                if let Ok(job) = self.job(text(args, "token")?) {
                    job.cancel.store(true, Ordering::SeqCst);
                }
                Ok(json!({ "ok": true }))
            }
            "release" => {
                self.release(text(args, "token")?);
                Ok(json!({ "ok": true }))
            }
            other => Err(Fail::failed(format!("Unknown call {other}"))),
        }
    }

    // ---- downloads

    fn job(&self, token: &str) -> Result<Arc<Job>, Fail> {
        lock(&self.jobs)
            .get(token)
            .cloned()
            .ok_or_else(|| Fail::failed("Unknown download"))
    }

    fn token(&self) -> String {
        let n = self.made.fetch_add(1, Ordering::Relaxed);
        format!("{}{n:x}", hex(&random_bytes(12)))
    }

    /// A song downloaded whole before, still there.
    fn ready_one(&self, song: &str) -> Option<(PathBuf, Value)> {
        lock(&self.ready)
            .iter()
            .find(|r| r.song == song && r.downloaded.file.is_file())
            .map(|r| (r.downloaded.file.clone(), r.downloaded.info.clone()))
    }

    /// Lets go of the songs kept downloaded from `key`.
    fn forget_ready(&self, key: &str) {
        let prefix = format!("{key}\n");
        lock(&self.ready).retain(|r| {
            let keep = !r.song.starts_with(&prefix);
            if !keep {
                r.downloaded.cleanup();
            }
            keep
        });
    }

    fn start_download(&self, args: &Value) -> Answer {
        let key = text(args, "key")?;
        let id = text(args, "id")?;
        let for_playback = args
            .get("forPlayback")
            .and_then(Value::as_bool)
            .unwrap_or(true);
        let quality = args
            .get("quality")
            .and_then(Value::as_str)
            .map(str::to_string);
        let remembered = self.packages.track(key, id);
        let known_ms = remembered.as_ref().and_then(|t| t.duration_ms);
        let job = Job::new(key, id, for_playback, known_ms);
        let token = self.token();

        // Make room: a phone keeps few downloads; the oldest finished ones the app never released go first.
        {
            let mut jobs = lock(&self.jobs);
            while jobs.len() >= JOBS_MOST {
                let oldest = jobs
                    .iter()
                    .filter(|(_, j)| lock(&j.state).finished)
                    .min_by_key(|(_, j)| j.made)
                    .map(|(t, _)| t.clone());
                match oldest.and_then(|t| jobs.remove(&t)) {
                    Some(old) => {
                        old.released.store(true, Ordering::SeqCst);
                        old.cleanup();
                    }
                    None => return Err(Fail::failed("Too many downloads at once")),
                }
            }
            jobs.insert(token.clone(), Arc::clone(&job));
        }

        let song = format!("{key}\n{id}");
        if for_playback && let Some((file, info)) = self.ready_one(&song) {
            job.update(|s| {
                s.stage = Some("ready".into());
                s.percent = Some(100.0);
                s.finished = true;
                s.whole = Some(Whole {
                    file,
                    info,
                    cached: true,
                    downloaded: None,
                });
            });
            return Ok(job.status(&token));
        }

        let hint = remembered
            .map(|t| json!({ "id": t.id, "name": t.name, "artists": t.artists, "duration_ms": t.duration_ms }));
        let progress: Arc<dyn Fn(&Progress) + Send + Sync> = {
            let job = Arc::clone(&job);
            Arc::new(move |p: &Progress| {
                job.update(|s| {
                    s.stage = p.stage.clone().or(s.stage.take());
                    s.percent = p.percent.or(s.percent);
                    s.message = p.message.clone().or(s.message.take());
                })
            })
        };
        // Each step of a single-file download: once 64 KiB are in and they begin a FLAC or fast-start MP4, it can
        // be played as it comes in (stashd `prepare`).
        let transfer: Arc<dyn Fn(&stash_mornye::host::Transfer) + Send + Sync> = {
            let job = Arc::clone(&job);
            Arc::new(move |t: &stash_mornye::host::Transfer| {
                if t.total == 0 || !live::playable_name(&t.file) {
                    return;
                }
                let mut state = lock(&job.state);
                state.written = t.written;
                state.total = t.total;
                if let Some((growing, _)) = &state.growing {
                    growing.wrote(t.written);
                    return;
                }
                if !job.for_playback || t.written < live::ENOUGH {
                    return;
                }
                let mut head = vec![0u8; live::ENOUGH as usize];
                let read = File::open(if t.done { &t.file } else { &t.part })
                    .and_then(|mut f| f.read_exact(&mut head));
                if read.is_err() {
                    return;
                }
                if let Some(playable) = live::playable(&head) {
                    let growing = Growing::new(t.part.clone(), t.file.clone(), t.total);
                    growing.wrote(t.written);
                    state.growing = Some((growing, playable));
                    drop(state);
                    job.changed.notify_all();
                }
            })
        };
        let request = DownloadRequest {
            quality,
            for_playback,
            hint,
            progress: Some(progress),
            transfer: Some(transfer),
            cancel: Arc::clone(&job.cancel),
        };

        let (packages, runner, key_owned, id_owned) = (
            Arc::clone(&self.packages),
            Arc::clone(&job),
            key.to_string(),
            id.to_string(),
        );
        // The thread holds the pieces it needs, never the facade itself.
        let ready = Arc::clone(&self.ready);
        std::thread::Builder::new()
            .name("mornye-download".into())
            .spawn(move || {
                let came = packages.download(&key_owned, &id_owned, request);
                let growing = lock(&runner.state).growing.clone();
                match came {
                    Ok(downloaded) => {
                        if let Some((g, _)) = &growing {
                            g.finished(true);
                        }
                        if downloaded.decryption_key.is_some() {
                            // The player cannot open it without FFmpeg (a live one never starts for these).
                            if growing.is_none() {
                                downloaded.cleanup();
                            }
                            runner.update(|s| {
                                s.failure = Some(Fail::failed(
                                    "this song comes encrypted, and Stash needs FFmpeg to open it",
                                ));
                                s.finished = true;
                            });
                            return;
                        }
                        let file = downloaded.file.clone();
                        let info = downloaded.info.clone();
                        let mut info = info;
                        info["quality"] = json!(downloaded.quality);
                        if runner.released.load(Ordering::SeqCst) {
                            downloaded.cleanup();
                            return;
                        }
                        if runner.for_playback {
                            keep_ready(&ready, format!("{key_owned}\n{id_owned}"), downloaded);
                            runner.update(|s| {
                                s.stage = Some("ready".into());
                                s.percent = Some(100.0);
                                s.finished = true;
                                s.whole = Some(Whole {
                                    file,
                                    info,
                                    cached: true,
                                    downloaded: None,
                                });
                            });
                        } else {
                            runner.update(|s| {
                                s.stage = Some("ready".into());
                                s.percent = Some(100.0);
                                s.finished = true;
                                s.whole = Some(Whole {
                                    file,
                                    info,
                                    cached: false,
                                    downloaded: Some(downloaded),
                                });
                            });
                        }
                    }
                    Err(trouble) => {
                        if let Some((g, _)) = &growing {
                            g.finished(false);
                        }
                        runner.update(|s| {
                            s.failure = Some(Fail::from(trouble));
                            s.finished = true;
                        });
                    }
                }
            })
            .map_err(|e| Fail::failed(format!("the download could not start ({e})")))?;
        Ok(job.status(&token))
    }

    fn await_ready(&self, token: &str, wait: Duration) -> Answer {
        let job = self.job(token)?;
        let until = Instant::now() + wait.min(PREPARE_MOST);
        let mut state = lock(&job.state);
        loop {
            let playable = state.growing.is_some() || state.whole.is_some();
            if playable || state.finished {
                break;
            }
            let now = Instant::now();
            if now >= until {
                break;
            }
            state = job
                .changed
                .wait_timeout(state, until - now)
                .map(|(guard, _)| guard)
                .unwrap_or_else(|poisoned| poisoned.into_inner().0);
        }
        drop(state);
        Ok(job.status(token))
    }

    fn release(&self, token: &str) {
        if let Some(job) = lock(&self.jobs).remove(token) {
            job.released.store(true, Ordering::SeqCst);
            job.cancel.store(true, Ordering::SeqCst);
            job.cleanup();
        }
    }

    /// Reads up to `buf.len()` bytes of the song `token` from `offset`; waits for bytes still coming in. 0 at the
    /// end.
    pub fn read_at(&self, token: &str, offset: u64, buf: &mut [u8]) -> Result<usize, String> {
        let job = self.job(token).map_err(|f| f.message)?;
        let (growing, whole) = {
            let state = lock(&job.state);
            (
                state.growing.as_ref().map(|(g, _)| Arc::clone(g)),
                state.whole.as_ref().map(|w| w.file.clone()),
            )
        };
        if let Some(whole) = whole {
            // Whole beats growing: the file is final.
            return read_file(&whole, offset, buf).map_err(|e| e.to_string());
        }
        match growing {
            Some(growing) => growing.read_at(offset, buf).map_err(|e| e.to_string()),
            None => Err("The song is not ready to play".into()),
        }
    }

    /// Stops everything: the open downloads are cancelled and their work folders removed.
    pub fn close(&self) {
        let jobs: Vec<Arc<Job>> = lock(&self.jobs).drain().map(|(_, j)| j).collect();
        for job in jobs {
            job.released.store(true, Ordering::SeqCst);
            job.cancel.store(true, Ordering::SeqCst);
            job.cleanup();
        }
    }
}

/// Keeps a song downloaded whole, to play again; the oldest go first (stashd `keep_ready`).
fn keep_ready(ready: &Mutex<VecDeque<Ready>>, song: String, downloaded: Downloaded) {
    let mut ready = lock(ready);
    if let Some(at) = ready.iter().position(|r| r.song == song)
        && let Some(old) = ready.remove(at)
    {
        old.downloaded.cleanup();
    }
    ready.push_back(Ready { song, downloaded });
    while ready.len() > READY_MOST {
        if let Some(old) = ready.pop_front() {
            old.downloaded.cleanup();
        }
    }
}

fn read_file(path: &Path, offset: u64, buf: &mut [u8]) -> std::io::Result<usize> {
    let mut file = File::open(path)?;
    let length = file.metadata()?.len();
    if offset >= length || buf.is_empty() {
        return Ok(0);
    }
    file.seek(SeekFrom::Start(offset))?;
    let want = buf.len().min((length - offset) as usize);
    file.read(&mut buf[..want])
}
