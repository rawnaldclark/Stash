package com.stash.core.data.library

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.TrackEntity
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** A renamed song is found by the names it has now, and answers with the ones it came with. */
class RenamedSongsTest {
    @get:Rule val tmp = TemporaryFolder()

    private val trackDao = mockk<TrackDao>()
    private val edits by lazy { SongEdits(PreferenceDataStoreFactory.create { File(tmp.root, "song_edits.preferences_pb") }) }
    private val renamed by lazy { RenamedSongs(edits, trackDao) }

    private val row = TrackEntity(id = 7, title = "Birds Test", artist = "Nobody Test", album = "Mine", youtubeId = "video7")
    private val first = SongEdit("Starlings", "Elbow", "The Seldom Seen Kid", "Elbow")

    @Test fun `a renamed song is told by its new names, its spaces and capitals aside`() = runTest {
        edits.put(7, first)
        coEvery { trackDao.getByIds(listOf(7L)) } returns listOf(row)

        val song = renamed.all().single()
        assertThat(song.cameAs).isEqualTo(row.copy(title = "Starlings", artist = "Elbow", album = "The Seldom Seen Kid", albumArtist = "Elbow"))
        assertThat(song.isCalled(" birds  test", "NOBODY TEST")).isTrue()
        assertThat(song.isCalled("Birds Test", "Nobody Test", "video7")).isTrue()
        // The same names on another video: another song.
        assertThat(song.isCalled("Birds Test", "Nobody Test", "video8")).isFalse()
        assertThat(song.isCalled("Starlings", "Elbow")).isFalse()
        assertThat(song.wasCalled("starlings", "Elbow")).isTrue()
        assertThat(song.wasCalled("Starlings (Live)", "Elbow", "video7")).isTrue()
    }

    @Test fun `a new cover or album alone doesn't rename a song, and with no edits no song is read`() = runTest {
        assertThat(renamed.all()).isEmpty()
        coVerify(exactly = 0) { trackDao.getByIds(any()) }

        edits.put(7, first.copy(named = false))
        edits.put(8, SongEdit("Same", "Same", "Before", ""))
        coEvery { trackDao.getByIds(any()) } returns listOf(row, TrackEntity(id = 8, title = "Same", artist = "Same", album = "After"))
        assertThat(renamed.all()).isEmpty()
    }

    @Test fun `first names that say nothing are never what a song is looked up by`() = runTest {
        edits.put(7, SongEdit("AUD-20240101-WA0001", "Unknown Artist", "", ""))
        coEvery { trackDao.getByIds(any()) } returns listOf(row)

        assertThat(edits.asItCame(row)).isEqualTo(row)
        assertThat(edits.lookUpAs(row)).containsExactly(row)
        assertThat(renamed.all()).isEmpty()
    }

    @Test fun `a lookup goes by the first names, then by the listener's`() = runTest {
        assertThat(edits.lookUpAs(row)).containsExactly(row)
        edits.put(7, first)
        assertThat(edits.lookUpAs(row).map { it.title to it.artist })
            .containsExactly("Starlings" to "Elbow", "Birds Test" to "Nobody Test").inOrder()
    }
}
