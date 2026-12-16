package com.stash.data.download.files

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.dao.AlbumArtPathChange
import com.stash.core.data.db.dao.DownloadedArtRow
import com.stash.core.data.db.dao.TrackDao
import com.stash.data.download.files.DownloadedArtKeeper.Network
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * #928: the pass that gives every downloaded song a copy of its cover kept on the phone, so it
 * shows offline. [rows] stands in for the tracks table (id, audio file, cover URL, cover file);
 * a "picture" here is `name@px`, its long side the number after the `@`.
 */
class DownloadedArtKeeperTest {

    @get:Rule val tmp = TemporaryFolder()

    private val rows = sortedMapOf<Long, DownloadedArtRow>()
    private val everyRowReads = mutableListOf<Boolean>()
    private val count = MutableStateFlow(0)
    private val trackDao = mockk<TrackDao>()
    private val sources = FakeSources()
    private lateinit var cacheDir: File
    private lateinit var store: DownloadedArtStore
    private lateinit var keeper: DownloadedArtKeeper

    @Before fun setUp() {
        cacheDir = tmp.newFolder("cache")
        store = DownloadedArtStore(File(tmp.newFolder("files"), DownloadedArtStore.DIR_NAME))
        keeper = DownloadedArtKeeper(trackDao, store, sources, cacheDir, passGapMs = 10_000, startDelayMs = 5_000)
        coEvery { trackDao.downloadedArtAfter(any(), any(), any()) } answers {
            val after = firstArg<Long>()
            val limit = secondArg<Int>()
            val everyRow = thirdArg<Boolean>()
            if (after == 0L) everyRowReads += everyRow
            rows.values.filter { it.id > after && (everyRow || it.albumArtPath.isNullOrEmpty()) }.take(limit)
        }
        coEvery { trackDao.setAlbumArtPaths(any()) } answers {
            firstArg<List<AlbumArtPathChange>>().count { c ->
                val row = rows[c.trackId]
                (row != null && row.albumArtPath == c.checkedPath).also { if (it) rows[c.trackId] = row!!.copy(albumArtPath = c.path) }
            }
        }
        coEvery { trackDao.artPathsIn(any()) } answers {
            val dir = "/${firstArg<String>()}/"
            rows.values.mapNotNull { it.albumArtPath }.filter { dir in it.replace('\\', '/') }
        }
        coEvery { trackDao.downloadedArtPathsIn(any()) } answers {
            val dir = "/${firstArg<String>()}/"
            rows.values.mapNotNull { it.albumArtPath }.filter { dir in it.replace('\\', '/') }.distinct()
        }
        coEvery { trackDao.countDownloadedArtOutside(any()) } answers {
            val dir = "/${firstArg<String>()}/"
            rows.values.mapNotNull { it.albumArtPath }.count { File(it).isAbsolute && dir !in it.replace('\\', '/') }
        }
        every { trackDao.observeDownloadedWithoutArtCount() } returns count
    }

    private fun keeper(looksPerPass: Int = DownloadedArtKeeper.LOOKS_PER_PASS) = DownloadedArtKeeper(
        trackDao, store, sources, cacheDir, passGapMs = 10_000, startDelayMs = 5_000,
        looksPerPass = looksPerPass, networkSettleMs = 30_000,
    )

    /** The network goes to [network], as Android's callback would tell it. */
    private fun networkIs(network: Network) {
        sources.network = network
        sources.networkChanges.value = network
    }

    private fun song(id: Long, url: String? = null, path: String? = null) {
        rows[id] = DownloadedArtRow(id, "/music/$id.opus", url, path)
    }

    private fun pic(name: String, px: Int) = "$name@$px".toByteArray()

    /** The picture [id]'s row records now, read from its cover file. */
    private fun coverOf(id: Long): String? = rows[id]?.albumArtPath?.let { String(File(it).readBytes()) }

    private fun isKept(id: Long) = rows[id]?.albumArtPath?.let { File(it).parentFile == store.dir } == true

