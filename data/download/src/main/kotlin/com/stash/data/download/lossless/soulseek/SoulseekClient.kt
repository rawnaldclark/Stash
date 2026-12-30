package com.stash.data.download.lossless.soulseek

import android.util.Log
import com.stash.data.download.lossless.soulseek.protocol.DownloadOutcome
import com.stash.data.download.lossless.soulseek.protocol.SoulseekSession
import com.stash.data.download.lossless.soulseek.protocol.server.LoginResponse
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * The one Soulseek connection. Logs in when first needed and hangs up after [IDLE_MS] unused, so
 * the phone is not relaying other people's searches all day.
 */
@Singleton
class SoulseekClient @Inject constructor(
    private val credentials: SoulseekCredentialStore,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connecting = Mutex()
    private val searching = Mutex()
    /** The session tracks one transfer at a time, so downloads queue here. */
    private val transferring = Mutex()

    private var session: SoulseekSession? = null
    private var idle: Job? = null
    private var lastSearchMs = 0L
    @Volatile private var busy = 0

    /** Signs in with the given details and saves them only if the server accepts. Null = success. */
    suspend fun signIn(username: String, password: String): String? = withContext(Dispatchers.IO) {
        connecting.withLock {
            close()
            val fresh = SoulseekSession(username, password, listenPort = 0)
            try {
                when (val response = fresh.connect()) {
                    is LoginResponse.Success -> {
                        credentials.save(username, password)
                        session = fresh
                        scheduleHangUp()
                        null
                    }
                    is LoginResponse.Rejected -> {
                        fresh.close()
                        response.detail ?: response.reason
                    }
                }
            } catch (e: CancellationException) {
                fresh.close()
                throw e
            } catch (e: Exception) {
                fresh.close()
                Log.w(TAG, "sign in failed", e)
                "Could not reach Soulseek"
            }
        }
    }

    /**
     * Sets a new password, saved here only once the server confirms it. Runs in the client's own
     * scope, so leaving the screen cannot lose a change the server already made.
     */
    suspend fun changePassword(newPassword: String): Boolean = scope.async {
        busy++
        try {
            val live = connected() ?: return@async false
            val username = credentials.load()?.first ?: return@async false
            live.changePassword(newPassword).also { if (it) credentials.save(username, newPassword) }
        } finally {
            busy--
            scheduleHangUp()
        }
    }.await()

    suspend fun signOut() = connecting.withLock {
        close()
        credentials.clear()
    }

    private suspend fun connected(): SoulseekSession? = connecting.withLock {
        session?.takeIf { it.isConnected }?.let { return@withLock it }
        close()
        val (user, password) = credentials.load() ?: return@withLock null
        var created: SoulseekSession? = null
        val fresh = SoulseekSession(
            username = user,
            password = password,
            listenPort = 0,
            onServerLost = {
                scope.launch { connecting.withLock { if (session === created) close() } }
            },
        )
        created = fresh
        try {
            if (fresh.connect() is LoginResponse.Success) {
                session = fresh
                fresh
            } else {
                fresh.close()
                null
            }
        } catch (e: Exception) {
            fresh.close()
            if (e is CancellationException) throw e
            Log.w(TAG, "connect failed: ${e.message}")
            null
        }
    }

    /** Every file offered for [term] within the search window. Null when we could not connect. */
    suspend fun search(term: String): List<SoulseekFile>? = withContext(Dispatchers.IO) {
        busy++
        try {
            val live = connected() ?: return@withContext null
            val found = ConcurrentLinkedQueue<SoulseekFile>()
            val answered = java.util.concurrent.atomic.AtomicInteger()
            // The server bans clients that flood it with searches: space them out.
            searching.withLock {
                delay((lastSearchMs + SEARCH_GAP_MS - System.currentTimeMillis()).coerceAtLeast(0L))
                lastSearchMs = System.currentTimeMillis()
                live.search(term) { response ->
                    answered.incrementAndGet()
                    response.files.forEach { file ->
                        if (file.filename.endsWith(".flac", ignoreCase = true) && found.size < MAX_RESULTS) {
                            found += SoulseekFile(
                                username = response.username,
                                path = file.filename,
                                size = file.size,
                                durationSeconds = file.attributes.durationSeconds,
                                sampleRateHz = file.attributes.sampleRateHz,
                                bitDepth = file.attributes.bitDepth,
                                freeSlot = response.hasFreeUploadSlot,
                                queueLength = response.queueLength,
                                speed = response.averageSpeed,
                            )
                        }
                    }
                }
            }
            delay(SEARCH_WINDOW_MS)
            val blocked = live.excludedPhrases.filter { it.isNotEmpty() && it in term.lowercase() }
            Log.i(
                TAG,
                "search '$term': ${answered.get()} peers answered, ${found.size} flac; " +
                    "server lists ${live.excludedPhrases.size} excluded phrases, matching this search: $blocked",
            )
            found.toList()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "search failed: ${e.message}")
            null
        } finally {
            busy--
            scheduleHangUp()
        }
    }

    /** Fetches [file] into [destination], giving up if no byte arrives for [STALL_MS]. */
    suspend fun download(
        file: SoulseekFile,
        destination: File,
        onProgress: (Long, Long) -> Unit,
    ): Boolean = transferring.withLock {
        busy++
        try {
            val live = connected() ?: return@withLock false
            destination.delete()
            coroutineScope {
                // The transfer blocks its thread; cancelActiveDownload is what unblocks it.
                val transfer = async(Dispatchers.IO) {
                    live.download(file.username, file.path, destination, file.size)
                }
                try {
                    var seen = 0L
                    var quietMs = 0L
                    while (!transfer.isCompleted) {
                        delay(POLL_MS)
                        val now = destination.length()
                        quietMs = if (now > seen) 0L else quietMs + POLL_MS
                        seen = now
                        onProgress(now, file.size)
                        if (quietMs >= STALL_MS) {
                            live.cancelActiveDownload()
                            break
                        }
                    }
                    val outcome = transfer.await()
                    if (outcome is DownloadOutcome.Failed) Log.i(TAG, "transfer failed: ${outcome.reason}")
                    outcome is DownloadOutcome.Completed
                } finally {
                    if (!transfer.isCompleted) live.cancelActiveDownload()
                }
            }
        } finally {
            busy--
            scheduleHangUp()
        }
    }

    private fun scheduleHangUp() {
        idle?.cancel()
        idle = scope.launch {
            delay(IDLE_MS)
            connecting.withLock { if (busy == 0) close() }
        }
    }

    private fun close() {
        runCatching { session?.close() }
        session = null
    }

    private companion object {
        const val TAG = "Soulseek"
        const val SEARCH_GAP_MS = 7_000L
        const val SEARCH_WINDOW_MS = 8_000L
        const val MAX_RESULTS = 2_000
        const val POLL_MS = 500L
        const val STALL_MS = 45_000L
        const val IDLE_MS = 5 * 60_000L
    }
}
