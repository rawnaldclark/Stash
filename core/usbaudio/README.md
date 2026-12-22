# :core:usbaudio

Stash's own USB audio output: a USB Audio Class 1 and 2 driver in user space. It talks to a USB DAC through the file
descriptor of an Android `UsbDeviceConnection`, past Android's mixer, so the DAC gets a song at its own sample rate
and bits. It exists because some phones refuse to run a DAC at 44.1 kHz.

The player uses it when the listener picks "Stash USB driver" under Settings > Audio & Quality > Hi-Res output:
`core/media/.../output/usb/` (below). The debug app also has a hardware probe for it.

| Where | What |
| --- | --- |
| `rust/` | The driver core, crate `stash-usbaudio`: descriptors, clocks, formats, packets, volume, usbfs. No Android in it. Its own [README](rust/README.md). |
| `jni/` | Crate `stash-usbaudio-android`, built to `libstash_usbaudio_jni.so`: the session (the quiet first start, the start at a level chosen before), the volume scale (`level.rs`), the trace of what was done on the bus, the description of a DAC as text, and the JNI entries. |
| `src/main/kotlin` | `UsbAudioNative` (the JNI door), `UsbAudioDevice` (one opened DAC), `UsbAudioOffer` (what a DAC declares, read without taking it), `UsbAudioPump` (the thread that feeds it), `UsbAudioStats`, `UsbAudioException`. |
| `tools/` | `usb-probe-grant.sh`, for the probe on a phone nobody can tap. |

## Hearing safety

The driver bypasses Android's volume: what is written is what the DAC plays. There are two ways to start playing:

- `startFirst()`, the probe's: the DAC's own volume control at -40 dB or lower, or, when it has none the host can
  set, software gain at -30 dB; fading in.
- `start(level)`, the player's: at a level from 0 to 40 (`jni/src/level.rs`; 1.5 dB a step near the top) that the
  listener chose on this very DAC before, or `NO_LEVEL`. With `NO_LEVEL` the software gain is at -30 dB or lower AND
  the DAC's own control is down: some DACs have a control that does nothing, and nobody can tell from here.

`setLevel` is for the listener's volume. Nothing else may pass a level, and no level is ever written down that the listener
did not choose (`DacLevelPreference`, by the DAC's model and the scale the level was chosen on, `levelScale()`).

## The player's side (`core/media/src/main/kotlin/com/stash/core/media/output/usb`)

- `ExclusiveDac`: one thread that does everything with the DAC. Takes it at `play()`, keeps it across seeks and songs,
  gives it back 30 s after the music, at once when another app asks for silence or starts to play after a pause, and
  when the mode changes, a preview plays, a cast starts or the service ends. `answer` says what a song would be played with, or why not.
- `ExclusiveAudioOutput`: what Media3 writes to in the AudioTrack's place. For a stream that loses the DAC,
  `StashAudioOutput` has the player build another one at its position.
- `AndroidDacHost`: the USB devices, the permission question (once per plug-in, when a song plays), the wake lock.
- `AndroidVolume`: Android's media volume as the DAC's volume control. The keys and the slider move Android's volume for
  its USB output on every phone, also while Stash has the DAC, and the DAC's level follows. `AndroidDacHost` compares
  that volume with the last state it saw: the system's words on it come late, leave steps out, and are sent for what
  Stash sets as well.

Android asks for the permission again at every plug-in, and until the listener has answered, the song waits
(`ExclusiveDac.asking`, `StashAudioOutput.startTrack`): started through Android it would be heard at that one's volume, and
jump to the driver's with the OK. It waits 30 s at most, and not at all while the screen is off or locked, where nobody can
answer: then Android plays it, as after a "no". A song that is playing when the mode is chosen falls silent for the
question and goes on from where it was. Pulled out meanwhile, the DAC is lost to it like at any other time: the player pauses.

While Stash has the DAC, Android may lose its own route to it and call that "headphones unplugged": Stash's players
ignore it for that time, and the driver itself notices a real unplug (the player pauses). After a hand-back no
ordinary stream starts until Android has the DAC again, or it would play on the phone's speaker. If Android never gets
it (unplugged on the way, or 4 s without), the player pauses, and what was waiting stays silent until it is played again.

What is remembered of a plug-in (the permission question, what the DAC refused, that it failed) ends with it: phones count
their USB devices from the start again when the port is empty, so the next plug-in often has the same name.

Volume: when Stash takes the DAC, Android's slider is made to show the DAC's level (never the other way round: it may
stand at full), and from then on the level follows what the listener does to the slider, which is put right again once
they are done. "Quieter" never makes the DAC louder, whatever Android's volume stands at, and counts from what is heard,
also while the level is still climbing; where Android's volume has none of it left, the DAC's level is moved directly. The
level climbs 20 ms a step; on a DAC the listener has no level of yet, or only one below where the driver starts by
itself, 150 ms, and no further than a press beyond what is heard, so that a key held down there stops soon after it is let
go. The media session stays an ordinary, local one: a session with a volume of its own ("remote", as for a
Cast speaker) gets no volume keys on phones whose Android has `config_volumeAdjustmentForRemoteGroupSessions` off, such
as the Pixel 5 (Android 14). There the level would be stuck at the quiet start.

While Stash has the DAC nothing plays through Android itself, and Android gives the keys by what plays: the first press
only brings its slider up, and a Samsung phone with "Use volume keys for media" off would turn the ringtone (inferred,
not tried). So on Stash's own screens `MainActivity` hands the keys to `ExclusiveDac.volumeKey` while a song plays on
the DAC. In a bottom sheet (a window of its own), in other apps and with the screen off it is still Android's rule.

The listener's level is kept per DAC model and per scale (the DAC's own control, or software gain alone). A
louder one is kept once it has lasted 5 s. If the DAC's control doesn't do as told, it goes back to where it was found,
the software gain takes over, and only a quieter level is kept.

