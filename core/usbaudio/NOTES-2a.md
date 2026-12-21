# Milestone 2a working notes (driver on a real phone, debug probe)

Kept on the branch so the work can be picked up from the branch alone. Updated with each push.
Delete this file when 2a is merged.

## Done (pushed)

- Core crate `core/usbaudio/rust` (commit 5d6c6354), 105 tests on Windows, 108 on Linux (WSL Ubuntu, cargo 1.93):
  - `UsbTransport::take_notes` (default empty); `UsbDevFs` notes every claim and release with the kernel's errno,
    the driver bound before (USBDEVFS_GETDRIVER, number checked against the kernel header: 0x41045508) and after
    CONNECT.
  - `UsbOutput::clocks()`, `UsbOutput::read_device_rate()`, `ClockTable::entries()`, `clock::read_uac2/read_uac1`.
  - `format::survey` (a verdict per setting for a song); `choose` picks from it.
- JNI crate `core/usbaudio/jni` (`stash-usbaudio-android`, cdylib `libstash_usbaudio_jni.so`, `jni = "0.21"`):
  `ring.rs`, `trace.rs`, `report.rs`, `session.rs`, `lib.rs`. 26 tests pass on Windows and on Linux (WSL).
  `cargo ndk -t arm64-v8a -t armeabi-v7a -t x86_64 --platform 26 build --release --locked` builds all three
  (600 KB / 431 KB / 671 KB); 15 `Java_com_stash_core_usbaudio_UsbAudioNative_*` symbols; LOAD alignment 0x4000.
  JNI surface: version, open(fd, rawDescriptors): Long, describe, configure(rate, bits, channels), startFirst,
  write(ByteArray, offset, length): Int, endOfStream, pump(waitMs): Boolean (true = drained), stats(): LongArray
  (positions in `session::stat`), pause, resume, flush: Long, stop, trace, close: String. Errors are thrown as
  `com.stash.core.usbaudio.UsbAudioException(kind: String, message: String)`.
  The ONLY start is `startFirst` (`Session::start_first` + `quiet_enough`, both unit-tested).

## Half done (pushed as WIP, NEVER RUN THROUGH GRADLE)

- `core/usbaudio/build.gradle.kts` (trimmed copy of mornye's CargoNdkTask; `-Pstash.usbaudio=skip`,
  `-Pstash.usbaudio.abis=`), `core/usbaudio/consumer-rules.pro`, `include(":core:usbaudio")` in
  `settings.gradle.kts`, `implementation(project(":core:usbaudio"))` in `app/build.gradle.kts`.
  The module has NO Kotlin sources yet (the folders `src/main/kotlin/com/stash/core/usbaudio` and `src/test/...`
  are not in git because they are empty). No Gradle command has been run on any of it.

## Next steps, in order

1. Kotlin in `core/usbaudio/src/main/kotlin/com/stash/core/usbaudio/`:
   - `UsbAudioNative` (object, `System.loadLibrary("stash_usbaudio_jni")`, `isLoaded`, `@JvmStatic external` for the
     15 methods above, same names),
   - `UsbAudioException(val kind: String, message: String) : Exception(message)` (the constructor signature
     `(String, String)` is what the native side calls and what consumer-rules.pro keeps),
   - `UsbAudioStats` (data class from the LongArray, positions as in `jni/src/session.rs` `mod stat`, 18 values),
   - `UsbAudioDevice` (handle wrapper: open(fd, rawDescriptors), describe, configure, startFirst, write,
     endOfStream, pump, stats, pause, resume, flush, stop, trace, close(): String; the caller keeps the
     `UsbDeviceConnection` open and does no transfers of its own on it),
   - `UsbAudioPump` (dedicated thread, THREAD_PRIORITY_AUDIO, optional feeder callback before each pump, ends with
     Drained / Stopped / Failed(UsbAudioException)).
   - JVM tests for the stats mapping and the pump loop (against a small interface, not the native library).
2. CI: a `usbaudio-rust` job in `.github/workflows/tests.yml` (`cargo test --locked` in `core/usbaudio/rust` and
   `core/usbaudio/jni`); `codeql.yml` GRADLE_OPTS gets `-Dorg.gradle.project.stash.usbaudio=skip`;
   `.github/actions/setup-mornye-rust` cache also covers `core/usbaudio/jni`; optionally
   `-Pstash.usbaudio.abis=arm64-v8a,armeabi-v7a` on the two assembleRelease lines.
3. Debug probe in `app/src/debug`: `UsbProbeActivity` (exported, `android:permission="android.permission.DUMP"`
   like the debug receivers, `--es cmd describe|tone|stop`, `--ei rate/bits/seconds`, seconds capped at 15), log tag
   `UsbProbe`, file under `getExternalFilesDir(null)/usb-probe/`, tone generator at -20 dBFS (1 kHz, short fade in
   and out) with its unit test in `app/src/testDebug`. USB permission: PendingIntent FLAG_MUTABLE with
   `setPackage`, receiver RECEIVER_NOT_EXPORTED; handle denial, a detach broadcast, and log whether Android lists a
   USB audio output again after close (AudioManager.getDevices).
4. `./gradlew :app:assembleDebug` (copy local.properties from the main checkout first, never commit it; one Gradle
   at a time; push before starting it), then check that the release manifest has no probe.
5. `core/usbaudio/README.md` with the adb lines; update `core/usbaudio/rust/README.md` ("not wired into Gradle yet"
   is no longer true).

## Decisions worth keeping

- The probe never raises a volume: after a tone on a DAC with a hardware volume, the DAC is left at the first-start
  level (-40 dB or lower). The log says so; a replug resets it. Restoring the level found is for the Media3 work.
- Android shows a warning in the USB permission dialog for DACs with a capture stream when the app lacks
  RECORD_AUDIO; it does not refuse. No manifest permission added.
