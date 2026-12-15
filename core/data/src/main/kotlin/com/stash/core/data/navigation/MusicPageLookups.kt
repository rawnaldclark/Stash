package com.stash.core.data.navigation

import com.stash.core.model.MusicPageQuery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

/**
 * The View Artist and View Album taps being looked up ([find] does the looking), one at a time:
 * - a second tap on the same entry of the same song while it runs is ignored;
 * - a tap on another entry, or another song's, replaces the running lookup, whose answer would open a page the
 *   listener no longer wants.
 *
 * [looking] says what is being looked up once a lookup has run [SAY_LOOKING_AFTER_MS], so a quick answer shows
 * nothing and a slow one doesn't look like a tap that did nothing. [T] is what the caller keeps with a tap (where the
 * listener was), handed back with its answer in [found].
 *
 * Main thread only (the taps and [scope]'s dispatcher).
 */
class MusicPageLookups<T>(
    private val scope: CoroutineScope,
    private val find: suspend (MusicPage.Kind, MusicPageQuery) -> MusicPage,
) {
    /** A tap's answer: the [page] to open and what the caller kept with the tap. */
    data class Answer<T>(val page: MusicPage, val asked: T)

    // Buffered: an answer that lands while its collector is being recreated (a rotation) waits for it.
    private val answers = Channel<Answer<T>>(Channel.BUFFERED)
    val found: Flow<Answer<T>> = answers.receiveAsFlow()

    private val _looking = MutableStateFlow<MusicPage.Kind?>(null)

    /** What the running lookup is for, once it has taken long enough to say so; null otherwise. */
    val looking: StateFlow<MusicPage.Kind?> = _looking.asStateFlow()

    private class Running(val kind: MusicPage.Kind, val song: MusicPageQuery) {
        var job: Job? = null
    }

    private var running: Running? = null

    fun ask(kind: MusicPage.Kind, song: MusicPageQuery, asked: T) {
        running?.let { now ->
            if (now.kind == kind && now.song == song) return
            now.job?.cancel()
        }
        _looking.value = null
        val lookup = Running(kind, song)
        running = lookup
        lookup.job = scope.launch {
            val saying = launch {
                delay(SAY_LOOKING_AFTER_MS)
                _looking.value = kind
            }
            val page = try {
                find(kind, song)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                MusicPage.NotFound(kind)
            } finally {
                // Before the answer goes out, so the sign is gone when the page opens or "couldn't find" shows.
                saying.cancel()
                if (running === lookup) {
                    running = null
                    _looking.value = null
                }
            }
            answers.send(Answer(page, asked))
        }
    }

    companion object {
        /** How long a lookup runs before it says so: an answer that comes sooner shows nothing in between. */
        const val SAY_LOOKING_AFTER_MS = 500L
    }
}
