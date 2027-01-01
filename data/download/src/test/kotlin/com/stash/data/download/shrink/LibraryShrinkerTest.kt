package com.stash.data.download.shrink

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.ShrinkableTrack
import com.stash.core.data.db.dao.TrackDao
import com.stash.data.download.files.LibraryRewriteGate
import com.stash.data.download.lossless.LosslessQualityTier
import com.stash.data.download.lossless.LosslessSourcePreferences
import com.stash.data.download.shrink.SongShrinker.Outcome
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The run: one song at a time, kept over pauses and restarts. (Robolectric for the store's AtomicFile.) */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class LibraryShrinkerTest {
    @get:Rule val tmp = TemporaryFolder()

    private val store by lazy { ShrinkRunStore(tmp.root.resolve("run.json")) }
    private val gate = LibraryRewriteGate()
    private val prefs = mockk<LosslessSourcePreferences>(relaxed = true)

    /** What each song comes to, in the order it is asked; Shrunk by 10 bytes when nothing is said. */
    private val outcomes = HashMap<Long, MutableList<Outcome>>()
    private val asked = ArrayList<Long>()
    private var onAsk: suspend (Long) -> Unit = {}
    private val songs = mockk<SongShrinker> {
        coEvery { shrink(any(), any(), any()) } coAnswers {
            val id = firstArg<Long>()
            asked += id
            onAsk(id)
            val outcome = outcomes[id]?.removeFirstOrNull() ?: Outcome.Shrunk(10)
            if (outcome is Outcome.Shrunk) thirdArg<suspend (Long) -> Unit>()(outcome.freedBytes)
            outcome
        }
    }

    private class Work : ShrinkWork(mockk()) {
        val calls = ArrayList<String>()
        var alive = false
        override fun start() { calls += "start"; alive = true }
        override fun stop() { calls += "stop"; alive = false }
        override suspend fun isAlive() = alive
        override fun startNew() { calls += "new" }
    }

    private val work = Work()

    private fun TestScope.shrinker() = LibraryShrinker(mockk<TrackDao>(relaxed = true), songs, store, gate, prefs, work, backgroundScope)

    private fun plan(vararg ids: Long) = ShrinkPlan(
        ShrinkLevel.KHZ_48, ids.map { ShrinkableTrack(it, "Song $it", "", "", null, null, "/$it", 100, 1, 96_000, 24, null) }, 1_000, 500,
    )

    @Test fun `it goes through the songs and says what came back`() = runTest {
        val shrinker = shrinker()
        outcomes[2] = mutableListOf(Outcome.Kept)
        outcomes[3] = mutableListOf(Outcome.Failed("broken"))
        shrinker.start(plan(1, 2, 3, 4), libraryBytes = 9_999)
        assertThat(work.calls).containsExactly("start")

        val seen = ArrayList<Int>()
        shrinker.work { seen += it.done }

        assertThat(asked).containsExactly(1L, 2L, 3L, 4L).inOrder()
        assertThat(seen).containsExactly(0, 0, 1, 2, 3).inOrder()
        val run = shrinker.run.value!!
        assertThat(run.phase).isEqualTo(ShrinkRun.Phase.DONE)
        assertThat(run.shrunk).isEqualTo(2)
        assertThat(run.left).containsExactly(2L, 3L)
        assertThat(run.freedBytes).isEqualTo(20)
        assertThat(run.libraryBytes).isEqualTo(9_999)
        assertThat(gate.heldBy).isNull()
        assertThat(shrinker.now.value).isNull()

        shrinker.putAway()
        assertThat(shrinker.run.value).isNull()
        assertThat(store.load()).isNull()
    }

    @Test fun `a song that was playing gets a second turn at the end`() = runTest {
        val shrinker = shrinker()
        outcomes[1] = mutableListOf(Outcome.InUse, Outcome.Shrunk(10))
        outcomes[2] = mutableListOf(Outcome.InUse, Outcome.InUse)
        shrinker.start(plan(1, 2, 3), 0)
        shrinker.work {}

        assertThat(asked).containsExactly(1L, 2L, 3L, 1L, 2L).inOrder()
        val run = shrinker.run.value!!
        assertThat(run.phase).isEqualTo(ShrinkRun.Phase.DONE)
        assertThat(run.left).containsExactly(2L)
        assertThat(run.shrunk).isEqualTo(2)
        assertThat(run.freedBytes).isEqualTo(20)
    }

    @Test fun `without room it ends there and says so`() = runTest {
        val shrinker = shrinker()
        outcomes[2] = mutableListOf(Outcome.NoRoom)
        shrinker.start(plan(1, 2, 3), 0)
        shrinker.work {}

        assertThat(asked).containsExactly(1L, 2L).inOrder()
        assertThat(shrinker.run.value!!.phase).isEqualTo(ShrinkRun.Phase.DONE)
        assertThat(shrinker.run.value!!.noRoom).isTrue()
        assertThat(shrinker.run.value!!.shrunk).isEqualTo(1)
    }

    @Test fun `paused halfway, it goes on with the song it was at`() = runTest {
        val shrinker = shrinker()
        shrinker.start(plan(1, 2, 3), 0)
        val never = CompletableDeferred<Unit>()
        onAsk = { if (it == 2L) never.await() }
        val worker = launch { shrinker.work {} }
        shrinker.now.first { it == 2L } // not runCurrent: the run is saved on a real thread after each song
        assertThat(gate.heldBy).isEqualTo(LibraryShrinker.OWNER)

        shrinker.pause()
        worker.cancelAndJoin() // what stopping the work does
        assertThat(shrinker.run.value!!.phase).isEqualTo(ShrinkRun.Phase.PAUSED)
        assertThat(shrinker.run.value!!.done).isEqualTo(1)
        assertThat(gate.heldBy).isNull()

        onAsk = {}
        shrinker.carryOn()
        assertThat(work.calls).containsExactly("start", "stop", "start").inOrder()
        shrinker.work {}
        assertThat(asked).containsExactly(1L, 2L, 2L, 3L).inOrder()
        assertThat(shrinker.run.value!!.shrunk).isEqualTo(3)
    }

    @Test fun `stopped, it is over with what it did`() = runTest {
        val shrinker = shrinker()
        shrinker.start(plan(1, 2, 3), 0)
        onAsk = { if (it == 2L) shrinker.stop() }
        outcomes[2] = mutableListOf(Outcome.Kept)
        shrinker.work {}

        assertThat(asked).containsExactly(1L, 2L).inOrder()
        assertThat(shrinker.run.value!!.phase).isEqualTo(ShrinkRun.Phase.DONE)
        assertThat(shrinker.run.value!!.shrunk).isEqualTo(1)
        shrinker.work {}
        assertThat(asked).hasSize(2)
    }

    @Test fun `after a restart it is where it was, and paused when its worker is gone`() = runTest {
        val first = shrinker()
        first.start(plan(1, 2, 3), 77)
        onAsk = { if (it == 3L) first.pause() }
        outcomes[3] = mutableListOf(Outcome.InUse)
        first.work {}
        val left = first.run.value!!
        assertThat(left.phase).isEqualTo(ShrinkRun.Phase.PAUSED)
        assertThat(shrinker().apply { load() }.run.value).isEqualTo(left)

        store.save(left.copy(phase = ShrinkRun.Phase.RUNNING))
        work.alive = true
        assertThat(shrinker().apply { load() }.run.value!!.phase).isEqualTo(ShrinkRun.Phase.RUNNING)
        work.alive = false
        assertThat(shrinker().apply { load() }.run.value!!.phase).isEqualTo(ShrinkRun.Phase.PAUSED)
    }

    @Test fun `the notification's Pause pauses it, and Android's own stop does not`() = runTest {
        val shrinker = shrinker()
        shrinker.start(plan(1), 0)
        shrinker.onStopped() // work.alive: Android will start it again
        advanceTimeBy(1_000)
        runCurrent()
        assertThat(shrinker.run.value!!.phase).isEqualTo(ShrinkRun.Phase.RUNNING)

        work.alive = false
        shrinker.onStopped()
        advanceTimeBy(1_000)
        runCurrent()
        assertThat(shrinker.run.value!!.phase).isEqualTo(ShrinkRun.Phase.PAUSED)
    }

    @Test fun `it waits for a pass that moves the library`() = runTest {
        val shrinker = shrinker()
        gate.tryAcquire("Move library")
        shrinker.start(plan(1), 0)
        val worker = launch { shrinker.work {} }
        advanceTimeBy(10_000)
        assertThat(asked).isEmpty()

        gate.release("Move library")
        advanceTimeBy(2_000)
        worker.join()
        assertThat(asked).containsExactly(1L)
    }

    @Test fun `a second run can't start over one that isn't finished`() = runTest {
        val shrinker = shrinker()
        shrinker.start(plan(1, 2), 0)
        shrinker.pause()
        shrinker.start(plan(3), 0)
        assertThat(shrinker.run.value!!.songs).containsExactly(1L, 2L).inOrder()
        shrinker.stop()
        shrinker.start(plan(3), 0)
        assertThat(shrinker.run.value!!.songs).containsExactly(3L)
        shrinker.stop()
        shrinker.start(plan(), 0)
        assertThat(shrinker.run.value!!.songs).containsExactly(3L)
    }

    @Test fun `new downloads follow through FLAC quality, or are made small once they are here`() = runTest {
        val shrinker = shrinker()
        shrinker.useForNewDownloads(ShrinkLevel.KHZ_48)
        coVerify { prefs.setQualityTier(LosslessQualityTier.HI_RES_48) }
        shrinker.useForNewDownloads(ShrinkLevel.OPUS)
        coVerify { prefs.setSmallerDownloads("OPUS", any()) }
    }

    @Test fun `a file that can't be read back is no run`() = runTest {
        tmp.root.resolve("run.json").writeText("{ half a run")
        assertThat(store.load()).isNull()
    }
}
