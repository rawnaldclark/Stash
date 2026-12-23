package com.stash.core.data.db

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.PlaylistTrackCrossRef
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.madeforyou.SavedPick
import com.stash.core.data.madeforyou.SavedPlaylist
import com.stash.core.data.madeforyou.SavedPlaylists
import com.stash.core.model.MusicSource
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What the app keeps by row number outside the library's database, when a backup replaces that library: the real stores, over a
 * real restore. The backup has another playlist and another song under the same numbers. The app that restores runs on until it
 * starts again, and still writes what it was doing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class RowNumbersAfterRestoreTest {

    @get:Rule val tmp = TemporaryFolder()

    private val phone: Context = ApplicationProvider.getApplicationContext()
    private val libraryFile: File = phone.getDatabasePath(StashDatabase.DATABASE_NAME)
    private val libraries = mutableListOf<StashDatabase>()

    private val rainy = SavedPlaylist(1L, "Rainy Sunday", note = "Slow ones", picks = listOf(SavedPick("Teardrop", "Massive Attack", trackId = 1L)))

    @Before fun setUp() {
        libraryFile.parentFile?.mkdirs()
    }

    @After fun tearDown() {
        libraries.forEach { it.close() }
        listOf("", "-journal", "-wal", "-shm", ".rollback").forEach { File(libraryFile.path + it).delete() }
    }

    private fun library(file: File = libraryFile): StashDatabase =
        Room.databaseBuilder(phone, StashDatabase::class.java, file.path)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .build()
            .also { libraries += it }

    /** Playlist 1 and song 1 of an empty library. */
    private suspend fun StashDatabase.playlistOne(name: String, song: String) = also {
        val songId = trackDao().insert(TrackEntity(title = song, artist = "Artist", canonicalTitle = song.lowercase(), canonicalArtist = "artist"))
        val id = playlistDao().insert(PlaylistEntity(name = name, source = MusicSource.BOTH, sourceId = "custom_$name", trackCount = 1))
        playlistDao().insertCrossRef(PlaylistTrackCrossRef(playlistId = id, trackId = songId, position = 0))
        assertThat(listOf(id, songId)).containsExactly(1L, 1L)
    }

    /** In [app], whose library is [live], a backup replaces the library: its playlist 1 is "Wedding", with one song. */
    private suspend fun restore(app: Context, live: StashDatabase = library()) {
        val file = File(tmp.root, "other.db").also { it.delete() }
        val other = library(file).playlistOne("Wedding", "Our wedding song")
        val version = other.openHelper.readableDatabase.version
        other.close()
        val zip = File(tmp.root, "backup.zip")
        ZipOutputStream(zip.outputStream()).use { out ->
            val manifest = """{"dbSchemaVersion":$version,"exportTimestamp":1}"""
            for ((name, bytes) in listOf("manifest.json" to manifest.toByteArray(), "stash.db" to file.readBytes())) {
                out.putNextEntry(ZipEntry(name))
                out.write(bytes)
                out.closeEntry()
            }
        }
        DatabaseBackupManager(app, live).importDatabase(Uri.fromFile(zip), BackupImportScope.LIBRARY_REPLACE).getOrThrow()
    }

    @Test fun `a restored playlist never opens as the one made for the listener before it`() = runBlocking<Unit> {
        val first = AppStart(phone)
        SavedPlaylists(first).put(rainy)
        assertThat(SavedPlaylists(AppStart(phone)).get(1L)).isEqualTo(rainy)

        restore(first)
        assertThat(SavedPlaylists(first).get(1L)).isEqualTo(rainy) // the app that restored is still about its own
        SavedPlaylists(first).put(rainy.copy(playlistId = 2L))

        val pages = SavedPlaylists(AppStart(phone))
        assertThat(pages.get(1L)).isNull()
        assertThat(pages.get(2L)).isNull()
        assertThat(pages.recentSongs()).isEmpty()
        assertThat(pages.recentNotes()).isEmpty()

        // The restored library's own from here on, and the old ones are gone from the phone
        val wedding = SavedPlaylist(1L, "Wedding", note = "The first dance")
        pages.put(wedding)
        assertThat(SavedPlaylists(AppStart(phone)).get(1L)).isEqualTo(wedding)
        assertThat(SavedPlaylists(AppStart(phone)).get(2L)).isNull()
        assertThat(File(phone.filesDir, "made_for_you").exists()).isFalse()
    }

    @Test fun `the update loses nothing on a phone that had restored before, and the next restore lets go of it`() = runBlocking<Unit> {
        // As 0.9.128 left it, which counted its restores and named nothing by them
        restoredBeforeTheUpdate(phone, times = 1)
        SavedPlaylists(File(phone.filesDir, "made_for_you")).put(rainy)

        val updated = AppStart(phone)
        assertThat(SavedPlaylists(updated).get(1L)).isEqualTo(rainy)

        restore(updated)
        assertThat(SavedPlaylists(AppStart(phone)).get(1L)).isNull()
    }
}
