package com.stash.app

import android.content.Context
import android.util.Log
import com.stash.core.mornye.MornyeEngine
import com.stash.core.mornye.MornyeException
import com.stash.core.mornye.MornyeLog
import com.stash.core.mornye.MornyeNative
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Mornye's debug check (plan 2026-12-01, PR 1 and 2): in a debug build, loads the Mornye library once per launch, runs
 * its built-in extension, and opens the app's engine, so logcat (tag `MornyeSelfTest`) shows whether the Rust engine
 * works on this phone. Nothing else uses Mornye yet (PR 3 plugs extensions in as sources).
 *
 * A second check goes on the network and costs data, so it runs only when asked: create the file
 * `no_backup/mornye-rig-test` (`adb shell run-as com.stash.app.debug sh -c 'echo jiosaavn > no_backup/mornye-rig-test'`),
 * its text naming the extensions to try, comma separated (`jiosaavn`, `soundcloud`; empty means JioSaavn). For each it
 * installs the extension from Mornye's own repository, finds songs, downloads the first that plays, logs how long each
 * step took, and removes the extension again. `keep:jiosaavn` only installs it and leaves it installed, so it is a source
 * in the play order and a song can be played through the normal player (and `remove:jiosaavn` removes it). The file is
 * deleted first, so a crash never repeats it.
 *
 * What an extension wrote (a failure's words) goes through [MornyeLog.safe] before it is logged: never a URL or a token.
 */
internal object MornyeSelfTest {
    private const val TAG = "MornyeSelfTest"
    private const val RIG_FLAG = "mornye-rig-test"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** What each extension is asked to find. */
    private val queries = mapOf("jiosaavn" to "Kesariya", "soundcloud" to "Tame Impala Let It Happen")

    /** Runs the checks in the background on the app's own [engine]. Never throws; the answers are only logged. */
    fun runInBackground(context: Context, engine: MornyeEngine) {
        val appContext = context.applicationContext
        scope.launch {
            if (!MornyeNative.isLoaded) {
                Log.w(TAG, "library not loaded")
                return@launch
            }
            try {
                Log.i(TAG, "version: ${MornyeNative.version()}")
                val scratch = appContext.noBackupFilesDir.resolve("mornye-selftest").absolutePath
                Log.i(TAG, "result: ${MornyeNative.selfTest(scratch)}")
                val state = engine.refreshState()
                Log.i(TAG, "engine: installed=${state.installed.size} listed=${state.catalogue.size} repositories=${state.repositories.size}")
                val flag = File(appContext.noBackupFilesDir, RIG_FLAG)
                if (flag.exists()) {
                    val wanted = flag.readText().split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
                        .ifEmpty { listOf("jiosaavn") }
                    flag.delete()
                    wanted.forEach { runRigCheck(engine, it) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: MornyeException) {
                Log.w(TAG, "check failed: ${MornyeLog.safe(e.trouble)}")
            } catch (e: Exception) {
                Log.e(TAG, "check failed: ${e.javaClass.simpleName} ${MornyeLog.safe(e.message)}")
            }
        }
    }

    private suspend fun runRigCheck(engine: MornyeEngine, spec: String) {
        fun since(start: Long) = (System.nanoTime() - start) / 1_000_000
        val keep = spec.startsWith("keep:")
        val removeOnly = spec.startsWith("remove:")
        val name = spec.substringAfter(':')
        if (removeOnly) {
            // A name is needed: an empty one would match, and remove, every extension.
            if (name.isBlank()) return
            engine.refreshState().installed.filter { it.name.contains(name, true) || it.displayName.contains(name, true) }
                .forEach { engine.remove(it.key); Log.i(TAG, "rig[$name]: removed") }
            return
        }
        var t = System.nanoTime()
        val state = engine.refreshRepositories()
        Log.i(TAG, "rig[$name]: repositories read in ${since(t)} ms, ${state.catalogue.size} packages listed")
        val entry = state.catalogue.firstOrNull { it.id.contains(name, true) || it.displayName.contains(name, true) }
        if (entry == null) {
            Log.w(TAG, "rig[$name]: not in the repository")
            return
        }
        t = System.nanoTime()
        val installed = engine.install(entry.repository, entry.id)
        Log.i(TAG, "rig[$name]: installed ${installed.name} ${installed.version} in ${since(t)} ms, ready=${installed.access.ready}")
        if (keep) {
            Log.i(TAG, "rig[$name]: kept: it is a source now")
            return
        }
        var token: String? = null
        try {
            t = System.nanoTime()
            val songs = engine.search(installed.key, queries[name] ?: name, 5)
            Log.i(TAG, "rig[$name]: search found ${songs.size} songs in ${since(t)} ms; first: ${songs.firstOrNull()?.let { MornyeLog.safe("${it.name} / ${it.artists}") }}")
            // Some songs an extension finds are not playable (a preview, a region): the next one is tried.
            for (song in songs) {
                t = System.nanoTime()
                val started = try {
                    engine.startDownload(installed.key, song.id, forPlayback = true)
                } catch (e: MornyeException) {
                    Log.w(TAG, "rig[$name]: ${MornyeLog.safe(e.trouble)}")
                    continue
                }
                token = started.token
                val playable = try {
                    engine.awaitPlayable(started.token, 180_000)
                } catch (e: MornyeException) {
                    Log.w(TAG, "rig[$name]: song skipped: ${MornyeLog.safe(e.trouble)}")
                    engine.release(started.token)
                    token = null
                    continue
                }
                Log.i(TAG, "rig[$name]: playable after ${since(t)} ms: codec=${playable.codec} total=${playable.total} done=${playable.done} stage=${playable.stage}")
                var now = playable
                while (!now.finished && since(t) < 240_000) {
                    // awaitPlayable returns at once for a song that can already be read: wait here, not in a busy loop.
                    delay(500)
                    now = engine.awaitPlayable(started.token, 5_000)
                }
                Log.i(TAG, "rig[$name]: whole after ${since(t)} ms: done=${now.done} codec=${now.codec} rate=${now.sampleRate} depth=${now.bitDepth} bytes=${now.total}")
                val buffer = ByteArray(16)
                val read = engine.readAt(started.token, 0, buffer, 0, buffer.size)
                Log.i(TAG, "rig[$name]: read $read bytes from the start")
                t = System.nanoTime()
                val again = engine.startDownload(installed.key, song.id, forPlayback = true)
                Log.i(TAG, "rig[$name]: the same song again: done=${again.done} in ${since(t)} ms (from the ready cache)")
                engine.release(again.token)
                break
            }
        } catch (e: MornyeException) {
            Log.w(TAG, "rig[$name]: ${MornyeLog.safe(e.trouble)}")
        } finally {
            token?.let { runCatching { engine.release(it) } }
            runCatching { engine.remove(installed.key) }
            Log.i(TAG, "rig[$name]: removed")
        }
    }
}
