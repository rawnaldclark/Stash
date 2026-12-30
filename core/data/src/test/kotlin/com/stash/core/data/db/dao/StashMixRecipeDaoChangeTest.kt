package com.stash.core.data.db.dao

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.DiscoveryQueueEntity
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.PlaylistTrackCrossRef
import com.stash.core.data.db.entity.StashMixRecipeEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.model.MusicSource
import com.stash.core.model.PlaylistType
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A mix changed in New mix (Dec 27, 2026, on a phone: 15 songs asked for came to 8, and to 13 after Change it). What was found for
 * other picks goes with them, and a mix that is short of its length is told from one that is whole.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class StashMixRecipeDaoChangeTest {
    private lateinit var db: StashDatabase
    private lateinit var dao: StashMixRecipeDao

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), StashDatabase::class.java).allowMainThreadQueries().build()
        dao = db.stashMixRecipeDao()
    }

    @After fun tearDown() { db.close() }

    private suspend fun mix(length: Int = 3, ratio: Float = 0.5f): StashMixRecipeEntity {
        val id = dao.insert(StashMixRecipeEntity(name = "Jazz Mix", includeTagsCsv = "jazz", discoveryRatio = ratio, targetLength = length, algo = 2, seedStrategy = "TAG_GRAPH"))
        val playlist = db.playlistDao().insert(PlaylistEntity(name = "Jazz Mix", source = MusicSource.BOTH, sourceId = "stash_mix_$id", type = PlaylistType.STASH_MIX))
        dao.setPlaylistId(id, playlist)
        return dao.getById(id)!!
    }

    private suspend fun found(mix: StashMixRecipeEntity, title: String): Long {
        val track = db.trackDao().insert(TrackEntity(title = title, artist = "Alice Coltrane"))
        db.discoveryQueueDao().insertIfNew(
            DiscoveryQueueEntity(recipeId = mix.id, artist = "Alice Coltrane", title = title, seedArtist = "x", status = DiscoveryQueueEntity.STATUS_DONE, trackId = track, completedAt = 1),
        )
        return track
    }

    private suspend fun put(mix: StashMixRecipeEntity, track: Long, at: Int) =
        db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(playlistId = mix.playlistId!!, trackId = track, position = at))

    @Test fun `other picks forget what was found, for that mix alone`() = runTest {
        val jazz = mix()
        val other = mix()
        found(jazz, "Journey in Satchidananda")
        db.discoveryQueueDao().insertIfNew(DiscoveryQueueEntity(recipeId = jazz.id, artist = "Sun Ra", title = "Lanquidity", seedArtist = "x"))
        val kept = found(other, "Turiya and Ramakrishna")

        dao.change(jazz.copy(includeTagsCsv = "ambient"))

        assertThat(dao.getById(jazz.id)!!.includeTagsCsv).isEqualTo("ambient")
        assertThat(dao.findsOf(jazz.id)).isEmpty()
        assertThat(db.discoveryQueueDao().getRecipesWithPending(listOf(-1L))).isEmpty()
        assertThat(dao.findsOf(other.id)).containsExactly(kept)
    }

    @Test fun `another name, length, balance or artist to leave out keeps it`() = runTest {
        val jazz = mix()
        val find = found(jazz, "Journey in Satchidananda")
        dao.change(jazz.copy(name = "Slow jazz", targetLength = 40, discoveryRatio = 0.85f, leaveOutJson = "[\"Kenny G\"]"))
        assertThat(dao.getById(jazz.id)!!.name).isEqualTo("Slow jazz")
        assertThat(dao.findsOf(jazz.id)).containsExactly(find)
    }

    @Test fun `a mix of three with two songs is short of its length, and whole with the third`() = runTest {
        val jazz = mix(length = 3)
        put(jazz, found(jazz, "One"), 0)
        put(jazz, found(jazz, "Two"), 1)
        assertThat(dao.anyShortOfItsLength()).isTrue()
        put(jazz, found(jazz, "Three"), 2)
        assertThat(dao.anyShortOfItsLength()).isFalse()
    }

    @Test fun `built-in and classic mixes, and ones of only new or only their own songs, don't count`() = runTest {
        dao.update(mix().copy(isBuiltin = true))
        dao.update(mix().copy(algo = 1))
        mix(ratio = 1f)
        mix(ratio = 0f)
        assertThat(dao.anyShortOfItsLength()).isFalse()
    }
}
