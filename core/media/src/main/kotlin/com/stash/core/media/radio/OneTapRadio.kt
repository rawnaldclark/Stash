package com.stash.core.media.radio

import com.stash.core.data.radio.RadioSeed
import com.stash.core.model.RadioStartResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * What a radio button does ([com.stash.core.media.PlayerRepository.requestRadio]: every one in the app comes here).
 *
 * With "Start radio right away" off (Settings > Playback, the default) it opens the Start a radio sheet, as before.
 * With it on, a song or an artist starts its station at once, from the saved engine and reach, which the engines read
 * themselves. A playlist still opens the sheet: a playlist station is made only there.
 *
 * While such a station is being built [starting] is true, which lights the radio buttons' tuning indicators, and
 * further presses do nothing. A station that didn't start says why through [tell]: there is no sheet to show it, and
 * a press with no answer looks dead.
 */
internal class OneTapRadio(
    private val scope: CoroutineScope,
    /** The saved switch, read at each press. */
    private val atOnce: suspend () -> Boolean,
    private val openSheet: (from: RadioPick, keepCurrent: Boolean) -> Unit,
    private val start: suspend (seed: RadioSeed, keepCurrent: Boolean) -> RadioStartResult,
    /** Called with each result other than [RadioStartResult.Started]. */
    private val tell: (RadioStartResult) -> Unit,
) {
    /** Set from the press itself, so a second press in the same frame can't pass before the first is under way. */
    private val busy = AtomicBoolean(false)

    private val _starting = MutableStateFlow(false)

    /** A station started by a press is being built. */
    val starting: StateFlow<Boolean> = _starting.asStateFlow()

    fun press(from: RadioPick, keepCurrent: Boolean) {
        if (!busy.compareAndSet(false, true)) return
        scope.launch {
            try {
                val seed = from.toSeed()
                if (seed == null || !quietly { atOnce() }.orFalse()) {
                    openSheet(from, keepCurrent)
                    return@launch
                }
                _starting.value = true
                val result = quietly { start(seed, keepCurrent) } ?: RadioStartResult.NoStation
                if (result != RadioStartResult.Started) tell(result)
            } finally {
                _starting.value = false
                busy.set(false)
            }
        }
    }

    private fun Boolean?.orFalse(): Boolean = this ?: false

    /** An unreadable switch is off, and a start that throws is a station that didn't start. */
    private suspend inline fun <T> quietly(block: () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }
}

/** The seed a press starts from, as the sheet would make it for this one pick; null for a playlist (the sheet's own). */
internal fun RadioPick.toSeed(): RadioSeed? = when (this) {
    is RadioPick.Song -> RadioSeed.Song(title, artist, ytVideoId)
    is RadioPick.Artist -> RadioSeed.Artist(name, ytBrowseId)
    is RadioPick.Playlist -> null
}
