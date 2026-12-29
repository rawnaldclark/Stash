//! Host tests of the facade: every JSON shape the app reads, the Trouble mapping, and a song from a fixture
//! extension from the download to the bytes. (The playing logic itself, the cache, the limits and the panics, is
//! tested in the crate: `stash_mornye::play`. The JNI entries are proved on a phone.)

use std::path::PathBuf;
use std::time::Duration;

use serde_json::{Value, json};
use stash_mornye::Trouble;

use crate::facade::{Facade, Fail, OpenOptions};
use crate::fixture;

/// A scratch folder that goes when the test does.
struct Scratch(PathBuf);

impl Scratch {
    fn new(name: &str) -> Scratch {
        let dir = std::env::temp_dir().join(format!("mornye-facade-{name}-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        Scratch(dir)
    }
}

impl Drop for Scratch {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

fn open(scratch: &Scratch) -> Facade {
    let store = scratch.0.join("store");
    let ready = scratch.0.join("ready");
    Facade::open(OpenOptions {
        root: store.to_str().unwrap(),
        ready_dir: ready.to_str().unwrap(),
        master_hex: &"ab".repeat(32),
        app_version: "9.9.9",
        ffmpeg: None,
        ffmpeg_env: Vec::new(),
        ready_bytes: 0,
        max_downloads: 0,
    })
    .unwrap()
}

fn install(facade: &Facade, scratch: &Scratch, name: &str, bytes: Vec<u8>) -> String {
    let path = scratch.0.join(format!("{name}.sflx"));
    std::fs::write(&path, bytes).unwrap();
    let said = facade.call("installFile", &json!({ "path": path.to_str().unwrap() }));
    said["installed"]["key"]
        .as_str()
        .unwrap_or_else(|| panic!("not installed: {said}"))
        .to_string()
}

#[test]
fn a_trouble_keeps_its_kind_and_what_goes_with_it() {
    let json_of = |t: Trouble| Fail::from(t).to_json();
    assert_eq!(
        json_of(Trouble::Failed("boom".into())),
        json!({ "failure": "boom", "trouble": "failed" })
    );
    assert_eq!(
        json_of(Trouble::Unavailable("gone".into())),
        json!({ "failure": "gone", "trouble": "unavailable" })
    );
    assert_eq!(
        json_of(Trouble::RateLimited { seconds: 30, message: "slow".into() }),
        json!({ "failure": "slow", "trouble": "rate_limited", "seconds": 30 })
    );
    assert_eq!(
        json_of(Trouble::Verify { url: Some("https://x.test/v".into()), message: "pass it".into() }),
        json!({ "failure": "pass it", "trouble": "verify", "url": "https://x.test/v" })
    );
    // A verification that names no page has no url at all.
    assert!(json_of(Trouble::Verify { url: None, message: "pass it".into() }).get("url").is_none());
    assert_eq!(
        json_of(Trouble::Missing("off".into())),
        json!({ "failure": "off", "trouble": "missing" })
    );
}

#[test]
fn the_state_of_a_new_store_has_the_official_repository_and_nothing_installed() {
    let scratch = Scratch::new("state");
    let facade = open(&scratch);
    let state = facade.call("state", &json!({}));
    assert_eq!(state["installed"], json!([]));
    assert_eq!(state["catalogue"], json!([]));
    let repositories = state["repositories"].as_array().unwrap();
    assert_eq!(repositories.len(), 1);
    assert_eq!(repositories[0]["official"], json!(true));
}

#[test]
fn an_installed_extension_shows_in_the_state_with_its_access() {
    let scratch = Scratch::new("installed");
    let facade = open(&scratch);
    let key = install(&facade, &scratch, "t", fixture::downloader_package());
    let state = facade.call("state", &json!({}));
    let installed = &state["installed"][0];
    assert_eq!(installed["key"], json!(key));
    assert_eq!(installed["display_name"], json!("Tiny downloader"));
    assert_eq!(installed["enabled"], json!(true));
    assert_eq!(installed["playable"], json!(true));
    assert_eq!(installed["access"]["ready"], json!(true));
    let access = facade.call("access", &json!({ "key": key }));
    assert_eq!(access["access"]["kind"], json!("none"));
    // Nothing to set: only the engine's own empty section.
    assert_eq!(
        facade.call("settings", &json!({ "key": key }))["settings"],
        json!({ "qualitySettings": {} })
    );
}

#[test]
fn a_search_gives_songs_and_a_switched_off_extension_is_missing() {
    let scratch = Scratch::new("search");
    let facade = open(&scratch);
    let key = install(&facade, &scratch, "t", fixture::downloader_package());
    let found = facade.call("search", &json!({ "key": key, "query": "x", "limit": 5 }));
    assert_eq!(found["tracks"][0]["id"], json!("t1"));
    assert_eq!(found["tracks"][0]["name"], json!("Song"));
    assert_eq!(found["tracks"][0]["artists"], json!("Artist"));

    assert_eq!(facade.call("setEnabled", &json!({ "key": key, "enabled": false })), json!({ "ok": true }));
    let off = facade.call("search", &json!({ "key": key, "query": "x" }));
    assert_eq!(off["trouble"], json!("missing"));
    assert!(off["failure"].is_string());

    assert_eq!(facade.call("remove", &json!({ "key": key })), json!({ "ok": true }));
    assert_eq!(facade.call("state", &json!({}))["installed"], json!([]));
}

#[test]
fn a_songs_details_come_under_the_id_they_were_asked_by() {
    let scratch = Scratch::new("details");
    let facade = open(&scratch);
    let key = install(&facade, &scratch, "t", fixture::downloader_package());
    // The search's row has no length; the song's own details do.
    let found = facade.call("search", &json!({ "key": key, "query": "x", "limit": 5 }));
    assert_eq!(found["tracks"][0]["duration_ms"], json!(null));
    let said = facade.call("details", &json!({ "key": key, "id": "t1" }));
    let track = &said["track"];
    assert_eq!(track["id"], json!("t1"), "the id a download takes, not the twin's: {said}");
    assert_eq!(track["name"], json!("Song"));
    assert_eq!(track["artists"], json!("Artist"));
    assert_eq!(track["duration_ms"], json!(215_000));
    assert_eq!(track["isrc"], json!("GBAYE0000001"));

    // Nothing under that id; a lookup that fails; an extension that cannot look one song up; one that is off.
    assert_eq!(facade.call("details", &json!({ "key": key, "id": "gone" })), json!({ "track": null }));
    let broken = facade.call("details", &json!({ "key": key, "id": "broken" }));
    assert_eq!(broken["trouble"], json!("failed"));
    let plain = install(&facade, &scratch, "s", fixture::self_test_package());
    assert_eq!(facade.call("details", &json!({ "key": plain, "id": "selftest-1" })), json!({ "track": null }));
    facade.call("setEnabled", &json!({ "key": key, "enabled": false }));
    assert_eq!(facade.call("details", &json!({ "key": key, "id": "t1" }))["trouble"], json!("missing"));
}

#[test]
fn bad_calls_are_failures_and_never_a_panic() {
    let scratch = Scratch::new("bad");
    let facade = open(&scratch);
    assert_eq!(facade.call("nonsense", &json!({}))["trouble"], json!("failed"));
    assert!(facade.call("search", &json!({}))["failure"].as_str().unwrap().contains("key"));
    assert_eq!(facade.call("status", &json!({ "token": "nope" }))["failure"], json!("Unknown download"));
    let missing = facade.call("installFile", &json!({ "path": "/no/such/file" }));
    assert!(missing["failure"].as_str().unwrap().contains("Cannot read"));
    assert!(crate::facade::open_from(&json!({ "root": "/x", "readyDir": "/y", "masterKey": "short" })).is_err());
}

fn await_done(facade: &Facade, token: &str) -> Value {
    facade.call("awaitReady", &json!({ "token": token, "timeoutMs": 20_000 }));
    // A song that is playable may still be coming in; wait for the end too.
    for _ in 0..400 {
        let now = facade.call("status", &json!({ "token": token }));
        if now["finished"] == json!(true) {
            return now;
        }
        std::thread::sleep(Duration::from_millis(25));
    }
    panic!("the download did not end");
}

fn read(facade: &Facade, token: &str, offset: u64, buf: &mut [u8]) -> Result<Option<usize>, String> {
    facade.read_at(token, offset, buf, Duration::from_secs(2))
}

#[test]
fn a_song_is_downloaded_read_and_played_again_from_the_ready_cache() {
    let scratch = Scratch::new("download");
    let facade = open(&scratch);
    let key = install(&facade, &scratch, "t", fixture::downloader_package());
    facade.call("search", &json!({ "key": key, "query": "x" }));

    let started = facade.call("startDownload", &json!({ "key": key, "id": "t1", "forPlayback": true }));
    let token = started["token"].as_str().unwrap().to_string();
    let done = await_done(&facade, &token);
    assert_eq!(done["done"], json!(true), "{done}");
    assert_eq!(done["playable"], json!(true));
    assert_eq!(done["codec"], json!("flac"));
    assert_eq!(done["content_type"], json!("audio/flac"));
    assert_eq!(done["total"], json!(fixture::FLAC_HEAD.len()));
    assert_eq!(done["percent"], json!(100.0));
    assert!(done["quality"].is_string(), "{done}");
    // The song is in the cache folder the app gave, not in the store.
    assert!(done["file"].as_str().unwrap().starts_with(scratch.0.join("ready").to_str().unwrap()));

    // The bytes the player reads: whole, from an offset, and nothing past the end.
    let mut buf = vec![0u8; 100];
    assert_eq!(read(&facade, &token, 0, &mut buf).unwrap(), Some(42));
    assert_eq!(&buf[..42], &fixture::FLAC_HEAD[..]);
    assert_eq!(read(&facade, &token, 40, &mut buf).unwrap(), Some(2));
    assert_eq!(read(&facade, &token, 42, &mut buf).unwrap(), Some(0));
    facade.call("release", &json!({ "token": token }));
    assert!(read(&facade, &token, 0, &mut buf).is_err());

    // The same song again is ready at once, without asking the extension, with its quality.
    let again = facade.call("startDownload", &json!({ "key": key, "id": "t1", "forPlayback": true }));
    assert_eq!(again["done"], json!(true), "{again}");
    assert_eq!(again["stage"], json!("ready"));
    assert_eq!(again["quality"], done["quality"]);
}

#[test]
fn changing_settings_or_signing_out_drops_the_songs_kept() {
    let scratch = Scratch::new("forget");
    let facade = open(&scratch);
    let key = install(&facade, &scratch, "t", fixture::downloader_package());
    for change in ["setSettings", "logout"] {
        let started = facade.call("startDownload", &json!({ "key": key, "id": "t1" }));
        let token = started["token"].as_str().unwrap().to_string();
        assert_eq!(await_done(&facade, &token)["done"], json!(true));
        facade.call("release", &json!({ "token": token }));
        let hit = facade.call("startDownload", &json!({ "key": key, "id": "t1" }));
        assert_eq!(hit["done"], json!(true), "kept before {change}: {hit}");
        facade.call("release", &json!({ "token": hit["token"] }));

        let changed = facade.call(change, &json!({ "key": key, "values": {} }));
        assert!(changed.get("failure").is_none(), "{change}: {changed}");
        let after = facade.call("startDownload", &json!({ "key": key, "id": "t1" }));
        assert_eq!(after["done"], json!(false), "the song is asked for again after {change}: {after}");
        await_done(&facade, after["token"].as_str().unwrap());
        facade.call("release", &json!({ "token": after["token"] }));
    }
}

#[test]
fn a_song_the_extension_refuses_fails_with_its_words() {
    let scratch = Scratch::new("refused");
    let facade = open(&scratch);
    let key = install(&facade, &scratch, "t", fixture::downloader_package());
    let started = facade.call("startDownload", &json!({ "key": key, "id": "nope" }));
    let token = started["token"].as_str().unwrap().to_string();
    let done = await_done(&facade, &token);
    assert_eq!(done["finished"], json!(true));
    assert_eq!(done["done"], json!(false));
    assert_eq!(done["trouble"], json!("failed"));
    assert!(done["failure"].as_str().unwrap().contains("no such song"), "{done}");
    let mut buf = [0u8; 4];
    assert!(read(&facade, &token, 0, &mut buf).is_err());
}

#[test]
fn a_kept_song_is_cleaned_up_when_released() {
    let scratch = Scratch::new("keep");
    let facade = open(&scratch);
    let key = install(&facade, &scratch, "t", fixture::downloader_package());
    let started = facade.call("startDownload", &json!({ "key": key, "id": "t1", "forPlayback": false }));
    let token = started["token"].as_str().unwrap().to_string();
    let done = await_done(&facade, &token);
    let file = PathBuf::from(done["file"].as_str().unwrap_or_else(|| panic!("{done}")));
    assert!(file.is_file());
    facade.call("release", &json!({ "token": token }));
    assert!(!file.exists(), "the work folder goes with the release");
}

#[test]
fn the_store_is_opened_once_and_opening_it_again_changes_nothing() {
    // The one test that touches the process-wide store.
    let said: Value = serde_json::from_str(&crate::call("search", "{}")).unwrap();
    assert_eq!(said["failure"], json!("Mornye is not initialised"));

    let scratch = Scratch::new("global");
    let args = json!({
        "root": scratch.0.join("store").to_str().unwrap(),
        "readyDir": scratch.0.join("ready").to_str().unwrap(),
        "masterKey": "cd".repeat(32),
    })
    .to_string();
    let call = |method: &str, args: &str| -> Value { serde_json::from_str(&crate::call(method, args)).unwrap() };
    assert_eq!(call("open", &args), json!({ "ok": true }));
    let path = scratch.0.join("t.sflx");
    std::fs::write(&path, fixture::downloader_package()).unwrap();
    let installed = call("installFile", &json!({ "path": path.to_str().unwrap() }).to_string());
    let key = installed["installed"]["key"].as_str().unwrap().to_string();
    let started = call("startDownload", &json!({ "key": key, "id": "t1" }).to_string());
    let token = started["token"].as_str().unwrap().to_string();

    // A second open (the app's other parts asking) leaves the download alone.
    assert_eq!(call("open", &args), json!({ "ok": true }));
    let status = call("status", &json!({ "token": token }).to_string());
    assert_eq!(status["token"], json!(token), "{status}");

    assert_eq!(call("close", "{}"), json!({ "ok": true }));
    assert_eq!(call("search", "{}")["failure"], json!("Mornye is not initialised"));
}

#[test]
fn the_self_test_extension_runs() {
    let scratch = Scratch::new("selftest");
    let report: Value = serde_json::from_str(&crate::self_test(scratch.0.to_str().unwrap())).unwrap();
    assert_eq!(report["ok"], json!(true), "{report}");
}
