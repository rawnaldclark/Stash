import javax.inject.Inject
import org.gradle.process.ExecOperations

plugins {
    id("stash.android.library")
}

/**
 * Mornye extensions (SpotiFLAC-format packages) on Android. The engine is the PC's Rust crate `stash-mornye`
 * (stash-desktop), reached through a small JNI library, `rust/` (crate `stash-mornye-android`, built to
 * libstash_mornye_jni.so). Mornye plan 2026-12-01.
 *
 * Building needs, on the machine: Rust (rustup) with the Android targets, cargo-ndk, and libclang for rquickjs's
 * bindgen (rquickjs ships no prebuilt bindings for Android). See rust/README.md. `-Pstash.mornye=skip` builds
 * without any of that: no library is built or packaged (a library from an earlier build never rides along), and
 * MornyeNative.isLoaded is false so the feature stays hidden.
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

/** Builds the Mornye JNI library (rust/) for every ABI with cargo-ndk, into [outputDir] (one folder per ABI). */
abstract class CargoNdkTask : DefaultTask() {
    /** The Rust sources, the manifest, the lock file and the linker flags: the task is up to date until one changes. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Input
    abstract val abis: ListProperty<String>

    @get:Input
    abstract val ndkVersion: Property<String>

    @get:Internal
    abstract val rustDir: DirectoryProperty

    @get:Internal
    abstract val sdkDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @get:Inject
    abstract val exec: ExecOperations

    @TaskAction
    fun build() {
        val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
        val exe = if (windows) ".exe" else ""
        val ndkHome = sdkDir.get().asFile.resolve("ndk/${ndkVersion.get()}")
        check(ndkHome.isDirectory) { "Android NDK ${ndkVersion.get()} not found at $ndkHome (install it with the SDK manager)" }

        // Gradle may not inherit the shell's PATH entries for rustup's tools: add the usual place.
        val cargoBin = File(System.getProperty("user.home"), ".cargo/bin")
        val path = System.getenv("PATH") ?: ""
        val missing = listOf("cargo", "cargo-ndk").filter { tool ->
            !File(cargoBin, tool + exe).exists() && path.split(File.pathSeparator).none { File(it, tool + exe).exists() }
        }
        check(missing.isEmpty()) {
            "Missing ${missing.joinToString()}: install Rust (rustup) and `cargo install cargo-ndk --locked`, " +
                "or build with -Pstash.mornye=skip (the app then has no Mornye extensions). See core/mornye/rust/README.md."
        }

        val env = mutableMapOf<String, String>()
        env["ANDROID_NDK_HOME"] = ndkHome.absolutePath
        env["PATH"] = cargoBin.absolutePath + File.pathSeparator + path
        // bindgen (rquickjs) needs libclang: the CI runners and a LLVM install put it in these places.
        var libclang = System.getenv("LIBCLANG_PATH")
        if (libclang == null) {
            libclang = listOf("C:/Program Files/LLVM/bin", "/usr/lib/llvm-18/lib", "/usr/lib/llvm-17/lib", "/usr/lib/llvm-16/lib")
                .firstOrNull { File(it).isDirectory }
                ?.also { env["LIBCLANG_PATH"] = it }
        }
        if (windows) env += windowsBindgenArguments(ndkHome, libclang)

        // Nothing from an earlier run stays: a library of an ABI no longer asked for must not be packaged.
        val out = outputDir.get().asFile
        out.deleteRecursively()
        out.mkdirs()

        exec.exec {
            workingDir = rustDir.get().asFile
            environment(env)
            // Release mode Rust even for the debug app: QuickJS unoptimised is about 10 times slower. `-j 2`: a cold
            // build of the engine's dependencies is heavy on a small machine.
            commandLine(
                listOf("cargo$exe", "ndk") +
                    abis.get().flatMap { listOf("-t", it) } +
                    listOf("--platform", "26", "-o", out.absolutePath, "build", "--release", "--locked", "-j", "2"),
            )
        }
    }

    /**
     * A libclang that cannot tell where its own headers are (LLVM 23's libclang.dll on Windows: its InstalledDir comes
     * out empty) fails bindgen with "'stdbool.h' file not found". cargo-ndk sets BINDGEN_EXTRA_CLANG_ARGS_<triple with
     * underscores> and bindgen reads the dashed name first, so these carry the same arguments plus the resource dir
     * (<libclang>/../lib/clang/<version>). Windows only: where libclang finds its headers (the CI's Linux) cargo-ndk's own
     * arguments stay as they are. Bindgen splits the value like a shell does, so every path is quoted (C:/Program Files).
     */
    private fun windowsBindgenArguments(ndkHome: File, libclang: String?): Map<String, String> {
        val resourceDir = libclang?.let { File(it).parentFile?.resolve("lib/clang") }
            ?.listFiles { f -> f.isDirectory && f.resolve("include/stddef.h").exists() }
            ?.maxByOrNull { it.name }
            ?: return emptyMap()
        val sysroot = ndkHome.resolve("toolchains/llvm/prebuilt/windows-x86_64/sysroot").absolutePath.replace('\\', '/')
        val resource = resourceDir.absolutePath.replace('\\', '/')
        return mapOf(
            "aarch64-linux-android" to "aarch64-linux-android",
            "armv7-linux-androideabi" to "arm-linux-androideabi",
            "x86_64-linux-android" to "x86_64-linux-android",
        ).map { (target, sysrootTriple) ->
            "BINDGEN_EXTRA_CLANG_ARGS_$target" to "--sysroot=\"$sysroot\" -I\"$sysroot/usr/include/$sysrootTriple\" -resource-dir=\"$resource\""
        }.toMap()
    }
}

val skipRust = providers.gradleProperty("stash.mornye").orNull == "skip"
val rustAbis = (providers.gradleProperty("stash.mornye.abis").orNull ?: "arm64-v8a,armeabi-v7a,x86_64")
    .split(',').map { it.trim() }.filter { it.isNotEmpty() }

// With skip, no task exists and no folder is added to the packaged libraries: a library an earlier build left in the
// build folder is never picked up.
if (!skipRust) {
    val rustDir = layout.projectDirectory.dir("rust")
    val cargoNdk = tasks.register<CargoNdkTask>("cargoNdk") {
        group = "build"
        description = "Builds the Mornye JNI library (rust/) for every ABI with cargo-ndk."
        sources.from(fileTree(rustDir) { include("src/**", "Cargo.toml", "Cargo.lock", ".cargo/**") })
        abis.set(rustAbis)
        ndkVersion.set("27.0.12077973")
        this.rustDir.set(rustDir)
        sdkDir.set(androidComponents.sdkComponents.sdkDirectory)
        // Only a default, for running the task by itself: when the Android plugin wires it into a variant
        // (addGeneratedSourceDirectory below) it sets the directory to build/generated/jniLibs/cargoNdk instead.
        outputDir.convention(layout.buildDirectory.dir("rustJniLibs"))
    }
    // The libraries are packaged from the task's output, and only the steps that gather native libraries wait for Rust:
    // compiling or unit-testing Kotlin never needs the Rust toolchain.
    androidComponents.onVariants { variant ->
        variant.sources.jniLibs?.addGeneratedSourceDirectory(cargoNdk, CargoNdkTask::outputDir)
    }
}

dependencies {
    // MornyeEngine's API is JsonElement and StateFlow.
    api(libs.kotlinx.serialization.json)
    api(libs.kotlinx.coroutines.android)

    testImplementation("junit:junit:4.13.2")
    testImplementation(libs.truth)
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.1")
}
