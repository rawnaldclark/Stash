package com.stash.core.data.weblink.account

import android.content.Context
import android.net.Uri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.BackupImportScope
import com.stash.core.data.db.DatabaseBackupManager
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.ListeningEventEntity
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.PlaylistTrackCrossRef
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.social.stash.StashLikedPlaylistRepository
import com.stash.core.data.weblibrary.WebLibraryFile
import com.stash.core.data.weblibrary.computerIdOf
import com.stash.core.data.weblink.SyncErrorCode
import com.stash.core.data.weblink.SyncResult
import com.stash.core.data.weblink.handoff.HandoffSongMatcher
import com.stash.core.data.weblink.handoff.WireSong
import com.stash.core.data.weblink.merge.PlayRec
import com.stash.core.data.weblink.mirror.FakeMirrorLibrary
import com.stash.core.data.weblink.mirror.FileMirrorStore
import com.stash.core.data.weblink.mirror.InMemoryMirrorStore
import com.stash.core.data.weblink.mirror.MirrorRun
import com.stash.core.data.weblink.mirror.PrefsAliasStore
import com.stash.core.data.weblink.mirror.RoomMirrorLibrary
import com.stash.core.data.weblink.mirror.song
import com.stash.core.data.youtube.ExportedYouTubePlaylists
import com.stash.core.model.MusicSource
import com.stash.core.model.PlaylistType
import com.stash.core.model.share.SharedTrack
import io.mockk.coEvery
import io.mockk.mockk
import java.io.File
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The listener restores their own backup, made a moment before, on the phone it was made on: nothing about their music may be other
 * than it was. This phone is real (its library, the restore, the record on disk); the account's other phone is a library in memory.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class OwnBackupRestoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dbFile: File = context.getDatabasePath(StashDatabase.DATABASE_NAME)
    private val opened = mutableListOf<StashDatabase>()
    private lateinit var db: StashDatabase

    private val phones = AccountPhones()
    private val there = FakeMirrorLibrary()
    private val b = phones.Phone("Pixel 6", there, InMemoryMirrorStore())
    private lateinit var a: AccountPhones.Phone<RoomMirrorLibrary, FileMirrorStore>

    @Before fun setUp() {
        dbFile.parentFile?.mkdirs()
        db = open(dbFile)
        a = phones.Phone("Pixel 5", library(), FileMirrorStore(context))
    }

    @After fun tearDown() {
        opened.forEach { it.close() }
        listOf("", "-journal", "-wal", "-shm", ".rollback").forEach { File(dbFile.path + it).delete() }
    }

    private fun open(file: File): StashDatabase = Room.databaseBuilder(context, StashDatabase::class.java, file.path)
        .setJournalMode(RoomDatabase.JournalMode.TRUNCATE).allowMainThreadQueries().build().also { opened += it }

    private fun library(): RoomMirrorLibrary {
        val database = db
        val music = mockk<MusicRepository>()
        // As MusicRepositoryImpl.ensureExactTrackPersisted does: an existing row by YouTube id, Spotify id or ISRC, else a new one.
        coEvery { music.ensureExactTrackPersisted(any()) } coAnswers {
            val s = firstArg<SharedTrack>()
            val t = database.trackDao()
            val existing = s.youtubeId?.let { t.findByYoutubeId(it) } ?: s.spotifyId?.let { t.findBySpotifyUri("spotify:track:$it") } ?: s.isrc?.let { t.findByIsrc(it) }
            existing?.id ?: t.insert(track(s.title, s.artist).copy(isrc = s.isrc, youtubeId = s.youtubeId, spotifyUri = s.spotifyId?.let { "spotify:track:$it" }))
        }
        coEvery { music.addTrackToPlaylist(any(), any()) } coAnswers {
            database.playlistDao().insertCrossRef(PlaylistTrackCrossRef(playlistId = secondArg(), trackId = firstArg(), position = database.playlistDao().getNextPosition(secondArg())))
        }
        coEvery { music.removeTrackFromPlaylist(any(), any()) } coAnswers { database.playlistDao().removeTrackFromPlaylist(secondArg(), firstArg()) }
        return RoomMirrorLibrary(
            database, HandoffSongMatcher(database.trackDao(), music, database),
            StashLikedPlaylistRepository(database.playlistDao(), database.trackDao(), music),
            PrefsAliasStore(context.getSharedPreferences(FileMirrorStore.MAP_PREFS, Context.MODE_PRIVATE)),
        )
    }

    // ---- this phone's library

    private fun track(title: String, artist: String = "Artist") = TrackEntity(
        title = title, artist = artist, isStreamable = true, canonicalTitle = title.lowercase(), canonicalArtist = artist.lowercase(),
    )

    private suspend fun add(title: String): Long = db.trackDao().insert(track(title))

    private suspend fun addFile(title: String, artist: String = "Artist"): Long = db.trackDao().insert(
        track(title, artist).copy(source = MusicSource.LOCAL, isDownloaded = true, isStreamable = false, filePath = "/music/$title.m4a"),
    )

    private suspend fun playlist(name: String, vararg tracks: Long, database: StashDatabase = db): Long {
        val id = database.playlistDao().insert(PlaylistEntity(name = name, source = MusicSource.BOTH, sourceId = "custom_1", type = PlaylistType.CUSTOM, isActive = true))
        tracks.forEachIndexed { i, t -> database.playlistDao().insertCrossRef(PlaylistTrackCrossRef(id, t, i, addedAt = Instant.ofEpochMilli(1_000L + i))) }
        return id
    }

    private suspend fun entities(): List<PlaylistEntity> = db.playlistDao().getAllForBackupMerge().filter { it.isActive && it.type == PlaylistType.CUSTOM }

    /** The playlists here, short: each its name and its songs' titles, a file of the listener's own marked. */
    private suspend fun here(): List<String> = entities().map { p ->
        "${p.name} ${db.playlistOrderDao().memberIdsInOrder(p.id).map { id -> db.trackDao().getById(id)!!.let { if (it.isDownloaded) "${it.title} (file)" else it.title } }}"
    }

    // ---- a restore

    private fun zipOf(database: StashDatabase, file: File, settings: String? = null): Uri {
        val zip = tmp.newFile("backup-${System.nanoTime()}.zip")
        val version = database.openHelper.readableDatabase.version
        ZipOutputStream(zip.outputStream()).use { out ->
            val entries = listOfNotNull(
                "manifest.json" to """{"dbSchemaVersion":$version,"exportTimestamp":1}""".toByteArray(),
                "stash.db" to file.readBytes(),
                settings?.let { "datastore/$it" to "x".toByteArray() },
            )
            for ((name, bytes) in entries) {
                out.putNextEntry(ZipEntry(name))
                out.write(bytes)
                out.closeEntry()
            }
        }
        return Uri.fromFile(zip)
    }

    /** A backup of this phone's library as it is now. */
    private fun backup(): Uri = zipOf(db, dbFile)

    /** The app starts again, over what is on the phone's disk. */
    private fun startedAgain() {
        db.close()
        db = open(dbFile)
        a.lib = library()
        a.records = FileMirrorStore(context)
        a.start()
    }

    private suspend fun restore(backup: Uri = backup()) {
        restoreBeforeSync(backup)
        phones.rounds(a, b)
    }

    /** The restore and the start after it, with no sync yet. */
    private suspend fun restoreBeforeSync(backup: Uri = backup()) {
        DatabaseBackupManager(context, db).importDatabase(backup, BackupImportScope.LIBRARY_REPLACE).getOrThrow()
        startedAgain()
    }

    /** A restore that fails once the backup's library is in place, and puts the one from before back. */
    private suspend fun failedRestore() {
        val inTheWay = File(context.filesDir, "datastore/theme_preferences.preferences_pb")
        assertThat(File(inTheWay, "x").mkdirs()).isTrue()
        try {
            val backup = zipOf(db, dbFile, settings = inTheWay.name)
            assertThat(DatabaseBackupManager(context, db).importDatabase(backup, BackupImportScope.EVERYTHING_REPLACE).isFailure).isTrue()
        } finally {
            inTheWay.deleteRecursively()
        }
        startedAgain()
        phones.rounds(a, b)
    }

    private suspend fun signedInOnBoth() {
        a.creates()
        b.signsIn()
        phones.rounds(a, b)
    }

    /** The other phone's playlist "Late night", here as the account's copy. */
    private suspend fun oneFromTheOtherPhone() {
        signedInOnBoth()
        there.addPlaylist("Late night", listOf(song("Gooey"), song("Angel")))
        phones.rounds(b, a)
        assertThat(here()).containsExactly("Late night [Gooey, Angel]")
    }

    // ------------------------------------------------------------------------------------------------ songs under other words

    /** The song this phone holds as "Gooey", in the other phone's words: the same video. */
    private val gooeyThere = WireSong("Gooey (Official Video)", "Glass Animals", refs = mapOf("youtube" to "abcdefghijk"))

    private suspend fun gooeyHere(): Long = db.trackDao().insert(track("Gooey", "Glass Animals").copy(youtubeId = "abcdefghijk"))

    @Test fun `a playlist with a song this phone holds under other words is there once on every device after a restore`() = runTest {
        gooeyHere()
        signedInOnBoth()
        there.addPlaylist("Late night", listOf(gooeyThere, song("Angel")))
        phones.rounds(b, a)
        restore()
        assertThat(here()).containsExactly("Late night [Gooey, Angel]")
        assertThat(there.shown()).containsExactly("Late night [Gooey (Official Video), Angel]")
    }

    @Test fun `a like of such a song is no second like on the other devices after a restore`() = runTest {
        gooeyHere()
        signedInOnBoth()
        there.like(gooeyThere)
        there.like(song("Angel"))
        phones.rounds(b, a)
        restore()
        assertThat(there.likedTitles()).containsExactly("Gooey (Official Video)", "Angel")
        assertThat(db.mirrorDao().likes().map { it.song.title }).containsExactly("Gooey", "Angel")
    }

    @Test fun `a play of such a song counts once on every device after a restore`() = runTest {
        val gooey = gooeyHere()
        signedInOnBoth()
        there.plays += PlayRec(gooeyThere, 900_000L)
        phones.rounds(b, a)
        db.listeningEventDao().insert(ListeningEventEntity(trackId = gooey, startedAt = 950_000L))
        phones.rounds(a, b)
        restore()
        assertThat(db.mirrorDao().playKeysBetween(1, Long.MAX_VALUE).map { it.startedAt }).containsExactly(900_000L, 950_000L)
        assertThat(there.plays.map { it.playedAt }).containsExactly(900_000L, 950_000L)
    }

    @Test fun `what such a song is known as elsewhere is never said of the song that has its number in another library`() = runTest {
        assertThat(gooeyHere()).isEqualTo(1L)
        signedInOnBoth()
        there.addPlaylist("Late night", listOf(gooeyThere))
        there.like(gooeyThere)
        phones.rounds(b, a)
        // Another person's backup, where number 1 is another song.
        val file = File(tmp.newFolder(), "stash.db")
        val other = open(file)
        val harder = other.trackDao().insert(track("Harder").copy(stashLikedAt = 5L))
        assertThat(harder).isEqualTo(1L)
        playlist("Gym", harder, database = other)
        val backup = zipOf(other, file)
        other.close()

        restore(backup)
        assertThat(there.shown()).containsExactly("Late night [Gooey (Official Video)]", "Gym [Harder]")
        assertThat(there.likedTitles()).containsExactly("Gooey (Official Video)", "Harder")
        assertThat(here()).containsExactly("Late night [Gooey (Official Video)]", "Gym [Harder]")
    }

    // ------------------------------------------------------------------------------------------------ playlists stay as they are

    @Test fun `a playlist keeps the listener's own file, not the stream of the same song, after a restore`() = runTest {
        val stream = db.trackDao().insert(track("Gooey").copy(spotifyUri = "spotify:track:aaa"))
        val file = addFile("Gooey")
        val mine = playlist("Mine", file, add("Angel"))
        signedInOnBoth()
        restore()
        assertThat(here()).containsExactly("Mine [Gooey (file), Angel]")
        // Nor does one that holds both lose either.
        db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(mine, stream, 2))
        phones.rounds(a, b)
        restore()
        assertThat(here()).containsExactly("Mine [Gooey (file), Angel, Gooey]")
    }

    @Test fun `the songs of a playlist in the listener's own order keep that order and the day they were added after a restore`() = runTest {
        val one = add("One")
        val two = add("Two")
        val mine = playlist("Mine", one, two)
        assertThat(db.playlistOrderDao().move(mine, two, beforeTrackId = one, afterTrackId = null)).isTrue()
        signedInOnBoth()
        restore()
        assertThat(here()).containsExactly("Mine [Two, One]")
        val added = db.openHelper.readableDatabase.query("SELECT added_at FROM playlist_tracks WHERE playlist_id = $mine ORDER BY track_id")
            .use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
        assertThat(added).containsExactly(1_000L, 1_001L).inOrder()
    }

    @Test fun `a playlist with a file without tags is there once on every device, however often a backup is restored`() = runTest {
        playlist("Party", add("One"), add("Two"), addFile("REC_0042", artist = ""))
        signedInOnBoth()
        repeat(3) { restore() }
        assertThat(here()).containsExactly("Party [One, Two, REC_0042 (file)]")
        assertThat(there.shown()).containsExactly("Party [One, Two]")
    }

    @Test fun `a playlist of nothing but files without an artist is there once on every device, however often a backup is restored`() = runTest {
        playlist("Voice notes", addFile("REC_1", artist = ""), addFile("REC_2", artist = ""))
        signedInOnBoth()
        assertThat(there.shown()).containsExactly("Voice notes []")
        repeat(3) { restore() }
        assertThat(here()).containsExactly("Voice notes [REC_1 (file), REC_2 (file)]")
        assertThat(there.shown()).containsExactly("Voice notes []")
    }

    private suspend fun listFrom(source: MusicSource, sourceId: String, name: String, vararg tracks: Long): Long {
        val id = db.playlistDao().insert(
            PlaylistEntity(name = name, source = source, sourceId = sourceId, type = PlaylistType.CUSTOM, isActive = true, syncEnabled = source != MusicSource.BOTH),
        )
        tracks.forEachIndexed { i, t -> db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(id, t, i, addedAt = Instant.ofEpochMilli(1_000L + i))) }
        return id
    }

    /**
     * "Road trip" is the listener's own, "Add to YouTube Music" made a list of it there, and a computer sent its copy of that list.
     * The backup is from before the own one got its third song: it has the very songs of the copy.
     */
    private suspend fun olderBackupNextToACopy(named: Boolean) {
        val one = add("One")
        val two = add("Two")
        val mine = playlist("Road trip", one, two)
        signedInOnBoth()
        val own = b.engine.status.value.mirrored.keys.single()
        there.addPlaylist("Road trip", listOf(song("One"), song("Two")))
        b.sync()
        val copy = b.engine.status.value.mirrored.keys.single { it != own }
        val onYouTube = db.playlistDao().getById(listFrom(MusicSource.YOUTUBE, "PLcopy1", "Road trip", one, two))!!
        if (named) b.namesCopies(mapOf(copy to computerIdOf(onYouTube, WebLibraryFile.FROM_YOUTUBE, WebLibraryFile.KIND_PLAYLIST, fallback = "")))
        phones.rounds(a, b)
        assertThat(here()).containsExactly("Road trip [One, Two]", "Road trip [One, Two]")
        val older = backup()
        db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(mine, add("Three"), 2))
        phones.rounds(a, b)
        restore(older)
        phones.rounds(a, b)
        assertThat(there.shown()).containsExactly("Road trip [One, Two, Three]", "Road trip [One, Two]")
        assertThat(here()).containsExactly("Road trip [One, Two, Three]", "Road trip [One, Two]")
    }

    @Test fun `an older backup's playlist is never taken for a computer's copy of a YouTube Music list`() = runTest { olderBackupNextToACopy(named = true) }

    @Test fun `nor for such a copy a computer didn't name`() = runTest { olderBackupNextToACopy(named = false) }

    /** The other phone's holds a song twice, which is once here; this phone's own has the same two songs, and a file without an artist. */
    @Test fun `two playlists of one name with the same songs keep their order, files and lasting ids through a restore`() = runTest {
        signedInOnBoth()
        there.addPlaylist("Mix", listOf(song("One"), song("Two"), song("One")))
        phones.rounds(b, a)
        val (one, two) = listOf("One", "Two").map { db.trackDao().findAllByExactWords(it, "Artist").first().id }
        playlist("Mix", two, one, addFile("REC_1", artist = ""))
        phones.rounds(a, b)
        val was = entities().map { it.id to it.sourceId }
        val songs = here()
        assertThat(songs).containsExactly("Mix [One, Two]", "Mix [Two, One, REC_1 (file)]").inOrder()
        restore()
        assertThat(here()).isEqualTo(songs)
        assertThat(entities().map { it.id to it.sourceId }).isEqualTo(was)
        assertThat(there.shown()).containsExactly("Mix [One, Two, One]", "Mix [Two, One]")
    }

    // ------------------------------------------------------------------------------------------------ the lasting ids

    @Test fun `Send to computer names a playlist from another device the same after every restore`() = runTest {
        oneFromTheOtherPhone()
        suspend fun forTheComputer() = entities().map { computerIdOf(it, null, WebLibraryFile.KIND_PLAYLIST, fallback = "app-${it.id}") }
        val before = forTheComputer()
        repeat(2) {
            restore()
            assertThat(forTheComputer()).isEqualTo(before)
        }
    }

    @Test fun `a playlist from another device that was added to YouTube Music doesn't come back from there after a restore`() = runTest {
        oneFromTheOtherPhone()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val made = PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "exported.preferences_pb") }
            ExportedYouTubePlaylists(made, db.playlistDao()).remember("VLPLmadeByStash", entities().single().id)
            restore()
            // What the sync leaves out of the account's playlists there.
            assertThat(ExportedYouTubePlaylists(made, db.playlistDao()).doubles()).containsExactly("PLmadeByStash")
        } finally {
            scope.cancel()
        }
    }

    @Test fun `nor does it while the first sync after a restore has not finished`() = runTest {
        oneFromTheOtherPhone()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val made = PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "exported.preferences_pb") }
            val late = entities().single()
            ExportedYouTubePlaylists(made, db.playlistDao()).remember("VLPLmadeByStash", late.id)
            restoreBeforeSync()
            phones.server.failNext("logAfter", SyncResult.Error(503, SyncErrorCode.HTTP))
            assertThat(a.sync()).isNotEqualTo(MirrorRun.Done)
            assertThat(entities().single().sourceId).isNotEqualTo(late.sourceId) // let go, and not given back yet
            assertThat(ExportedYouTubePlaylists(made, db.playlistDao()).doubles()).containsExactly("PLmadeByStash")

            assertThat(a.sync()).isEqualTo(MirrorRun.Done)
            assertThat(entities().single().sourceId).isEqualTo(late.sourceId)
            assertThat(ExportedYouTubePlaylists(made, db.playlistDao()).doubles()).containsExactly("PLmadeByStash")
        } finally {
            scope.cancel()
        }
    }

    @Test fun `nor one added there while the first sync after a restore has not finished`() = runTest {
        oneFromTheOtherPhone()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val made = PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "exported.preferences_pb") }
            val late = entities().single()
            restoreBeforeSync()
            phones.server.failNext("logAfter", SyncResult.Error(503, SyncErrorCode.HTTP))
            assertThat(a.sync()).isNotEqualTo(MirrorRun.Done)
            assertThat(entities().single().sourceId).isNotEqualTo(late.sourceId)
            ExportedYouTubePlaylists(made, db.playlistDao()).remember("VLPLmadeByStash", late.id)
            assertThat(ExportedYouTubePlaylists(made, db.playlistDao()).doubles()).containsExactly("PLmadeByStash")

            assertThat(a.sync()).isEqualTo(MirrorRun.Done)
            assertThat(entities().single().sourceId).isEqualTo(late.sourceId)
            assertThat(ExportedYouTubePlaylists(made, db.playlistDao()).doubles()).containsExactly("PLmadeByStash")
        } finally {
            scope.cancel()
        }
    }

    @Test fun `a backup merged after it was restored brings no playlist in a second time`() = runTest {
        oneFromTheOtherPhone()
        val backup = backup()
        restore(backup)
        DatabaseBackupManager(context, db).importDatabase(backup, BackupImportScope.LIBRARY_MERGE).getOrThrow()
        phones.rounds(a, b)
        assertThat(here()).containsExactly("Late night [Gooey, Angel]")
        assertThat(there.shown()).containsExactly("Late night [Gooey, Angel]")
    }

    // ------------------------------------------------------------------------------------------------ a restore that is taken back

    @Test fun `after a restore that failed the playlists changed since the last sync are still the same ones`() = runTest {
        oneFromTheOtherPhone()
        val late = entities().single()
        db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(late.id, add("Glory Box"), 2))
        failedRestore()
        assertThat(here()).containsExactly("Late night [Gooey, Angel, Glory Box]")
        assertThat(there.shown()).containsExactly("Late night [Gooey, Angel, Glory Box]")
        assertThat(entities().single().sourceId).isEqualTo(late.sourceId)
    }
}
