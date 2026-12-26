import javax.inject.Inject
import org.gradle.process.ExecOperations

plugins {
    id("stash.android.library")
}

/**
 * Stash's own USB audio output: a USB Audio Class driver in user space, so a DAC gets a song at its own rate and
 * bits, past Android's mixer. The driver is the Rust crate `rust/` (`stash-usbaudio`, host-testable, no Android in
 * it); `jni/` (`stash-usbaudio-android`) wraps it for JNI and is built to libstash_usbaudio_jni.so.
 *
 * Built like `:core:mornye`, with the same NDK and the same ABIs. It needs, on the machine: Rust (rustup) with the
 * Android targets, and cargo-ndk. No libclang: nothing here runs bindgen. `-Pstash.usbaudio=skip` builds without
 * any of that: no library is built or packaged (a library from an earlier build never rides along), and
 * UsbAudioNative.isLoaded is false.
 *
 * `-Pstash.usbaudio.abis=arm64-v8a,armeabi-v7a` narrows the ABIs.
 */
android {
    namespace = "com.stash.core.usbaudio"

    // The same NDK the C++ tuning library and :core:mornye use (pinned in .github/workflows).
    ndkVersion = "27.0.12077973"

    testOptions {
        unitTests {
            // android.util.Log and android.os.Process in the wrapper must not throw "not mocked" in JVM tests.
            isReturnDefaultValues = true
        }
    }
}

/** Builds the JNI library (jni/) for every ABI with cargo-ndk, into [outputDir] (one folder per ABI). */
abstract class CargoNdkTask : DefaultTask() {
    /** The Rust sources of both crates, the manifests, the lock files and the linker flags. */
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
                "or build with -Pstash.usbaudio=skip (the app then has no USB audio driver). See core/usbaudio/README.md."
        }

        // Nothing from an earlier run stays: a library of an ABI no longer asked for must not be packaged.
        val out = outputDir.get().asFile
        out.deleteRecursively()
        out.mkdirs()

        exec.exec {
            workingDir = rustDir.get().asFile
            environment("ANDROID_NDK_HOME", ndkHome.absolutePath)
            environment("PATH", cargoBin.absolutePath + File.pathSeparator + path)
            // Release mode Rust even for the debug app: this is the code between a song and the DAC's clock.
            commandLine(
                listOf("cargo$exe", "ndk") +
                    abis.get().flatMap { listOf("-t", it) } +
                    listOf("--platform", "26", "-o", out.absolutePath, "build", "--release", "--locked", "-j", "2"),
            )
        }
    }
}

val skipRust = providers.gradleProperty("stash.usbaudio").orNull == "skip"
val rustAbis = (providers.gradleProperty("stash.usbaudio.abis").orNull ?: "arm64-v8a,armeabi-v7a,x86_64")
    .split(',').map { it.trim() }.filter { it.isNotEmpty() }

// With skip, no task exists and no folder is added to the packaged libraries: a library an earlier build left in the
// build folder is never picked up.
if (!skipRust) {
    val jniDir = layout.projectDirectory.dir("jni")
    val coreDir = layout.projectDirectory.dir("rust")
    val cargoNdk = tasks.register<CargoNdkTask>("cargoNdk") {
        group = "build"
        description = "Builds the USB audio JNI library (jni/, over rust/) for every ABI with cargo-ndk."
        sources.from(fileTree(jniDir) { include("src/**", "Cargo.toml", "Cargo.lock", ".cargo/**") })
        // The driver core is a path dependency of the JNI crate: a change there rebuilds the library too.
        sources.from(fileTree(coreDir) { include("src/**", "Cargo.toml") })
        abis.set(rustAbis)
        ndkVersion.set("27.0.12077973")
        rustDir.set(jniDir)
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
    testImplementation("junit:junit:4.13.2")
    testImplementation(libs.truth)
}
