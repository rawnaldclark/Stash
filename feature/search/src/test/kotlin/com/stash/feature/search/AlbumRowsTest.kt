package com.stash.feature.search

import com.stash.data.ytmusic.model.TrackSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AlbumRowsTest {
    private fun song(title: String, disc: Int? = null) = TrackSummary("", title, "A", "Al", 1.0, null, discNumber = disc)

    @Test fun `one disc has no headers`() {
        val rows = albumRows(listOf(song("a"), song("b")), discCount = 1)
        assertEquals(listOf(true, true), rows.map { it is AlbumRow.Song })
    }

    @Test fun `each disc of a multi-disc album gets a header, song indexes stay the queue's`() {
        val rows = albumRows(listOf(song("a", 1), song("b", 1), song("c", 2), song("d", 2)), discCount = 2)
        assertEquals(
            listOf("D1", "S0", "S1", "D2", "S2", "S3"),
            rows.map { if (it is AlbumRow.Disc) "D${it.number}" else "S${(it as AlbumRow.Song).index}" },
        )
        assertEquals(4, rowPositionOfSong(rows, 2))
        assertNull(rowPositionOfSong(rows, 9))
    }

    @Test fun `a song with no disc stays under the disc before it`() {
        val rows = albumRows(listOf(song("a", 1), song("b"), song("c", 2)), discCount = 2)
        assertEquals(listOf(true, false, false, true, false), rows.map { it is AlbumRow.Disc })
    }

    @Test fun `discs out of order never repeat a key`() {
        val rows = albumRows(listOf(song("a", 1), song("b", 2), song("c", 1)), discCount = 2)
        val headers = rows.filterIsInstance<AlbumRow.Disc>()
        assertEquals(listOf(1, 2, 1), headers.map { it.number })
        assertEquals(listOf(0, 1, 2), headers.map { it.run })
        // The screen keys a header by its run: all distinct, though "Disc 1" is there twice.
        assertEquals(3, headers.map { "album_disc_run_${it.run}" }.toSet().size)
    }
}
