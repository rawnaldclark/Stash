package com.stash.app

import android.content.Context
import android.util.Log
import com.stash.core.mornye.MornyeEngine
import com.stash.core.mornye.MornyeEngines
import com.stash.core.mornye.MornyeNative
import com.stash.core.mornye.MornyePaths
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Mornye's debug check (plan 2026-12-01, PR 1 and 2): in a debug build, loads the Mornye library once per launch, runs its
 * built-in extension, and opens the real engine, so logcat (tag `MornyeSelfTest`) shows whether the Rust engine works on
 * this phone. Nothing else uses Mornye yet (PR 3 plugs extensions in as sources).
 *
 * A second check goes on the network and costs data, so it runs only when asked: create the file
 * `no_backup/mornye-rig-test` (`adb shell run-as com.stash.app.debug touch no_backup/mornye-rig-test`). It then installs
 * JioSaavn from Mornye's own repository, finds one song, downloads it for playback, logs how long each step took, and
 * removes the extension again. The file is deleted first, so a crash never repeats it. Never logs a URL or a token.
 */
internal object MornyeSelfTest {
    private const val TAG = "MornyeSelfTest"
    private const val RIG_FLAG = "mornye-rig-test"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Runs the checks in the background. Never throws; the answers are only logged. */
    fun runInBackground(context: Context) {
        val appContext = context.applicationContext
        scope.launch {
            if (!MornyeNative.isLoaded) {
                Log.w(TAG, "library not loaded")
                return@launch
            }
            runCatching {
                Log.i(TAG, "version: ${MornyeNative.version()}")
                val scratch = appContext.noBackupFilesDir.resolve("mornye-selftest").absolutePath
                Log.i(TAG, "result: ${MornyeNative.selfTest(scratch)}")
                val engine = MornyeEngines.create(appContext, BuildConfig.VERSION_NAME)
                val state = engine.refreshState()
                Log.i(TAG, "engine: installed=${state.installed.size} listed=${state.catalogue.size} repositories=${state.repositories.size}")
                val flag = File(appContext.noBackupFilesDir, RIG_FLAG)
                if (flag.exists()) {
                    flag.delete()
                    runRigCheck(engine)
                }
            }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it else Log.e(TAG, "check failed", it) }
        }
    }

    private suspend fun runRigCheck(engine: MornyeEngine) {
        fun since(start: Long) = (System.nanoTime() - start) / 1_000_000
        var t = System.nanoTime()
        val state = engine.refreshRepositories()
        Log.i(TAG, "rig: repositories read in ${since(t)} ms, ${state.catalogue.size} packages listed")
        val entry = state.catalogue.firstOrNull { it.id.contains("jiosaavn", true) || it.displayName.contains("jiosaavn", true) }
        if (entry == null) {
            Log.w(TAG, "rig: no JioSaavn in the repository")
            return
        }
        t = System.nanoTime()
        val installed = engine.install(entry.repository, entry.id)
        Log.i(TAG, "rig: installed ${installed.name} ${installed.version} in ${since(t)} ms, ready=${installed.access.ready}")
        try {
            t = System.nanoTime()
            val songs = engine.search(installed.key, "Kesariya", 5)
            Log.i(TAG, "rig: search found ${songs.size} songs in ${since(t)} ms; first: ${songs.firstOrNull()?.let { "${it.name} / ${it.artists}" }}")
            val song = songs.firstOrNull() ?: return
            t = System.nanoTime()
            val started = engine.startDownload(installed.key, song.id, forPlayback = true)
            val playable = engine.awaitPlayable(started.token, 120_000)
            Log.i(TAG, "rig: playable after ${since(t)} ms: codec=${playable.codec} total=${playable.total} done=${playable.done} stage=${playable.stage}")
            var now = playable
            while (!now.finished && since(t) < 180_000) now = engine.awaitPlayable(started.token, 5_000)
            Log.i(TAG, "rig: whole after ${since(t)} ms: done=${now.done} codec=${now.codec} rate=${now.sampleRate} depth=${now.bitDepth} bytes=${now.total}")
            val buffer = ByteArray(16)
            val read = engine.readAt(started.token, 0, buffer, buffer.size)
            Log.i(TAG, "rig: read $read bytes from the start")
            t = System.nanoTime()
            val again = engine.startDownload(installed.key, song.id, forPlayback = true)
            Log.i(TAG, "rig: the same song again: done=${again.done} in ${since(t)} ms (from the ready cache)")
            engine.release(again.token)
            engine.release(started.token)
        } finally {
            engine.remove(installed.key)
            Log.i(TAG, "rig: removed; ${MornyePaths.DIR} left as it was")
        }
    }
}
