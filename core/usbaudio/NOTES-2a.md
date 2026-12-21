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

## Done since (pushed)

- `:core:usbaudio` builds through Gradle and has its Kotlin: `UsbAudioNative`, `UsbAudioException`, `UsbAudioStats`,
  `UsbAudioSink` + `UsbAudioDevice`, `UsbAudioPump`. `./gradlew :core:usbaudio:testDebugUnitTest`: 11 JVM tests pass
  (stats mapping 4, pump loop 7).
- The app takes the module as `debugImplementation` (was `implementation`): no player uses the driver yet, so a
  release APK carries neither the library nor the wrapper. Flip it when Media3 uses it.
- CI: job `usbaudio-rust` in `tests.yml` (`cargo test --locked` in both crates); `codeql.yml` skips the native build
  (`-Dorg.gradle.project.stash.usbaudio=skip`); `setup-mornye-rust` caches `core/usbaudio/jni` too. None of it has
  run on GitHub yet (pushes to this branch only run CI with `[do test]` in the message).

- The probe (app/src/debug/kotlin/com/stash/app/debug/usbprobe/): `UsbProbeActivity` (screen + intent extras),
  `UsbProbe` (the engine: one command at a time on its own thread; describe, tone, unattended auto with a reopen
  check), `ProbePlan` + `ProbeCommand` (pure: parsing, which tones auto plays, the stats line, the hand-back
  verdict), `ProbeTone` (pure: 1 kHz at -20 dBFS, fades), `UsbProbeShellGrant` (a program for the adb shell, run
  with app_process: grants the USB permission with no dialog). Debug manifest: the activity (DUMP guard) and the
  alias `UsbProbeOnAttach` (attach intent-filter + `res/xml/usb_probe_device_filter.xml`, disabled by default).
  Tests: `app/src/testDebug/.../ProbeToneTest`, `ProbePlanTest`.
- `core/usbaudio/README.md` (the adb lines, the three ways to get the USB permission without a tap and what of it
  was verified in AOSP source), `core/usbaudio/tools/usb-probe-grant.sh` (runs on the phone).
- Rust: one new test in `jni/src/report.rs` that pins two descriptions as files (`jni/tests/fixtures/describe-*.txt`),
  which `ProbePlanTest` reads too. 27 tests in jni now. No other change to the crates.

## Next steps, in order

1. See the end of this file for the state of the build checks (the last thing done before each push).
2. The parent installs the debug APK and runs the probe on the Pixel 5 with the DAC (README, "The USB permission
   without a tap"). Nothing has run on a phone yet, including `UsbProbeShellGrant`.

## Decisions worth keeping

- The probe never raises a volume: after a tone on a DAC with a hardware volume, the DAC is left at the first-start
  level (-40 dB or lower). The log says so; a replug resets it. Restoring the level found is for the Media3 work.
- Android shows a warning in the USB permission dialog for DACs with a capture stream when the app lacks
  RECORD_AUDIO; it does not refuse. No manifest permission added.