Before anything plays through Android on the DAC again, Android's own media volume is brought down to what was heard last:
its steps are other decibels than the levels. That can be long after the DAC went (it was unplugged, or Bluetooth
headphones were on), so it is done whenever outputs come and go, when a mute ends, and before Stash plays through Android
(`settle`). If the listener turns the DAC down there, Stash starts no louder than that.

What Android can't tell yet is not "quiet enough" and stays owed. Its sound service may have failed and be starting again:
for a moment there is no output at all, and once the DAC is back, a volume has no loudness yet. The Pixel 5's did so when
the DAC was pulled out (see the end of this page). What the volume says meanwhile is no output's, and a "louder" that can't
be dated afterwards doesn't count.

Android also moves its media volume by itself, and none of that is the listener's "louder":

- Muted (Do Not Disturb, a mute key) it reads 0, and comes back as what it was. The DAC is silent for that time and
  then climbs back to its level. A song that takes the DAC ends a mute made with a key, for it is to be heard; Do Not
  Disturb stays in force. While it is muted nobody can tell where it stands, so what is owed to it waits for the end of
  that, whoever has the DAC by then.
- Above its "safe" volume it has the listener confirm first, and makes up for the step it refused once they have. Stash
  puts that question once, not at every song, and a move that ends on a step it was refused only has the level shown again.
- Where the volume has become another output's meanwhile (Bluetooth headphones), the newest word counts: quieter as it
  was meant, louder as a press at most.

These rules are Android's own (`AudioService`, `SoundDoseHelper` and `ZenModeHelper` of Android 14 to 16); a phone's maker
may have others.

A DAC that has a microphone is kept from every app while microphone access is off in the quick settings, even after "OK"
to Android's question: the signal path says so.

When the phone stops finishing what is queued for the DAC (nothing comes back for 400 ms), the stream is set up again at
the same place and level, three times a minute at most, before the DAC is given back to Android as failed.

If the app is killed while it has the DAC, nobody asks the kernel's driver back. The next song in this mode takes the
DAC again; in any other mode it has to be plugged in again.

## Building

Built like `:core:mornye`: a Gradle task runs `cargo ndk` for every ABI when an APK is packaged. It needs Rust
(rustup) with the Android targets and `cargo-ndk`; no libclang.

- `-Pstash.usbaudio=skip`: no library is built or packaged, `UsbAudioDevice.isAvailable` is false, and the probe says
  so. CodeQL builds this way.
- `-Pstash.usbaudio.abis=arm64-v8a`: fewer ABIs (default `arm64-v8a,armeabi-v7a,x86_64`).

