package com.stash.core.data.library.duplicates

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.files.LocalFileOps
import com.stash.core.model.PlaylistType
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Library Health → Possible duplicates ([PossibleDuplicates]) on a real database: the uncertain
 * pairs are offered with the best row to keep first, "Not a duplicate" is remembered, a Merge keeps
 * the row the user picks, and the extra file goes only after the rows are merged.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class PossibleDuplicatesTest {

    @get:Rule val tmp = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: StashDatabase
    private lateinit var f: DuplicateFixtures
    private lateinit var duplicates: PossibleDuplicates

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, StashDatabase::class.java).allowMainThreadQueries().build()
        f = DuplicateFixtures(db)
        duplicates = PossibleDuplicates(db, TrackMerger(db), LocalFileOps(context))
    }

    @After fun tearDown() = db.close()

    @Test fun `two uploads of one song are offered with the downloaded row first`() = runBlocking {
        val downloaded = f.song(youtubeId = "handVideo01", spotifyUri = "spotify:track:so", file = "/music/so.flac", format = "flac")
        val other = f.song(youtubeId = "otherVideo1", plays = 9)
        f.member(f.playlist("Liked", type = PlaylistType.LIKED_SONGS), other, position = 0)

        val pair = duplicates.find().single()

        assertEquals(DuplicateKind.TWO_UPLOADS, pair.kind)
        assertEquals("downloaded beats more plays", downloaded, pair.keeper.id)
        assertEquals(other, pair.other.id)
        assertFalse(pair.removesAFile)
        assertTrue(pair.mayKeep(pair.keeper))
        assertFalse("the song's only file stays", pair.mayKeep(pair.other))
    }

    @Test fun `different version words of one length are offered, a much longer one is not`() = runBlocking {
        f.song(youtubeId = "studioVideo", file = "/music/studio.flac")
        f.song(title = "Starting Over (Live)", youtubeId = "liveVideo01", lengthMs = 309_000L)
        f.song(title = "Starting Over (Extended Mix)", youtubeId = "extended001", lengthMs = 420_000L)

        val pair = duplicates.find().single()

        assertEquals(DuplicateKind.VERSION_WORDS, pair.kind)
        assertEquals("Starting Over (Live)", pair.other.title)
    }

    @Test fun `explicit against clean and a flagged row are never offered`() = runBlocking {
        f.song(youtubeId = "explicit001", explicit = true, file = "/music/e.flac")
        f.song(youtubeId = "clean000001", explicit = false)
        f.song(title = "Other", youtubeId = "otherOne001", file = "/music/o.flac")
        f.song(title = "Other", youtubeId = "otherTwo001", flagged = true)

        assertTrue(duplicates.find().isEmpty())
    }

    @Test fun `not a duplicate is remembered and the pair never comes back`() = runBlocking {
        val a = f.song(youtubeId = "handVideo01", file = "/music/so.flac")
        val b = f.song(youtubeId = "otherVideo1")
        assertEquals(1, duplicates.find().size)

        duplicates.dismiss(b, a)

        assertTrue(duplicates.find().isEmpty())
        assertTrue("a new reader of the same library agrees", PossibleDuplicates(db, TrackMerger(db), LocalFileOps(context)).find().isEmpty())
        assertNotNull(f.row(a)); assertNotNull(f.row(b))
    }

    @Test fun `merging two files keeps the chosen row and deletes the other file after the merge`() = runBlocking {
        val flac = tmp.newFile("starting-over.flac").apply { writeBytes(ByteArray(64)) }
        val opus = tmp.newFile("starting-over.opus").apply { writeBytes(ByteArray(32)) }
        val keep = f.song(youtubeId = "handVideo01", file = flac.path, format = "flac")
        val go = f.stub(file = opus.path)
        val mix = f.playlist("Daily Discover", type = PlaylistType.STASH_MIX)
        f.member(mix, go, position = 2)
        val pair = duplicates.find().single()
        assertEquals(DuplicateKind.TWO_FILES, pair.kind)
        assertTrue(pair.removesAFile)

        val result = duplicates.merge(keeperId = keep, otherId = go, confirmed = true)

        assertEquals(PossibleDuplicates.MergeResult.Merged(keptId = keep, removedId = go, removedFile = true), result)
        assertNull(f.row(go))
        assertFalse("the extra copy is gone", opus.exists())
        assertTrue("the kept file is untouched", flac.exists())
        assertEquals(2, f.link(mix, keep)!!.position)
        assertTrue(duplicates.find().isEmpty())
    }

    @Test fun `the user may keep the other row when both hold a file`() = runBlocking {
        val first = tmp.newFile("a.flac").apply { writeBytes(ByteArray(8)) }
        val second = tmp.newFile("b.flac").apply { writeBytes(ByteArray(8)) }
        val suggested = f.song(youtubeId = "videoOne001", file = first.path, format = "flac", plays = 5)
        val chosen = f.song(youtubeId = "videoTwo001", file = second.path, format = "flac")

        val result = duplicates.merge(keeperId = chosen, otherId = suggested, confirmed = true)

        assertTrue(result is PossibleDuplicates.MergeResult.Merged)
        assertNull(f.row(suggested))
        assertEquals(5, f.row(chosen)!!.playCount)
        assertFalse(first.exists())
        assertTrue(second.exists())
    }

    @Test fun `a merge that would lose the song's only file is refused`() = runBlocking {
        val file = tmp.newFile("only.flac").apply { writeBytes(ByteArray(8)) }
        val bare = f.song(youtubeId = "bareVideo01")
        val withFile = f.song(youtubeId = "fileVideo01", file = file.path)

        assertEquals(PossibleDuplicates.MergeResult.Refused(MergeRefusal.ONLY_FILE), duplicates.merge(keeperId = bare, otherId = withFile, confirmed = true))
        assertTrue(file.exists())
        assertNotNull(f.row(withFile))
    }

    @Test fun `a download that finished after the list was read is not deleted without asking`() = runBlocking {
        val flac = tmp.newFile("kept.flac").apply { writeBytes(ByteArray(64)) }
        val keep = f.song(youtubeId = "handVideo01", file = flac.path, format = "flac")
        val other = f.song(youtubeId = "otherVideo1")
        assertFalse("read with one file: no question to ask", duplicates.find().single().removesAFile)
        // The other row's download lands while the list is on screen.
        val landed = tmp.newFile("landed.opus").apply { writeBytes(ByteArray(16)) }
        db.trackDao().update(f.row(other)!!.copy(filePath = landed.path, isDownloaded = true))

        assertEquals(PossibleDuplicates.MergeResult.NeedsConfirmation, duplicates.merge(keeperId = keep, otherId = other, confirmed = false))
        assertNotNull("nothing changed", f.row(other))
        assertTrue(landed.exists())

        assertEquals(
            PossibleDuplicates.MergeResult.Merged(keptId = keep, removedId = other, removedFile = true),
            duplicates.merge(keeperId = keep, otherId = other, confirmed = true),
        )
        assertFalse(landed.exists())
        assertTrue(flac.exists())
    }

    @Test fun `a stale downloaded mark on the kept row never costs the song its real file`() = runBlocking {
        val real = tmp.newFile("real.opus").apply { writeBytes(ByteArray(16)) }
        val stale = f.song(youtubeId = "staleVideo1", file = java.io.File(tmp.root, "gone.flac").path, format = "flac")
        val other = f.song(youtubeId = "otherVideo1", file = real.path)

        assertEquals(
            PossibleDuplicates.MergeResult.Refused(MergeRefusal.KEPT_FILE_MISSING),
            duplicates.merge(keeperId = stale, otherId = other, confirmed = true),
        )
        assertNotNull(f.row(stale))
        assertNotNull(f.row(other))
        assertTrue(real.exists())
    }

    @Test fun `a liked row is suggested before a more played one`() = runBlocking {
        f.song(youtubeId = "playedVid01", plays = 9)
        val liked = f.song(youtubeId = "likedVid001", likedAt = 1L)

        assertEquals(liked, duplicates.find().single().keeper.id)
    }

    @Test fun `a file another row still plays from is kept`() = runBlocking {
        val shared = tmp.newFile("shared.flac").apply { writeBytes(ByteArray(8)) }
        val keepFile = tmp.newFile("keep.flac").apply { writeBytes(ByteArray(8)) }
        val keep = f.song(youtubeId = "videoOne001", file = keepFile.path)
        val go = f.song(youtubeId = "videoTwo001", file = shared.path)
        f.song(title = "Some Import", file = shared.path, source = com.stash.core.model.MusicSource.LOCAL)

        val result = duplicates.merge(keeperId = keep, otherId = go, confirmed = true) as PossibleDuplicates.MergeResult.Merged

        assertFalse(result.removedFile)
        assertTrue(shared.exists())
    }

    /**
     * The owner's "Merge all stuck at 43": every pair Merge all is offered either merges with its
     * suggested keeper or is listed with the reason it can't, the very reason the merge then gives;
     * so after one Merge all, nothing that looks mergeable is left. Run over a library holding every
     * kind of row that is special to a merge.
     */
    @Test fun `every pair offered to merge all either merges with its suggested keeper or is listed with its reason`() = runBlocking {
        // A download backed up to Google Drive, kept; the other row has no file.
        val backedUpKept = f.song(title = "Song A", youtubeId = "videoA00001", file = file("a.opus"))
        f.backUp(backedUpKept)
        f.song(title = "Song A", youtubeId = "videoA00002")
        // A download backed up to Google Drive, merged away into a lossless download: its backup moves.
        val losslessB = f.song(title = "Song B", youtubeId = "videoB00001", file = file("b.flac"), format = "flac")
        val backedUpGone = f.song(title = "Song B", youtubeId = "videoB00002", file = file("b.opus"))
        val movedFile = f.backUp(backedUpGone)
        // Both backed up, each to its own Drive file.
        f.backUp(f.song(title = "Song C", youtubeId = "videoC00001", file = file("c.flac"), format = "flac"))
        f.backUp(f.song(title = "Song C", youtubeId = "videoC00002", file = file("c.opus")))
        // A download running for the row that would go.
        f.song(title = "Song D", youtubeId = "videoD00001", file = file("d.opus"))
        f.download(f.stub(title = "Song D"), com.stash.core.model.DownloadStatus.IN_PROGRESS)
        // The suggested keeper's file is gone from the phone; the other's is there.
        val missingE = f.song(title = "Song E", youtubeId = "videoE00001", file = java.io.File(tmp.root, "gone-e.flac").path, format = "flac")
        val presentE = f.song(title = "Song E", youtubeId = "videoE00002", file = file("e.opus"))
        // Never offered: a real cloud song, a local file, a flagged row, explicit against clean.
        val cloud = f.cloudSong(title = "Song F")
        f.stub(title = "Song F")
        val local = f.song(title = "Song G", source = com.stash.core.model.MusicSource.LOCAL, file = file("g.mp3"))
        f.stub(title = "Song G")
        val flagged = f.song(title = "Song H", youtubeId = "videoH00001", file = file("h.opus"), flagged = true)
        f.stub(title = "Song H")
        f.song(title = "Song I", youtubeId = "videoI00001", explicit = true, file = file("i.opus"))
        f.song(title = "Song I", youtubeId = "videoI00002", explicit = false)

        val offered = duplicates.find().filter { it.kind != DuplicateKind.VERSION_WORDS }

        val listed = offered.flatMap { listOf(it.keeper.id, it.other.id) }
        assertTrue("never offered", listed.none { it == cloud || it == local || it == flagged })
        assertEquals(listOf("Song A", "Song B", "Song C", "Song D", "Song E"), offered.map { it.keeper.title }.sorted())
        assertEquals(
            "the library holds every case",
            mapOf(
                "Song A" to null, "Song B" to null, "Song C" to MergeRefusal.BOTH_BACKED_UP,
                "Song D" to MergeRefusal.DOWNLOAD_RUNNING, "Song E" to MergeRefusal.KEPT_FILE_MISSING,
            ),
            offered.associate { it.keeper.title to it.refusal(it.keeper.id) },
        )
        val songE = offered.single { it.keeper.title == "Song E" }
        assertEquals(missingE, songE.keeper.id)
        assertNull("keeping the copy that is on the phone works", songE.refusal(presentE))

        // Merge all, as the screen runs it: the suggested keeper, a file removed only where it says so.
        for (pair in offered) {
            val result = duplicates.merge(keeperId = pair.keeper.id, otherId = pair.other.id, confirmed = pair.removesAFile)
            when (val expected = pair.refusal(pair.keeper.id)) {
                null -> assertTrue("${pair.keeper.title} merges, got $result", result is PossibleDuplicates.MergeResult.Merged)
                else -> assertEquals(pair.keeper.title, PossibleDuplicates.MergeResult.Refused(expected), result)
            }
        }

        assertEquals("the backup moved with the merge", movedFile, db.cloudDao().getItemForTrack(losslessB)?.itemId)
        assertNotNull(db.cloudDao().getItemForTrack(backedUpKept))
        val left = duplicates.find().filter { it.kind != DuplicateKind.VERSION_WORDS }
        assertEquals(listOf("Song C", "Song D", "Song E"), left.map { it.keeper.title }.sorted())
        assertTrue("whatever is left says why", left.all { it.refusal(it.keeper.id) != null })
    }

    private fun file(name: String): String = tmp.newFile(name).apply { writeBytes(ByteArray(8)) }.path
}