    private inner class FakeSources : DownloadedArtKeeper.CoverSources {
        val cached = mutableMapOf<String, ByteArray>()
        val embedded = mutableMapOf<String, ByteArray>()
        val remote = mutableMapOf<String, ByteArray>()
        var network = Network.UNMETERED
        val networkChanges = MutableStateFlow(Network.UNMETERED)
        val embeddedReads = mutableListOf<String>()
        val fetches = mutableListOf<String>()

        /** Runs as a song's file is read: lets a test change its row meanwhile. */
        var onEmbeddedRead: (String) -> Unit = {}

        override fun cached(url: String) = cached[url]

        override suspend fun embedded(audioPath: String): ByteArray? {
            embeddedReads += audioPath
            onEmbeddedRead(audioPath)
            return embedded[audioPath]
        }

        override suspend fun fit(bytes: ByteArray) =
            EmbedArtScaler.Fitted(bytes, String(bytes).substringAfter('@', "0").toIntOrNull() ?: 0)

        override fun network() = network

        override fun networkChanges() = networkChanges

        override suspend fun fetched(trackId: Long, url: String): ByteArray? {
            fetches += url
            return remote[url]
        }
    }

    // ---- where a cover comes from ----

    @Test fun `a song with no cover file is given the cover its download cached, kept for good`() = runTest {
        song(1, url = "u1")
        sources.cached["u1"] = pic("cached", 1200)

        assertThat(keeper.runPass()).isEqualTo(1)

        assertThat(isKept(1)).isTrue()
        assertThat(coverOf(1)).isEqualTo("cached@1200")
        assertThat(sources.embeddedReads).isEmpty()
        assertThat(sources.fetches).isEmpty()
    }

    @Test fun `a full-size picture in the file is kept with no connection`() = runTest {
        song(1, url = "u1")
        sources.embedded["/music/1.opus"] = pic("embedded", 1200)
        sources.network = Network.NONE

        keeper.runPass()

        assertThat(coverOf(1)).isEqualTo("embedded@1200")
        assertThat(sources.fetches).isEmpty()
    }

    @Test fun `on wi-fi a small picture is passed over for the full-size cover`() = runTest {
        song(1, url = "u1")
        sources.cached["u1"] = pic("cached", 226)
        sources.embedded["/music/1.opus"] = pic("embedded", 640)
        sources.remote["u1"] = pic("remote", 1200)

        keeper.runPass()

        assertThat(coverOf(1)).isEqualTo("remote@1200")
    }

    @Test fun `on mobile data the picture on the phone is kept, the bigger one, and nothing is fetched`() = runTest {
        song(1, url = "u1")
        sources.cached["u1"] = pic("cached", 226)
        sources.embedded["/music/1.opus"] = pic("embedded", 640)
        sources.remote["u1"] = pic("remote", 1200)
        sources.network = Network.METERED

        keeper.runPass()

        assertThat(coverOf(1)).isEqualTo("embedded@640")
        assertThat(sources.fetches).isEmpty()
    }

    @Test fun `on mobile data a song with no picture on the phone fetches its cover`() = runTest {
        song(1, url = "u1")
        sources.remote["u1"] = pic("remote", 1200)
        sources.network = Network.METERED

        keeper.runPass()

        assertThat(coverOf(1)).isEqualTo("remote@1200")
    }

    @Test fun `offline a small picture is kept rather than nothing, and a failed fetch falls back to it`() = runTest {
        song(1, url = "u1")
        song(2, url = "u2")
        sources.embedded["/music/1.opus"] = pic("small1", 640)
        sources.embedded["/music/2.opus"] = pic("small2", 640)

        sources.network = Network.NONE
        keeper.runPass()
        assertThat(coverOf(1)).isEqualTo("small1@640")
        assertThat(coverOf(2)).isEqualTo("small2@640")
        assertThat(sources.fetches).isEmpty()

        // On wi-fi with the fetch failing: the small one still.
        song(3, url = "u3")
        sources.embedded["/music/3.opus"] = pic("small3", 640)
        sources.network = Network.UNMETERED
        keeper.runPass()
        assertThat(sources.fetches).containsExactly("u3")
        assertThat(coverOf(3)).isEqualTo("small3@640")
    }