## Tests

```
cd core/usbaudio/rust && cargo test --locked     # the core: 126 tests on Windows, a few more on Linux
cd core/usbaudio/jni  && cargo test --locked     # session, levels, trace, report, ring: 46 tests
./gradlew :core:usbaudio:testDebugUnitTest       # the Kotlin wrapper: 13 tests
./gradlew :core:media:testDebugUnitTest --tests "com.stash.core.media.output.*"   # the player's side, against a fake DAC
./gradlew :app:testDebugUnitTest --tests "com.stash.app.debug.usbprobe.*"   # the probe's tone and plan
```

None of them needs a phone or a DAC. CI runs the Rust ones in the job `usbaudio-rust`.

`jni/tests/fixtures/describe-*.txt` are descriptions as the driver writes them. The driver's test checks them and
the probe's test (`ProbePlanTest`) reads them, because the probe's unattended run reads the format table at the end
of a description. After a change to the description: `UPDATE_DESCRIBE_FIXTURES=1 cargo test the_descriptions_the_probe`
in `jni/`, then run `ProbePlanTest`.

## Using it from Kotlin

```kotlin
val connection = usbManager.openDevice(device)                    // needs the USB permission
val dac = UsbAudioDevice.open(connection.fileDescriptor, connection.rawDescriptors)   // Android's audio loses the DAC here
dac.describe()                                                    // the DAC in words; changes nothing
dac.configure(44_100, 16, 2)                                      // or UsbAudioException("no_format") with the reason
dac.startFirst()                                                  // quiet, always; refused = nothing was played
val pump = UsbAudioPump(dac, feeder = { /* dac.write(...) what the queue takes */ })
pump.start()                                                      // ends Drained, Stopped or Failed(reason)
dac.endOfStream(); dac.stats(); dac.pause(); dac.resume(); dac.flush()
dac.stop()                                                        // the stream; the DAC stays taken
dac.close()                                                       // volume back as found, released, the kernel's driver asked back; returns the log
connection.close()
```

`UsbAudioSink` is the part a pump and a writer need, so that a Media3 audio output can be tested against a fake.

# The hardware probe (debug builds only)

`app/src/debug/kotlin/com/stash/app/debug/usbprobe/`: `UsbProbeActivity` is a scrolling log, driven by intent extras
from adb. Everything it does is written to

