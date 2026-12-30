package com.stash.core.media.equalizer

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.library.SongVolumeStore
import com.stash.core.data.repository.MusicRepository
import com.stash.core.media.tuning.SongStreams
import com.stash.core.model.Track
import com.stash.core.model.scannedTrackId
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

/** A song's own volume between the slider, the store and the two players of a crossfade. */
@OptIn(ExperimentalCoroutinesApi::class)
class SongVolumesTest {
    private val dispatcher = StandardTestDispatcher()
    private val kept = MutableStateFlow<Map<Long, Int>>(emptyMap())
    private val store = mockk<SongVolumeStore>(relaxed = true).also { every { it.all } returns kept }
    private val library = mockk<MusicRepository>(relaxed = true).also {
        coEvery { it.ensureTrackPersisted(any()) } answers { firstArg<Track>().id }
    }

    @Before fun setUp() = Dispatchers.setMain(dispatcher)

    @After fun tearDown() = Dispatchers.resetMain()

    private fun song(id: Long) = Track(id = id, title = "Song $id", artist = "Mira")

    private fun SongStreams.play(id: Long?, fresh: Boolean = true) {
        val offset = if (fresh) 1_000L else 181_000L
        onStreamRead(offset, id?.toString(), fresh = fresh, songId = id)
        onOutputStream(offset)
        onBuffer()
    }

    @Test fun `it is heard at once, before it is kept, and kept in whole dB`() = runTest(dispatcher) {
        val volumes = SongVolumes(store, library)
        advanceUntilIdle()
        volumes.set(song(7), 3.4f)
        assertThat(volumes.given.value.of(7)).isEqualTo(3f)
        coVerify(exactly = 0) { store.set(any(), any()) }
        advanceUntilIdle()
        coVerify(exactly = 1) { store.set(7, 3) }
        // The same again is nothing new.
        volumes.set(song(7), 2.8f)
        advanceUntilIdle()
        coVerify(exactly = 1) { store.set(7, 3) }
    }

    @Test fun `a drag keeps where it ends, and what the store says meanwhile doesn't pull it back`() = runTest(dispatcher) {
        kept.value = mapOf(7L to -2)
        val volumes = SongVolumes(store, library)
        advanceUntilIdle()
        for (db in -1..6) volumes.set(song(7), db.toFloat())
        kept.value = mapOf(7L to -2, 9L to 1) // the store, from before the drag, for another song's sake
        advanceUntilIdle()
        assertThat(volumes.given.value.of(7)).isEqualTo(6f)
        assertThat(volumes.given.value.of(9)).isEqualTo(1f)
        coVerify(exactly = 1) { store.set(7, any()) }
        coVerify { store.set(7, 6) }
        // Kept: from here on the store's word counts again (a merge, say).
        kept.value = mapOf(7L to 6)
        advanceUntilIdle()
        kept.value = mapOf(7L to 1)
        advanceUntilIdle()
        assertThat(volumes.given.value.of(7)).isEqualTo(1f)
    }

    @Test fun `a stream gets its row to keep it by, an All Songs file has its own number`() = runTest(dispatcher) {
        val stream = song(-12345)
        coEvery { library.ensureTrackPersisted(stream) } returns 42L
        val volumes = SongVolumes(store, library)
        volumes.set(stream, 5f)
        volumes.set(song(scannedTrackId(3)), -5f)
        volumes.set(song(0), 5f)
        advanceUntilIdle()
        coVerify { store.set(42, 5) }
        coVerify { store.set(scannedTrackId(3), -5) }
        coVerify(exactly = 2) { store.set(any(), any()) }
        assertThat(volumes.given.value.of(stream.id)).isEqualTo(5f)
    }

    @Test fun `where it can't be kept it still plays, and the next one is kept`() = runTest(dispatcher) {
        coEvery { store.set(7, any()) } throws IOException("full")
        val volumes = SongVolumes(store, library)
        volumes.set(song(7), 5f)
        advanceUntilIdle()
        assertThat(volumes.given.value.of(7)).isEqualTo(5f)
        volumes.set(song(8), 2f)
        advanceUntilIdle()
        coVerify { store.set(8, 2) }
    }

    @Test fun `each player hears the song its own frames belong to`() = runTest(dispatcher) {
        kept.value = mapOf(1L to 6, 2L to -4)
        val volumes = SongVolumes(store, library)
        advanceUntilIdle()
        val outgoing = SongStreams().apply { play(1) }
        val incoming = SongStreams().apply { play(2) }
        val a = volumes.onStream(outgoing) { false }
        val b = volumes.onStream(incoming) { false }
        assertThat(a.db()).isEqualTo(6f)
        assertThat(b.db()).isEqualTo(-4f)
        assertThat(b.anyRaised()).isTrue() // the other song's
        val before = b.serial()
        incoming.play(3, fresh = false)
        assertThat(b.serial()).isNotEqualTo(before)
        assertThat(b.db()).isEqualTo(0f)
        volumes.set(song(3), 2f)
        assertThat(b.db()).isEqualTo(2f)
        incoming.play(null, fresh = false)
        assertThat(b.db()).isEqualTo(0f)
    }

    @Test fun `a DAC kept bit-perfect gets no song's volume`() = runTest(dispatcher) {
        kept.value = mapOf(1L to 6)
        val volumes = SongVolumes(store, library)
        advanceUntilIdle()
        var untouched = true
        val own = volumes.onStream(SongStreams().apply { play(1) }) { untouched }
        assertThat(own.db()).isEqualTo(0f)
        assertThat(own.anyRaised()).isFalse()
        untouched = false
        assertThat(own.db()).isEqualTo(6f)
        assertThat(own.anyRaised()).isTrue()
    }

    @Test fun `it says what the song that plays was given`() = runTest(dispatcher) {
        kept.value = mapOf(1L to 6)
        val volumes = SongVolumes(store, library)
        volumes.nowPlays(1)
        advanceUntilIdle()
        assertThat(volumes.playing.value).isEqualTo(6f)
        volumes.nowPlays(2)
        advanceUntilIdle()
        assertThat(volumes.playing.value).isEqualTo(0f)
        volumes.nowPlays(null)
        advanceUntilIdle()
        assertThat(volumes.playing.value).isEqualTo(0f)
    }
}
