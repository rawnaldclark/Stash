# Stash DAC Test

A small Android app to send to somebody who has a USB DAC that Stash has trouble with. It installs next to Stash,
asks for nothing but Android's own "allow access to the DAC" question, goes nowhere near the internet, and takes about
two minutes. It is not part of any Stash release.

What it does (the guided run of the USB probe, `app/src/debug/kotlin/com/stash/app/debug/usbprobe`):

1. writes down which modes Android offers for the DAC (Android 14 and later), which is what limits Stash today;
2. takes the DAC over with Stash's own USB driver (`:core:usbaudio`) and writes down how it describes itself;
3. plays quiet tones at 44.1, 48 and 96 kHz (those the DAC has) and 30 seconds at 44.1 kHz, and asks after each what
   was heard;
4. gives the DAC back to Android with its volume where it was, and offers to send the report, a text file.

Build: `./gradlew :tools:dactest:assembleDebug` (needs Rust, see `core/usbaudio/README.md`); the APK is
`tools/dactest/build/outputs/apk/debug/dactest-debug.apk`. It is signed with the repository's shared debug key.
