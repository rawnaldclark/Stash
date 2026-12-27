package com.stash.feature.library.mixbuilder

import androidx.work.WorkInfo.State
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.StashMixRecipeDao
import com.stash.core.data.db.entity.StashMixRecipeEntity
import com.stash.core.data.repository.MusicRepository
import com.stash.core.media.PlayerRepository
import com.stash.core.model.PlaybackSource
import com.stash.core.model.PlayerState
import com.stash.core.model.Track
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
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verifyBlocking

/** A mix just made: it plays with its first songs, and what is found joins the queue while the mix is what plays. */
@OptIn(ExperimentalCoroutinesApi::class)
class MixMakingTest {

    private val dispatcher = StandardTestDispatcher()
    private val recipes = MutableStateFlow(listOf(StashMixRecipeEntity(id = 1, name = "Jazz Mix")))
    private val songs = MutableStateFlow(listOf(song(1), song(2)))
    private val playing = MutableStateFlow(PlayerState())
    private val filling = MutableStateFlow(Filling.Looking)
    private var unreadable = false
    private val player = mock<PlayerRepository> { on { playerState } doReturn playing }

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private fun making(): MixMaking {
        val dao = mock<StashMixRecipeDao> {
            on { observeAll() } doReturn recipes
            onBlocking { findsOf(1) } doAnswer { if (unreadable) error("the library can't be read") else listOf(3L, 4L) }
        }
        val music = mock<MusicRepository> { on { getTracksByPlaylist(9) } doReturn songs }
        val works = mock<MixWorks> { on { filling(1) } doReturn filling }
        return MixMaking(dao, music, player, works)
    }

    private val mix = MadeMix(recipeId = 1, name = "Jazz Mix", moods = emptyList(), length = 4)
    private val ofTheMix = PlaybackSource.Playlist(9, "Jazz Mix")

    @Test fun `it plays once its playlist has songs, and later finds join the queue`() = runTest {
        val making = making()
        making.follow(mix)
        advanceUntilIdle()
        assertThat(making.made.value!!.songs).isEmpty()
        verifyBlocking(player, never()) { setQueue(any(), any(), any()) }

        recipes.value = listOf(recipes.value.first().copy(playlistId = 9))
        advanceUntilIdle()
        verifyBlocking(player) { setQueue(listOf(song(1), song(2)), 0, ofTheMix) }
        assertThat(making.made.value!!.songs.map { it.isNew }).containsExactly(false, false)

        playing.value = PlayerState(currentTrack = song(1), playWhenReady = true, source = ofTheMix)
        // A find comes in on top of the playlist; the record and the queue take it last.
        songs.value = listOf(song(3), song(1), song(2))
        advanceUntilIdle()
        verifyBlocking(player) { addToQueue(listOf(song(3))) }
        val made = making.made.value!!
        assertThat(made.songs.map { it.id }).containsExactly(1L, 2L, 3L).inOrder()
        assertThat(made.songs.last().isNew).isTrue()
        assertThat(made.fresh).isEqualTo(1)
        assertThat(made.playing).isTrue()
        assertThat(made.now).isEqualTo("t1")
    }

    @Test fun `their own songs that come last, for places nothing was found for, are not called new`() = runTest {
        recipes.value = listOf(recipes.value.first().copy(playlistId = 9))
        val making = making()
        making.follow(mix)
        advanceUntilIdle()
        songs.value = listOf(song(3), song(1), song(2), song(8))
        advanceUntilIdle()
        val made = making.made.value!!
        assertThat(made.songs.filter { it.isNew }.map { it.id }).containsExactly(3L)
        assertThat(made.songs.map { it.id }).containsExactly(1L, 2L, 3L, 8L).inOrder()
        assertThat(made.fresh).isEqualTo(1)
    }

    @Test fun `when it can't be read which songs are new, the mix shows and plays all the same`() = runTest {
        unreadable = true
        recipes.value = listOf(recipes.value.first().copy(playlistId = 9))
        val making = making()
        making.follow(mix)
        advanceUntilIdle()
        assertThat(making.made.value!!.songs.map { it.id }).containsExactly(1L, 2L).inOrder()
        verifyBlocking(player) { setQueue(listOf(song(1), song(2)), 0, ofTheMix) }
    }

