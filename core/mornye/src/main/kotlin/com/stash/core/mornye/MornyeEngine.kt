package com.stash.core.mornye

import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Mornye extensions, as the rest of the app sees them: suspend functions over the native engine ([MornyeBackend]).
 *
 * There is ONE engine per process (the app provides it as a singleton): the native library keeps one open store, so a
 * second engine would replace the first's downloads. Its calls run on two small pools of their own: [dispatcher] for
 * the ones that may block (a download waits for bytes), [controlDispatcher] for the quick ones that must never wait
 * behind them (status, cancel, release). A failed call throws [MornyeException] carrying a [MornyeTrouble]; a cancelled
 * coroutine is never wrapped (a download in flight is told to stop, then [CancellationException] goes on).
 *
 * The engine opens itself on first use: it needs [root] (under `no_backup/`, see [MornyePaths]), [readyDir] (the cache
 * of songs to play again: Android may clear it), and the master key ([masterKey], hex, drawn once and sealed by the
 * Keystore: [MornyeMasterKey]). When [enabled] is false (a build with Mornye off) it never opens and every call fails.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MornyeEngine(
    private val backend: MornyeBackend,
    private val root: File,
    private val readyDir: File,
    private val masterKey: () -> String,
    private val appVersion: String,
    private val enabled: Boolean = true,
    /** Whether the master key had to be made anew (see [MornyeMasterKey.replaced]); read once the engine has opened. */
    private val keyReplaced: () -> Boolean = { false },
    private val ffmpegPath: () -> String? = { null },
    private val ffmpegEnv: () -> Map<String, String> = { emptyMap() },
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(PARALLEL_CALLS),
    private val controlDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(CONTROL_CALLS),
    private val waitDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(WAIT_CALLS),
    /** Searches have a pool of their own, so a search that hangs cannot hold up installs, reads of the state or other searches' neighbours. */
    private val searchDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(SEARCH_CALLS),
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val openLock = Mutex()

    @Volatile private var opened = false

    /** The FFmpeg last given to the engine, so a change (it is unpacked at the app's start) is passed on once. */
    @Volatile private var ffmpegGiven: Pair<String?, Map<String, String>>? = null

    private val installedFlow = MutableStateFlow<List<MornyeExtension>>(emptyList())
    private val keyReplacedFlow = MutableStateFlow(false)

    /**
     * True when the key extensions' sign-ins are sealed with had to be made anew this run (the Keystore key was lost): what
     * they had sealed is unreadable, and a screen may say "Extension sign-ins were reset".
     */
    val keyWasReplaced: StateFlow<Boolean> = keyReplacedFlow

    /** The installed extensions as of the last read ([refreshState] and every change keep it current). */
    val installed: StateFlow<List<MornyeExtension>> = installedFlow

    /** Whether Mornye is on in this build and the native library is there. When not, the feature stays hidden. */
    val isAvailable: Boolean get() = enabled && backend.isAvailable

    // ---- opening and calling

    /** Opens the engine (once). Throws [MornyeException] when it cannot: not turned on, no library, a folder it cannot make. */
    suspend fun open() {
        if (opened) return
        openLock.withLock {
            if (opened) return
            if (!enabled) throw MornyeException(MornyeTrouble.Failed("Mornye extensions are not turned on in this build"))
            // The Keystore may refuse (locked, busy): that is a failed call, not a crash, and says nothing of why.
            val key = try {
                withContext(dispatcher) { masterKey() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw MornyeException(MornyeTrouble.Failed("The Mornye key is not available"))
            }
            val reply = withContext(dispatcher) {
                val args = buildJsonObject {
                    put("root", root.path)
                    put("readyDir", readyDir.path)
                    put("masterKey", key)
                    put("appVersion", appVersion)
                    put("ffmpeg", ffmpegPath())
                    put("ffmpegEnv", ffmpegEnv().toJson())
                }
                parse(backend.call("open", args.toString()))
            }
            reply.toTrouble()?.let { throw MornyeException(it) }
            ffmpegGiven = ffmpegPath() to ffmpegEnv()
            keyReplacedFlow.value = keyReplaced()
            opened = true
            readState()
        }
    }

    private fun Map<String, String>.toJson(): JsonObject = buildJsonObject { forEach { (k, v) -> put(k, v) } }

    private fun parse(text: String): JsonObject {
        val reply = try {
            json.parseToJsonElement(text) as? JsonObject
        } catch (e: SerializationException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
        return reply ?: buildJsonObject {
            put("failure", "Mornye gave an answer the app cannot read")
            put("trouble", "failed")
        }
    }

    /** Reads what the engine answered into the app's types; an answer of the wrong shape is a failure, never a crash. */
    private inline fun <T> shaped(read: () -> T): T = try {
        read()
    } catch (e: RuntimeException) {
        if (e is CancellationException) throw e
        throw MornyeException(MornyeTrouble.Failed("Mornye gave an answer the app cannot read"))
    }

    private fun JsonObject.obj(name: String): JsonObject =
        this[name] as? JsonObject
            ?: throw MornyeException(MornyeTrouble.Failed("Mornye gave an answer the app cannot read"))

    /** One call to the engine; a failure throws. */
    private suspend fun call(method: String, args: JsonObject = JsonObject(emptyMap())): JsonObject {
        open()
        return withContext(dispatcher) { parse(backend.call(method, args.toString())) }.orFail()
    }

    /** A quick call that must not queue behind the blocking ones (the engine is already open when a job exists). */
    private suspend fun control(method: String, args: JsonObject): JsonObject =
        withContext(controlDispatcher) { parse(backend.call(method, args.toString())) }.orFail()

    /** `awaitReady`: a call that waits, so it has a pool of its own and never opens the engine (a job already exists). */
    private suspend fun waitCall(args: JsonObject): JsonObject =
        withContext(waitDispatcher) { parse(backend.call("awaitReady", args.toString())) }.orFail()

    private fun JsonObject.orFail(): JsonObject = also { reply -> reply.toTrouble()?.let { throw MornyeException(it) } }

    private suspend fun readState(): MornyeState {
        val reply = withContext(dispatcher) { parse(backend.call("state", "{}")) }.orFail()
        val state = shaped {
            MornyeState(
                installed = reply.objects("installed").map { it.toExtension() },
                catalogue = reply.objects("catalogue").map { it.toCatalogueEntry() },
                repositories = reply.objects("repositories").map { it.toRepository() },
            )
        }
        installedFlow.value = state.installed
        return state
    }

    // ---- what the settings screens show

    /** Reads what is installed, what the repositories list and the repositories themselves (no network). */
    suspend fun refreshState(): MornyeState {
        open()
        return readState()
    }

    /** Reads the repositories again from the network ([repository]: just that one); then the state. */
    suspend fun refreshRepositories(repository: String? = null): MornyeState {
        call("refresh", buildJsonObject { repository?.let { put("repository", it) } })
        return readState()
    }

    suspend fun addRepository(url: String): MornyeRepository {
        val reply = call("addRepository", buildJsonObject { put("url", url) })
        val added = shaped { reply.obj("repository").toRepository() }
        readState()
        return added
    }

    suspend fun removeRepository(id: String) {
        call("removeRepository", buildJsonObject { put("id", id) })
        readState()
    }

    /** Installs (or updates to) the package [id] a repository lists. */
    suspend fun install(repository: String, id: String): MornyeExtension {
        val reply = call("install", buildJsonObject { put("repository", repository); put("id", id) })
        val extension = shaped { reply.obj("installed").toExtension() }
        readState()
        return extension
    }

    /** Installs a package file the person picked ([path] must be a file the engine can read: a copy in app storage). */
    suspend fun installFile(path: String): MornyeExtension {
        val reply = call("installFile", buildJsonObject { put("path", path) })
        val extension = shaped { reply.obj("installed").toExtension() }
        readState()
        return extension
    }

    suspend fun remove(key: String) {
        call("remove", buildJsonObject { put("key", key) })
        readState()
    }

    suspend fun setEnabled(key: String, enabled: Boolean) {
        call("setEnabled", buildJsonObject { put("key", key); put("enabled", enabled) })
        readState()
    }

    // ---- settings, sign-in and verification

    suspend fun settings(key: String): JsonElement =
        call("settings", buildJsonObject { put("key", key) })["settings"] ?: JsonNull

    suspend fun setSettings(key: String, values: JsonObject): JsonElement {
        val reply = call("setSettings", buildJsonObject { put("key", key); put("values", values) })
        readState()
        return reply["settings"] ?: JsonNull
    }

    suspend fun access(key: String): MornyeAccess {
        val reply = call("access", buildJsonObject { put("key", key) })
        return shaped { reply.obj("access").toAccess() }
    }

    /** The page to show for a verification or sign-in; null when the extension is already verified. */
    suspend fun verify(key: String): String? =
        (call("verify", buildJsonObject { put("key", key) })["url"] as? JsonPrimitive)
            ?.takeIf { it !is JsonNull }?.contentOrNull

    /**
     * Whether [url] is the address the extension's verification ends at (the page must not load it). A quick answer
     * on the control path: it never queues behind a download. The engine is open already (a page exists only after
     * [verify]); when it is not, the call fails and the answer is no.
     */
    suspend fun isCallback(key: String, url: String): Boolean =
        (control("isCallback", buildJsonObject { put("key", key); put("url", url) })["callback"] as? JsonPrimitive)
            ?.booleanOrNull == true

    /** Hands the extension the address its verification ended at. Re-reads the state: it may now be ready. */
    suspend fun callback(key: String, url: String): JsonElement {
        val reply = call("callback", buildJsonObject { put("key", key); put("url", url) })
        readState()
        return reply["result"] ?: JsonNull
    }

    suspend fun logout(key: String) {
        call("logout", buildJsonObject { put("key", key) })
        readState()
    }

    /**
     * Runs one of the extension's own actions. [token] is the follow-up form's token (from the answer that asked for the
     * form): it goes beside the input, not inside it, as the engine reads it.
     */
    suspend fun action(key: String, action: String, input: JsonElement? = null, token: String? = null): JsonElement {
        val reply = call(
            "action",
            buildJsonObject {
                put("key", key)
                put("action", action)
                input?.let { put("input", it) }
                token?.let { put("token", it) }
            },
        )
        readState()
        return reply["result"] ?: JsonNull
    }

    // ---- songs

    /** Asks the extension [key] for songs matching [query]. */
    suspend fun search(key: String, query: String, limit: Int = 20): List<MornyeSong> {
        open()
        val reply = withContext(searchDispatcher) {
            parse(backend.call("search", buildJsonObject { put("key", key); put("query", query); put("limit", limit) }.toString()))
        }.orFail()
        return shaped { reply.objects("tracks").map { it.toSong() } }
    }

    /**
     * The song [id] as the extension [key] describes it when asked for it alone: what a search's row can leave out (Amazon
     * Music's rows have no length). Null when the extension cannot look one song up or says nothing of this one. The answer
     * keeps [id], and a download of the song then knows its length too. As a [search], it may take the network's time and
     * cannot be interrupted.
     */
    suspend fun details(key: String, id: String): MornyeSong? {
        open()
        val reply = withContext(searchDispatcher) {
            parse(backend.call("details", buildJsonObject { put("key", key); put("id", id) }.toString()))
        }.orFail()
        return shaped { (reply["track"] as? JsonObject)?.toSong() }
    }

    /**
     * Starts downloading the song [id] of the extension [key]. [forPlayback]: to be played (its file joins the cache for
     * the next play); else to be kept (the caller owns the file until [release]). Returns at once: ask with
     * [awaitPlayable]. Songs wait their turn (`queued`): only a few download at once.
     */
    suspend fun startDownload(
        key: String,
        id: String,
        quality: String? = null,
        forPlayback: Boolean = true,
    ): MornyeDownload {
        open()
        passFfmpegOn()
        // The native start is not interrupted: a cancelled caller would otherwise leave a job nobody holds the token of.
        val started = withContext(NonCancellable) {
            // The start returns at once (a song waits its turn in the engine), so it uses the quick pool: it never queues behind
            // a search or an install that blocks.
            val reply = control(
                "startDownload",
                buildJsonObject {
                    put("key", key)
                    put("id", id)
                    quality?.let { put("quality", it) }
                    put("forPlayback", forPlayback)
                },
            )
            shaped { reply.toDownload() }
        }
        if (!currentCoroutineContext().isActive) {
            // Cancelled while it started: let the job go (straight to the library, as a cancel does), then say so.
            withContext(NonCancellable + controlDispatcher) {
                runCatching { backend.call("release", buildJsonObject { put("token", started.token) }.toString()) }
            }
            throw CancellationException("cancelled while the download started")
        }
        return started
    }

    /**
     * FFmpeg is unpacked when the app starts, which may be after the engine opened: its path and environment are given
     * to the engine again whenever they have changed.
     */
    private suspend fun passFfmpegOn() {
        val now = ffmpegPath() to ffmpegEnv()
        if (now == ffmpegGiven) return
        call(
            "setFfmpeg",
            buildJsonObject {
                put("path", now.first)
                put("env", now.second.toJson())
            },
        )
        ffmpegGiven = now
    }

    /** How a download stands now. */
    suspend fun status(token: String): MornyeDownload {
        val reply = control("status", buildJsonObject { put("token", token) })
        return shaped { reply.toDownload() }
    }

    /**
     * Waits (at most [timeoutMs]) until the download can be read ([MornyeDownload.playable]) or has ended, and says how it
     * stands. A failure of the download throws, like any other. Cancelling the caller cancels the download, unless
     * [stopsWithCaller] is false (a download that goes on for whoever asks next).
     */
    suspend fun awaitPlayable(token: String, timeoutMs: Long, stopsWithCaller: Boolean = true): MornyeDownload {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        try {
            var now = status(token)
            while (!now.playable && !now.finished) {
                val left = (deadline - System.nanoTime()) / 1_000_000
                if (left <= 0) break
                val reply = waitCall(buildJsonObject { put("token", token); put("timeoutMs", minOf(left, SLICE_MS)) })
                now = shaped { reply.toDownload() }
            }
            now.failure?.let { throw MornyeException(it) }
            return now
        } catch (e: CancellationException) {
            if (!stopsWithCaller) throw e
            // Straight to the library: not through open() (an engine that was closed meanwhile stays closed), and
            // whatever it answers, the cancellation is what goes on.
            withContext(NonCancellable + controlDispatcher) {
                runCatching { backend.call("cancel", buildJsonObject { put("token", token) }.toString()) }
            }
            throw e
        }
    }

    /** Tells the download to stop. */
    suspend fun cancel(token: String) {
        control("cancel", buildJsonObject { put("token", token) })
    }

    /** Whether [file] is inside the song cache (the folder of songs kept to play again): a file there is never moved out. */
    fun isInReadyCache(file: File): Boolean = try {
        file.canonicalFile.toPath().startsWith(readyDir.canonicalFile.toPath())
    } catch (e: IOException) {
        true // cannot tell: treated as the cache's, so it is not taken
    }

    /** Lets go of a download: stops it if it still runs, and removes what it owns (a file kept for the caller goes). */
    suspend fun release(token: String) {
        control("release", buildJsonObject { put("token", token) })
    }

    /**
     * Reads bytes of a song being played: up to [length] into [buffer] at [bufferOffset], from [offset] in the song,
     * waiting at most [waitMs] for bytes still coming in. Returns the count (0 is the end of the song) or
     * [READ_TRY_AGAIN] when none came in time: a seek, a pause or a cancel is then never stuck behind a slow download,
     * and the caller asks again or gives up. Blocking (for [waitMs] at most): call it from a player's loader thread.
     * Throws [IOException] for a bad argument or a song that cannot be read.
     */
    @Throws(IOException::class)
    fun readAt(token: String, offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int, waitMs: Int = DEFAULT_READ_WAIT_MS): Int {
        if (offset < 0) throw IOException("A negative offset cannot be read")
        if (bufferOffset < 0 || length < 0 || bufferOffset > buffer.size - length) {
            throw IOException("The buffer cannot hold that read")
        }
        if (length == 0) return 0
        val read = backend.readAt(token, offset, buffer, bufferOffset, length, waitMs.coerceIn(0, MAX_READ_WAIT_MS))
        // 0 is the end of the song and [READ_TRY_AGAIN] is "not yet"; any other negative is not an answer to read as an end.
        if (read < 0 && read != READ_TRY_AGAIN) throw IOException("The Mornye song could not be read")
        return read
    }

    /** Stops every download and closes the engine (it opens again on the next call). */
    suspend fun close() {
        openLock.withLock {
            if (!opened) return
            withContext(dispatcher) { backend.call("close", "{}") }
            opened = false
            ffmpegGiven = null
            installedFlow.value = emptyList()
        }
    }

    companion object {
        /** [readAt]'s answer when the wait ran out. */
        const val READ_TRY_AGAIN = MornyeBackend.TRY_AGAIN

        /** How long a read waits by default: short enough that a loader is never stuck, long enough not to spin. */
        const val DEFAULT_READ_WAIT_MS = 2_000

        private const val MAX_READ_WAIT_MS = 30_000

        /** Calls that may block at once (a download wait holds one while a search runs on another). */
        private const val PARALLEL_CALLS = 4

        /** Quick calls (status, cancel, release): their own small pool, so a blocked download never delays them. */
        private const val CONTROL_CALLS = 2

        /** Waits for a download (`awaitReady`): a pool of their own, so they are never stuck behind searches. */
        private const val WAIT_CALLS = 2

        /** Searches that may run at once. */
        private const val SEARCH_CALLS = 2

        /** How long one wait for a download lasts: short, so cancelling the caller stops it quickly. */
        private const val SLICE_MS = 500L
    }
}
