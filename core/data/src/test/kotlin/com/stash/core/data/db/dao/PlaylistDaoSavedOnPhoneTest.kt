package com.stash.core.data.db.dao

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.PlaylistTrackCrossRef
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.model.MusicSource
import com.stash.core.model.PlaylistType
import java.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What the first sync saves, and how much of a saved playlist is on the phone. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class PlaylistDaoSavedOnPhoneTest {

    private lateinit var db: StashDatabase
    private lateinit var dao: PlaylistDao

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), StashDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.playlistDao()
    }

    @After fun tearDown() { db.close() }

    @Test fun `Save to this phone leaves the playlists made in Stash unpicked, and nothing else`() = runTest {
        val made = playlist("custom_1", MusicSource.BOTH)
        val imported = playlist("custom_link_file_9", MusicSource.BOTH)
        val kept = playlist("custom_2", MusicSource.BOTH, keepOffline = true)
        val followed = playlist("share:abc", MusicSource.BOTH)
        val downloadsMix = playlist("custom_3", MusicSource.BOTH, type = PlaylistType.STASH_MIX)
        val spotify = playlist("custom_4", MusicSource.SPOTIFY)

        dao.leaveOwnPlaylistsUnpicked()

        assertThat(listOf(made, imported, kept, followed, downloadsMix, spotify).map { dao.getById(it)!!.syncEnabled })
            .containsExactly(false, false, true, true, true, true).inOrder()
        // Still in Library, with nothing downloaded.
        assertThat(dao.getAllVisible(includeStreamable = true).first().map { it.id }).containsAtLeast(made, imported)
    }

    /** On the Pixel 5 (Dec 30) Stash Bot's three playlists queued 75 songs at the first sync: only `custom_` rows were unpicked. */
    @Test fun `Save to this phone leaves Stash Bot's playlists and saved albums unpicked too, and in Library`() = runTest {
        val stashBot = playlist("opus_1", MusicSource.BOTH)
        val album = playlist("album:youtube:MPREb_1", MusicSource.BOTH)
        val keptBot = playlist("opus_2", MusicSource.BOTH, keepOffline = true)
        val syncedAlbum = playlist("album:spotify:1", MusicSource.SPOTIFY)
        listOf(stashBot, album).forEach { song(it, downloaded = false) }

        dao.leaveOwnPlaylistsUnpicked()

        assertThat(listOf(stashBot, album, keptBot, syncedAlbum).map { dao.getById(it)!!.syncEnabled })
            .containsExactly(false, false, true, true).inOrder()
        // Download mode lists a playlist by its downloads; these stay without any.
        assertThat(dao.getAllVisible(includeStreamable = false).first().map { it.id }).containsAtLeast(stashBot, album)
    }

    @Test fun `a saved playlist's songs, and how many are on the phone`() = runTest {
        val half = playlist("spotify:half", syncEnabled = false, keepOffline = true)
        val new = playlist("spotify:new", syncEnabled = true)
        val notSaved = playlist("spotify:not", syncEnabled = false)
        song(half, downloaded = true)
        song(half, downloaded = false)
        song(half, downloaded = true, removed = true)
        song(notSaved, downloaded = true)

        assertThat(dao.observeSavedSongsOnPhone(withSynced = true).first()).containsExactly(
            SavedSongsOnPhone(half, songs = 2, onPhone = 1),
            SavedSongsOnPhone(new, songs = 0, onPhone = 0),
        )
        // In Online mode switched on for sync isn't saved.
        assertThat(dao.observeSavedSongsOnPhone(withSynced = false).first().map { it.playlistId }).containsExactly(half)
    }

    private suspend fun playlist(
        sourceId: String,
        source: MusicSource = MusicSource.SPOTIFY,
        type: PlaylistType = PlaylistType.CUSTOM,
        syncEnabled: Boolean = true,
        keepOffline: Boolean = false,
    ): Long = dao.insert(
        PlaylistEntity(
            name = sourceId, source = source, sourceId = sourceId, type = type,
            syncEnabled = syncEnabled, keepOffline = keepOffline,
        ),
    )

    private var songs = 0

    private suspend fun song(playlistId: Long, downloaded: Boolean, removed: Boolean = false) {
        songs++
        val id = db.trackDao().insert(
            TrackEntity(
                title = "S$songs", artist = "A", canonicalTitle = "s$songs", canonicalArtist = "a",
                isDownloaded = downloaded, filePath = if (downloaded) "/music/$songs.opus" else null,
            ),
        )
        dao.insertCrossRef(
            PlaylistTrackCrossRef(playlistId = playlistId, trackId = id, position = songs, removedAt = if (removed) Instant.now() else null),
        )
    }
}
