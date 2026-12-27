package com.stash.core.data.library

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.LibraryBoundStore
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.TrackEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/** What the listener named keeps, in the library and beside it. */
@RunWith(RobolectricTestRunner::class)
class SongEditsTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var db: StashDatabase
    private lateinit var store: DataStore<Preferences>
    private lateinit var edits: SongEdits

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), StashDatabase::class.java).allowMainThreadQueries().build()
        store = PreferenceDataStoreFactory.create { File(tmp.root, "song_edits.preferences_pb") }
        edits = SongEdits(store)
    }

    @After fun tearDown() = db.close()

    private val first = SongEdit("Paper Lanterns (Official Video)", "MiraVEVO", "", "", artPath = "/kept/first.jpg")

    @Test fun `a song's first words come back as they were kept`() = runTest {
        assertThat(edits.of(7)).isNull()
        edits.put(7, first)
        edits.put(9, first.copy(title = "\"Odd\" title, with {marks}", artPath = null))

        assertThat(edits.of(7)).isEqualTo(first)
        assertThat(edits.of(9)?.title).isEqualTo("\"Odd\" title, with {marks}")
        assertThat(edits.ids.first()).containsExactly(7L, 9L)
        assertThat(edits.firstCovers()).containsExactly("/kept/first.jpg")

        edits.remove(7)
        assertThat(edits.of(7)).isNull()
        assertThat(edits.ids.first()).containsExactly(9L)
    }

    @Test fun `a file is owed until it is written, and a cover once owed stays owed`() = runTest {
        edits.oweFile(7, cover = true)
        edits.oweFile(7, cover = false)
        edits.oweFile(3, cover = false)
        assertThat(edits.owedFiles()).containsExactly(3L, false, 7L, true).inOrder()
        // Owing a file isn't an edit.
        assertThat(edits.ids.first()).isEmpty()
        edits.filePaid(7)
        assertThat(edits.owedFiles()).containsExactly(3L, false)
    }

    @Test fun `songs that left the library are forgotten`() = runTest {
        val id = db.trackDao().insert(TrackEntity(title = "Kept", artist = "A"))
        edits.put(id, first)
        edits.put(id + 1, first)
        edits.oweFile(id + 2, cover = false)

        edits.forgetGone(db.trackDao())

        assertThat(edits.ids.first()).containsExactly(id)
        assertThat(edits.owedFiles()).isEmpty()
    }

    @Test fun `after a restore the numbers are other songs', and none counts as edited`() = runTest {
        var restores = 0L
        SongEdits(LibraryBoundStore(store, { restores })).put(7, first)
        restores = 1
        assertThat(SongEdits(LibraryBoundStore(store, { restores })).of(7)).isNull()
    }

    @Test fun `the new words go in the row, and how a sync finds the song and its cover's address stay`() = runTest {
        val dao = db.trackDao()
        val id = dao.insert(
            TrackEntity(
                title = "Paper Lanterns (Official Video)", artist = "MiraVEVO", canonicalTitle = "paper lanterns", canonicalArtist = "miravevo",
                youtubeId = "abc", albumArtUrl = "https://i.ytimg.com/vi/abc/hqdefault.jpg",
            ),
        )
        assertThat(dao.setSongDetails(id, "Paper Lanterns", "Mira Okafor", "Night Market", "Mira Okafor", "/kept/new.jpg")).isEqualTo(1)
        // What a sync writes to a song it knows.
        dao.updateAlbumArtUrl(id, "https://i.scdn.co/image/ab67616d")

        val row = dao.getById(id)!!
        assertThat(listOf(row.title, row.artist, row.album, row.albumArtist)).containsExactly("Paper Lanterns", "Mira Okafor", "Night Market", "Mira Okafor").inOrder()
        assertThat(row.albumArtPath).isEqualTo("/kept/new.jpg")
        assertThat(row.canonicalTitle to row.canonicalArtist).isEqualTo("paper lanterns" to "miravevo")
        assertThat(row.youtubeId).isEqualTo("abc")
        assertThat(dao.idsAmong(listOf(id, id + 1))).containsExactly(id)
    }
}
