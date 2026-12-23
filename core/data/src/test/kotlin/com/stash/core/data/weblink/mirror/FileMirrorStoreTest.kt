package com.stash.core.data.weblink.mirror

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.weblink.handoff.WireSong
import com.stash.core.model.weblink.Hlc
import java.io.File
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The mirror's file: what it gives back, what it costs in memory, and what is read of it without the songs. */
@RunWith(RobolectricTestRunner::class)
class FileMirrorStoreTest {
    @get:Rule val dir = TemporaryFolder()

    private val prefs = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("mirror_test", Context.MODE_PRIVATE)
    private val file by lazy { File(dir.root, "m.json.gz") }
    private val store by lazy { FileMirrorStore(file, prefs) }
    private val at = Hlc(5, 0, "d_aaaaaaaa")

    /** A song of its own each time, as a decode without sharing makes them. */
    private fun song(i: Int) = WireSong(
        title = "Señorita 🎸 $i", artist = "Artist ${i % 900}", album = "Album ${i % 4_000}", durationMs = 200_000L + i,
        spotifyId = "%022d".format(i), refs = mapOf("youtube" to "%011d".format(i)), artwork = listOf("https://i.scdn.co/image/%040d".format(i)),
    )

    private fun record(playlists: Int, songs: Int): MirrorRecord {
        fun items(p: Int, n: Int = songs) = List(n) { song((p * 37 + it) % 60_000) }
        val ids = List(playlists) { "pl_$it" }
        return MirrorRecord(
            spaceId = "s1",
            seen = 292,
            view = SpaceView(
                likes = List(3) { ViewLike(song(it), it != 1, at, 4) },
                plays = List(2) { ViewPlay(song(it), 9L + it, "d_aaaaaaaa", 4) },
                playlists = ids.withIndex().associate { (p, id) -> id to ViewPl("List $p", items(p), ro = p % 2 == 0, at = at, hash = "h", seq = 4) },
            ),
            basePlaylists = ids.withIndex().associate { (p, id) -> id to BasePl("List $p", items(p), ro = p % 2 == 0, at = at, hash = "h") },
            pastPlaylists = ids.withIndex().associate { (p, id) -> id to List(2) { BasePl("List $p", items(p, songs - 1 - it), at = at, hash = "h$it") } },
            map = ids.withIndex().associate { (p, id) -> id to MappedPl(p + 1L) },
            lastRunAt = 10,
            lastResult = "ok",
        )
    }

    @Test fun `what is saved is read back the same`() = runTest {
        val r = record(playlists = 5, songs = 40)
        store.save(r)
        assertThat(store.load()).isEqualTo(r)
        assertThat(store.savedMap("s1")).isEqualTo(r.map)
    }

    @Test fun `a playlist's songs are held once, however many of its versions name them`() = runTest {
        store.save(record(playlists = 2, songs = 40))
        val r = store.load()!!
        for ((id, pl) in r.view.playlists) pl.items!!.forEachIndexed { i, s ->
            assertThat(r.basePlaylists.getValue(id).items!![i]).isSameInstanceAs(s)
            if (i < 38) for (past in r.pastPlaylists.getValue(id)) assertThat(past.items!![i]).isSameInstanceAs(s)
        }
    }

    @Test fun `what this phone's lists held of a like is kept, few lists for however many likes, and not noted where it wasn't`() = runTest {
        val r = MirrorRecord(
            spaceId = "s1",
            baseLikes = listOf(
                BaseLike(song(1), true, at, listOf("stash", "spotify"), listOf("spotify")),
                BaseLike(song(2), true, at, listOf("spotify"), listOf("spotify")),
                BaseLike(song(3), true, at, listOf("stash"), emptyList()),
                BaseLike(song(4), true, at, listOf("spotify")), // as 0.9.128 wrote every like
                BaseLike(song(5), false, at),
            ),
        )
        store.save(r)
        val back = store.load()!!
        assertThat(back).isEqualTo(r)
        assertThat(back.baseLikes[1].listed).isSameInstanceAs(back.baseLikes[0].listed)
        val text = GZIPInputStream(file.inputStream()).use { it.readBytes() }.decodeToString()
        assertThat(Regex("\"listed\"").findAll(text).count()).isEqualTo(3)
    }

