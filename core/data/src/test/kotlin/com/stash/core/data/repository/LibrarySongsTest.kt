package com.stash.core.data.repository

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.model.Track
import java.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The Songs list re-read after a write: the songs that didn't change are the same objects. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class LibrarySongsTest {
    private lateinit var db: StashDatabase
    private lateinit var dao: TrackDao

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), StashDatabase::class.java)
            .allowMainThreadQueries().build()
        dao = db.trackDao()
    }

    @After fun tearDown() { db.close() }

    private suspend fun insert(id: Long) = dao.insert(
        TrackEntity(
            id = id, title = "Song $id", artist = "Artist ${id % 3}", album = "Album ${id % 3}",
            albumArtUrl = "https://img.example/${id % 3}.jpg", canonicalArtist = "a$id", canonicalTitle = "s$id",
            isDownloaded = true, filePath = "/music/$id.flac", dateAdded = Instant.ofEpochMilli(1_000),
        ),
    )

    private fun library() = LibrarySongs(dao::getLibraryIdsByDateAdded, dao::getLibraryRows)

    @Test fun `a library of several pages comes whole and in order`() = runBlocking {
        for (id in 1L..1_203L) insert(id)

        val songs = library().songs().first()

        assertEquals((1_203L downTo 1L).toList(), songs.map { it.id })
        assertEquals("Song 700", songs.single { it.id == 700L }.title)
    }

    @Test fun `a listen makes one new song and keeps the others`() = runBlocking {
        for (id in 1L..1_203L) insert(id)
        val library = library()
        val before: List<Track> = library.songs().first()

        dao.incrementPlayCount(600)
        val after = library.songs().first()

        val changed = before.indices.filter { before[it] !== after[it] }
        assertEquals(listOf(600L), changed.map { after[it].id })
        assertEquals(1, after[changed.single()].playCount)
        assertEquals(before.size, after.size)
    }

    @Test fun `a new song and a removed song show up with the rest kept`() = runBlocking {
        for (id in 1L..4L) insert(id)
        val library = library()
        val before = library.songs().first()

        insert(9)
        dao.deleteById(2)
        val after = library.songs().first()

        assertEquals(listOf(9L, 4L, 3L, 1L), after.map { it.id })
        assertSame(before.first { it.id == 3L }, after.first { it.id == 3L })
    }

    @Test fun `songs of one album share its words`() = runBlocking {
        insert(1); insert(4); insert(2)

        val songs = library().songs().first().associateBy { it.id }

        assertSame(songs.getValue(1).artist, songs.getValue(4).artist)
        assertSame(songs.getValue(1).album, songs.getValue(4).album)
        assertSame(songs.getValue(1).albumArtUrl, songs.getValue(4).albumArtUrl)
        assertNotSame(songs.getValue(1).title, songs.getValue(4).title)
    }

    @Test fun `a song gone between the ids and its row is left out`() = runBlocking {
        insert(1); insert(2)

        val songs = LibrarySongs({ flowOf(listOf(2L, 77L, 1L)) }, dao::getLibraryRows).songs().first()

        assertEquals(listOf(2L, 1L), songs.map { it.id })
        assertTrue(songs.none { it.id == 77L })
    }
}
