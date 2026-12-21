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

## Build and test state (2026-12-21, Windows host, this worktree)

- `cargo test --locked`: core 105 pass (49 + 37 + 19), jni 27 pass.
- `./gradlew :core:usbaudio:testDebugUnitTest`: 11 pass. `./gradlew :app:testDebugUnitTest --tests
  "com.stash.app.debug.usbprobe.*"`: 18 pass (ProbePlanTest 12, ProbeToneTest 6).
- `./gradlew :app:assembleDebug`: BUILD SUCCESSFUL (19 min cold). The APK (versionName 0.9.128, Room 84, the branch
  is 2 commits behind origin/master) holds `libstash_usbaudio_jni.so` for arm64-v8a, armeabi-v7a and x86_64, all
  16 KB-aligned (`tools/check-elf-alignment.py --only libstash_usbaudio`), and the probe activity and its disabled
  alias in its manifest.
- Release has nothing of it: `:app:processReleaseMainManifest`'s merged manifest has no `usbprobe` and no
  `USB_DEVICE_ATTACHED`; `:app:dependencies --configuration releaseRuntimeClasspath` does not name `:core:usbaudio`
  (debugRuntimeClasspath does). No `assembleRelease` was run.
- `-Pstash.usbaudio=skip`: `:app:assembleDebug --dry-run` then has no `:core:usbaudio:cargoNdk` task.
- GitHub CI on commit c402fe4b (run 50842893873, pushed with `[do test]`): all 8 jobs green. The new job
  `USB audio Rust tests` on Linux: core 108 pass, jni 27 pass. `Build debug APK` ran both cargoNdk tasks on Linux.
  `All module unit tests` failed once on `CrossfadeEngineRunOutTest` in :core:media (the known flaky crossfade
  tests, nothing of this branch) and passed on the one rerun.
- NOT run: anything on a phone; CodeQL (it only runs for master and PRs), so its `stash.usbaudio=skip` line is
  untried there.

## First run on a phone (2026-12-21, Pixel 5, Android 14, kernel 4.19)

The DAC was a generic USB-C headphone adapter, 001f:0b21 "USB Audio": UAC1 at full speed, adaptive, ONE playback
setting (48 kHz, 16-bit) and a microphone.

- Works: the shell grant, taking the DAC from `snd-usb-audio`, the description, 8 s at 48 kHz (8000 packets, none
  failed or short, no underrun, rate confirmed by the DAC), handing it back (the kernel's driver holds it again, twice),
  and playing through Android afterwards. Whether the tone was HEARD is for the owner to say.
- Not shown: 44.1 kHz, 96 kHz, 24-bit, an asynchronous DAC, a feedback endpoint, UAC2, high speed. This adapter has none
  of them; the probe skipped 44100 and 96000 with the right reason.
- Found and fixed: the adapter gives its volume range as 0x8000 to 0x80ff ("-128 dB" to "-127 dB") and sits at the
  top of it, which is its full volume. The first-start rule took that for a very quiet level and sent the samples
  unchanged. Now a range whose loudest level is at or below -40 dB is not a volume control (software gain at -30 dB
  instead), and a first start is also 40 dB below the DAC's own loudest level. The fix has run against the fake DAC
  with this adapter's bytes, not yet on the adapter.
- `cmd media_session volume --set` is ignored on that phone, so the songs before the probe started at 25 of 25. A
  script that plays anything must set the volume another way, read it back, and not play when it is not as asked.

## Next steps, in order

1. Milestone 2b (Media3): written 2026-12-21, see README.md, "The player's side". Its run on a phone is owed.
2. A run on a DAC that has 44.1 kHz, best an asynchronous one.

## Decisions worth keeping

- The probe never raises a DAC's volume. `close` puts a volume the driver has set back where it was found, channel by
  channel, once the stream is at its idle setting (2026-12-21: a DAC that remembers its volume would otherwise stay
  nearly silent in every other app).
- The DAC test app (`tools/dactest`) may play a tone again 7 dB louder, twice at most, and only after its listener said
  they heard nothing: from inaudible one step is still quiet, whatever the DAC claims about its volume.
- Android shows a warning in the USB permission dialog for DACs with a capture stream when the app lacks
  RECORD_AUDIO; it does not refuse, but it hides the dialog's "always" box. No manifest permission added.
- The unattended run is ONE driver session (describe + the tones), so the tone at 44.1 kHz does not depend on a
  hand-back having worked; the hand-back is checked afterwards by a reopen.
- A run ends when the probe's screen is out of sight for 3 s: Android may freeze a hidden app with the DAC taken.
- The probe finds the DAC by polling `UsbManager.getDeviceList` (2 a second), not by attach broadcasts, and takes
  a USB grant from wherever it comes (dialog, attach handler, shell) by polling `hasPermission`.
