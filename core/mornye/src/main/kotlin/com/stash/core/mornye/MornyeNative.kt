package com.stash.core.mornye

import android.util.Log

/**
 * The JNI door to the Mornye engine: `libstash_mornye_jni.so`, built from `rust/` (a thin layer over the PC's
 * `stash-mornye` crate). Every call takes strings and returns JSON text; the library never throws into the JVM.
 *
 * The names of the native methods are fixed by the library (see `rust/src/lib.rs` and `consumer-rules.pro`).
 */
object MornyeNative {
    private const val TAG = "Mornye"

    /** Whether the library loaded. False on a build without Rust (`-Pstash.mornye=skip`) or an ABI it was not built for. */
    val isLoaded: Boolean = try {
        System.loadLibrary("stash_mornye_jni")
        true
    } catch (e: UnsatisfiedLinkError) {
        Log.w(TAG, "Mornye library not available: ${e.message}")
        false
    }

    /** The library's version line, for diagnostics. */
    @JvmStatic external fun version(): String

    /** Runs a built-in extension end to end in a scratch folder under [dir]; the JSON says what ran and how long it took. */
    @JvmStatic external fun selfTest(dir: String): String

    /** Opens the extension store under [root]; [masterHex] is the 32-byte sealing key as 64 hex digits. */
    @JvmStatic external fun init(root: String, masterHex: String): String

    /** Installs the package file at [path]. */
    @JvmStatic external fun installFile(path: String): String

    /** The installed extensions. */
    @JvmStatic external fun list(): String

    /** Asks the extension [key] for songs matching [query]. */
    @JvmStatic external fun search(key: String, query: String, limit: Int): String
}
