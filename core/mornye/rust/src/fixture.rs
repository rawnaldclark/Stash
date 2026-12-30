//! Tiny extensions built in memory: the self test the app runs on a phone, and the ones the host tests use. None of
//! them touches the network.

use std::io::Write;

use serde_json::{Value, json};

/// A package (`manifest.json` + `index.js` in a zip), as an extension file is.
pub fn package(manifest: &Value, code: &str) -> Vec<u8> {
    let mut writer = zip::ZipWriter::new(std::io::Cursor::new(Vec::new()));
    let options = zip::write::SimpleFileOptions::default();
    for (name, bytes) in [
        ("manifest.json", manifest.to_string().into_bytes()),
        ("index.js", code.as_bytes().to_vec()),
    ] {
        writer.start_file(name, options).expect("a zip entry starts");
        writer.write_all(&bytes).expect("a zip entry is written");
    }
    writer.finish().expect("a zip finishes").into_inner()
}

/// The text the self-test extension titles its one song with: the query and the host's MD5 and SHA-256 of `abc`
/// (so the engine, the prelude and the host bridge all ran).
pub fn self_test_title(query: &str) -> String {
    format!(
        "{query}|900150983cd24fb0d6963f7d28e17f72|{}",
        stash_mornye::hex(&stash_mornye::crypto::sha256(b"abc"))
    )
}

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

/// The package the app's self test installs.
pub fn self_test_package() -> Vec<u8> {
    package(
        &json!({
            "name": "stash-selftest",
            "displayName": "Stash self test",
            "version": "1.0.0",
            "description": "Runs once to prove the extension engine works on this phone.",
            "type": ["download_provider"],
            "permissions": { "network": [], "storage": false, "file": false }
        }),
        SELF_TEST_CODE,
    )
}

/// The first bytes of a FLAC file (marker, then a STREAMINFO block for 44.1 kHz, 16 bit, no samples). Enough for
/// the crate to name it `flac`; no audio in it.
pub const FLAC_HEAD: [u8; 42] = [
    0x66, 0x4c, 0x61, 0x43, // "fLaC"
    0x80, 0x00, 0x00, 0x22, // last block, STREAMINFO, 34 bytes
    0x10, 0x00, 0x10, 0x00, // block sizes 4096
    0x00, 0x00, 0x00, 0x00, 0x00, 0x00, // frame sizes unknown
    0x0a, 0xc4, 0x42, 0xf0, 0x00, 0x00, 0x00, 0x00, // 44100 Hz, 2 channels, 16 bit, 0 samples
    0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, // MD5
];

/// An extension that finds one song and "downloads" it by writing [`FLAC_HEAD`] where it is asked to.
pub fn downloader_package() -> Vec<u8> {
    let bytes = FLAC_HEAD
        .iter()
        .map(|b| b.to_string())
        .collect::<Vec<_>>()
        .join(",");
    let code = format!(
        r#"
registerExtension({{
  searchTracks(query, limit) {{
    return {{ success: true, tracks: [{{ id: 't1', name: 'Song', artists: 'Artist', duration_ms: 0 }}] }};
  }},
  getTrack(id) {{
    if (id === 'gone') return null;
    if (id === 'broken') throw new Error('its page did not open');
    // Named under another country's id, as Amazon Music may answer.
    return {{ id: 'twin-of-' + id, name: 'Song', artists: 'Artist', album_name: 'Album', duration_ms: 215000, isrc: 'GBAYE0000001' }};
  }},
  download(id, quality, output, context) {{
    if (id === 'nope') return {{ success: false, error: 'no such song' }};
    file.writeBytes(output, [{bytes}]);
    return {{ success: true, file_path: output }};
  }},
}});
"#
    );
    package(
        &json!({
            "name": "tiny-downloader",
            "displayName": "Tiny downloader",
            "version": "1.0.0",
            "description": "Test extension.",
            "type": ["download_provider"],
            "permissions": { "network": [], "storage": false, "file": true }
        }),
        &code,
    )
}
