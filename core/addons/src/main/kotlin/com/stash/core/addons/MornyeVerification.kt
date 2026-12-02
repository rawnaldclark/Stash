package com.stash.core.addons

import android.util.Log
import com.stash.core.mornye.MornyeEngine
import com.stash.core.mornye.MornyeException
import com.stash.core.mornye.MornyeLog
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

/**
 * Passing a Mornye extension's verification page, or its sign-in, on this phone: what the screen that shows the page
 * asks of the engine, and what it does when the page is done. All the state (the tokens, the session, the cookies the
 * extension keeps) is the engine's, under `no_backup/mornye`: nothing here stores any, and nothing here logs an address.
 */
@Singleton
class MornyeVerification @Inject constructor(
    private val engine: MornyeEngine,
    private val client: HttpAddonClient,
) {
    /** Mornye is part of this build and its library loaded. */
    val available: Boolean get() = engine.isAvailable

    /** What starting a verification found. */
    sealed interface Start {
        /** Nothing to pass: the extension is verified already (its state was read again). */
        data object Ready : Start

        /** The page to show; always an https address [MornyeVerifyUrls.isAllowedPage] accepts, never `about:blank`. */
        data class Page(val url: String) : Start

        /** The extension named a page that may not be opened (not https, or blank). Nothing is opened. */
        data object Refused : Start

        /** The engine could not say (the extension is off, or the call failed). */
        data object Failed : Start
    }

    /** How a verification ended. */
    enum class Outcome {
        /** Ready now: its 1 h pause is over and it is a source at once. */
        VERIFIED,

        /** The page closed and the extension is not ready yet (the person went back before it was done). */
        NOT_YET,

        /** The engine refused the page's hand-back. */
        FAILED,
    }

    /** Asks the engine for the page to show for [key]. */
    suspend fun start(key: String): Start = try {
        when (val url = engine.verify(key)) {
            null -> {
                finish(key, null)
                Start.Ready
            }
            else -> if (url != MornyeVerifyUrls.BLANK && MornyeVerifyUrls.isAllowedPage(url)) Start.Page(url) else Start.Refused
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: MornyeException) {
        Log.w(TAG, "verify not started: ${MornyeLog.safe(e.trouble)}")
        Start.Failed
    }

    /** Whether the engine says [url] is [key]'s callback (the page must not load it). False when it cannot say. */
    suspend fun isCallback(key: String, url: String): Boolean = try {
        engine.isCallback(key, url)
    } catch (e: CancellationException) {
        throw e
    } catch (e: MornyeException) {
        false
    }

    /**
     * The page is done. With [callbackUrl] (where the page ended) the engine takes it; then its state is read again and,
     * when [key] is ready, its pause from an unauthorized answer ([HttpAddonClient.forgive]) ends now, so the source works
     * at once. Without a [callbackUrl] (the person closed the page) it only looks again: a page that passed itself is
     * noticed, one that did not changes nothing.
     */
    suspend fun finish(key: String, callbackUrl: String?): Outcome {
        try {
            if (callbackUrl != null) engine.callback(key, callbackUrl)
            engine.refreshState()
        } catch (e: CancellationException) {
            throw e
        } catch (e: MornyeException) {
            Log.w(TAG, "verify not finished: ${MornyeLog.safe(e.trouble)}")
            return if (callbackUrl != null) Outcome.FAILED else Outcome.NOT_YET
        }
        val ready = engine.installed.value.firstOrNull { it.key == key }?.access?.ready == true
        if (!ready) return if (callbackUrl != null) Outcome.FAILED else Outcome.NOT_YET
        client.forgive(MornyeAddons.idOf(key))
        return Outcome.VERIFIED
    }

    private companion object {
        const val TAG = "MornyeVerification"
    }
}
