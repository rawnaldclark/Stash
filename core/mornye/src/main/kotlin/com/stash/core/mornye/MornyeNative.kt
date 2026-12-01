package com.stash.core.mornye

import android.util.Log
import java.io.IOException

/**
 * The JNI door to the Mornye engine: `libstash_mornye_jni.so`, built from `core/mornye/rust` (a thin layer over the PC's
 * `stash-mornye` crate). Four static methods, named as the library exports them (see `rust/src/lib.rs` and
 * `consumer-rules.pro`); everything else goes through [call]. Nothing here throws except [readAt].
 *
 * Use it through [MornyeBackend] ([JniMornyeBackend]) so tests can stand a fake in its place.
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

    /** One call to the engine: [method] with its JSON [args]; the JSON answer (a failure is `{"failure": ...}`). */
    @JvmStatic external fun call(method: String, args: String): String

    /**
     * Fills [buffer] from [bufferOffset] with up to [length] bytes of the song [token] from [offset], waiting at most
     * [waitMs] for bytes still coming in. The count, 0 at the end, or -2 when none came in time. Throws on a bad
     * argument (a negative offset, a null or too small buffer) and when the song cannot be read.
     */
    @JvmStatic @Throws(IOException::class)
    external fun readAt(token: String, offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int, waitMs: Int): Int
}
