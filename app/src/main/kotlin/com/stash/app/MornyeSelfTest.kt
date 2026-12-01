package com.stash.app

import android.content.Context
import android.util.Log
import com.stash.core.mornye.MornyeNative

/**
 * Mornye PR 1 (the go/no-go spike): in a debug build, loads the Mornye library once per launch and runs its built-in
 * extension, so logcat (tag `MornyeSelfTest`) shows whether the Rust engine works on this phone. Nothing else uses
 * Mornye yet; PR 2 replaces this with the real engine and drops it.
 */
internal object MornyeSelfTest {
    private const val TAG = "MornyeSelfTest"

    /** Runs the self test on a background thread. Never throws; the answer is only logged (no URLs or secrets in it). */
    fun runInBackground(context: Context) {
        val scratch = context.noBackupFilesDir.resolve("mornye").absolutePath
        Thread({
            if (!MornyeNative.isLoaded) {
                Log.w(TAG, "library not loaded")
                return@Thread
            }
            runCatching {
                Log.i(TAG, "version: ${MornyeNative.version()}")
                Log.i(TAG, "result: ${MornyeNative.selfTest(scratch)}")
            }.onFailure { Log.e(TAG, "self test failed", it) }
        }, "mornye-selftest").start()
    }
}
