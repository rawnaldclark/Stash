package com.stash.core.media.tidal

import com.google.common.truth.Truth.assertThat
import com.stash.core.media.cast.CastMedia
import com.stash.core.media.cast.CastStatus
import com.stash.core.media.cast.CastStatus.IdleReason
import com.stash.core.media.cast.CastStatus.PlayerState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The Tidal app played as it behaved on a phone (12-19): ids change as a song starts, the old position shows for a moment. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class TidalAppRemoteTest {
    private val scope = TestScope()
    private val clock get() = scope.testScheduler.currentTime

    private inner class FakeTidal : TidalSession {
        val calls = mutableListOf<String>()
        var opens = true
        var openMs = 0L
        override var keepButtons = false
        override var now: TidalNow? = TidalNow(null, null, null, 0, TidalNow.State.STOPPED, 0, 0)
        override var onChange: (() -> Unit)? = null
        override suspend fun open(): Boolean = opens.also {
            if (openMs > 0) kotlinx.coroutines.delay(openMs)
        }.also { if (it && now == null) now = TidalNow(null, null, null, 0, TidalNow.State.STOPPED, 0, 0) }
        override fun playSong(title: String, artist: String, album: String?) { calls += "song $title" }
        override fun play() { calls += "play"; set(now!!.copy(state = TidalNow.State.PLAYING, positionAtMs = clock)) }
        override fun pause() {
            calls += "pause"
            now?.let { set(it.copy(state = TidalNow.State.PAUSED, positionMs = it.positionAt(clock), positionAtMs = clock)) }
        }
        override fun seekTo(positionMs: Long) { calls += "seek $positionMs"; set(now!!.copy(positionMs = positionMs, positionAtMs = clock)) }
        override fun close() { calls += "close" }

        fun set(n: TidalNow?) { now = n; onChange?.invoke() }
        fun starts(title: String, id: String = title, ms: Long = LENGTH) =
            set(TidalNow("TRACK::$id", title, "Artist", ms, TidalNow.State.PLAYING, 0, clock))
    }

    private val tidal = FakeTidal()
    private val outcomes = mutableListOf<String>()
    private val seen = mutableListOf<CastStatus>()
    private var stops = 0
    private val remote = TidalAppRemote(
        session = tidal,
        scope = scope.backgroundScope,
        matches = { asked, playing -> asked.title == playing.title },
        clock = { clock },
        onAsked = { media, outcome -> outcomes += "${media.title} $outcome" },
        onStopped = { stops++ },
    ).also { r -> r.addListener { seen += r.status } }

    private fun media(title: String, n: Int = 1) =
        CastMedia("$title#$n", "", "", title, "Artist", null, null, LENGTH)

    private fun playing(title: String, startMs: Long = 0) {
        remote.load(media(title), startMs, autoplay = true)
        scope.runCurrent()
        scope.advanceTimeBy(600)
        tidal.starts(title)
        scope.runCurrent()
        tidal.calls.clear()
    }

    @Test fun `a song is asked for and plays`() {
        remote.load(media("A"), 0, autoplay = true)
        scope.runCurrent()
        assertThat(tidal.calls).containsExactly("song A")
        assertThat(remote.status.playerState).isEqualTo(PlayerState.LOADING)
        scope.advanceTimeBy(600)
        tidal.starts("A")
        assertThat(remote.status.playerState).isEqualTo(PlayerState.PLAYING)
        assertThat(remote.status.contentId).isEqualTo("A#1")
        assertThat(outcomes).containsExactly("A PLAYING")
    }

    @Test fun `a song that carries on from the phone starts where it was`() {
        remote.load(media("A"), 60_000, autoplay = true)
        scope.runCurrent()
        assertThat(remote.status.positionMs).isEqualTo(60_000)
        tidal.starts("A")
        assertThat(tidal.calls).containsExactly("song A", "seek 60000").inOrder()
        assertThat(remote.status.positionMs).isEqualTo(60_000)
    }

    @Test fun `the next song is asked for just before the end and takes over`() {
        playing("A")
        remote.setNext(media("B"))
        scope.advanceTimeBy(LENGTH - 1_001)
        scope.runCurrent()
        assertThat(tidal.calls).isEmpty()
        scope.advanceTimeBy(2)
        scope.runCurrent()
        assertThat(tidal.calls).containsExactly("song B")
        assertThat(remote.status.contentId).isEqualTo("A#1") // still heard
        scope.advanceTimeBy(500)
        // As on the phone: the new song's name comes first, with the old song's position.
        tidal.set(tidal.now!!.copy(id = "TRACK::B", title = "B", positionMs = LENGTH - 200, positionAtMs = clock))
        assertThat(remote.status.contentId).isEqualTo("B#1")
        assertThat(remote.status.positionMs).isEqualTo(0)
        scope.advanceTimeBy(150)
        tidal.starts("B")
        assertThat(remote.status.playerState).isEqualTo(PlayerState.PLAYING)
        assertThat(seen.none { it.contentId == "B#1" && it.positionMs > 1_000 }).isTrue()
    }

    @Test fun `headphone buttons are Stash's while its song plays, and Tidal's once the user picks a song there`() {
        playing("A")
        assertThat(tidal.keepButtons).isTrue()
        remote.pause()
        assertThat(tidal.keepButtons).isFalse()
        remote.play()
        assertThat(tidal.keepButtons).isTrue()
        scope.advanceTimeBy(5_000)
        tidal.starts("picked by hand")
        assertThat(tidal.keepButtons).isFalse()
    }

    @Test fun `a pause nobody asked for as a song starts is played over once, a later one shows`() {
        playing("A")
        scope.advanceTimeBy(1_000)
        val paused = { tidal.set(tidal.now!!.copy(state = TidalNow.State.PAUSED, positionMs = 1_000, positionAtMs = clock)) }
        paused()
        assertThat(tidal.calls).containsExactly("play")
        assertThat(remote.status.playerState).isEqualTo(PlayerState.PLAYING)
        paused()
        assertThat(tidal.calls).containsExactly("play")
        assertThat(remote.status.playerState).isEqualTo(PlayerState.PAUSED)
        seen.clear()
        scope.advanceTimeBy(2_600)
        assertThat(seen.map { it.playerState }).contains(PlayerState.PAUSED)
    }

    @Test fun `a pause from Stash stays one`() {
        playing("A")
        remote.pause()
        scope.advanceTimeBy(5_000)
        assertThat(tidal.calls).containsExactly("pause")
        assertThat(remote.status.playerState).isEqualTo(PlayerState.PAUSED)
    }

    @Test fun `the account starts playing on another device`() {
        playing("A")
        scope.advanceTimeBy(20_000)
        // As on the phone: no pause, the session just says it holds nothing.
        repeat(2) { tidal.set(tidal.now!!.copy(state = TidalNow.State.STOPPED, positionMs = 20_000, positionAtMs = clock)) }
        assertThat(stops).isEqualTo(1)
        assertThat(remote.status.playerState).isEqualTo(PlayerState.PAUSED)
        remote.play()
        scope.runCurrent()
        assertThat(tidal.calls).containsExactly("song A")
        assertThat(remote.status.positionMs).isEqualTo(20_000)
    }

    @Test fun `with nothing next Tidal is stopped before it plays a pick of its own`() {
        playing("A")
        scope.advanceTimeBy(LENGTH - 299)
        scope.runCurrent()
        assertThat(tidal.calls).containsExactly("pause")
        assertThat(remote.status.idleReason).isEqualTo(IdleReason.FINISHED)
    }

    @Test fun `another song than the one asked for is stopped and fails`() {
        remote.load(media("A"), 0, autoplay = true)
        scope.runCurrent()
        tidal.starts("Something else")
        assertThat(tidal.calls).containsExactly("song A", "pause").inOrder()
        assertThat(remote.status.idleReason).isEqualTo(IdleReason.ERROR)
        assertThat(outcomes).containsExactly("A OTHER_SONG")
    }

    @Test fun `a song that never starts fails`() {
        remote.load(media("A"), 5_000, autoplay = true)
        scope.advanceTimeBy(6_001)
        assertThat(remote.status.idleReason).isEqualTo(IdleReason.ERROR)
        assertThat(remote.status.positionMs).isEqualTo(5_000)
        assertThat(outcomes).containsExactly("A NOTHING")
    }

    @Test fun `without the app the song fails`() {
        tidal.opens = false
        remote.load(media("A"), 0, autoplay = true)
        scope.runCurrent()
        assertThat(outcomes).containsExactly("A NO_APP")
    }

    @Test fun `a next song Tidal hasn't got fails as that song`() {
        playing("A")
        remote.setNext(media("B"))
        scope.advanceTimeBy(LENGTH - 999)
        scope.runCurrent()
        scope.advanceTimeBy(1_500)
        tidal.starts("Tidal's own pick")
        assertThat(outcomes).containsExactly("A PLAYING") // ours may still come
        scope.advanceTimeBy(600)
        scope.runCurrent()
        // It didn't: asked once more, and Tidal answers with another song again.
        assertThat(tidal.calls.count { it == "song B" }).isEqualTo(2)
        assertThat(outcomes).containsExactly("A PLAYING")
        scope.advanceTimeBy(500)
        tidal.starts("Not B either")
        assertThat(outcomes).containsExactly("A PLAYING", "B OTHER_SONG").inOrder()
        assertThat(remote.status.contentId).isEqualTo("B#1")
        assertThat(remote.status.idleReason).isEqualTo(IdleReason.ERROR)
        assertThat(tidal.calls.last()).isEqualTo("pause")
    }

    @Test fun `a song picked in Tidal is left alone, and play here asks for ours again`() {
        playing("A")
        scope.advanceTimeBy(30_000)
        tidal.set(tidal.now!!.copy(positionMs = 30_000, positionAtMs = clock))
        tidal.starts("Picked there")
        assertThat(tidal.calls).isEmpty()
        assertThat(remote.status.playerState).isEqualTo(PlayerState.PAUSED)
        assertThat(remote.status.positionMs).isEqualTo(30_000)
        remote.play()
        scope.runCurrent()
        assertThat(tidal.calls).containsExactly("song A")
        tidal.starts("A")
        assertThat(tidal.calls.last()).isEqualTo("seek 30000")
    }

    @Test fun `Tidal's own pick after a song that ended early counts as the end`() {
        playing("A")
        tidal.set(tidal.now!!.copy(positionMs = LENGTH - 2_000, positionAtMs = clock))
        tidal.starts("Tidal's own pick")
        assertThat(remote.status.idleReason).isEqualTo(IdleReason.FINISHED)
        assertThat(tidal.calls.last()).isEqualTo("pause")
    }

    @Test fun `the same song again is heard from its start`() {
        playing("A")
        tidal.set(tidal.now!!.copy(positionMs = 100_000, positionAtMs = clock))
        remote.load(media("A", 2), 0, autoplay = true)
        scope.runCurrent()
        assertThat(remote.status.playerState).isEqualTo(PlayerState.LOADING)
        scope.advanceTimeBy(400)
        tidal.starts("A")
        assertThat(remote.status.contentId).isEqualTo("A#2")
        assertThat(remote.status.playerState).isEqualTo(PlayerState.PLAYING)
    }

    @Test fun `a paused start asks Tidal for nothing until play`() {
        remote.load(media("A"), 20_000, autoplay = false)
        scope.runCurrent()
        assertThat(tidal.calls).isEmpty()
        assertThat(remote.status.playerState).isEqualTo(PlayerState.PAUSED)
        assertThat(remote.status.positionMs).isEqualTo(20_000)
        remote.play()
        scope.runCurrent()
        assertThat(tidal.calls).containsExactly("song A")
    }

    @Test fun `a pause before the song is heard stops it when it starts`() {
        remote.load(media("A"), 0, autoplay = true)
        scope.runCurrent()
        remote.pause()
        scope.advanceTimeBy(400)
        tidal.starts("A")
        assertThat(tidal.now!!.state).isEqualTo(TidalNow.State.PAUSED)
        assertThat(remote.status.playerState).isEqualTo(PlayerState.PAUSED)
    }

    @Test fun `a closed Tidal app is started again where it was`() {
        playing("A")
        scope.advanceTimeBy(40_000) // Tidal told only the song's start
        tidal.set(null)
        scope.runCurrent()
        assertThat(tidal.calls).containsExactly("song A")
        assertThat(remote.status.positionMs).isEqualTo(40_000)
        tidal.starts("A")
        assertThat(tidal.calls.last()).isEqualTo("seek 40000")
    }

    @Test fun `a song's running position is not news, a pause there is`() {
        playing("A")
        scope.advanceTimeBy(5_000)
        seen.clear()
        repeat(50) {
            scope.advanceTimeBy(30)
            tidal.set(tidal.now!!.copy(positionMs = tidal.now!!.positionAt(clock), positionAtMs = clock))
        }
        assertThat(seen).isEmpty()
        tidal.set(tidal.now!!.copy(state = TidalNow.State.PAUSED))
        assertThat(seen.map { it.playerState }).containsExactly(PlayerState.PAUSED)
    }

    private fun askedAhead(title: String) {
        remote.setNext(media(title))
        scope.advanceTimeBy(LENGTH - 999)
        scope.runCurrent()
        assertThat(tidal.calls).containsExactly("song $title")
    }

    @Test fun `Tidal stopping the song before while it looks for the next one is no pause`() {
        playing("A")
        askedAhead("B")
        seen.clear()
        tidal.set(tidal.now!!.copy(state = TidalNow.State.PAUSED, positionMs = -1, positionAtMs = clock))
        assertThat(remote.status.playerState).isEqualTo(PlayerState.BUFFERING)
        assertThat(seen.map { it.playerState }).doesNotContain(PlayerState.PAUSED)
        scope.advanceTimeBy(400)
        tidal.starts("B")
        assertThat(remote.status.contentId).isEqualTo("B#1")
        assertThat(remote.status.playerState).isEqualTo(PlayerState.PLAYING)
    }

    @Test fun `Tidal's own pick for the song that ended, before ours, is waited out`() {
        playing("A")
        askedAhead("B")
        scope.advanceTimeBy(700)
        tidal.starts("Tidal's own pick")
        scope.advanceTimeBy(300)
        tidal.starts("B")
        scope.advanceTimeBy(3_000)
        assertThat(outcomes).containsExactly("A PLAYING", "B PLAYING").inOrder()
        assertThat(remote.status.contentId).isEqualTo("B#1")
        assertThat(remote.status.playerState).isEqualTo(PlayerState.PLAYING)
    }

    @Test fun `Tidal's own pick in place of ours is answered by asking again`() {
        playing("A")
        askedAhead("B")
        scope.advanceTimeBy(900)
        tidal.starts("Tidal's own pick")
        scope.advanceTimeBy(1_200)
        scope.runCurrent()
        assertThat(tidal.calls).containsExactly("song B", "song B")
        assertThat(remote.status.contentId).isEqualTo("A#1")
        scope.advanceTimeBy(400)
        tidal.starts("B")
        assertThat(outcomes).containsExactly("A PLAYING", "B PLAYING").inOrder()
        assertThat(remote.status.contentId).isEqualTo("B#1")
        assertThat(remote.status.playerState).isEqualTo(PlayerState.PLAYING)
        assertThat(tidal.calls).doesNotContain("pause")
    }

    @Test fun `while it is being asked for again, Tidal's own pick isn't taken for the user's`() {
        playing("A")
        askedAhead("B")
        scope.advanceTimeBy(900)
        tidal.starts("Tidal's own pick")
        tidal.openMs = 50
        scope.advanceTimeBy(1_110) // the wait is over and the second request is on its way
        tidal.set(tidal.now!!.copy(positionMs = 1_100, positionAtMs = clock))
        // Neither handed to the user (paused) nor taken for the end of the song before (finished, and paused in Tidal).
        assertThat(remote.status.idleReason).isEqualTo(IdleReason.NONE)
        assertThat(remote.status.playerState).isNotEqualTo(PlayerState.PAUSED)
        assertThat(tidal.calls).doesNotContain("pause")
        scope.advanceTimeBy(400)
        tidal.starts("B")
        assertThat(remote.status.contentId).isEqualTo("B#1")
        assertThat(remote.status.playerState).isEqualTo(PlayerState.PLAYING)
    }

    @Test fun `asked again and Tidal plays nothing of ours, the song fails once the wait is over`() {
        playing("A")
        askedAhead("B")
        scope.advanceTimeBy(900)
        tidal.starts("Tidal's own pick")
        scope.advanceTimeBy(1_200)
        scope.runCurrent()
        scope.advanceTimeBy(6_001)
        assertThat(outcomes).containsExactly("A PLAYING", "B NOTHING").inOrder()
        assertThat(remote.status.idleReason).isEqualTo(IdleReason.ERROR)
        assertThat(tidal.calls.last()).isEqualTo("pause")
    }

    @Test fun `Tidal's own pick right after ours started is answered by asking again`() {
        playing("A")
        askedAhead("B")
        scope.advanceTimeBy(800)
        tidal.starts("B")
        scope.advanceTimeBy(900)
        tidal.calls.clear()
        tidal.starts("Tidal's own pick")
        scope.runCurrent()
        assertThat(tidal.calls).containsExactly("song B")
        scope.advanceTimeBy(500)
        tidal.starts("B")
        assertThat(remote.status.contentId).isEqualTo("B#1")
        assertThat(remote.status.playerState).isEqualTo(PlayerState.PLAYING)
    }

    @Test fun `a song Tidal starts late, after Stash gave up on it, is stopped there`() {
        remote.load(media("A"), 0, autoplay = true)
        scope.advanceTimeBy(6_001)
        assertThat(outcomes).containsExactly("A NOTHING")
        remote.dispose()
        assertThat(tidal.calls).doesNotContain("close")
        scope.advanceTimeBy(12_000)
        tidal.starts("A")
        assertThat(tidal.now!!.state).isEqualTo(TidalNow.State.PAUSED)
        assertThat(tidal.calls.last()).isEqualTo("close")
    }

    @Test fun `with nothing late to watch for, Tidal is let go at once`() {
        playing("A")
        remote.dispose()
        assertThat(tidal.calls.last()).isEqualTo("close")
    }

    private companion object {
        const val LENGTH = 200_000L
    }
}
