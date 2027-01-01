package com.stash.data.download.shrink

import androidx.work.ListenableWorker.Result
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.sync.DownloadSlots
import com.stash.data.download.files.LibraryRewriteGate
import com.stash.data.download.files.LibrarySizeHolder
import com.stash.data.download.lossless.LosslessSourcePreferences
import com.stash.data.download.lossless.LosslessSourcePreferences.SmallerDownloads
import com.stash.data.download.shrink.SongShrinker.Outcome
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** New downloads that are made smaller once they are in the library, and what starts that. */
class ShrinkNewSongsWorkerTest {
    private val chosen = MutableStateFlow<SmallerDownloads?>(SmallerDownloads("OPUS", since = 500))
    private val prefs = mockk<LosslessSourcePreferences> { every { smallerDownloads } returns chosen }
    private val run = MutableStateFlow<ShrinkRun?>(null)
    private val library = mockk<LibraryShrinker> { every { run } returns this@ShrinkNewSongsWorkerTest.run }
    private val sizes = mockk<LibrarySizeHolder>(relaxed = true)
    private val slots = DownloadSlots()
    private val gate = LibraryRewriteGate()

    /** The songs that came since, as the library lists them, and how each one's conversion ends. */
    private val new = linkedMapOf<Long, Outcome>()
    private val made = mutableListOf<Pair<Long, ShrinkLevel>>()
    private val dao = mockk<TrackDao>(relaxed = true) { coEvery { getNewToShrink(500) } answers { new.keys.toList() } }
    private val songs = mockk<SongShrinker> {
        coEvery { shrink(any(), any(), any()) } answers {
            val id = firstArg<Long>()
            made += id to secondArg()
            new.getValue(id).also { if (it is Outcome.Shrunk) new -= id }
        }
    }

    private suspend fun work() =
        ShrinkNewSongsWorker(mockk(relaxed = true), mockk(relaxed = true), prefs, dao, songs, library, slots, gate, sizes).doWork()

    @Test fun `every new song is made what was chosen, and Storage used is counted again`() = runTest {
        new[1] = SHRUNK
        new[2] = SHRUNK
        assertThat(work()).isEqualTo(Result.success())
        assertThat(made).containsExactly(1L to ShrinkLevel.OPUS, 2L to ShrinkLevel.OPUS).inOrder()
        verify { sizes.refresh() }
        assertThat(gate.heldBy).isNull()
    }

    @Test fun `it waits while songs download, while a library run works, and while another pass rewrites files`() = runTest {
        new[1] = SHRUNK
        slots.permits.acquire()
        assertThat(work()).isEqualTo(Result.retry())
        slots.permits.release()
        run.value = mockk { every { phase } returns ShrinkRun.Phase.RUNNING }
        assertThat(work()).isEqualTo(Result.retry())
        run.value = null
        gate.tryAcquire("another pass")
        assertThat(work()).isEqualTo(Result.retry())
        assertThat(gate.heldBy).isEqualTo("another pass")
        assertThat(made).isEmpty()
    }

    @Test fun `a song that is playing gets another turn, and the rest don't wait for it`() = runTest {
        new[1] = Outcome.InUse
        new[2] = SHRUNK
        assertThat(work()).isEqualTo(Result.retry())
        assertThat(made.map { it.first }).containsExactly(1L, 2L).inOrder()
    }

    @Test fun `a song that can't be converted stays as it came and isn't tried for ever`() = runTest {
        new[1] = Outcome.Failed("not a FLAC inside")
        new[2] = Outcome.Kept
        new[3] = SHRUNK
        assertThat(work()).isEqualTo(Result.success())
        assertThat(made.map { it.first }).containsExactly(1L, 2L, 3L).inOrder()
        coVerify(exactly = 1) { dao.setShrunkTo(1, TrackEntity.SHRUNK_KEEP_FULL) }
    }

    @Test fun `a full phone ends it`() = runTest {
        new[1] = Outcome.NoRoom
        new[2] = SHRUNK
        assertThat(work()).isEqualTo(Result.success())
        assertThat(made.map { it.first }).containsExactly(1L)
    }

    @Test fun `switched off meanwhile, nothing is touched`() = runTest {
        new[1] = SHRUNK
        chosen.value = null
        assertThat(work()).isEqualTo(Result.success())
        chosen.value = SmallerDownloads("A level of a later version", since = 500)
        assertThat(work()).isEqualTo(Result.success())
        assertThat(made).isEmpty()
    }

    @Test fun `only a FLAC that came in with a level chosen starts it`() = runTest {
        val work = mockk<ShrinkWork>(relaxed = true)
        val subject = ShrinkNewSongs(prefs, work)
        subject.onSaved("opus")
        verify(exactly = 0) { work.startNew() }
        subject.onSaved("flac")
        verify(exactly = 1) { work.startNew() }
        chosen.value = null
        subject.onSaved("flac")
        verify(exactly = 1) { work.startNew() }
    }

    private companion object {
        val SHRUNK = Outcome.Shrunk(freedBytes = 1)
    }
}
