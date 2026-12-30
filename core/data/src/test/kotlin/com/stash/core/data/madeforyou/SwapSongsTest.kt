package com.stash.core.data.madeforyou

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.db.entity.TrackTagEntity
import com.stash.core.model.MusicSource
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** One of the listener's own songs for the place of another, found on the phone. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class SwapSongsTest {

    private lateinit var db: StashDatabase
    private lateinit var swaps: SwapSongs

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), StashDatabase::class.java).allowMainThreadQueries().build()
        swaps = SwapSongs(db.trackDao(), db.trackTagDao())
    }

    @After fun tearDown() = db.close()

    private suspend fun song(title: String, artist: String, tag: String? = null, plays: Int = 1, mine: Boolean = true, source: MusicSource = MusicSource.YOUTUBE): Pick {
        val id = db.trackDao().insert(TrackEntity(title = title, artist = artist, source = source, playCount = if (mine) plays else 0, isStreamable = true))
        if (tag != null) db.trackTagDao().upsert(TrackTagEntity(id, tag, 1f, TrackTagEntity.SOURCE_TRACK, 0L))
        return Pick(title, artist, "", isNew = false, trackId = id)
    }

    @Test fun `it is one that is tagged alike, theirs, not in the playlist and not taken out before`() = runBlocking<Unit> {
        val out = song("Halah", "Mazzy Star", "dream pop")
        val stays = song("Alison", "Slowdive", "dream pop")
        val gone = song("Myth", "Beach House", "dream pop")
        song("Someone else's", "Cocteau Twins", "dream pop", mine = false)
        song("In the cloud", "Lush", "dream pop", source = MusicSource.CLOUD)
        song("Loud", "Metallica", "metal", plays = 500)
        song("Heaven or Las Vegas", "Cocteau Twins", "dream pop")
        repeat(6) {
            val pick = swaps.own(out, listOf(out, stays), listOf(gone))!!
            assertThat(pick.title).isEqualTo("Heaven or Las Vegas")
            assertThat(pick.isNew).isFalse()
            assertThat(pick.trackId).isNotNull()
            assertThat(pick.why).contains("dream pop")
        }
        // Someone left out isn't offered; then it is one they play a lot.
        assertThat(swaps.own(out, listOf(out, stays), listOf(gone), avoid = listOf("cocteau twins"))!!.title).isEqualTo("Loud")
    }

    @Test fun `a song with no tags is swapped for one like the rest of the playlist`() = runBlocking<Unit> {
        val out = song("Untagged", "Nobody")
        val rest = song("Alison", "Slowdive", "dream pop")
        song("Halah", "Mazzy Star", "dream pop")
        song("Loud", "Metallica", "metal", plays = 500)
        assertThat(swaps.own(out, listOf(out, rest), emptyList())!!.title).isEqualTo("Halah")
    }

    @Test fun `with nothing else of theirs there is none`() = runBlocking<Unit> {
        val out = song("Halah", "Mazzy Star", "dream pop")
        assertThat(swaps.own(out, listOf(out), emptyList())).isNull()
    }
}
