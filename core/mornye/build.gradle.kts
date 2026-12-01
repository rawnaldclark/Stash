plugins {
    id("stash.android.library")
}

/**
 * Mornye extensions (SpotiFLAC-format packages) on Android. The engine is the PC's Rust crate `stash-mornye`
 * (stash-desktop), reached through a small JNI library, `rust/` (crate `stash-mornye-android`, built to
 * libstash_mornye_jni.so). Mornye plan 2026-12-01, PR 1: this module is the build plumbing and a self test.
 *
 * Building needs, on the machine: Rust (rustup) with the Android targets, cargo-ndk, and libclang for rquickjs's
 * bindgen (rquickjs ships no prebuilt bindings for Android). See rust/README.md. `-Pstash.mornye=skip` builds
 * without any of that: no library, and MornyeNative.isLoaded is false so the feature stays hidden.
 *
 * `-Pstash.mornye.abis=arm64-v8a,armeabi-v7a` narrows the ABIs (CI release builds only what the release APK keeps).
 */
android {
    namespace = "com.stash.core.mornye"

    // The same NDK the C++ tuning library uses (pinned in .github/workflows).
    ndkVersion = "27.0.12077973"

    testOptions {
        unitTests {
            // android.util.Log in MornyeNative must not throw "not mocked" in JVM tests.
            isReturnDefaultValues = true
        }
    }
}

val rustDir = layout.projectDirectory.dir("rust")
val rustJniLibs = layout.buildDirectory.dir("rustJniLibs")
val skipRust = providers.gradleProperty("stash.mornye").orNull == "skip"
val rustAbis = (providers.gradleProperty("stash.mornye.abis").orNull ?: "arm64-v8a,armeabi-v7a,x86_64")
    .split(',').map { it.trim() }.filter { it.isNotEmpty() }
val isWindows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)

// Where the NDK lives: the SDK the Android plugin found, plus the version pinned above.
val sdkDirectory = androidComponents.sdkComponents.sdkDirectory

val cargoNdk = tasks.register<Exec>("cargoNdk") {
    group = "build"
    description = "Builds the Mornye JNI library (rust/) for every ABI with cargo-ndk."
    enabled = !skipRust

    // Up to date until a Rust source, the manifest, the lock file or the linker flags change.
    inputs.files(fileTree(rustDir) {
        include("src/**", "Cargo.toml", "Cargo.lock", ".cargo/**")
    })
    inputs.property("abis", rustAbis)
    outputs.dir(rustJniLibs)

    workingDir = rustDir.asFile
    // Release mode Rust even for the debug app: QuickJS unoptimised is about 10 times slower.
    // `-j 2`: a cold build of the engine's dependencies is heavy on a small machine.
    val cargo = if (isWindows) "cargo.exe" else "cargo"
    doFirst {
        val ndkHome = sdkDirectory.get().asFile.resolve("ndk/27.0.12077973")
        check(ndkHome.isDirectory) { "Android NDK 27.0.12077973 not found at $ndkHome (install it with the SDK manager)" }
        environment("ANDROID_NDK_HOME", ndkHome.absolutePath)
        // Gradle may not inherit the shell's PATH entries for rustup's tools: add the usual place.
        val cargoBin = File(System.getProperty("user.home"), ".cargo/bin")
        val path = System.getenv("PATH") ?: ""
        environment("PATH", cargoBin.absolutePath + File.pathSeparator + path)
        // bindgen (rquickjs) needs libclang: the CI runners and a `winget install LLVM.LLVM` put it in these places.
        if (System.getenv("LIBCLANG_PATH") == null) {
            listOf("C:/Program Files/LLVM/bin", "/usr/lib/llvm-18/lib", "/usr/lib/llvm-17/lib", "/usr/lib/llvm-16/lib")
                .firstOrNull { File(it).isDirectory }
                ?.let { environment("LIBCLANG_PATH", it) }
        }
        // A libclang that cannot tell where its own headers are (seen with LLVM 23's libclang.dll on Windows, where its
        // InstalledDir comes out empty) fails bindgen with "'stdbool.h' file not found". cargo-ndk sets the target's
        // BINDGEN_EXTRA_CLANG_ARGS_<triple_with_underscores>; bindgen reads the dashed name first, so these carry the
        // same arguments plus the resource dir (<libclang>/../lib/clang/<version>), which is harmless where it works.
        val libclangDir = environment["LIBCLANG_PATH"]?.toString() ?: System.getenv("LIBCLANG_PATH")
        val resourceDir = libclangDir?.let { File(it).parentFile?.resolve("lib/clang") }
            ?.listFiles { f -> f.isDirectory && f.resolve("include/stddef.h").exists() }?.maxByOrNull { it.name }
        if (resourceDir != null) {
            val prebuilt = listOf("windows-x86_64", "linux-x86_64", "darwin-x86_64").map { ndkHome.resolve("toolchains/llvm/prebuilt/$it/sysroot") }
                .first { it.isDirectory }
            val sysroot = prebuilt.absolutePath.replace('\\', '/')
            mapOf(
                "aarch64-linux-android" to "aarch64-linux-android",
                "armv7-linux-androideabi" to "arm-linux-androideabi",
                "x86_64-linux-android" to "x86_64-linux-android",
            ).forEach { (rustTarget, sysrootTriple) ->
                environment(
                    "BINDGEN_EXTRA_CLANG_ARGS_$rustTarget",
                    "--sysroot=$sysroot -I$sysroot/usr/include/$sysrootTriple -resource-dir=${resourceDir.absolutePath.replace('\\', '/')}",
                )
            }
        }
        val missing = listOf("cargo", "cargo-ndk").filter { tool ->
            !File(cargoBin, if (isWindows) "$tool.exe" else tool).exists() &&
                path.split(File.pathSeparator).none { File(it, if (isWindows) "$tool.exe" else tool).exists() }
        }
        check(missing.isEmpty()) {
            "Missing ${missing.joinToString()}: install Rust (rustup) and `cargo install cargo-ndk --locked`, " +
                "or build with -Pstash.mornye=skip (the app then has no Mornye extensions). See core/mornye/rust/README.md."
        }
    }
    commandLine(
        listOf(cargo, "ndk") +
            rustAbis.flatMap { listOf("-t", it) } +
            listOf(
                "--platform", "26",
                "-o", rustJniLibs.get().asFile.absolutePath,
                "build", "--release", "--locked", "-j", "2",
            ),
    )
}

// The libraries are packaged from build/rustJniLibs; only the steps that gather native libraries wait for Rust, so
// compiling or unit-testing Kotlin never needs the Rust toolchain.
android.sourceSets.getByName("main").jniLibs.srcDir(rustJniLibs)
tasks.configureEach {
    if (name.startsWith("merge") && name.endsWith("JniLibFolders")) dependsOn(cargoNdk)
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation(libs.truth)
}