    @Test fun `a picture that can't be read is no picture`() = runTest {
        song(1, url = "u1")
        sources.cached["u1"] = "garbage".toByteArray()
        sources.network = Network.NONE

        keeper.runPass()

        assertThat(rows[1]?.albumArtPath).isNull()
    }

    // ---- one look per album ----

    @Test fun `the songs of one album are given one file from one look`() = runTest {
        song(1, url = "album")
        song(2, url = "album")
        song(3, url = "album")
        sources.embedded["/music/1.opus"] = pic("embedded", 1200)

        assertThat(keeper.runPass()).isEqualTo(3)

        assertThat(sources.embeddedReads).containsExactly("/music/1.opus")
        assertThat(rows.values.map { it.albumArtPath }.toSet()).hasSize(1)
        assertThat(store.dir.list()!!.toList()).hasSize(1)
    }

    @Test fun `a big library is read and written a page at a time`() = runTest {
        for (id in 1L..1234L) song(id, url = "album${id % 3}")
        for (i in 0..2) sources.cached["album$i"] = pic("cover$i", 1200)

        assertThat(keeper.runPass()).isEqualTo(1234)

        assertThat(rows.values.all { it.albumArtPath != null }).isTrue()
        assertThat(store.dir.list()!!.toList()).hasSize(3)
    }

    // ---- covers already recorded ----

    @Test fun `a cover in cacheDir (an older import's) is moved to where it is kept`() = runTest {
        val old = File(cacheDir, "albumart/local_1.jpg").apply { parentFile!!.mkdirs(); writeBytes(pic("import", 600)) }
        song(1, path = old.absolutePath)

        keeper.runPass()

        assertThat(isKept(1)).isTrue()
        assertThat(coverOf(1)).isEqualTo("import@600")
        assertThat(sources.embeddedReads).isEmpty()
    }

    @Test fun `a recorded cover that has gone is found again, or forgotten so the URL shows`() = runTest {
        val gone = File(cacheDir, "albumart/gone.jpg").absolutePath
        song(1, url = "u1", path = gone)
        song(2, url = "u2", path = gone)
        sources.embedded["/music/1.opus"] = pic("embedded", 1200)
        sources.network = Network.NONE

        keeper.runPass()

        assertThat(coverOf(1)).isEqualTo("embedded@1200")
        assertThat(rows[2]?.albumArtPath).isNull()

        // Not looked for again until the next start, even when it could be found now.
        sources.embedded["/music/2.opus"] = pic("late", 1200)
        val reads = sources.embeddedReads.size
        keeper.runPass()
        assertThat(rows[2]?.albumArtPath).isNull()
        assertThat(sources.embeddedReads).hasSize(reads)
    }

    @Test fun `a cover kept for good, or one that isn't a file, is left alone`() = runTest {
        val kept = store.save(pic("kept", 1200))!!
        song(1, url = "u1", path = kept)
        song(2, url = "u2", path = "content://media/external/images/2")
        sources.cached["u1"] = pic("other", 1200)
        sources.cached["u2"] = pic("other", 1200)

        assertThat(keeper.runPass()).isEqualTo(0)

        assertThat(rows[1]?.albumArtPath).isEqualTo(kept)
        assertThat(rows[2]?.albumArtPath).isEqualTo("content://media/external/images/2")
    }

    @Test fun `with nothing to repair, the start's pass reads only the songs with no cover file`() = runTest {
        song(1, url = "u1", path = store.save(pic("kept", 1200))!!)
        song(2, url = "u2")
        sources.cached["u2"] = pic("cover", 1200)

        keeper.runPass()
        keeper.runPass()

        assertThat(everyRowReads).containsExactly(false, false).inOrder()
        assertThat(coverOf(2)).isEqualTo("cover@1200")
    }

