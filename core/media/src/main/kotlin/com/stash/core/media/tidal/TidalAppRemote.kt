package com.stash.core.media.tidal

import android.util.Log
import com.stash.core.media.cast.CastMedia
import com.stash.core.media.cast.CastRemote
import com.stash.core.media.cast.CastStatus
import com.stash.core.media.cast.CastStatus.IdleReason
import com.stash.core.media.cast.CastStatus.PlayerState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The phone's Tidal app as the place this phone's queue plays, behind the same [CastRemote] a speaker uses. Tidal is asked for
 * one song at a time by its words; Stash keeps the queue.
 *
 * - **The right song**: what Tidal starts is checked against what was asked ([matches]). Another song, or nothing within
 *   [FIND_TIMEOUT_MS], is an error on that song, and the phone plays it the normal way.
 * - **The next song**: Tidal's session takes no queue, and at a song's end Tidal goes on to a pick of its own. So the next song
 *   is asked for [NEXT_LEAD_MS] before the end (it takes about half a second to start), and with none Tidal is paused just
 *   before the end and the song reported finished.
 * - **Hands off**: when Tidal plays a song Stash didn't ask for, the user picked it there. Stash shows paused and leaves Tidal
 *   alone; play in Stash asks for Stash's song again, where it was.
 *
 * Main thread only.
 */
