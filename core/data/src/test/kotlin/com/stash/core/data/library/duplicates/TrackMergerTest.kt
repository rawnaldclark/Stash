package com.stash.core.data.library.duplicates

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.dao.findByYoutubeIdOrAlias
import com.stash.core.data.db.dao.findBySpotifyUriOrAlias
import com.stash.core.data.db.dao.getByIdOrMerged
import com.stash.core.data.db.entity.CloudUploadEntity
import com.stash.core.data.db.entity.CloudUploadOrigin
import com.stash.core.data.db.entity.CloudUploadState
import com.stash.core.data.db.entity.DuplicateDismissalEntity
import com.stash.core.data.db.entity.LyricsEntity
import com.stash.core.data.db.entity.TrackAliasEntity
import com.stash.core.data.db.entity.TrackMergeLogEntity
import com.stash.core.model.DownloadStatus
import com.stash.core.model.MusicSource
import com.stash.core.model.PlaylistType
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * [TrackMerger] on a real database: everything that pointed at the merged-away row points at the
 * row that stays, nothing is listed twice, and what can't be merged is left exactly as it was, with
 * its reason named ([MergeRefusal]).
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class TrackMergerTest {

    private lateinit var db: StashDatabase
    private lateinit var f: DuplicateFixtures
    private lateinit var merger: TrackMerger

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), StashDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        f = DuplicateFixtures(db)
        merger = TrackMerger(db)
    }

    @After fun tearDown() = db.close()

    @Test fun `a merge moves memberships, plays, likes and history, and writes aliases`() = runBlocking {
        val kept = f.song(youtubeId = "keptVideo1", file = "/music/starting-over.flac", format = "flac", plays = 2)
        val gone = f.song(
            youtubeId = "otherVideo1", spotifyUri = "spotify:track:gone", source = MusicSource.SPOTIFY,
            plays = 4, likedAt = 1_234L, isrc = "USABC2600001",
        )
        val both = f.playlist("Both in it")
        f.member(both, kept, position = 3)
        f.member(both, gone, position = 7, userAdded = true)
        val onlyGone = f.playlist("Only the other", type = PlaylistType.STASH_MIX)
        f.member(onlyGone, gone, position = 1)
        f.play(gone); f.play(gone, at = 20_000L); f.skip(gone)
        val discovery = f.discovered(gone)
        db.lyricsDao().upsert(LyricsEntity(gone, "words", null, false, null, "lrclib", null, 0L))

        val merged = merger.merge(kept, gone, TrackMergeLogEntity.REASON_USER_MERGE, now = 99L)

        assertTrue(merged is TrackMerger.Merged)
        assertNull("the merged-away row is gone", f.row(gone))
        // Both in one playlist: one membership, the kept row's place, the user's mark kept.
        assertEquals(1, f.count("SELECT COUNT(*) FROM playlist_tracks WHERE playlist_id = $both"))
        val link = f.link(both, kept)!!
        assertEquals(3, link.position)
        assertTrue("added by the user, as one of the two was", link.locallyAdded)
        // Only the other: moved as it was.
        assertEquals(1, f.link(onlyGone, kept)!!.position)
        // Plays, skips, the mix's discovery row.
        assertEquals(2, f.count("SELECT COUNT(*) FROM listening_events WHERE track_id = $kept"))
        assertEquals(1, f.count("SELECT COUNT(*) FROM track_skip_events WHERE track_id = $kept"))
        assertEquals(kept, f.count("SELECT track_id FROM discovery_queue WHERE id = $discovery").toLong())
        assertNotNull("lyrics came along", db.lyricsDao().get(kept))
        // The row that stays: its own video and file, the other's Spotify id and like, plays added.
        val row = f.row(kept)!!
        assertEquals("keptVideo1", row.youtubeId)
        assertEquals("/music/starting-over.flac", row.filePath)
        assertEquals("spotify:track:gone", row.spotifyUri)
        assertEquals(1_234L, row.stashLikedAt)
        assertEquals(6, row.playCount)
        assertEquals("USABC2600001", row.isrc)
        // The other video and the old row id still find the song; no Spotify alias (the column has it).
        assertEquals(kept, db.trackDao().findByYoutubeIdOrAlias("otherVideo1")!!.id)
        assertEquals(kept, db.trackDao().findBySpotifyUriOrAlias("spotify:track:gone")!!.id)
        assertEquals(kept, db.trackDao().getByIdOrMerged(gone)!!.id)
        assertEquals(mapOf(gone to kept), db.trackDao().mergedIntoAll(listOf(gone, kept)).mapValues { it.value.id })
        assertNull(db.trackDao().findByAlias(TrackAliasEntity.KIND_SPOTIFY_URI, "spotify:track:gone"))
        // One log line, naming both rows.
        val log = db.duplicateDao().recentLog(10).single()
        assertEquals(TrackMergeLogEntity.REASON_USER_MERGE, log.reason)
        assertEquals(kept, log.keptTrackId)
        assertEquals(gone, log.removedTrackId)
        assertTrue(log.detail.contains("otherVideo1"))
    }

    @Test fun `a removed membership of the kept row comes back with the other's place`() = runBlocking {
        val kept = f.song(youtubeId = "keptVideo1", file = "/music/a.flac")
        val gone = f.stub()
        val liked = f.playlist("Liked", type = PlaylistType.STASH_LIKED)
        f.member(liked, kept, position = 2, removed = true)
        f.member(liked, gone, position = 9, userAdded = true)

        merger.merge(kept, gone, TrackMergeLogEntity.REASON_USER_MERGE)

        val link = f.link(liked, kept)!!
        assertNull("the song is still in the playlist", link.removedAt)
        assertEquals(9, link.position)
        assertTrue(link.locallyAdded)
    }

    @Test fun `a waiting download moves to a kept row with no file, and is dropped when it has one`() = runBlocking {
        val bare = f.song(youtubeId = "bareVideo01")
        val stub = f.stub()
        f.download(stub, DownloadStatus.PENDING)
        merger.merge(bare, stub, TrackMergeLogEntity.REASON_AUTO_MERGE)
        val moved = db.downloadQueueDao().getByTrackId(bare)
        assertNotNull("the user's download request now downloads the kept row", moved)
        assertEquals("https://music.youtube.com/watch?v=bareVideo01", moved!!.youtubeUrl)

        val onPhone = f.song(title = "Other Song", youtubeId = "onPhone001", file = "/music/b.flac")
        val stub2 = f.stub(title = "Other Song")
        f.download(stub2, DownloadStatus.PENDING)
        merger.merge(onPhone, stub2, TrackMergeLogEntity.REASON_AUTO_MERGE)
        assertNull("already on the phone: nothing to download", db.downloadQueueDao().getByTrackId(onPhone))
        assertEquals(1, f.count("SELECT COUNT(*) FROM download_queue"))
    }

    @Test fun `a user's waiting download moves past the kept row's old failed one, not past an active one`() = runBlocking {
        val bare = f.song(youtubeId = "bareVideo01")
        f.download(bare, DownloadStatus.FAILED, userRequested = false)
        val stub = f.stub()
        f.download(stub, DownloadStatus.PENDING, userRequested = true)
        merger.merge(bare, stub, TrackMergeLogEntity.REASON_AUTO_MERGE)
        assertEquals(
            "the user's request now downloads the kept row",
            1,
            f.count("SELECT COUNT(*) FROM download_queue WHERE track_id = $bare AND status = 'PENDING' AND user_requested = 1"),
        )

        val busy = f.song(title = "Other Song", youtubeId = "busyVideo01")
        f.download(busy, DownloadStatus.PENDING)
        val stub2 = f.stub(title = "Other Song")
        f.download(stub2, DownloadStatus.PENDING, userRequested = true)
        merger.merge(busy, stub2, TrackMergeLogEntity.REASON_AUTO_MERGE)
        assertEquals("one download of the song, not two", 1, f.count("SELECT COUNT(*) FROM download_queue WHERE track_id = $busy"))
    }

    @Test fun `a stub's explicit guess never fills the kept row's unknown flag, an identified row's does`() = runBlocking {
        val kept = f.song(youtubeId = "keptVideo1", file = "/music/k.flac")
        val stub = f.stub(explicit = true)
        merger.merge(kept, stub, TrackMergeLogEntity.REASON_AUTO_MERGE)
        assertNull(f.row(kept)!!.explicit)

        val listing = f.song(youtubeId = "otherVideo1", explicit = true)
        merger.merge(kept, listing, TrackMergeLogEntity.REASON_USER_MERGE)
        assertEquals(true, f.row(kept)!!.explicit)
    }

    @Test fun `custom order, sync undo, Spotify resolution and cloud upload state move to the kept row`() = runBlocking {
        val kept = f.song(youtubeId = "keptVideo1", file = "/music/k.flac")
        val gone = f.song(youtubeId = "otherVideo1", file = "/music/o.opus")
        val other = f.song(title = "Other Song", youtubeId = "otherSong01")
        val pl = f.playlist("Ordered")
        f.member(pl, gone, position = 0)
        f.member(pl, other, position = 1)
        val w = db.openHelper.writableDatabase
        w.execSQL("INSERT INTO playlist_order (playlist_id) VALUES ($pl)")
        w.execSQL("INSERT INTO playlist_order_entries (playlist_id, track_id, rank) VALUES ($pl, $gone, 7), ($pl, $other, 8)")
        w.execSQL(
            "INSERT INTO sync_undo_memberships (sync_id, playlist_id, track_id, position, added_at, removed_at, locally_added) " +
                "VALUES (5, $pl, $gone, 0, NULL, NULL, 1)",
        )
        w.execSQL(
            "INSERT INTO spotify_resolution (trackId, status, spotifyUri, matchedIsrc, titleSim, durDeltaSec, resolvedAtMs, " +
                "expiresAtMs, attempts) VALUES ($gone, 'MATCHED', 'spotify:track:so', NULL, 1.0, 0, 0, 9, 1)",
        )
        // A finished upload, as real ones are: with the link to its Drive file.
        f.backUp(gone)

        assertTrue("merged, not refused (${refusals()})", merger.merge(kept, gone, TrackMergeLogEntity.REASON_USER_MERGE) is TrackMerger.Merged)

        assertEquals("its place in the custom order", 7, f.count("SELECT rank FROM playlist_order_entries WHERE playlist_id = $pl AND track_id = $kept"))
        assertEquals(1, f.count("SELECT COUNT(*) FROM sync_undo_memberships WHERE track_id = $kept AND locally_added = 1"))
        assertEquals(1, f.count("SELECT COUNT(*) FROM spotify_resolution WHERE trackId = $kept"))
        assertEquals(1, f.count("SELECT COUNT(*) FROM cloud_uploads WHERE track_id = $kept"))
        assertEquals(1, f.count("SELECT COUNT(*) FROM cloud_items WHERE track_id = $kept"))
        assertEquals(
            "nothing left on the merged-away id",
            0,
            f.count(
                "SELECT (SELECT COUNT(*) FROM playlist_order_entries WHERE track_id = $gone) + " +
                    "(SELECT COUNT(*) FROM sync_undo_memberships WHERE track_id = $gone) + " +
                    "(SELECT COUNT(*) FROM spotify_resolution WHERE trackId = $gone) + " +
                    "(SELECT COUNT(*) FROM cloud_uploads WHERE track_id = $gone) + " +
                    "(SELECT COUNT(*) FROM cloud_items WHERE track_id = $gone)",
            ),
        )
    }

    @Test fun `an upload still waiting moves to a kept row that has none`() = runBlocking {
        val kept = f.song(youtubeId = "keptVideo1", file = "/music/k.flac")
        val gone = f.song(youtubeId = "otherVideo1", file = "/music/o.opus")
        db.cloudDao().putUpload(
            CloudUploadEntity(
                trackId = gone, accountId = f.driveAccount(), state = CloudUploadState.QUEUED.name,
                origin = CloudUploadOrigin.MANUAL.name, queuedAt = 1L, updatedAt = 1L,
            ),
        )

        assertTrue(merger.merge(kept, gone, TrackMergeLogEntity.REASON_USER_MERGE) is TrackMerger.Merged)

        assertEquals("no link, nothing to agree with: it stays queued", CloudUploadState.QUEUED.name, db.cloudDao().getUpload(kept)?.state)
        assertEquals(0, f.count("SELECT COUNT(*) FROM cloud_items"))
    }

    @Test fun `the kept row's own order, undo snapshot and resolution win, and the other's go`() = runBlocking {
        val kept = f.song(youtubeId = "keptVideo1", file = "/music/k.flac")
        val gone = f.song(youtubeId = "otherVideo1")
        val pl = f.playlist("Ordered")
        f.member(pl, kept, position = 0)
        f.member(pl, gone, position = 1)
        val w = db.openHelper.writableDatabase
        w.execSQL("INSERT INTO playlist_order (playlist_id) VALUES ($pl)")
        w.execSQL("INSERT INTO playlist_order_entries (playlist_id, track_id, rank) VALUES ($pl, $kept, 3), ($pl, $gone, 4)")
        w.execSQL(
            "INSERT INTO sync_undo_memberships (sync_id, playlist_id, track_id, position, added_at, removed_at, locally_added) " +
                "VALUES (5, $pl, $kept, 0, NULL, NULL, 0), (5, $pl, $gone, 1, NULL, NULL, 0)",
        )
        w.execSQL(
            "INSERT INTO spotify_resolution (trackId, status, spotifyUri, matchedIsrc, titleSim, durDeltaSec, resolvedAtMs, " +
                "expiresAtMs, attempts) VALUES ($kept, 'NO_MATCH', NULL, NULL, NULL, NULL, 0, 9, 1), " +
                "($gone, 'MATCHED', 'spotify:track:so', NULL, 1.0, 0, 0, 9, 1)",
        )

        assertTrue(merger.merge(kept, gone, TrackMergeLogEntity.REASON_USER_MERGE) is TrackMerger.Merged)

        assertEquals(3, f.count("SELECT rank FROM playlist_order_entries WHERE track_id = $kept"))
        assertEquals(0, f.count("SELECT position FROM sync_undo_memberships WHERE track_id = $kept"))
        assertEquals(1, f.count("SELECT COUNT(*) FROM spotify_resolution WHERE trackId = $kept AND status = 'NO_MATCH'"))
        assertEquals(
            0,
            f.count(
                "SELECT (SELECT COUNT(*) FROM playlist_order_entries WHERE track_id = $gone) + " +
                    "(SELECT COUNT(*) FROM sync_undo_memberships WHERE track_id = $gone) + " +
                    "(SELECT COUNT(*) FROM spotify_resolution WHERE trackId = $gone)",
            ),
        )
    }

    @Test fun `a playlist that held both rows counts the song once`() = runBlocking {
        val kept = f.song(youtubeId = "keptVideo1", file = "/music/k.flac")
        val gone = f.stub()
        val third = f.song(title = "Other Song", youtubeId = "otherSong01")
        val pl = db.playlistDao().insert(
            com.stash.core.data.db.entity.PlaylistEntity(
                name = "Both", source = MusicSource.BOTH, sourceId = "test_both", type = PlaylistType.CUSTOM, trackCount = 3,
            ),
        )
        f.member(pl, kept, position = 0)
        f.member(pl, gone, position = 1)
        f.member(pl, third, position = 2)

        assertTrue(merger.merge(kept, gone, TrackMergeLogEntity.REASON_AUTO_MERGE) is TrackMerger.Merged)

        assertEquals(2, f.count("SELECT track_count FROM playlists WHERE id = $pl"))
        assertEquals(2, f.count("SELECT COUNT(*) FROM playlist_tracks WHERE playlist_id = $pl"))
    }

    @Test fun `explicit and clean are never merged`() = runBlocking {
        val explicit = f.song(youtubeId = "explicit001", explicit = true, file = "/music/e.flac")
        val clean = f.song(youtubeId = "clean000001", explicit = false)

        assertEquals(TrackMerger.Refused(MergeRefusal.EXPLICIT_VS_CLEAN), merger.merge(explicit, clean, TrackMergeLogEntity.REASON_USER_MERGE))

        assertNotNull(f.row(explicit)); assertNotNull(f.row(clean))
        assertEquals(0, f.count("SELECT COUNT(*) FROM track_aliases"))
        assertEquals(0, f.count("SELECT COUNT(*) FROM track_merge_log"))
    }

    @Test fun `a row flagged as a wrong match is never merged, on either side`() = runBlocking {
        val flagged = f.song(youtubeId = "flagged0001", file = "/music/wrong.flac", flagged = true)
        val stub = f.stub()

        assertEquals(TrackMerger.Refused(MergeRefusal.FLAGGED), merger.merge(flagged, stub, TrackMergeLogEntity.REASON_USER_MERGE))
        assertEquals(TrackMerger.Refused(MergeRefusal.FLAGGED), merger.merge(stub, flagged, TrackMergeLogEntity.REASON_USER_MERGE))

        assertNotNull(f.row(flagged)); assertNotNull(f.row(stub))
    }

    @Test fun `the song's only file is never merged away`() = runBlocking {
        val bare = f.song(youtubeId = "bareVideo01")
        val withFile = f.song(youtubeId = "fileVideo01", file = "/music/only.flac")

        assertEquals(TrackMerger.Refused(MergeRefusal.ONLY_FILE), merger.merge(keeperId = bare, loserId = withFile, reason = TrackMergeLogEntity.REASON_USER_MERGE))
        assertEquals("/music/only.flac", f.row(withFile)!!.filePath)
    }

    @Test fun `a local file and a running download are never merged`() = runBlocking {
        val local = f.song(source = MusicSource.LOCAL, file = "/music/mine.mp3")
        val stub = f.stub()
        assertEquals(TrackMerger.Refused(MergeRefusal.LOCAL_FILE), merger.merge(local, stub, TrackMergeLogEntity.REASON_USER_MERGE))

        val kept = f.song(youtubeId = "keptVideo1", file = "/music/k.flac")
        f.download(stub, DownloadStatus.IN_PROGRESS)
        assertEquals("its file is landing right now", TrackMerger.Refused(MergeRefusal.DOWNLOAD_RUNNING), merger.merge(kept, stub, TrackMergeLogEntity.REASON_USER_MERGE))
        assertNotNull(f.row(stub))
    }

    // ── Downloads backed up to Google Drive (owner's "Merge all stuck at 43") ───────────────────

    @Test fun `a download backed up to Google Drive merges as the kept row and keeps its backup`() = runBlocking {
        val kept = f.song(youtubeId = "keptVideo1", file = "/music/k.opus")
        val driveFile = f.backUp(kept)
        val gone = f.song(youtubeId = "otherVideo1", plays = 3)

        val outcome = merger.merge(kept, gone, TrackMergeLogEntity.REASON_USER_MERGE)

        assertTrue("merged, not refused (${refusals()})", outcome is TrackMerger.Merged)
        assertNull(f.row(gone))
        assertEquals(3, f.row(kept)!!.playCount)
        assertEquals("the backup stays with the kept row", driveFile, db.cloudDao().getItemForTrack(kept)?.itemId)
        assertEquals(CloudUploadState.DONE.name, db.cloudDao().getUpload(kept)?.state)
    }

    @Test fun `a download backed up to Google Drive merges away, and its backup moves to the kept row`() = runBlocking {
        val kept = f.song(youtubeId = "keptVideo1", file = "/music/k.flac", format = "flac")
        val gone = f.song(youtubeId = "otherVideo1", file = "/music/o.opus")
        val driveFile = f.backUp(gone)

        val outcome = merger.merge(kept, gone, TrackMergeLogEntity.REASON_USER_MERGE)

        assertTrue("merged, not refused (${refusals()})", outcome is TrackMerger.Merged)
        assertNull(f.row(gone))
        val link = db.cloudDao().getItemForTrack(kept)
        assertEquals("the Drive copy is still known, as the kept row's", driveFile, link?.itemId)
        assertEquals("one link, never a second song for the scan", 1, f.count("SELECT COUNT(*) FROM cloud_items"))
        val upload = db.cloudDao().getUpload(kept)!!
        assertEquals(CloudUploadState.DONE.name, upload.state)
        assertEquals(driveFile, upload.driveFileId)
        assertTrue("the merge log says the backup moved", db.duplicateDao().recentLog(1).single().detail.contains(driveFile))
    }

    @Test fun `a backup that moves to a kept row waiting in the backup queue is not uploaded again`() = runBlocking {
        val kept = f.song(youtubeId = "keptVideo1", file = "/music/k.flac", format = "flac")
        val gone = f.song(youtubeId = "otherVideo1", file = "/music/o.opus")
        val driveFile = f.backUp(gone)
        val account = f.driveAccount()
        db.cloudDao().putUpload(
            CloudUploadEntity(
                trackId = kept, accountId = account, state = CloudUploadState.QUEUED.name,
                origin = CloudUploadOrigin.BACKUP.name, queuedAt = 5L, updatedAt = 5L, sessionUri = "session", sessionSize = 9L,
            ),
        )

        val outcome = merger.merge(kept, gone, TrackMergeLogEntity.REASON_USER_MERGE, now = 50L)

        assertTrue("merged, not refused (${refusals()})", outcome is TrackMerger.Merged)
        val upload = db.cloudDao().getUpload(kept)!!
        assertEquals("the song is in Drive already: nothing more to send", CloudUploadState.DONE.name, upload.state)
        assertEquals(driveFile, upload.driveFileId)
        assertNull("its session is spent", upload.sessionUri)
        assertEquals(0, db.cloudDao().countQueuedUploads(listOf(-1L)))
        assertEquals(driveFile, db.cloudDao().getItemForTrack(kept)?.itemId)
    }

    @Test fun `two downloads each backed up to Google Drive are not merged, and nothing changes`() = runBlocking {
        val kept = f.song(youtubeId = "keptVideo1", file = "/music/k.flac", plays = 1)
        val gone = f.song(youtubeId = "otherVideo1", file = "/music/o.opus", plays = 2)
        f.backUp(kept, driveFileId = "driveKept")
        f.backUp(gone, driveFileId = "driveGone")

        assertEquals(TrackMerger.Refused(MergeRefusal.BOTH_BACKED_UP), merger.merge(kept, gone, TrackMergeLogEntity.REASON_USER_MERGE))
        assertEquals(TrackMerger.Refused(MergeRefusal.BOTH_BACKED_UP), merger.merge(gone, kept, TrackMergeLogEntity.REASON_USER_MERGE))

        assertEquals(2, f.row(gone)!!.playCount)
        assertEquals(1, f.row(kept)!!.playCount)
        assertEquals("driveKept", db.cloudDao().getItemForTrack(kept)?.itemId)
        assertEquals("driveGone", db.cloudDao().getItemForTrack(gone)?.itemId)
        assertEquals(0, f.count("SELECT COUNT(*) FROM track_merge_log"))
        assertEquals(0, f.count("SELECT COUNT(*) FROM track_aliases"))
    }

    @Test fun `a real cloud song is never merged, on either side, backed-up partner or not`() = runBlocking {
        val cloud = f.cloudSong()
        val stub = f.stub()
        val download = f.song(youtubeId = "keptVideo1", file = "/music/k.flac")
        f.backUp(download)

        assertEquals(TrackMerger.Refused(MergeRefusal.CLOUD_SONG), merger.merge(cloud, stub, TrackMergeLogEntity.REASON_USER_MERGE))
        assertEquals(TrackMerger.Refused(MergeRefusal.CLOUD_SONG), merger.merge(stub, cloud, TrackMergeLogEntity.REASON_USER_MERGE))
        assertEquals(TrackMerger.Refused(MergeRefusal.CLOUD_SONG), merger.merge(download, cloud, TrackMergeLogEntity.REASON_USER_MERGE))
        assertEquals(TrackMerger.Refused(MergeRefusal.CLOUD_SONG), merger.merge(cloud, download, TrackMergeLogEntity.REASON_USER_MERGE))

        assertNotNull(f.row(cloud)); assertNotNull(f.row(stub)); assertNotNull(f.row(download))
        assertEquals("pickedFile1", db.cloudDao().getItemForTrack(cloud)?.itemId)
        assertEquals(0, f.count("SELECT COUNT(*) FROM track_merge_log"))
    }

    @Test fun `the same row twice and a row that is gone are refused by name`() = runBlocking {
        val kept = f.song(youtubeId = "keptVideo1", file = "/music/k.flac")

        assertEquals(TrackMerger.Refused(MergeRefusal.SAME_ROW), merger.merge(kept, kept, TrackMergeLogEntity.REASON_USER_MERGE))
        assertEquals(TrackMerger.Refused(MergeRefusal.MISSING_ROW), merger.merge(kept, 9_999L, TrackMergeLogEntity.REASON_USER_MERGE))
        assertNotNull(f.row(kept))
    }

    @Test fun `a merged-away row's not-a-duplicate marks move to the kept row`() = runBlocking {
        val kept = f.song(youtubeId = "keptVideo1", file = "/music/k.flac")
        val gone = f.stub()
        val third = f.song(title = "Starting Over (Live)", youtubeId = "liveVideo01")
        db.duplicateDao().dismiss(listOf(DuplicateDismissalEntity.of(gone, third)))

        merger.merge(kept, gone, TrackMergeLogEntity.REASON_USER_MERGE)

        val marks = db.duplicateDao().allDismissals().map { it.trackA to it.trackB }
        assertEquals(listOf(minOf(kept, third) to maxOf(kept, third)), marks)
    }

    /** What the merger logged about refusals, for a failure message. */
    private fun refusals(): String = ShadowLog.getLogsForTag("TrackMerger").joinToString { it.msg }
}