    @Test fun `a whole mix says how long it is, and one that found too few says so`() {
        val three = listOf(1L, 2L, 3L).map { MadeSong(it, "t$it", "a$it", null, isNew = it == 3L) }
        assertThat(madeWords(mix.copy(songs = three, done = true, length = 3))).isEqualTo("3 songs · 1 new to you · refreshes on its own")
        assertThat(madeWords(mix.copy(songs = three, done = true, length = 15))).isEqualTo("All 3 that fit, of 15 · 1 new to you · refreshes on its own")
        assertThat(madeWords(mix.copy(songs = three, length = 15))).isEqualTo("3 of 15 songs in")
    }

    @Test fun `once something else was put on, nothing is added to that queue`() = runTest {
        recipes.value = listOf(recipes.value.first().copy(playlistId = 9))
        val making = making()
        making.follow(mix)
        advanceUntilIdle()
        playing.value = PlayerState(currentTrack = song(1), playWhenReady = true, source = ofTheMix)
        advanceUntilIdle()
        playing.value = PlayerState(currentTrack = song(50), playWhenReady = true, source = PlaybackSource.Playlist(77, "Other"))
        advanceUntilIdle()

        songs.value = songs.value + song(3)
        advanceUntilIdle()
        verifyBlocking(player, never()) { addToQueue(any<List<Track>>()) }
        assertThat(making.made.value!!.songs).hasSize(3) // the page still shows it
        assertThat(making.made.value!!.current).isFalse()
        verifyBlocking(player, times(1)) { setQueue(any(), any(), any()) } // and nothing takes the music over again
    }

    @Test fun `once it is whole, a later refresh of the mix leaves the queue alone`() = runTest {
        recipes.value = listOf(recipes.value.first().copy(playlistId = 9))
        val making = making()
        making.follow(mix)
        advanceUntilIdle()
        playing.value = PlayerState(currentTrack = song(1), playWhenReady = true, source = ofTheMix)
        filling.value = Filling.Over
        advanceUntilIdle()
        // The next day, while it plays: other songs, and the search for new ones runs again.
        filling.value = Filling.Looking
        songs.value = listOf(song(7), song(8))
        advanceUntilIdle()
        verifyBlocking(player, never()) { addToQueue(any<List<Track>>()) }
        assertThat(making.made.value!!.songs.map { it.id }).containsExactly(7L, 8L).inOrder()
    }

    @Test fun `a mix that was changed plays its new songs, not the ones it had`() = runTest {
        recipes.value = listOf(recipes.value.first().copy(playlistId = 9, lastRefreshedAt = 5))
        val making = making()
        making.follow(mix, since = 5)
        advanceUntilIdle()
        verifyBlocking(player, never()) { setQueue(any(), any(), any()) }
        assertThat(making.made.value!!.songs).isEmpty()

        songs.value = listOf(song(7), song(8))
        recipes.value = listOf(recipes.value.first().copy(lastRefreshedAt = 6))
        advanceUntilIdle()
        verifyBlocking(player) { setQueue(listOf(song(7), song(8)), 0, ofTheMix) }
        verifyBlocking(player, never()) { addToQueue(any<List<Track>>()) }
    }

    @Test fun `it is whole a moment after the last work ends`() = runTest {
        recipes.value = listOf(recipes.value.first().copy(playlistId = 9))
        val making = making()
        making.follow(mix)
        advanceUntilIdle()
        assertThat(making.made.value!!.done).isFalse()
        assertThat(making.made.value!!.size).isEqualTo(4) // dark grooves for the two still to come
        filling.value = Filling.Over
        advanceUntilIdle()
        assertThat(making.made.value!!.done).isTrue()
        assertThat(making.made.value!!.size).isEqualTo(2)
    }

    // ── Made in airplane mode ─────────────────────────────────────────────

    @Test fun `made offline it has its songs, and says that new ones come later`() = runTest {
        recipes.value = listOf(recipes.value.first().copy(playlistId = 9))
        songs.value = listOf(song(1), song(2), song(11), song(12))
        val making = making()
        making.follow(mix)
        filling.value = Filling.Waiting
        advanceUntilIdle()
        val made = making.made.value!!
        assertThat(made.waits).isTrue()
        assertThat(made.done).isFalse()
        assertThat(madeWords(made)).isEqualTo("4 songs from your library · new ones once you're online")
        verifyBlocking(player) { setQueue(songs.value, 0, ofTheMix) }
    }

