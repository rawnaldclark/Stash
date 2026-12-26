package com.stash.data.lyrics.sidecar

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.LyricsEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.prefs.StoragePreference
import com.stash.data.lyrics.source.SpicyLyricsSource
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

/**
 * Robolectric-backed sidecar-writer tests. Internal-storage paths are
 * exercised against a [TemporaryFolder] so we can assert real file
 * contents; the SAF path is intentionally NOT exercised here (it
 * would require a SAF document-tree provider, which isn't viable in
 * Robolectric without a heavy stub) — coverage of the SAF branch is
 * done on-device in Task 14.
 *
 * The minimum surface verified here:
 *   1. internal-storage write lands `<basename>.lrc` next to the audio
 *      with the canonical header tags + body
 *   2. syncedLrc is preferred when present, plainText is the fallback
 *   3. instrumental (both null) is rejected without writing
 *   4. a missing track row throws
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class LyricsSidecarWriterTest {

    @get:Rule val tmp = TemporaryFolder()

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test fun `internal storage path writes basename dot lrc next to audio`() = runTest {
        val audio = tmp.newFile("Off The Grid.opus")
        val track = stubTrack(
            filePath = audio.absolutePath,
            title = "Off The Grid",
            artist = "Kanye West",
            album = "DONDA",
        )
        val writer = makeWriter(track)

        writer.write(track.id, lyricsEntity(syncedLrc = "[00:01.00]hello", plainText = "hello"))

        val sidecar = File(audio.parent, "Off The Grid.lrc")
        assertTrue("sidecar must exist", sidecar.exists())
        val body = sidecar.readText(Charsets.UTF_8)
        assertTrue("LRC header carries title tag: $body", body.contains("[ti:Off The Grid]"))
        assertTrue("LRC header carries artist tag: $body", body.contains("[ar:Kanye West]"))
        assertTrue("LRC header carries album tag: $body", body.contains("[al:DONDA]"))
        assertTrue("synced body present: $body", body.contains("[00:01.00]hello"))
        assertTrue("by tag stamped: $body", body.contains("[by:Stash]"))
    }

    @Test fun `prefers syncedLrc, falls back to plain when synced is null`() = runTest {
        val audio = tmp.newFile("track.flac")
        val track = stubTrack(filePath = audio.absolutePath)
        val writer = makeWriter(track)

        writer.write(track.id, lyricsEntity(syncedLrc = null, plainText = "plain text only"))

        val sidecar = File(audio.parent, "track.lrc")
        assertTrue("sidecar exists when plain-text only", sidecar.exists())
        val body = sidecar.readText(Charsets.UTF_8)
        assertTrue("plain text written: $body", body.contains("plain text only"))
    }

    @Test fun `blank syncedLrc falls back to nonblank plain text on filesystem`() = runTest {
        val audio = tmp.newFile("blank-synced.flac")
        val track = stubTrack(filePath = audio.absolutePath)
        val writer = makeWriter(track)

        writer.write(track.id, lyricsEntity(syncedLrc = " \n\t ", plainText = "fallback words"))

        val sidecar = File(audio.parent, "blank-synced.lrc")
        assertTrue("sidecar exists for plain-text fallback", sidecar.exists())
        assertTrue(
            "nonblank plain text replaces blank synced text",
            sidecar.readText(Charsets.UTF_8).endsWith("fallback words"),
        )
    }

    @Test fun `blank lyrics throws instead of silently skipping`() = runTest {
        val audio = tmp.newFile("inst.opus")
        val track = stubTrack(filePath = audio.absolutePath)
        val writer = makeWriter(track)

        assertThrows(IOException::class.java) {
            runBlocking { writer.write(track.id, lyricsEntity(instrumental = true)) }
        }
        val sidecar = File(audio.parent, "inst.lrc")
        assertFalse("sidecar must NOT exist for instrumental", sidecar.exists())
    }

    @Test fun `missing track throws instead of silently skipping`() = runTest {
        val trackDao = mockk<TrackDao>()
        coEvery { trackDao.getById(99L) } returns null
        val storagePrefs = mockk<StoragePreference>()
        // Should not even touch storage prefs when the track row is gone.
        val writer = LyricsSidecarWriter(trackDao = trackDao, context = context, storagePreference = storagePrefs)

        assertThrows(IOException::class.java) {
            runBlocking { writer.write(99L, lyricsEntity(syncedLrc = "x", plainText = "x")) }
        }
    }

    @Test fun `instrumental short-circuit precedes track lookup`() = runTest {
        // Even if a caller bypasses LyricsRepository's instrumental guard,
        // the writer must reject the body before touching the DAO.
        val trackDao = mockk<TrackDao>()
        // No `coEvery` stub for getById — if the writer reaches the DAO
        // it will throw, failing the test.
        val storagePrefs = mockk<StoragePreference>()
        val writer = LyricsSidecarWriter(trackDao = trackDao, context = context, storagePreference = storagePrefs)

        assertThrows(IOException::class.java) {
            runBlocking { writer.write(1L, lyricsEntity(instrumental = true)) }
        }
    }

    private fun makeWriter(track: TrackEntity): LyricsSidecarWriter {
        val trackDao = mockk<TrackDao>()
        coEvery { trackDao.getById(track.id) } returns track
        val storagePrefs = mockk<StoragePreference>()
        // Internal-storage tests don't reach the SAF path, but the prefs
        // call is read defensively even on the File path in some impl
        // variants — return null (= internal mode) so the writer commits
        // to the File branch.
        coEvery { storagePrefs.externalTreeUri } returns flowOf<Uri?>(null)
        return LyricsSidecarWriter(trackDao = trackDao, context = context, storagePreference = storagePrefs)
    }

    private fun stubTrack(
        filePath: String,
        title: String = "T",
        artist: String = "A",
        album: String = "AL",
        albumArtist: String = "",
        durationMs: Long = 0L,
    ): TrackEntity = TrackEntity(
        id = 1L,
        title = title,
        artist = artist,
        album = album,
        albumArtist = albumArtist,
        durationMs = durationMs,
        filePath = filePath,
    )

    private fun lyricsEntity(
        syncedLrc: String? = null,
        plainText: String? = null,
        instrumental: Boolean = false,
        ttml: String? = null,
    ) = LyricsEntity(
        trackId = 1L,
        plainText = plainText,
        syncedLrc = syncedLrc,
        instrumental = instrumental,
        language = null,
        source = "lrclib",
        sourceLyricsId = "42",
        fetchedAt = 1_700_000_000_000L,
        ttml = ttml,
    )

    // ── TTML behavior ────────────────────────────────────────────────────────────────────────

    @Test fun `existing track with TTML keeps its lrc and gets a ttml alongside it`() = runTest {
        val audio = tmp.newFile("existing.flac")
        // The .lrc already being on disk is what "existing track" means here — this write must
        // not delete it. An earlier version of the writer did delete the .lrc once a track had
        // TTML, which meant external-player (PowerAmp/VLC/Musicolet) users lost lyrics across
        // most of their library the first time the TTML upgrade ran.
        File(audio.parent, "existing.lrc").writeText("[00:01.00]old body", Charsets.UTF_8)
        val track = stubTrack(filePath = audio.absolutePath)
        val writer = makeWriter(track)

        writer.write(
            track.id,
            lyricsEntity(syncedLrc = "[00:01.00]new body", plainText = "new body", ttml = "<tt>new</tt>"),
        )

        val lrc = File(audio.parent, "existing.lrc")
        val ttmlFile = File(audio.parent, "existing.ttml")
        assertTrue(".lrc must still exist", lrc.exists())
        assertTrue(".ttml must be written alongside it", ttmlFile.exists())
        assertTrue(".lrc refreshed with this fetch's body", lrc.readText(Charsets.UTF_8).contains("new body"))
        assertEquals("<tt>new</tt>", ttmlFile.readText(Charsets.UTF_8))
    }

    @Test fun `brand-new track with TTML writes both ttml and lrc`() = runTest {
        val audio = tmp.newFile("brandnew.flac")
        val track = stubTrack(filePath = audio.absolutePath)
        val writer = makeWriter(track)

        writer.write(
            track.id,
            lyricsEntity(syncedLrc = "[00:01.00]hi", plainText = "hi", ttml = "<tt>hi</tt>"),
        )

        assertTrue(".ttml must exist", File(audio.parent, "brandnew.ttml").exists())
        assertTrue(
            "a new download gets an .lrc too, so external players see its lyrics",
            File(audio.parent, "brandnew.lrc").exists(),
        )
    }

    @Test fun `writeLrcSidecar always writes lrc regardless of ttml or new-track state`() = runTest {
        val audio = tmp.newFile("saveaction.flac")
        val track = stubTrack(filePath = audio.absolutePath)
        val writer = makeWriter(track)

        // Simulates the "Save with song file" button.
        writer.writeLrcSidecar(track.id, lyricsEntity(syncedLrc = "[00:01.00]saved", plainText = "saved"))

        val lrc = File(audio.parent, "saveaction.lrc")
        assertTrue("explicit save always produces an .lrc", lrc.exists())
        assertTrue(lrc.readText(Charsets.UTF_8).contains("saved"))
    }

    @Test fun `deleteTtmlSidecar removes only the ttml file, leaves lrc untouched`() = runTest {
        val audio = tmp.newFile("wipe.flac")
        File(audio.parent, "wipe.lrc").writeText("keep me", Charsets.UTF_8)
        File(audio.parent, "wipe.ttml").writeText("<tt>drop me</tt>", Charsets.UTF_8)
        val track = stubTrack(filePath = audio.absolutePath)
        val writer = makeWriter(track)

        writer.deleteTtmlSidecar(track.id)

        assertFalse(".ttml must be gone", File(audio.parent, "wipe.ttml").exists())
        assertTrue(".lrc must be untouched", File(audio.parent, "wipe.lrc").exists())
        assertEquals("keep me", File(audio.parent, "wipe.lrc").readText(Charsets.UTF_8))
    }

    // ── Spicy Lyrics' terms §5: its data is never a file, and the files older builds wrote are cleaned up ──

    @Test fun `a Spicy Lyrics row is never written as a file`() = runTest {
        val audio = tmp.newFile("never.flac")
        val track = stubTrack(filePath = audio.absolutePath)
        val writer = makeWriter(track)
        val spicy = lyricsEntity(syncedLrc = "[00:01.00]hi", plainText = "hi", ttml = "<tt>hi</tt>")
            .copy(source = SpicyLyricsSource.SOURCE_ID)

        assertThrows(IOException::class.java) { runBlocking { writer.write(track.id, spicy) } }
        assertThrows(IOException::class.java) { runBlocking { writer.writeLrcSidecar(track.id, spicy) } }

        assertFalse(File(audio.parent, "never.lrc").exists())
        assertFalse(File(audio.parent, "never.ttml").exists())
    }

    @Test fun `deleteSidecars removes the ttml written from the row and the lrc that carries Stash's line`() = runTest {
        val audio = tmp.newFile("old.flac")
        File(audio.parent, "old.ttml").writeText("<tt>from the row</tt>\n", Charsets.UTF_8)
        File(audio.parent, "old.lrc").writeText("[ti:T]\n[by:Stash]\n[00:01.00]hello", Charsets.UTF_8)
        val track = stubTrack(filePath = audio.absolutePath)

        makeWriter(track).deleteSidecars(track.id, "<tt>from the row</tt>")

        assertFalse(".ttml Stash wrote from the row must be gone", File(audio.parent, "old.ttml").exists())
        assertFalse(".lrc with Stash's line must be gone", File(audio.parent, "old.lrc").exists())
    }

    @Test fun `deleteSidecars leaves a ttml and an lrc that are not Stash's`() = runTest {
        val audio = tmp.newFile("own.flac")
        val ttml = File(audio.parent, "own.ttml").apply { writeText("<tt xml:lang=\"en\">my own</tt>", Charsets.UTF_8) }
        val lrc = File(audio.parent, "own.lrc").apply { writeText("[00:01.00]my own", Charsets.UTF_8) }
        val track = stubTrack(filePath = audio.absolutePath)
        val writer = makeWriter(track)

        writer.deleteSidecars(track.id, "<tt>from the row</tt>")
        writer.deleteSidecars(track.id, null) // a line-synced row has no TTML of its own

        assertEquals("<tt xml:lang=\"en\">my own</tt>", ttml.readText(Charsets.UTF_8))
        assertEquals("[00:01.00]my own", lrc.readText(Charsets.UTF_8))
    }

    @Test fun `deleteSidecars removes a ttml in the shape Stash builds from a Spicy answer, whatever the row holds now`() = runTest {
        val audio = tmp.newFile("stale.flac")
        File(audio.parent, "stale.ttml")
            .writeText(SpicyLyricsSource.BUILT_TTML_HEAD + "<body dur=\"1.000\"></body></tt>", Charsets.UTF_8)
        val track = stubTrack(filePath = audio.absolutePath)

        makeWriter(track).deleteSidecars(track.id, null)

        assertFalse(File(audio.parent, "stale.ttml").exists())
    }

    @Test fun `deleteTtmlSidecar on a missing track is a silent no-op`() = runTest {
        val trackDao = mockk<TrackDao>()
        coEvery { trackDao.getById(99L) } returns null
        val storagePrefs = mockk<StoragePreference>()
        val writer = LyricsSidecarWriter(trackDao = trackDao, context = context, storagePreference = storagePrefs)

        // Should not throw.
        writer.deleteTtmlSidecar(99L)
    }
}
