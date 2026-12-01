package com.stash.core.mornye

import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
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
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Mornye extensions, as the rest of the app sees them: suspend functions over the native engine ([MornyeBackend]).
 *
 * Every call runs on a small pool of its own ([dispatcher]); the engine's calls block (a download waits for bytes), so
 * they never run on the main thread or on the shared IO pool at large. A failed call throws [MornyeException] carrying a
 * [MornyeTrouble]; a cancelled coroutine is never wrapped (a download in flight is told to stop, then
 * [CancellationException] goes on).
 *
 * The engine opens itself on first use: it needs [root] (under `no_backup/`, see [MornyePaths]) and the master key
 * ([masterKey], hex, drawn once and sealed by the Keystore: [MornyeMasterKey]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MornyeEngine(
    private val backend: MornyeBackend,
    private val root: File,
    private val masterKey: () -> String,
    private val appVersion: String,
    private val ffmpegPath: () -> String? = { null },
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(PARALLEL_CALLS),
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val openLock = Mutex()

    @Volatile private var opened = false

    private val installedFlow = MutableStateFlow<List<MornyeExtension>>(emptyList())

    /** The installed extensions as of the last read ([refreshState] and every change keep it current). */
    val installed: StateFlow<List<MornyeExtension>> = installedFlow

    /** Whether the native library is there. When it is not, the feature stays hidden and every call fails. */
    val isAvailable: Boolean get() = backend.isAvailable

    // ---- opening and calling

    /** Opens the engine (once). Throws [MornyeException] when it cannot: no library, a folder it cannot make. */
    suspend fun open() {
        if (opened) return
        openLock.withLock {
            if (opened) return
            val reply = withContext(dispatcher) {
                val args = buildJsonObject {
                    put("root", root.path)
                    put("masterKey", masterKey())
                    put("appVersion", appVersion)
                    ffmpegPath()?.let { put("ffmpeg", it) }
                }
                parse(backend.call("open", args.toString()))
            }
            reply.toTrouble()?.let { throw MornyeException(it) }
            opened = true
            readState()
        }
    }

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

    /** One call to the engine; a failure throws. */
    private suspend fun call(method: String, args: JsonObject = JsonObject(emptyMap())): JsonObject {
        open()
        return withContext(dispatcher) { parse(backend.call(method, args.toString())) }
            .also { reply -> reply.toTrouble()?.let { throw MornyeException(it) } }
    }

    private suspend fun readState(): MornyeState {
        val reply = withContext(dispatcher) { parse(backend.call("state", "{}")) }
        reply.toTrouble()?.let { throw MornyeException(it) }
        val state = MornyeState(
            installed = reply.objects("installed").map { it.toExtension() },
            catalogue = reply.objects("catalogue").map { it.toCatalogueEntry() },
            repositories = reply.objects("repositories").map { it.toRepository() },
        )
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
        readState()
        return (reply["repository"] as JsonObject).toRepository()
    }

    suspend fun removeRepository(id: String) {
        call("removeRepository", buildJsonObject { put("id", id) })
        readState()
    }

    /** Installs (or updates to) the package [id] a repository lists. */
    suspend fun install(repository: String, id: String): MornyeExtension {
        val reply = call("install", buildJsonObject { put("repository", repository); put("id", id) })
        readState()
        return (reply["installed"] as JsonObject).toExtension()
    }

    /** Installs a package file the person picked ([path] must be a file the engine can read: a copy in app storage). */
    suspend fun installFile(path: String): MornyeExtension {
        val reply = call("installFile", buildJsonObject { put("path", path) })
        readState()
        return (reply["installed"] as JsonObject).toExtension()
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

    suspend fun access(key: String): MornyeAccess =
        (call("access", buildJsonObject { put("key", key) })["access"] as JsonObject).toAccess()

    /** The page to show for a verification or sign-in; null when the extension is already verified. */
    suspend fun verify(key: String): String? =
        (call("verify", buildJsonObject { put("key", key) })["url"] as? JsonPrimitive)
            ?.takeIf { it !is JsonNull }?.contentOrNull

    /** Whether [url] is the address the extension's verification ends at (the page must not load it). */
    suspend fun isCallback(key: String, url: String): Boolean =
        (call("isCallback", buildJsonObject { put("key", key); put("url", url) })["callback"] as? JsonPrimitive)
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

    /** Runs one of the extension's own actions. */
    suspend fun action(key: String, action: String, input: JsonElement? = null): JsonElement {
        val reply = call(
            "action",
            buildJsonObject {
                put("key", key)
                put("action", action)
                input?.let { put("input", it) }
            },
        )
        readState()
        return reply["result"] ?: JsonNull
    }

    // ---- songs

    /** Asks the extension [key] for songs matching [query]. */
    suspend fun search(key: String, query: String, limit: Int = 20): List<MornyeSong> =
        call("search", buildJsonObject { put("key", key); put("query", query); put("limit", limit) })
            .objects("tracks").map { it.toSong() }

    /**
     * Starts downloading the song [id] of the extension [key]. [forPlayback]: to be played (its file is kept for the next
     * play); else to be kept (the caller owns the file until [release]). Returns at once: ask with [awaitPlayable].
     */
    suspend fun startDownload(
        key: String,
        id: String,
        quality: String? = null,
        forPlayback: Boolean = true,
    ): MornyeDownload =
        call(
            "startDownload",
            buildJsonObject {
                put("key", key)
                put("id", id)
                quality?.let { put("quality", it) }
                put("forPlayback", forPlayback)
            },
        ).toDownload()

    /** How a download stands now. */
    suspend fun status(token: String): MornyeDownload =
        call("status", buildJsonObject { put("token", token) }).toDownload()

    /**
     * Waits (at most [timeoutMs]) until the download can be read ([MornyeDownload.playable]) or has ended, and says how it
     * stands. A failure of the download throws, like any other. Cancelling the caller cancels the download.
     */
    suspend fun awaitPlayable(token: String, timeoutMs: Long): MornyeDownload {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        try {
            var now = status(token)
            while (!now.playable && !now.finished) {
                val left = (deadline - System.nanoTime()) / 1_000_000
                if (left <= 0) break
                now = call(
                    "awaitReady",
                    buildJsonObject { put("token", token); put("timeoutMs", minOf(left, SLICE_MS)) },
                ).toDownload()
            }
            now.failure?.let { throw MornyeException(it) }
            return now
        } catch (e: CancellationException) {
            withContext(NonCancellable) { cancel(token) }
            throw e
        }
    }

    /** Tells the download to stop. */
    suspend fun cancel(token: String) {
        call("cancel", buildJsonObject { put("token", token) })
    }

    /** Lets go of a download: stops it if it still runs, and removes what it owns (a file kept for the caller goes). */
    suspend fun release(token: String) {
        call("release", buildJsonObject { put("token", token) })
    }

    /**
     * Reads bytes of a song being played: up to [length] into [buffer] from [offset], waiting for bytes still coming in;
     * 0 at the end. Blocking: call it from a player's loader thread, not the main thread. Throws `IOException`.
     */
    fun readAt(token: String, offset: Long, buffer: ByteArray, length: Int): Int =
        backend.readAt(token, offset, buffer, length)

    /** Stops every download and closes the engine (it opens again on the next call). */
    suspend fun close() {
        openLock.withLock {
            if (!opened) return
            withContext(dispatcher) { backend.call("close", "{}") }
            opened = false
            installedFlow.value = emptyList()
        }
    }

    private companion object {
        /** Calls that may block at once (a download wait holds one while a search runs on another). */
        const val PARALLEL_CALLS = 4

        /** How long one wait for a download lasts: short, so cancelling the caller stops it quickly. */
        const val SLICE_MS = 500L
    }
}
