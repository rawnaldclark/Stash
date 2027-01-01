# stash-usbaudio

Stash's own USB audio output: a USB Audio Class 1 and 2 driver in user space. It talks to a USB DAC through the
file descriptor of an Android `UsbDeviceConnection`, past Android's mixer, so the DAC gets the song's own sample
rate and bits.

This crate is the driver core. `../jni` wraps it for Android and `../README.md` says how the Gradle module, the
Kotlin wrapper and the debug app's hardware probe fit around it.

## What is where

| Module | What it does |
| --- | --- |
| `descriptor` | Reads the raw descriptors (`UsbDeviceConnection.getRawDescriptors()`): UAC1 and UAC2 functions, their units and clocks, every streaming setting. UAC3 is recognised and not read. |
| `clock` | UAC2 clock sources, selectors and their rates (RANGE); setting and reading back a rate, UAC1 and UAC2. |
| `format` | Picks the setting that carries a song unchanged, or says why none does. |
| `schedule` | How many frames go in each packet: exact fractions, and following a feedback endpoint. |
| `pcm` | Packs 16/24/32-bit PCM into a setting's slots, bit-exact; optional software gain, flagged as not bit-perfect. |
| `volume` | The DAC's own volume control, and the rule for how loud a start may be. |
| `transport` | The trait the driver talks to a device through. |
| `usbdevfs` | The real transport: Linux usbfs ioctls (Android and Linux only). |
| `fake` | A DAC in memory, for tests. |
| `output` | The whole thing: open, configure, start, pump, pause, flush, close. |

## Tests

```
cargo test
```

They run on Windows, macOS and Linux and need no device.

- `src/**`: unit tests beside the code.
- `tests/end_to_end.rs`: the output against the in-memory DAC.
- `tests/fixtures.rs`: the parser, the format choice and the output against descriptors of real DACs.

`tests/fixtures/*.lsusb.txt` are `lsusb -v` outputs as people published them; the `.source.txt` beside each says
where it came from. The test support rebuilds the raw descriptor bytes from the text and checks them against every
`bLength` and `wTotalLength`. To try a new dump, put it in a folder as `<vid>_<pid>_<name>.lsusb.txt` and run

```
USB_FIXTURES_DIR=/path/to/folder cargo test --test fixtures every_fixture -- --nocapture
```

Old versions of lsusb that print UAC2 descriptors with UAC1 layouts, and dumps with CDC interfaces, cannot be
rebuilt and fail that check.

On Linux, `cargo test` also checks the usbfs structure sizes and ioctl numbers.

## Building for Android

```
cargo ndk -t arm64-v8a -t armeabi-v7a -t x86_64 --platform 26 build --release --locked
```

needs `cargo-ndk`, the three Rust Android targets and `ANDROID_NDK_HOME`. The only dependency is `libc`, and only on
Android and Linux.
