package com.stash.core.common.startup

import kotlinx.coroutines.CompletableDeferred

/**
 * The moment a cold start has settled: the first screen is drawn and its content is in, or a few seconds have passed
 * since the app started without a screen (a start for a job, a widget or a media button). The app marks it (see
 * StashApplication's startup watcher); once marked it stays marked for the life of the process.
 *
 * Startup work that is only a head start for later waits for it: connecting to the playback service, booting YouTube's
 * PO-token WebView, the throwaway yt-dlp extraction, the blocklist sweep. On a Pixel 5 that work held both big CPU cores
 * and ~0.25 s of the main thread in the first second of every online cold start, while Home was drawing its first
 * frames.
 * After the mark, [await] returns at once, so nothing later in the session waits.
 */
object StartupSettled {

    private val settled = CompletableDeferred<Unit>()

    val isSettled: Boolean get() = settled.isCompleted

    /** Marks the start settled; a second call does nothing. */
    fun markSettled() {
        settled.complete(Unit)
    }

    /** Suspends until the start has settled. */
    suspend fun await() {
        settled.await()
    }
}