- logcat, tag `UsbProbe` (the native library's own warnings: tag `UsbAudioNative`),
- a file per command, `/sdcard/Android/data/com.stash.app.debug/files/usb-probe/usb-probe-<date>-<time>-<command>.txt`,
  flushed line by line,
- the screen.

```
adb shell am start -n com.stash.app.debug/com.stash.app.debug.usbprobe.UsbProbeActivity --es cmd describe
adb shell am start -n com.stash.app.debug/com.stash.app.debug.usbprobe.UsbProbeActivity --es cmd tone --ei rate 44100 --ei bits 16 --ei seconds 5
adb shell am start -n com.stash.app.debug/com.stash.app.debug.usbprobe.UsbProbeActivity --ez auto true
adb shell am start -n com.stash.app.debug/com.stash.app.debug.usbprobe.UsbProbeActivity --es cmd stop

adb logcat -d -s UsbProbe:* UsbAudioNative:*
adb shell ls /sdcard/Android/data/com.stash.app.debug/files/usb-probe/
adb pull /sdcard/Android/data/com.stash.app.debug/files/usb-probe/ usb-probe-logs
```

A command sent while the probe is showing goes to the same screen (`am start` then prints "intent has been delivered
to currently running top-most instance"); one command runs at a time, so send `stop` before the next.

(In Git Bash put `MSYS_NO_PATHCONV=1` before an adb line that has a phone path in it. If adb may not read the
app's folder on some phone, logcat has every line of the file.)

- **describe**: finds the attached USB device with an audio streaming interface, gets the USB permission, opens it,
  hands it to the driver and logs: the phone, the raw descriptors in hex, the claims with the kernel's answers (which
  kernel driver held each interface, errno), the parsed device, every playback setting, which setting carries which
  format and why each other one does not, the clock's rate list as the DAC answered, the hardware volume's facts and
  range, the bus speed. Then it closes: the interfaces are released and the kernel's driver is asked back.
- **tone**: `rate` (default 48000), `bits` (16, 24 or 32; default 16), `seconds` (default 5, never more than 15).
  Configures the DAC, logs the rate read back from the DAC's clock, starts through `startFirst`, plays a 1 kHz sine,
  logs a line of numbers every second (frames, packets ok / failed / lost, transfer errors, underruns, the rate the
  DAC's feedback reports and the last raw report), stops, closes, and logs how the hand-back went
  (`hand-back: ... CONFIRMED` only when the kernel says its driver holds the DAC again), then what Android's audio
  lists and, where an app may read them, the kernel's sound cards.
- **auto**, the unattended run: waits for a DAC (one that is attached already is used), leaves it to Android for 2 s,
  gets the permission, then in ONE session: describe, a tone at each of 44100, 48000 and 96000 Hz that the DAC
  offers (8 s each; a rate it does not list is logged as `SKIPPING`), close. Then a reopen check: the DAC is taken
  and released once more, with nothing played. Then it waits for the DAC to be unplugged and plugged in again and
  does it all again, until `cmd stop` or the screen is closed or left. Extras: `--es rates 44100,48000`, `--ei bits 24`,
  `--ei seconds 8`.
- **stop**: ends whatever runs; the DAC is released.

The screen stays on while the probe is showing. Leaving the screen (another app, the display off) for more than 3 s
ends the run and releases the DAC, because Android may freeze an app nobody sees; a system dialog over it does not
count. An unplug in the middle of anything, a denied permission, a refused
format or a refused start each end the step with a logged reason, and the driver and the connection are closed. If
the app is killed in the middle of a tone, the kernel releases the interfaces with the process, but nobody asks the
kernel's driver back: unplug the DAC and plug it in again.

**Safety**: the tone is at -20 dBFS and only ever starts through `startFirst` (-40 dB on the DAC's own volume, or
-30 dB of software gain), so it is quiet: -60 or -50 dB below full scale. The probe raises no volume; when the DAC is
handed back, the driver puts a volume control it has set back where it found it. If the driver refuses the start, the
log says why and nothing is played.

## The USB permission without a tap

An app may open a USB device only with the user's permission for that device. `UsbManager.requestPermission` shows a
system dialog; the grant lasts until the device is unplugged. The probe asks for it when it has to, and takes a
grant that is already there or that arrives while it waits (it checks `hasPermission` four times a second, for 4 s
before it asks in the unattended run and for 5 minutes after).

For a phone whose screen cannot be touched, and that has no adb while the DAC is in its only port, there are three
ways. What is marked VERIFIED was read in the Android 14 source (`android14-release`, on 2026-12-21); nothing here
has been tried on a phone yet.

### 1. The shell grants it (no tap at all)

```
adb push core/usbaudio/tools/usb-probe-grant.sh /data/local/tmp/
adb shell sh /data/local/tmp/usb-probe-grant.sh check     # 3 s in the foreground: must print "granting USB audio devices to com.stash.app.debug (uid ...)" and "done"
adb shell sh /data/local/tmp/usb-probe-grant.sh 900       # in the background for 15 minutes
adb shell am start -n com.stash.app.debug/com.stash.app.debug.usbprobe.UsbProbeActivity --ez auto true
```

Then pull the cable, plug the DAC in, wait about a minute (three tones of 8 s and the rest), plug the phone back
into the PC and read:

```
adb shell cat /data/local/tmp/usb-probe-grant.log         # "granted /dev/bus/usb/... to uid ..." if it worked
adb logcat -d -s UsbProbe:* UsbAudioNative:*
adb pull /sdcard/Android/data/com.stash.app.debug/files/usb-probe/ usb-probe-logs
```

The script runs `UsbProbeShellGrant` (a class in the debug APK) with `app_process` as the shell user. It waits for
USB audio devices and calls `IUsbManager.grantDevicePermission(device, uid)` for each: the call the system's dialog
makes when OK is tapped.

- VERIFIED: the shell user holds `android.permission.MANAGE_USB` (`packages/Shell/AndroidManifest.xml`), and
  `UsbService.grantDevicePermission` asks nothing else of its caller. `UsbService` has no shell command
  (`dumpsys usb ...`, `svc usb ...`) that grants a device permission, and `pm grant` is for other permissions: a
  program like this is the only way from the shell.
- VERIFIED: when the cable is pulled, adbd sends a hang-up to the shell process only
  (`packages/modules/adb/daemon/shell_service.cpp`); `nohup` ignores it.
- GUESS: that the program runs as written (it reaches hidden system classes by name; `check` proves everything but
  the grant itself), and that nothing else on this phone ends a shell user's background process when the cable is
  pulled. The log file says whether it lived and what it granted.

### 2. "Always open" for the DAC (one tap, once; or none with the script)

The debug manifest has an alias of the probe, `UsbProbeOnAttach`, that answers USB audio devices as they are
attached. It is off until adb turns it on:

```
adb shell pm enable com.stash.app.debug/com.stash.app.debug.usbprobe.UsbProbeOnAttach
adb shell pm disable com.stash.app.debug/com.stash.app.debug.usbprobe.UsbProbeOnAttach    # back to normal
```

While it is on, plugging a DAC in makes Android ask "Open Stash to handle this device?" with an "always" box. Once
Stash is the DAC's default handler, every later plug-in grants the permission and starts the probe's unattended run
with no dialog, also after a reboot. The default can be set without the tap: `usb-probe-grant.sh 900 --always` sets
it (`setDevicePackage`) at the moment it grants.

- VERIFIED: `UsbProfileGroupSettingsManager.deviceAttached` grants the permission to the device's default handler
  and starts it, with no dialog; an app that is not a system app is only the default after the user said "always"
  (`UsbConfirmActivity` then calls `setDevicePackage`, which asks for `MANAGE_USB`, which the shell holds). The
  default is kept per device (vendor, product, names, serial number) in the system's settings.
- VERIFIED: the dialogs HIDE the "always" box when the DAC has a capture stream and the app does not hold
  `RECORD_AUDIO` (Stash does not): for such a DAC only the script's `--always` sets the default.
- VERIFIED: a DAC with a capture stream is refused outright while the phone's microphone privacy switch is on
  (`UsbUserPermissionManager.hasPermission`).
- GUESS: all of it on this phone; the first "always" needs a tap or the script.

### 3. adb over Wi-Fi

If the phone can be reached with `adb connect <ip>:5555` while the DAC is plugged in, nothing above is needed: the
adb lines work as they are, logcat can be watched live, and the dialog can be answered with
`adb shell input keyevent` / `input tap`. Not tried.

## What has not been proven

One DAC so far has been driven for real (2026-12-21, Pixel 5 with Android 14): a UAC1 headphone adapter with one setting,
48 kHz and 16 bits, and a volume control whose figures can't be believed (-128 to -127 dB), so that Stash's software
gain does the volume. The probe's tones, songs in the player, seeks, the next song, the volume
keys, a mute, the hand-back, Android's own playback afterwards, and pulling the DAC out and plugging it in again (2026-12-22)
worked. Not yet seen on hardware: 44.1 kHz, 24 bits, a DAC with
a volume control of its own, an asynchronous DAC, a feedback endpoint, UAC2, high speed, and a Samsung phone.

What high-speed DACs need comes from sources, not from a test here (2026-12-21): at most 240 packets are queued, because
a ring segment of the host controller holds 255 and some phones' kernels (Android's 6.12 between May 2025 and spring
2026) go silent when the ring has to grow; and a seek lets the queue play out instead of cancelling it, because cancelled
packets keep their place in the ring until new ones have gone through.

Android's own sound service (`audioserver`) failed on that Pixel 5 at three unpluggings in two days, each time after a song
had started through Android in this mode and then moved to the driver. Android starts the service again within a second or
two, but other apps' music stops as well. The likely reason is a check that `AudioPolicyManager` lacks in Android 14 and the
first releases of 15 (15 QPR2 has it): an output it opened with a preferred mixer setting (`setPreferredMixerAttributes`) is
left without a device. Now that the song waits for the answer, no such setting is made before the driver has the DAC, and at
the two unpluggings since, the service went on. After a "no", and in "Match", the setting is still made; pulling the DAC out
then has not been tried on purpose.
