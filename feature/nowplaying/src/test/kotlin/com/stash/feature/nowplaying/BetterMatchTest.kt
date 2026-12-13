package com.stash.feature.nowplaying

import com.stash.data.download.matching.ManualMatch
import com.stash.data.download.matching.ResyncCandidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** ⋮ › Find a better match: where it shows, and how its versions are listed and marked. */
class BetterMatchTest {

    private fun version(id: String, seconds: Double, song: Boolean = false) = ManualMatch(
        candidate = ResyncCandidate(videoId = id, title = id, artist = "Radiohead", thumbnailUrl = null, durationSeconds = seconds),
        isSong = song,
    )

    // The mockup's song: 4:49 long, an instrumental playing, the album version closest.
    private val songMs = 289_000L
    private val instrumental = version("instrumental", 292.0)
    private val album = version("album", 290.0, song = true)
    private val lyrics = version("lyrics", 293.0)
    private val basement = version("basement", 316.0)
    private val live = version("live", 331.0)
    private val results = listOf(album, instrumental, lyrics, basement, live)

    @Test fun `the version playing is listed on its own, the rest in search order`() {
        val rows = versionRows(results, songMs, playingVideoId = "instrumental")
        assertEquals("instrumental", rows.playing!!.match.candidate.videoId)
        assertEquals(listOf("album", "lyrics", "basement", "live"), rows.others.map { it.match.candidate.videoId })
    }

    @Test fun `each version says how far it is from the song's length`() {
        val rows = versionRows(results, songMs, playingVideoId = "instrumental")
        assertEquals(3, rows.playing!!.diffSeconds)
        assertEquals(listOf(1, 4, 27, 42), rows.others.map { it.diffSeconds })
        assertEquals(listOf(true, false, false, false), rows.others.map { it.sameLength })
    }

    @Test fun `the nearest other version is the one marked closest`() {
        // Playing +3; the others +6, −4, +5: none the same length, so the −4 one is closest.
        val rows = versionRows(
            listOf(instrumental, version("a", 295.0), version("b", 285.0), version("c", 294.0)),
            songMs,
            playingVideoId = "instrumental",
        )
        assertEquals(listOf(6, -4, 5), rows.others.map { it.diffSeconds })
        assertEquals(listOf(false, true, false), rows.others.map { it.closest })
        assertFalse(rows.playing!!.closest)
    }

    /** The phone: "Closest" sat on a 1080p upload while another row read "Same length". */
    @Test fun `nothing is closest while any version reads the same length`() {
        // The album version is +1: the same length, so no row is Closest (it was the mockup's Closest too).
        val rows = versionRows(results, songMs, playingVideoId = "instrumental")
        assertTrue(rows.others.first().sameLength)
        assertTrue(rows.others.none { it.closest })

        // Two the same length: neither is Closest either.
        val twoSame = versionRows(listOf(version("upload1080", 289.0), album, lyrics), songMs, playingVideoId = null)
        assertEquals(listOf(true, true, false), twoSame.others.map { it.sameLength })
        assertTrue(twoSame.others.none { it.closest })
    }

    @Test fun `the song playing at the same length, found or not, leaves no other version closest`() {
        val near = listOf(version("upload1080", 294.0), version("lyrics", 296.0))
        // Not found (the Tidal FLAC plays): the player's length for it is the song's own.
        val tidal = versionRows(near, songMs, playingVideoId = null, playingMs = 289_400L)
        assertEquals(0, tidal.playingDiffSeconds)
        assertTrue(tidal.others.none { it.closest })
        // Without the player's length the nearest is Closest again.
        assertTrue(versionRows(near, songMs, playingVideoId = null).others.first().closest)
        // Found: its row's own length counts.
        val found = versionRows(near + version("playing", 290.0), songMs, playingVideoId = "playing")
        assertEquals(1, found.playingDiffSeconds)
        assertTrue(found.others.none { it.closest })
    }

    @Test fun `the video playing is never among the other versions`() {
        val rows = versionRows(results, songMs, playingVideoId = "album")
        assertEquals("album", rows.playing!!.match.candidate.videoId)
        assertTrue(rows.others.none { it.match.candidate.videoId == "album" })
    }

    @Test fun `shorter versions count as near as longer ones, and a tie goes to the first listed`() {
        val rows = versionRows(listOf(version("a", 295.0), version("b", 286.0), version("c", 292.0)), songMs, null)
        // a +6, b −3, c +3: b and c tie at 3 s; b is listed first.
        assertEquals(listOf(6, -3, 3), rows.others.map { it.diffSeconds })
        assertEquals(listOf(false, true, false), rows.others.map { it.closest })
    }

    @Test fun `nothing is closest when every version is far off`() {
        val rows = versionRows(listOf(basement, live), songMs, null)
        assertTrue(rows.others.none { it.closest })
    }

    @Test fun `a version or song with no known length has no difference and is never closest`() {
        val noLength = version("flat", 0.0, song = true)
        val rows = versionRows(listOf(noLength, lyrics), songMs, null)
        assertNull(rows.others[0].diffSeconds)
        assertFalse(rows.others[0].sameLength)
        assertFalse(rows.others[0].closest)
        assertTrue(rows.others[1].closest)
        assertTrue(versionRows(results, songMs = 0L, playingVideoId = null).others.all { it.diffSeconds == null && !it.closest })
    }

    @Test fun `a playing video the search didn't find leaves every result in the list`() {
        val rows = versionRows(results, songMs, playingVideoId = "somethingElse")
        assertNull(rows.playing)
        assertEquals(results.size, rows.others.size)
        assertEquals(results.size, versionRows(results, songMs, playingVideoId = null).others.size)
    }

    @Test fun `within two seconds reads as the same length`() {
        assertEquals(2, lengthDiffSeconds(291.4, songMs))
        assertTrue(VersionRow(album, diffSeconds = -2).sameLength)
        assertFalse(VersionRow(album, diffSeconds = 3).sameLength)
    }

    private val streaming = ActionContext(streams = true)

    @Test fun `it is offered for a song streaming on this phone's own queue`() {
        assertTrue(canFindBetterMatch(streaming, onComputer = false))
    }

    @Test fun `it is hidden where a swap can't or shouldn't happen`() {
        // Downloaded: the file plays; Flag as Wrong Match fixes the library's match.
        assertFalse(canFindBetterMatch(streaming.copy(isDownloaded = true), onComputer = false))
        // Download mode: nothing streams.
        assertFalse(canFindBetterMatch(ActionContext(streams = false), onComputer = false))
        // Listen Together owns the queue; a Cast speaker or a browser would not hear the swap.
        assertFalse(canFindBetterMatch(streaming.copy(inRoom = true), onComputer = false))
        assertFalse(canFindBetterMatch(streaming.copy(casting = true), onComputer = false))
        assertFalse(canFindBetterMatch(streaming.copy(onBrowser = true), onComputer = false))
        assertFalse(canFindBetterMatch(streaming, onComputer = true))
        // The file or the exact upload is the song.
        assertFalse(canFindBetterMatch(streaming.copy(isScannedSong = true), onComputer = false))
        assertFalse(canFindBetterMatch(streaming.copy(isCloudSong = true), onComputer = false))
        assertFalse(canFindBetterMatch(streaming.copy(isSoundCloudSong = true), onComputer = false))
        assertFalse(canFindBetterMatch(streaming.copy(isPreview = true), onComputer = false))
    }
}
