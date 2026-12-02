package com.stash.core.addons

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Where an extension's verification is, for the screen that shows its page: nothing, asking the engine for the page, or
 * the page open. The page's tokens and cookies are the engine's; this holds nothing but which extension and which page
 * (not logged, not kept past the screen). Going back mid-verify returns to [State.Idle], and the extension's state is
 * looked at again, so nothing is left half-done.
 */
class MornyeVerifyFlow(
    private val verification: MornyeVerification,
    private val scope: CoroutineScope,
    /** How long [open] waits for the engine to give the page; past it the person is told it failed. */
    private val startWaitMs: Long = START_WAIT_MS,
    /** How long the page waits for the engine to say whether an address is the callback; false when it cannot say. */
    private val callbackWaitMs: Long = CALLBACK_WAIT_MS,
) {
    sealed interface State {
        data object Idle : State
        data class Opening(val key: String) : State
        data class Page(val key: String, val url: String) : State
    }

    /** What the person is told, once. */
    enum class Said { DONE, REFUSED, FAILED }

    private val current = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = current

    private val told = MutableSharedFlow<Said>(extraBufferCapacity = 4)
    val said: SharedFlow<Said> = told.asSharedFlow()

    /** Verify (or sign in) [key]: asks the engine for the page. A second tap while one is open or opening changes nothing. */
    fun open(key: String) {
        if (!current.compareAndSet(State.Idle, State.Opening(key))) return
        scope.launch {
            try {
                // The engine's call does not stop when it is cancelled (it is blocking work), so it runs on its own and the
                // wait for it is what is bounded: past the limit the row is freed and a late answer is thrown away. Its
                // failure is held in a Result, so it never cancels the screen's scope. withTimeoutOrNull, not withTimeout:
                // the latter's exception would look like a cancellation and skip the message.
                val pending = scope.async { runCatching { verification.start(key) } }
                val started = withTimeoutOrNull(startWaitMs) { pending.await() }
                    ?.getOrElse { MornyeVerification.Start.Failed }
                    ?: run {
                        pending.cancel()
                        MornyeVerification.Start.Failed
                    }
                when (val start = started) {
                    is MornyeVerification.Start.Page -> current.value = State.Page(key, start.url)
                    MornyeVerification.Start.Ready -> {
                        current.value = State.Idle
                        told.tryEmit(Said.DONE)
                    }
                    MornyeVerification.Start.Refused -> {
                        current.value = State.Idle
                        told.tryEmit(Said.REFUSED)
                    }
                    MornyeVerification.Start.Failed -> {
                        current.value = State.Idle
                        told.tryEmit(Said.FAILED)
                    }
                }
            } catch (e: CancellationException) {
                // The screen is gone: not an error to tell, but the row must not stay busy.
                current.value = State.Idle
                throw e
            } catch (e: Exception) {
                // Whatever went wrong, the row is not left busy: back to idle, and the person is told it did not work.
                current.value = State.Idle
                told.tryEmit(Said.FAILED)
            }
        }
    }

    /** One thread for the engine's answers; it ends after a few idle seconds, and [release] ends it at once. */
    private val answers = ThreadPoolExecutor(0, 1, ANSWER_THREAD_IDLE_S, TimeUnit.SECONDS, LinkedBlockingQueue()) { task ->
        Thread(task, "mornye-callback").apply { isDaemon = true }
    }

    /**
     * Opens a page an extension's own action asked for (a sign-in), held to the same rule as any verification page: only
     * https is opened, never a blank page; anything else is refused and said ([Said.REFUSED]). While another page is open
     * or opening nothing changes, and the answer is [PageOpening.BUSY] so the caller can tell the person.
     */
    fun openPage(key: String, url: String): PageOpening {
        if (url == "about:blank" || !MornyeVerifyUrls.isAllowedPage(url)) {
            told.tryEmit(Said.REFUSED)
            return PageOpening.REFUSED
        }
        return if (current.compareAndSet(State.Idle, State.Page(key, url))) PageOpening.OPENED else PageOpening.BUSY
    }

    /** What [openPage] did. */
    enum class PageOpening { OPENED, REFUSED, BUSY }

    /**
     * Whether [url] is the open page's callback. The engine is asked on its own thread and waited for at most
     * [callbackWaitMs], because the page's thread must decide a navigation at once and must not run a coroutine itself.
     * False when no page is open; null when there is no answer (the engine is too slow or fails, or the flow was
     * released): the page treats that as "not the callback" but must not remember it. A late call is cancelled.
     */
    fun isCallbackNow(url: String): Boolean? {
        val page = current.value as? State.Page ?: return false
        val future = try {
            answers.submit<Boolean> { runBlocking { verification.isCallback(page.key, url) } }
        } catch (e: RejectedExecutionException) {
            return null
        }
        return try {
            future.get(callbackWaitMs, TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            // A timeout, an interruption or a failure: no answer. The call is cancelled, not left running.
            future.cancel(true)
            null
        }
    }

    /** The screen that owns this flow is gone: its answer thread ends, and nothing more is asked of the engine. */
    fun release() {
        answers.shutdownNow()
    }

    /** The page reached the callback [url]: the engine takes it, the extension becomes a source at once, and the page closes. */
    fun caught(url: String) {
        val page = current.value as? State.Page ?: return
        if (!current.compareAndSet(page, State.Idle)) return
        scope.launch {
            told.tryEmit(
                if (verification.finish(page.key, url) == MornyeVerification.Outcome.VERIFIED) Said.DONE else Said.FAILED,
            )
        }
    }

    /** The person went back (or the page was dismissed): nothing is kept, and the extension's state is looked at again. */
    fun closed() {
        val page = current.value as? State.Page
        current.value = State.Idle
        if (page != null) scope.launch { verification.finish(page.key, null) }
    }


    companion object {
        const val CALLBACK_WAIT_MS = 1_500L

        /** How long the engine has to give the page before the person is told it did not work. */
        const val START_WAIT_MS = 20_000L
        private const val ANSWER_THREAD_IDLE_S = 5L
    }
}