    @Test fun `a kept cover that has gone makes the start's pass read every song, and only that one`() = runTest {
        val gone = File(store.save(pic("gone", 1200))!!)
        song(1, url = "u1", path = gone.absolutePath)
        gone.delete()
        sources.cached["u1"] = pic("again", 1200)

        keeper.runPass()
        keeper.runPass()

        assertThat(everyRowReads).containsExactly(true, false).inOrder()
        assertThat(coverOf(1)).isEqualTo("again@1200")
    }

    @Test fun `a cover file outside the store makes the start's pass read every song`() = runTest {
        val old = File(cacheDir, "albumart/local_1.jpg").apply { parentFile!!.mkdirs(); writeBytes(pic("import", 600)) }
        song(1, path = old.absolutePath)

        keeper.runPass()
        keeper.runPass()

        assertThat(everyRowReads).containsExactly(true, false).inOrder()
        assertThat(isKept(1)).isTrue()
    }

    // ---- bounded work per pass ----

    @Test fun `a pass reads at most its share of audio files, and the next goes on from there`() = runTest {
        val keeper = keeper(looksPerPass = 2)
        for (id in 1L..5L) {
            song(id, url = "u$id")
            sources.embedded["/music/$id.opus"] = pic("e$id", 1200)
        }

        assertThat(keeper.runPass()).isEqualTo(2)
        assertThat(sources.embeddedReads).hasSize(2)
        assertThat(keeper.runPass()).isEqualTo(2)
        assertThat(keeper.runPass()).isEqualTo(1)

        assertThat(sources.embeddedReads).containsExactly(
            "/music/1.opus", "/music/2.opus", "/music/3.opus", "/music/4.opus", "/music/5.opus",
        ).inOrder()
        assertThat((1L..5L).map { coverOf(it) }).containsExactly("e1@1200", "e2@1200", "e3@1200", "e4@1200", "e5@1200").inOrder()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `a pass that stopped at its share runs again a gap later, with no download to wake it`() = runTest {
        val keeper = keeper(looksPerPass = 2)
        for (id in 1L..5L) {
            song(id, url = "u$id")
            sources.embedded["/music/$id.opus"] = pic("e$id", 1200)
        }

        keeper.start(backgroundScope)
        advanceTimeBy(5_001)
        assertThat(rows.values.count { it.albumArtPath != null }).isEqualTo(2)
        advanceTimeBy(10_000)
        assertThat(rows.values.count { it.albumArtPath != null }).isEqualTo(4)
        advanceTimeBy(10_000)
        assertThat(rows.values.count { it.albumArtPath != null }).isEqualTo(5)
        assertThat(sources.embeddedReads).hasSize(5)
    }

    // ---- a connection coming back ----

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `a song that found nothing offline is looked at again once a network stays up, and not before`() = runTest {
        val keeper = keeper()
        networkIs(Network.NONE)
        song(1, url = "u1")
        sources.remote["u1"] = pic("remote1", 1200)

        keeper.start(backgroundScope)
        advanceTimeBy(5_001)
        assertThat(sources.embeddedReads).containsExactly("/music/1.opus")
        assertThat(rows[1]?.albumArtPath).isNull()

        // A download lands, still offline: its song is looked at, the waiting one is not.
        song(2, url = "u2")
        sources.remote["u2"] = pic("remote2", 1200)
        count.value = 1
        advanceTimeBy(10_000)
        assertThat(sources.embeddedReads).containsExactly("/music/1.opus", "/music/2.opus")
        assertThat(sources.fetches).isEmpty()

        networkIs(Network.UNMETERED)
        advanceTimeBy(29_000)
        assertThat(sources.fetches).isEmpty()

        advanceTimeBy(1_001)
        assertThat(sources.fetches).containsExactly("u1", "u2")
        assertThat(coverOf(1)).isEqualTo("remote1@1200")
        assertThat(coverOf(2)).isEqualTo("remote2@1200")
        // Their files were read once: they hold no picture.
        assertThat(sources.embeddedReads).hasSize(2)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `a network that drops before it settles brings no retry, the next one that stays up does`() = runTest {
        val keeper = keeper()
        networkIs(Network.NONE)
        song(1, url = "u1")
        sources.remote["u1"] = pic("remote", 1200)
        keeper.start(backgroundScope)
        advanceTimeBy(5_001)

        networkIs(Network.UNMETERED)
        advanceTimeBy(20_000)
        networkIs(Network.NONE)
        advanceTimeBy(60_000)
        assertThat(sources.fetches).isEmpty()

        networkIs(Network.UNMETERED)
        advanceTimeBy(30_001)
        assertThat(sources.fetches).containsExactly("u1")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `on mobile data the retry fetches only what has no picture on the phone`() = runTest {
        val keeper = keeper()
        networkIs(Network.NONE)
        song(1, url = "u1")
        song(2, url = "u2")
        sources.remote["u1"] = pic("remote1", 1200)
        sources.remote["u2"] = pic("remote2", 1200)
        keeper.start(backgroundScope)
        advanceTimeBy(5_001)
        assertThat(rows.values.all { it.albumArtPath == null }).isTrue()

        // Meanwhile a small cover of song 2's album reached the phone.
        sources.cached["u2"] = pic("small2", 640)
        networkIs(Network.METERED)
        advanceTimeBy(30_001)

        assertThat(sources.fetches).containsExactly("u1")
        assertThat(coverOf(1)).isEqualTo("remote1@1200")
        assertThat(coverOf(2)).isEqualTo("small2@640")
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `a song that found nothing with the network up, or has no address, waits for the next start`() = runTest {
        val keeper = keeper()
        song(1, url = "u1") // the fetch fails online
        song(2) // no address to fetch
        keeper.start(backgroundScope)
        advanceTimeBy(5_001)
        assertThat(sources.fetches).containsExactly("u1")

        networkIs(Network.NONE)
        advanceTimeBy(1_000)
        networkIs(Network.UNMETERED)
        advanceTimeBy(60_000)

        assertThat(sources.fetches).containsExactly("u1")
        assertThat(sources.embeddedReads).hasSize(2)
    }

    @Test fun `a row written meanwhile keeps what was written to it`() = runTest {
        song(1, url = "u1")
        sources.embedded["/music/1.opus"] = pic("embedded", 1200)
        sources.onEmbeddedRead = { rows[1] = rows[1]!!.copy(albumArtPath = "/elsewhere/cover.jpg") }

        assertThat(keeper.runPass()).isEqualTo(0)

        assertThat(rows[1]?.albumArtPath).isEqualTo("/elsewhere/cover.jpg")
    }

    // ---- covers nothing records ----

    @Test fun `the start's pass deletes kept covers no song records once they are an hour old`() = runTest {
        val recorded = store.save(pic("recorded", 1200))!!
        song(1, url = "u1", path = recorded)
        val stale = File(store.save(pic("stale", 1200))!!)
        stale.setLastModified(System.currentTimeMillis() - 2 * 60 * 60 * 1000L)
        val fresh = File(store.save(pic("fresh", 1200))!!)

        keeper.runPass()

        assertThat(File(recorded).exists()).isTrue()
        assertThat(stale.exists()).isFalse()
        assertThat(fresh.exists()).isTrue()

        // Only the start's pass sweeps.
        fresh.setLastModified(System.currentTimeMillis() - 2 * 60 * 60 * 1000L)
        keeper.runPass()
        assertThat(fresh.exists()).isTrue()
    }

    // ---- when it runs ----

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `it runs after start, then again when a download lands`() = runTest {
        song(1, url = "u1")
        sources.cached["u1"] = pic("one", 1200)

        keeper.start(backgroundScope)
        runCurrent()
        assertThat(rows[1]?.albumArtPath).isNull()

        advanceTimeBy(5_001)
        assertThat(coverOf(1)).isEqualTo("one@1200")

        // A download lands: the count of songs with no cover file changes.
        song(2, url = "u2")
        sources.cached["u2"] = pic("two", 1200)
        count.value = 1
        advanceTimeBy(10_001)
        assertThat(coverOf(2)).isEqualTo("two@1200")
    }
}
