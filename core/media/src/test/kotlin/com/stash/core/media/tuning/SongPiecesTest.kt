package com.stash.core.media.tuning

import com.google.common.truth.Truth.assertThat
import com.stash.core.media.streaming.StreamUrl
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** What is measured ahead of a song's start, and what is not ([SongPieces]). */
@OptIn(ExperimentalCoroutinesApi::class)
class SongPiecesTest {
    private val rows = HashMap<Long, SongPieces.Song>()
    private val links = HashMap<Long, StreamUrl>()
    private val found = MutableSharedFlow<Long>(extraBufferCapacity = 8)
    private var streamingAllowed = true
    private var dataSaver = false
    private var metered = false
    private var tuningOn = true
    private val existing = HashSet<String>()

    private val fileMeasured = mutableListOf<Pair<String, Long?>>()
    private val streamMeasured = mutableListOf<Pair<String, Long?>>()
    private val wholeFiles = mutableListOf<Long>()
    private var fetching = 0

    private val pieces = SongPieces(
        song = { rows[it] },
        streamOf = { links[it] },
        streamFound = found,
        streamingAllowed = { streamingAllowed },
        dataSaver = { dataSaver },
        metered = { metered },
        tuningOn = { tuningOn },
        measureFile = { path, ms -> fileMeasured += path to ms; SongReadingBook.Piece(1f, 0.9f) },
        measureStream = { url, ms -> streamMeasured += url to ms; SongReadingBook.Piece(2f, 0.9f) },
        measureWholeFile = { wholeFiles += it },
        fileExists = { it in existing },
    )

    private fun link(origin: String?, url: String = "https://cdn.example/song", rate: Int? = 44_100, bits: Int? = 16, preview: Boolean = false) =
        StreamUrl(url = url, expiresAtMs = Long.MAX_VALUE, origin = origin, sampleRateHz = rate, bitsPerSample = bits, isPreview = preview, songMs = 200_000)

    private suspend fun measure(key: String) = pieces.measure(key) { fetching++ }

    @Test fun `a file not yet measured - a piece now, and the whole file behind it`() = runTest {
        rows[1] = SongPieces.Song("/music/a.flac", 240_000)
        existing += "/music/a.flac"
        assertThat(measure("1")).isEqualTo(SongReadingBook.Piece(1f, 0.9f))
        assertThat(fileMeasured).containsExactly("/music/a.flac" to 240_000L)
        assertThat(wholeFiles).containsExactly(1L)
        assertThat(fetching).isEqualTo(1)
        assertThat(streamMeasured).isEmpty()
    }

    @Test fun `a stream whose link is already known (looked ahead) is measured at once`() = runTest {
        links[1] = link("tidal")
        assertThat(measure("1")).isEqualTo(SongReadingBook.Piece(2f, 0.9f))
        assertThat(streamMeasured).containsExactly("https://cdn.example/song" to 200_000L)
        assertThat(fetching).isEqualTo(1)
    }

    @Test fun `a cold tap is measured the moment the player's own resolve finds the link - never by asking for one`() = runTest {
        val result = async { measure("1") }
        runCurrent()
        assertThat(result.isCompleted).isFalse()
        assertThat(fetching).isEqualTo(0) // not on its way yet: nothing waits for it

        found.emit(2L) // another song's link
        runCurrent()
        assertThat(result.isCompleted).isFalse()

        links[1] = link("qbdlx")
        found.emit(1L)
        runCurrent()
        assertThat(result.await()).isEqualTo(SongReadingBook.Piece(2f, 0.9f))
        assertThat(fetching).isEqualTo(1)
    }

    @Test fun `every source read with a plain request is measured ahead`() = runTest {
        for ((i, origin) in listOf("qbdlx", "tidal", "jiosaavn", "soundcloud", "youtube").withIndex()) {
            links[i + 1L] = link(origin)
            assertThat(measure("${i + 1}")).isNotNull()
        }
    }

    @Test fun `an add-on's stream, a cloud file, an unnamed source and a preview are never fetched`() = runTest {
        links[1] = link("addon:some.addon")
        links[2] = link("cloud")
        links[3] = link(null)
        links[4] = link("tidal", preview = true)
        links[5] = link("tidal", url = "data:application/dash+xml;base64,AAAA")
        for (id in 1..5) assertThat(measure("$id")).isNull()
        assertThat(streamMeasured).isEmpty()
        assertThat(fetching).isEqualTo(0)
    }

    @Test fun `Download mode fetches nothing`() = runTest {
        links[1] = link("tidal")
        streamingAllowed = false
        assertThat(measure("1")).isNull()
        assertThat(streamMeasured).isEmpty()
    }

    @Test fun `Data saver fetches nothing`() = runTest {
        links[1] = link("youtube")
        dataSaver = true
        assertThat(measure("1")).isNull()
        assertThat(streamMeasured).isEmpty()
    }

    @Test fun `a hi-res stream is not fetched twice over a metered network, but is on Wi-Fi`() = runTest {
        links[1] = link("tidal", rate = 96_000, bits = 24)
        metered = true
        assertThat(measure("1")).isNull()
        metered = false
        assertThat(measure("1")).isNotNull()

        links[2] = link("tidal") // CD quality on mobile data: measured
        metered = true
        assertThat(measure("2")).isNotNull()
    }

    @Test fun `with Tuning off nothing is read or fetched`() = runTest {
        tuningOn = false
        rows[1] = SongPieces.Song("/music/a.flac", 240_000)
        existing += "/music/a.flac"
        links[2] = link("tidal")
        assertThat(measure("1")).isNull()
        assertThat(measure("2")).isNull()
        assertThat(fileMeasured).isEmpty()
        assertThat(wholeFiles).isEmpty()
    }

    @Test fun `Tuning switched off while the link was awaited - nothing is fetched when it comes`() = runTest {
        val result = async { measure("1") }
        runCurrent()
        tuningOn = false
        links[1] = link("tidal")
        found.emit(1L)
        runCurrent()
        assertThat(result.await()).isNull()
        assertThat(streamMeasured).isEmpty()
    }

    @Test fun `a Listen Together override is not measured ahead - its link is never kept`() = runTest {
        links[1] = link("tidal")
        assertThat(measure("pin:yt:abc")).isNull()
        assertThat(fetching).isEqualTo(0)
    }

    @Test fun `a row whose file is gone is a stream`() = runTest {
        rows[1] = SongPieces.Song("/music/gone.flac", 180_000)
        links[1] = link("youtube").copy(songMs = null)
        assertThat(measure("1")).isEqualTo(SongReadingBook.Piece(2f, 0.9f))
        assertThat(streamMeasured).containsExactly("https://cdn.example/song" to 180_000L) // the row's length when the link has none
        assertThat(wholeFiles).isEmpty()
    }
}