internal class TidalAppRemote(
    private val session: TidalSession,
    private val scope: CoroutineScope,
    private val matches: (asked: CastMedia, playing: TidalNow) -> Boolean,
    private val clock: () -> Long,
    /** How asking for a song went. */
    private val onAsked: (media: CastMedia, outcome: Outcome) -> Unit = { _, _ -> },
) : CastRemote {

    enum class Outcome { PLAYING, OTHER_SONG, NOTHING, NO_APP }

    /** How far Tidal is with [current]. */
    private enum class Phase {
        /** Nothing here. */
        NONE,

        /** Held at a position, Tidal not asked yet (or the user took Tidal back): play asks for it. */
        HELD,

        /** Asked for, not heard yet. */
        ASKED,

        /** Tidal plays or pauses it. */
        ON,

        FINISHED,
        FAILED,
    }

    private class Ask(val media: CastMedia, val startMs: Long, val beforeId: String?, val atMs: Long)

    private var current: CastMedia? = null
    private var phase = Phase.NONE

    /** Where [current] starts or is held, for when Tidal's own position doesn't count. */
    private var heldMs = 0L

    /** Tidal's id for [current] while [Phase.ON]. */
    private var currentId: String? = null

    /** When Tidal took [current] up: for a moment its position is still the song before's. */
    private var tookUpAtMs = 0L
    private var settled = false

    /** Where [current] starts, still to be sought once it plays. */
    private var seekOnceOnMs = 0L

    private var next: CastMedia? = null
    private var ask: Ask? = null
    private var askJob: Job? = null
    private var timeoutJob: Job? = null
    private var endJob: Job? = null
    private var lastReported: Pair<PlayerState, String?>? = null

    private val listeners = LinkedHashSet<() -> Unit>()

    init {
        session.onChange = ::onSession
    }

    override val onThisPhone: Boolean get() = true

    override val status: CastStatus
        get() {
            val media = current ?: return CastStatus.EMPTY.copy(canSetVolume = false)
            val now = session.now
            val (state, reason) = when (phase) {
                Phase.NONE -> PlayerState.IDLE to IdleReason.NONE
                Phase.HELD -> PlayerState.PAUSED to IdleReason.NONE
                Phase.ASKED -> PlayerState.LOADING to IdleReason.NONE
                Phase.FINISHED -> PlayerState.IDLE to IdleReason.FINISHED
                Phase.FAILED -> PlayerState.IDLE to IdleReason.ERROR
                Phase.ON -> when {
                    !settled -> PlayerState.BUFFERING
                    now?.state == TidalNow.State.PLAYING -> PlayerState.PLAYING
                    now?.state == TidalNow.State.BUFFERING -> PlayerState.BUFFERING
                    else -> PlayerState.PAUSED
                } to IdleReason.NONE
            }
            val onAir = phase == Phase.ON && settled && now != null
            return CastStatus(
                playerState = state,
                idleReason = reason,
                contentId = media.contentId,
                positionMs = if (onAir) now!!.positionAt(clock()) else heldMs,
                durationMs = if (phase == Phase.ON && now != null && now.durationMs > 0) now.durationMs else media.durationMs,
                volume = 1f,
                muted = false,
                canSetVolume = false,
            )
        }

    override fun load(media: CastMedia, startPositionMs: Long, autoplay: Boolean) {
        next = null
        dropAsk()
        // The song before stops here: were this one not found, it would play on under it.
        if (phase == Phase.ON && session.now?.state != TidalNow.State.PAUSED) session.pause()
        hold(media, startPositionMs)
        if (autoplay) askFor(media, startPositionMs) else changed()
    }

    override fun setNext(media: CastMedia?) {
        next = media
        watchEnd()
    }

    override fun playNext(): Boolean {
        val media = next ?: return false
        load(media, 0L, autoplay = true)
        return true
    }

    override fun play() {
        val media = current ?: return
        when (phase) {
            Phase.HELD -> askFor(media, heldMs)
            Phase.ON -> when (session.now?.state) {
                // Stopped there (a "previous" press in Tidal does that), or its session is gone: play alone starts nothing.
                null, TidalNow.State.STOPPED -> askFor(media, status.positionMs)
                else -> session.play()
            }
            else -> Unit
        }
    }

    override fun pause() {
        val media = current ?: return
        when (phase) {
            Phase.ON -> session.pause()
            Phase.ASKED -> {
                // Not heard yet: forget the request. Tidal may start it a moment later all the same, so pause that too.
                val at = seekOnceOnMs
                dropAsk()
                hold(media, at)
                quietUntilMs = clock() + FIND_TIMEOUT_MS
                session.pause()
                changed()
            }
            else -> Unit
        }
    }

    /** Paused while Tidal was still starting the song: until then, its start is ours to stop. */
    private var quietUntilMs = 0L

    override fun seekTo(positionMs: Long) {
        when {
            phase == Phase.ON && settled -> session.seekTo(positionMs)
            phase == Phase.ON || phase == Phase.ASKED -> {
                heldMs = positionMs
                seekOnceOnMs = positionMs
                changed()
            }
            phase == Phase.HELD -> {
                heldMs = positionMs
                changed()
            }
        }
        watchEnd()
    }

    override fun stop() {
        dropAsk()
        endJob?.cancel()
        if (phase == Phase.ON || phase == Phase.ASKED) session.pause()
        next = null
        current = null
        phase = Phase.NONE
        changed()
    }

    /** The phone's own volume: the session player leaves it to the phone ([onThisPhone]). */
    override fun setVolume(level: Float) = Unit
    override fun setMuted(muted: Boolean) = Unit

    override fun addListener(listener: () -> Unit) { listeners += listener }
    override fun removeListener(listener: () -> Unit) { listeners -= listener }

    /** Done with Tidal: what it plays for Stash stops, and the app is let go. */
    fun dispose() {
        stop()
        listeners.clear()
        session.onChange = null
        session.close()
    }

    // ── Asking for a song ───────────────────────────────────────────────

    private fun hold(media: CastMedia, positionMs: Long) {
        endJob?.cancel()
        current = media
        phase = Phase.HELD
        heldMs = positionMs
        currentId = null
        settled = false
        seekOnceOnMs = 0L
    }

    /** Asks for [media] now; the song playing stops when Tidal starts it. */
    private fun askFor(media: CastMedia, startMs: Long) {
        dropAsk()
        hold(media, startMs)
        phase = Phase.ASKED
        quietUntilMs = 0L
        seekOnceOnMs = startMs
        changed()
        send(media, startMs)
    }

    private fun send(media: CastMedia, startMs: Long) {
        askJob = scope.launch {
            if (!session.open()) {
                if (ask == null) fail(media, Outcome.NO_APP)
                return@launch
            }
            ask = Ask(media, startMs, session.now?.id, clock())
            session.playSong(media.title.orEmpty(), media.artist.orEmpty(), media.album)
            timeoutJob?.cancel()
            timeoutJob = scope.launch {
                delay(FIND_TIMEOUT_MS)
                if (ask?.media === media) fail(media, Outcome.NOTHING)
            }
        }
    }

    private fun dropAsk() {
        askJob?.cancel()
        askJob = null
        timeoutJob?.cancel()
        timeoutJob = null
        ask = null
    }

    private fun onSession() {
        val now = session.now
        val asked = ask
        if (asked != null && now != null) {
            if (now.id != null && now.id != asked.beforeId) {
                return if (matches(asked.media, now)) takeUp(asked, now) else fail(asked.media, Outcome.OTHER_SONG)
            }
            // The song Tidal already held, asked for again: its id can't change, so its start is what shows.
            val since = clock() - asked.atMs
            if (now.id != null && now.state == TidalNow.State.PLAYING && now.positionAtMs > asked.atMs &&
                matches(asked.media, now) && asked.media.contentId != currentOnContentId() &&
                (now.positionMs < STARTED_MS || since > SAME_SONG_MS)
            ) {
                return takeUp(asked, now)
            }
        }
        if (phase == Phase.HELD && now?.state == TidalNow.State.PLAYING && clock() < quietUntilMs &&
            current?.let { matches(it, now) } == true
        ) {
            return session.pause()
        }
        if (phase != Phase.ON) return
        when {
            now == null -> lost()
            now.id != null && now.id != currentId && asked == null -> elsewhere()
            else -> {
                settle(now)
                reportIfChanged()
            }
        }
    }

    /** The song that plays while the next one is asked for (its own start must not be taken for the next one's). */
    private fun currentOnContentId(): String? = current?.contentId?.takeIf { phase == Phase.ON }

    private fun takeUp(asked: Ask, now: TidalNow) {
        dropAsk()
        endJob?.cancel()
        if (next?.contentId == asked.media.contentId) next = null
        val startMs = if (current?.contentId == asked.media.contentId) seekOnceOnMs else asked.startMs
        current = asked.media
        currentId = now.id
        phase = Phase.ON
        heldMs = startMs
        seekOnceOnMs = startMs
        tookUpAtMs = clock()
        settled = false
        Log.i(TAG, "plays ${asked.media.contentId} as ${now.id}, ${tookUpAtMs - asked.atMs} ms after asking")
        onAsked(asked.media, Outcome.PLAYING)
        settle(now)
        changed()
    }

    /** Once the new song's own position shows, it counts, and a start further in is sought. */
    private fun settle(now: TidalNow) {
        if (settled) return
        val since = clock() - tookUpAtMs
        if (now.state != TidalNow.State.PLAYING || (now.positionAt(clock()) >= since + STARTED_MS && since < SAME_SONG_MS)) return
        settled = true
        val to = seekOnceOnMs
        seekOnceOnMs = 0L
        if (to > SEEK_WORTH_MS) session.seekTo(to)
        watchEnd()
    }

    private fun fail(media: CastMedia, outcome: Outcome) {
        Log.i(TAG, "couldn't play ${media.contentId}: $outcome")
        dropAsk()
        endJob?.cancel()
        onAsked(media, outcome)
        val at = if (current?.contentId == media.contentId) heldMs else 0L
        when {
            current?.contentId == media.contentId -> Unit
            next?.contentId == media.contentId -> next = null
            // The queue changed while this one was asked for: nothing to fail, the song before is simply over.
            else -> {
                phase = Phase.FINISHED
                session.pause()
                return changed()
            }
        }
        current = media
        heldMs = at
        phase = Phase.FAILED
        session.pause() // whatever Tidal found instead, or the song before's end
        changed()
    }

    // ── While a song plays ──────────────────────────────────────────────

    /** Waits for the song's end, to ask for the next one just before it, or to stop Tidal there. Set again on every change. */
    private fun watchEnd() {
        endJob?.cancel()
        if (phase != Phase.ON || !settled || ask != null || askJob?.isActive == true) return
        val now = session.now ?: return
        if (now.state != TidalNow.State.PLAYING || now.durationMs <= 0) return
        endJob = scope.launch {
            val left = now.durationMs - now.positionAt(clock())
            delay((left - NEXT_LEAD_MS).coerceAtLeast(0))
            val media = next
            if (media != null) {
                Log.i(TAG, "asks for ${media.contentId} before the song ends")
                send(media, 0L)
                return@launch
            }
            delay((now.durationMs - END_LEAD_MS - now.positionAt(clock())).coerceAtLeast(0))
            finish()
        }
    }

    private fun finish() {
        val length = session.now?.durationMs ?: current?.durationMs ?: 0L
        heldMs = length
        phase = Phase.FINISHED
        session.pause()
        changed()
    }

    /** Tidal plays a song Stash didn't ask for. */
    private fun elsewhere() {
        val media = current ?: return
        endJob?.cancel()
        val length = media.durationMs
        if (length > 0 && lastPositionMs >= length - MISSED_END_MS) {
            // The song ended a little before its stated length, and this is Tidal's own pick after it.
            Log.i(TAG, "Tidal went on by itself after ${media.contentId}")
            finish()
            return
        }
        Log.i(TAG, "another song was picked in Tidal: hands off at $lastPositionMs")
        hold(media, lastPositionMs)
        changed()
    }

    /** Tidal's session went away (the app was closed): start it again where it was, if it played. */
    private fun lost() {
        val media = current ?: return
        val at = lastPositionMs
        endJob?.cancel()
        if (lastReported?.first == PlayerState.PAUSED) {
            hold(media, at)
            changed()
        } else {
            Log.i(TAG, "Tidal was closed at $at, starting it again")
            askFor(media, at)
        }
    }

    private var lastPositionMs = 0L

    /** A song's position comes many times a second; only what it does, and a jump, is news. */
    private fun reportIfChanged() {
        val s = status
        val jumped = kotlin.math.abs(s.positionMs - expectedPositionMs()) > JUMP_MS
        lastPositionMs = s.positionMs
        lastPositionAtMs = clock()
        if (lastReported != s.playerState to s.contentId || jumped) changed()
    }

    private var lastPositionAtMs = 0L

    private fun expectedPositionMs(): Long =
        if (lastReported?.first == PlayerState.PLAYING) lastPositionMs + (clock() - lastPositionAtMs) else lastPositionMs

    private fun changed() {
        val s = status
        lastPositionMs = s.positionMs
        lastPositionAtMs = clock()
        lastReported = s.playerState to s.contentId
        watchEnd()
        listeners.toList().forEach { it() }
    }

    internal companion object {
        private const val TAG = "TidalApp"

        /** A song Tidal has starts within about a second (two on a cold app, after [TidalSession.open]). */
        const val FIND_TIMEOUT_MS = 6_000L

        /** How long before the end the next song is asked for: measured 0.5 to 0.7 s from asking to hearing it. */
        const val NEXT_LEAD_MS = 700L

        /** With nothing next, Tidal is paused this long before the end, ahead of its own pick. */
        const val END_LEAD_MS = 300L

        /** A position under this is a song that just started. */
        private const val STARTED_MS = 3_000L
        private const val SAME_SONG_MS = 1_500L
        private const val SEEK_WORTH_MS = 1_000L
        private const val MISSED_END_MS = 3_000L
        private const val JUMP_MS = 1_500L
    }
}
