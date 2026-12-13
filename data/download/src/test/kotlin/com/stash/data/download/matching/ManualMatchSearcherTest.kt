package com.stash.data.download.matching

import com.stash.core.data.sync.TrackMatcher
import com.stash.data.download.ytdlp.YtDlpSearchResult
import com.stash.data.ytmusic.YTMusicApiClient
import com.stash.data.ytmusic.YTSong
import com.stash.data.ytmusic.model.SearchAllResults
import com.stash.data.ytmusic.model.SearchResultSection
import com.stash.data.ytmusic.model.TrackSummary
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * The finder's search outside Failed Matches (Now Playing's "Find a better match"): lengths filled in, order kept,
 * and for a song's own search only that song's versions.
 */
class ManualMatchSearcherTest {

    private val scorer = MatchScorer(TrackMatcher())

    private fun row(id: String, seconds: Double, title: String = id, artist: String = "A") = ManualMatch(
        candidate = ResyncCandidate(videoId = id, title = title, artist = artist, thumbnailUrl = null, durationSeconds = seconds),
        isSong = true,
    )

    @Test fun `a YouTube Music row with no length takes all of YouTube's length for the same video`() {
        val rows = listOf(row("aaaaaaaaaaa", 0.0), row("bbbbbbbbbbb", 200.0), row("ccccccccccc", 0.0))
        val videos = listOf(
            YtDlpSearchResult(id = "aaaaaaaaaaa", duration = 289.0),
            YtDlpSearchResult(id = "bbbbbbbbbbb", duration = 999.0),
        )
        val filled = rows.withLengthsFrom(videos)
        // Order kept; only a missing length is filled, a known one is never replaced.
        assertEquals(listOf("aaaaaaaaaaa", "bbbbbbbbbbb", "ccccccccccc"), filled.map { it.candidate.videoId })
        assertEquals(listOf(289.0, 200.0, 0.0), filled.map { it.candidate.durationSeconds })
    }

    @Test fun `no lengths to give leaves the rows as they are`() {
        val rows = listOf(row("aaaaaaaaaaa", 0.0))
        assertSame(rows, rows.withLengthsFrom(listOf(YtDlpSearchResult(id = "aaaaaaaaaaa", duration = 0.0))))
        assertSame(rows, rows.withLengths(emptyMap()))
    }

    /** The phone's "Reckoner" search: the artist's other songs were listed as versions. */
    @Test fun `a song's own search keeps its versions and drops the artist's other songs`() {
        val rows = listOf(
            row("reckoner", 290.0, "Reckoner", "Radiohead"),
            row("nude", 255.0, "Nude", "Radiohead"),
            row("codex", 287.0, "Codex", "Radiohead"),
            row("weird", 318.0, "Weird Fishes / Arpeggi", "Radiohead"),
            row("bodysnatch", 242.0, "Bodysnatchers", "Radiohead"),
            row("video", 289.0, "Radiohead - Reckoner (Official Video)", "Radiohead"),
            row("basement", 300.0, "Radiohead - Reckoner - From The Basement", "Radiohead"),
            row("upload", 291.0, "Radiohead - Reckoner 1080p", "Some Uploader"),
            row("live", 310.0, "Reckoner (Live)", "Radiohead"),
            row("cover", 280.0, "Reckoner - Radiohead (acoustic cover)", "Jane Doe"),
        )

        val kept = rows.onlyVersionsOf(VersionsOf(artist = "Radiohead", title = "Reckoner"), scorer)

        assertEquals(
            listOf("reckoner", "video", "basement", "upload", "live", "cover"),
            kept.map { it.candidate.videoId },
        )
    }

    /** A library row named as YouTube wrote it, or with a version after a dash, still looks for the song's title. */
    @Test fun `the song's own title is read without the artist, upload noise or a version`() {
        val rows = listOf(row("reckoner", 290.0, "Reckoner", "Radiohead"), row("nude", 255.0, "Nude", "Radiohead"))

        for (song in listOf(
            VersionsOf(artist = "RadioheadVEVO", title = "Radiohead - Reckoner (Official Video)"),
            VersionsOf(artist = "Radiohead", title = "Reckoner - 2011 Remaster"),
            VersionsOf(artist = "Radiohead", title = "Reckoner (Live)"),
        )) {
            assertEquals(song.title, listOf("reckoner"), rows.onlyVersionsOf(song, scorer).map { it.candidate.videoId })
        }
    }

    @Test fun `a title with no words to look for keeps every row`() {
        val rows = listOf(row("aaaaaaaaaaa", 1.0, "Something"), row("bbbbbbbbbbb", 1.0, "Else"))
        assertEquals(rows, rows.onlyVersionsOf(VersionsOf(artist = "A", title = "(Intro)"), scorer))
    }

    /** End to end: YouTube Music's flat rows carry no length, so each kept one is looked up; another song is not. */
    @Test fun `a song's search lists only its versions, with YouTube Music's lengths`() = runTest {
        fun song(id: String, title: String) = TrackSummary(
            videoId = id.padEnd(11, 'x'),
            title = title,
            artist = "Radiohead",
            album = null,
            durationSeconds = 0.0,
            thumbnailUrl = null,
            musicVideoType = "ATV",
        )
        val ytMusic = mockk<YTMusicApiClient>()
        coEvery { ytMusic.searchAll(any()) } returns SearchAllResults(
            listOf(SearchResultSection.Songs(listOf(song("reckoner", "Reckoner"), song("nude", "Nude")))),
        )
        coEvery { ytMusic.getSong("reckonerxxx") } returns
            YTSong("reckonerxxx", "Reckoner", "Radiohead", "In Rainbows", 290_000L, null)
        val search = mockk<HybridSearchExecutor>()
        coEvery { search.searchYtDlpDirect(any(), any()) } returns listOf(
            YtDlpSearchResult(id = "videoxxxxxx", title = "Radiohead - Reckoner", uploader = "Radiohead", duration = 289.0),
            YtDlpSearchResult(id = "codexxxxxxx", title = "Radiohead - Codex", uploader = "Radiohead", duration = 287.0),
        )
        val searcher = ManualMatchSearcher(ytMusic, search, scorer)

        val last = searcher.search(1L, "Radiohead Reckoner", VersionsOf("Radiohead", "Reckoner")).toList().last()

        assertEquals(listOf("reckonerxxx", "videoxxxxxx"), last.results.map { it.candidate.videoId })
        assertEquals(listOf(290.0, 289.0), last.results.map { it.candidate.durationSeconds })
        coVerify(exactly = 0) { ytMusic.getSong("nudexxxxxxx") }
    }

    /** The listener's own words show everything they found. */
    @Test fun `typed words are not filtered`() = runTest {
        val ytMusic = mockk<YTMusicApiClient>()
        coEvery { ytMusic.searchAll(any()) } returns SearchAllResults(emptyList())
        val search = mockk<HybridSearchExecutor>()
        coEvery { search.searchYtDlpDirect(any(), any()) } returns listOf(
            YtDlpSearchResult(id = "codexxxxxxx", title = "Radiohead - Codex", uploader = "Radiohead", duration = 287.0),
        )

        val last = ManualMatchSearcher(ytMusic, search, scorer).search(1L, "radiohead codex").toList().last()

        assertEquals(listOf("codexxxxxxx"), last.results.map { it.candidate.videoId })
    }
}