    @Test fun `back online, what is found takes places in the mix and leaves the queue as long as it was`() = runTest {
        recipes.value = listOf(recipes.value.first().copy(playlistId = 9))
        songs.value = listOf(song(1), song(2), song(11), song(12))
        val making = making()
        making.follow(mix)
        filling.value = Filling.Waiting
        advanceUntilIdle()
        playing.value = PlayerState(currentTrack = song(1), playWhenReady = true, source = ofTheMix)

        filling.value = Filling.Looking
        songs.value = listOf(song(3), song(4), song(1), song(2))
        advanceUntilIdle()
        filling.value = Filling.Over
        advanceUntilIdle()
        val made = making.made.value!!
        assertThat(made.songs.map { it.id }).containsExactly(1L, 2L, 3L, 4L).inOrder()
        assertThat(made.waits).isFalse()
        assertThat(madeWords(made)).isEqualTo("4 songs · 2 new to you · refreshes on its own")
        verifyBlocking(player, never()) { addToQueue(any<List<Track>>()) }
    }

    @Test fun `a mix that was short offline gets what is found in its queue too`() = runTest {
        recipes.value = listOf(recipes.value.first().copy(playlistId = 9))
        val making = making()
        making.follow(mix)
        filling.value = Filling.Waiting
        advanceUntilIdle()
        assertThat(madeWords(making.made.value!!)).isEqualTo("2 songs from your library · the rest once you're online")
        playing.value = PlayerState(currentTrack = song(1), playWhenReady = true, source = ofTheMix)

        filling.value = Filling.Looking
        songs.value = listOf(song(3), song(4), song(1), song(2))
        advanceUntilIdle()
        verifyBlocking(player) { addToQueue(listOf(song(3), song(4))) }
    }

    @Test fun `with nothing of theirs that fits, it says what it waits for`() {
        assertThat(madeWords(mix.copy(waits = true))).isEqualTo("You're offline. Its songs come once you're back online.")
    }

    @Test fun `it waits only for a connection, and is over when every work is`() {
        val ok = listOf(State.SUCCEEDED)
        val held = listOf(State.ENQUEUED)
        assertThat(fillingOf(refresh = emptyList(), later = emptyList(), find = emptyList(), link = emptyList())).isEqualTo(Filling.Looking)
        assertThat(fillingOf(refresh = listOf(State.RUNNING), later = held, find = held, link = emptyList())).isEqualTo(Filling.Looking)
        // Offline: its own songs are in, and the search and the linking wait for the same connection.
        assertThat(fillingOf(refresh = ok, later = held, find = held, link = emptyList())).isEqualTo(Filling.Waiting)
        assertThat(fillingOf(refresh = ok, later = listOf(State.RUNNING), find = emptyList(), link = emptyList())).isEqualTo(Filling.Looking)
        assertThat(fillingOf(refresh = ok, later = ok, find = listOf(State.RUNNING), link = ok)).isEqualTo(Filling.Looking)
        assertThat(fillingOf(refresh = ok, later = ok, find = ok, link = ok)).isEqualTo(Filling.Over)
        // Made online, nothing was left for later; and a refresh that took it over cancelled it.
        assertThat(fillingOf(refresh = ok, later = emptyList(), find = ok, link = emptyList())).isEqualTo(Filling.Over)
        assertThat(fillingOf(refresh = ok, later = listOf(State.CANCELLED), find = ok, link = ok)).isEqualTo(Filling.Over)
    }

    @Test fun `a song tapped on its page plays the mix from there`() = runTest {
        recipes.value = listOf(recipes.value.first().copy(playlistId = 9))
        val making = making()
        making.follow(mix, play = false)
        advanceUntilIdle()
        verifyBlocking(player, never()) { setQueue(any(), any(), any()) }
        making.playFrom(2)
        verifyBlocking(player) { setQueue(any(), eq(1), eq(ofTheMix)) }
    }

    private fun song(id: Long) = Track(id = id, title = "t$id", artist = "a$id", dateAdded = 0)
}