    @Test fun `the summary says what the record does, without its songs`() = runTest {
        val r = record(playlists = 5, songs = 40)
        store.save(r)
        assertThat(store.summary()).isEqualTo(MirrorSummary.of(r))
    }

    @Test fun `how a stopped run ended is noted beside the record, until a later run ends`() = runTest {
        val r = record(playlists = 2, songs = 5)
        store.save(r)
        val before = file.readBytes()
        assertThat(store.noteEnd("s1", at = 20, how = "retry")?.lastResult).isEqualTo("retry")
        assertThat(file.readBytes()).isEqualTo(before)
        assertThat(store.load()!!.lastRunAt).isEqualTo(20)
        assertThat(store.summary()!!.lastResult).isEqualTo("retry")

        store.save(r.copy(lastRunAt = 30, lastResult = "ok"))
        assertThat(store.load()!!.lastResult).isEqualTo("ok")
        assertThat(store.noteEnd("another", at = 40, how = "retry")).isNull()
        assertThat(store.summary()!!.lastRunAt).isEqualTo(30)

        store.clear()
        store.save(r)
        assertThat(store.summary()!!.lastRunAt).isEqualTo(10)
    }

    @Test fun `what was kept for the library a restore swapped out counts as nothing, also what the app still wrote then`() = runTest {
        var swaps = 3L
        fun started() = FileMirrorStore(file, prefs) { swaps }
        val r = record(playlists = 2, songs = 5)
        val before = started()
        before.save(r)
        assertThat(started().load()).isEqualTo(r)

        swaps++
        assertThat(before.swapped()).isTrue()
        before.save(r) // a run that was under way
        val after = started()
        assertThat(after.swapped()).isFalse()
        assertThat(after.load()).isNull()
        assertThat(after.summary()).isNull()
        assertThat(after.savedMap("s1")).isEmpty()
        assertThat(after.noteEnd("s1", at = 20, how = "retry")).isNull()

        after.save(r)
        assertThat(after.savedMap("s1")).isEqualTo(r.map)
        assertThat(started().load()).isEqualTo(r)
    }

    @Test fun `a run still going keeps nothing once a restore has swapped the library`() = runTest {
        var swaps = 3L
        fun started() = FileMirrorStore(file, prefs) { swaps }
        val r = record(playlists = 2, songs = 5)
        val running = started()
        running.save(r)
        swaps++
        running.save(r.copy(map = emptyMap()))
        swaps-- // that restore was taken back: the record is the one from before it
        assertThat(started().load()).isEqualTo(r)
        assertThat(started().savedMap("s1")).isEqualTo(r.map)
    }

    @Test fun `before a restore the record says which library it is about, and an earlier library's stays that one's`() = runTest {
        var swaps = 2L
        fun started() = FileMirrorStore(file, prefs) { swaps }
        val r = record(playlists = 1, songs = 5)

        // An older version's record, which nothing has read since
        FileMirrorStore(file, null).save(r)
        assertThat(started().saysLibrary()).isTrue()
        swaps++ // the restore
        assertThat(started().load()).isNull()

        // Another restore is asked for, and refused or taken back: what is kept is no more this library's than it was
        assertThat(started().saysLibrary()).isTrue()
        assertThat(started().load()).isNull()
    }

    @Test fun `a record from a version that didn't say which library it is about is the one's here, until a restore`() = runTest {
        FileMirrorStore(file, null).save(record(playlists = 1, songs = 5))
        var swaps = 2L // a restore long ago
        fun started() = FileMirrorStore(file, prefs) { swaps }
        assertThat(started().summary()).isNotNull()
        assertThat(started().load()).isNotNull()
        swaps++
        assertThat(started().load()).isNull()
    }

    @Test fun `a file that can't be read starts again`() = runTest {
        file.writeText("not a record")
        assertThat(store.load()).isNull()
        assertThat(store.summary()).isNull()
    }
}
