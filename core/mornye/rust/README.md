# Mornye engine for Android (`stash-mornye-android`)

A thin JNI layer over the PC's Rust crate `stash-mornye`
([stash-desktop](https://github.com/rawnaldclark/stash-desktop), `crates/stash-mornye`), built to
`libstash_mornye_jni.so` and loaded by `com.stash.core.mornye.MornyeNative`. One extension host for PC and phone:
the crate is pinned to one stash-desktop revision in `Cargo.toml` (`rev = "..."`) and `Cargo.lock` is committed.
To take a PC fix, bump the `rev` and the lock file.

## Building

Gradle does it: `:core:mornye:cargoNdk` runs `cargo ndk` for each ABI and the libraries land in
`build/rustJniLibs`, which the module packages. The build needs, on the machine:

1. **Rust** (rustup), with the Android targets:
   `rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android`
2. **cargo-ndk**: `cargo install cargo-ndk --locked`
3. **libclang** for rquickjs's bindgen (rquickjs ships no prebuilt bindings for Android). Set `LIBCLANG_PATH` to the
   folder holding `libclang.dll` / `libclang.so`. On Windows, LLVM from <https://github.com/llvm/llvm-project/releases>
   (or `winget install LLVM.LLVM`); only `bin/libclang.dll` and `lib/clang/<version>/include` are used.
   On Windows the build also passes bindgen the folder `<LIBCLANG_PATH>/../lib/clang/<version>` as `-resource-dir`
   (some `libclang.dll` builds cannot find their own headers: `'stdbool.h' file not found`); it is not done on Linux.
4. **The NDK** pinned in `core/mornye/build.gradle.kts` (the same one the C++ tuning library uses).

No Rust? `-Pstash.mornye=skip` builds the app without the library: `MornyeNative.isLoaded` is then false and the
feature stays hidden. `-Pstash.mornye.abis=arm64-v8a,armeabi-v7a` narrows the ABIs.

## 16 KB pages

`.cargo/config.toml` links every Android target with `-Wl,-z,max-page-size=16384`, like the C++ tuning library.
`tools/check-elf-alignment.py <apk-or-so>...` fails when a library's LOAD segments are not 16 KB-aligned.

## Tests

`cargo test` runs on the host (the Rust unit tests, including the self-test extension). On a phone, a debug build
runs the same self test at launch: `adb logcat -s MornyeSelfTest`.
