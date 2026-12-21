# Milestone 2a working notes (driver on a real phone, debug probe)

Kept on the branch so the work can be picked up from the branch alone. Updated with each push.
Delete this file when 2a is merged.

## Done (pushed)

- Core crate `core/usbaudio/rust` (commit 5d6c6354), 105 tests on Windows, 108 on Linux (WSL):
  - `UsbTransport::take_notes` (default empty); `UsbDevFs` notes every claim and release with the kernel's errno,
    the driver bound before (USBDEVFS_GETDRIVER, number checked against the kernel header: 0x41045508) and after
    CONNECT.
  - `UsbOutput::clocks()`, `UsbOutput::read_device_rate()`, `ClockTable::entries()`, `clock::read_uac2/read_uac1`.
  - `format::survey` (a verdict per setting for a song); `choose` picks from it.

## Half done

- Nothing on disk that is not committed.

## Next steps, in order

1. JNI crate `core/usbaudio/jni` (own `[workspace]`, `jni = "0.21"`, path dependency on `../rust`, cdylib
   `libstash_usbaudio_jni.so`, `.cargo/config.toml` with the 16 KB flags copied from core/mornye/rust). Modules:
   - `ring.rs`: byte queue between the player and the pump (whole frames only).
   - `trace.rs`: `Traced<T: UsbTransport>` wrapper: logs every control request, claim, release and alternate setting
     with its result, takes the transport's notes, counts isochronous packets and their error statuses, keeps the
     last raw feedback bytes. The log sits behind an `Arc<Mutex>` so it survives a failed `UsbOutput::open`.
   - `report.rs`: the `describe` text (device, entities, clocks as answered, streams, volume facts, and
     `format::survey` for the standard formats).
   - `session.rs`: `Session<T>`: open, describe, configure, `start_first` (ONLY start there is:
     `UsbOutput::first_start()` + a check that it is Hardware at or below -40 dB or Software at or below -30 dB,
     never FullScale), write, end_of_stream, pump, stats (i64 array), pause, resume, flush, stop, trace, close.
     Host tests against `FakeDevice` (test support included with `#[path = "../../rust/tests/support/mod.rs"]`).
   - `lib.rs`: JNI entries for `com.stash.core.usbaudio.UsbAudioNative`, handles in a registry (no raw pointers),
     `catch_unwind` at every entry, errors thrown as `com.stash.core.usbaudio.UsbAudioException(kind, message)`.
2. Gradle module `:core:usbaudio` modelled on `core/mornye/build.gradle.kts` (trimmed CargoNdkTask, no bindgen),
   properties `-Pstash.usbaudio=skip` and `-Pstash.usbaudio.abis=`; `settings.gradle.kts`; `:app` dependency;
   `consumer-rules.pro`; Kotlin `UsbAudioNative`, `UsbAudioDevice`, `UsbAudioStats`, `UsbAudioPump`,
   `UsbAudioException` + JVM tests.
3. CI: a `usbaudio-rust` job in `.github/workflows/tests.yml` (`cargo test --locked` in `core/usbaudio/rust` and
   `core/usbaudio/jni`); `codeql.yml` GRADLE_OPTS gets `-Dorg.gradle.project.stash.usbaudio=skip`;
   `setup-mornye-rust` cache also covers `core/usbaudio/jni`.
4. Debug probe in `app/src/debug`: `UsbProbeActivity` (exported, DUMP permission like the debug receivers,
   `--es cmd describe|tone|stop`, `--ei rate/bits/seconds`), tone generator at -20 dBFS with its unit test in
   `app/src/testDebug`.
5. `cargo ndk` build for the three ABIs, `./gradlew :app:assembleDebug` (copy local.properties first; one Gradle
   at a time), check the release manifest has no probe.
6. `core/usbaudio/README.md` with the adb lines.

## Decisions worth keeping

- The probe never raises a volume: after a tone on a DAC with a hardware volume, the DAC is left at the first-start
  level (-40 dB or lower). The log says so; a replug resets it. Restoring the level found is for the Media3 work.
- Android shows a warning in the USB permission dialog for DACs with a capture stream when the app lacks
  RECORD_AUDIO; it does not refuse. No manifest permission added.
