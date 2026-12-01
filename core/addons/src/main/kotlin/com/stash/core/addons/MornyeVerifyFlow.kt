package com.stash.core.addons

import kotlinx.coroutines.CoroutineScope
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
            when (val start = verification.start(key)) {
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
        }
    }

    /**
     * Opens a page an extension's own action asked for (a sign-in), held to the same rule as any verification page: only
     * http(s) is opened; anything else is refused and said so. Does nothing while a page is open.
     */
    fun openPage(key: String, url: String) {
        if (!MornyeVerifyUrls.isAllowedPage(url)) {
            told.tryEmit(Said.REFUSED)
            return
        }
        current.compareAndSet(State.Idle, State.Page(key, url))
    }

    /**
     * Whether [url] is the open page's callback, asked of the engine from the page's own thread (the navigation must be
     * decided at once): false when none is open or the engine does not answer in time.
     */
    fun isCallback(url: String): Boolean {
        val page = current.value as? State.Page ?: return false
        return runBlocking { withTimeoutOrNull(callbackWaitMs) { verification.isCallback(page.key, url) } } == true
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
    }
}
