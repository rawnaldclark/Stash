package com.stash.feature.library.allsongs

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.blocklist.BlocklistGuard
import com.stash.core.data.db.dao.ScannedSongDao
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.db.entity.ScanFolderEntity
import com.stash.core.data.db.entity.ScannedSongEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.library.RemovedDeviceFiles
import com.stash.core.data.repository.MusicRepository
import com.stash.core.model.MusicSource
import com.stash.core.model.Track
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** The songs On this device found get a row each in the library, which comes and goes with the file and never takes it along. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ScannedLibrarySyncTest {
    @get:Rule val tmp = TemporaryFolder()

    private val context = RuntimeEnvironment.getApplication()
    private val folder = ScanFolderEntity(id = 1, treeUri = MUSIC, displayName = "Music", addedAt = 1)
    private val folders = mutableListOf(folder)
    private val scanned = mutableListOf<ScannedSongEntity>()
    private val rows = mutableListOf<TrackEntity>()
    private val blocked = mutableSetOf<String>()

    private val scannedDao = mockk<ScannedSongDao> {
        every { observeSongs() } answers { flowOf(scanned.toList()) }
        coEvery { getFolders() } answers { folders.toList() }
    }
    private val trackDao = mockk<TrackDao>(relaxed = true) {
        coEvery { getAllFilePaths() } answers { rows.mapNotNull { it.filePath } }
        coEvery { getDeviceTracksUnder(any()) } answers { rows.filter { it.source == MusicSource.DEVICE && it.filePath!!.startsWith(firstArg<String>()) } }
        coEvery { delete(any()) } answers { rows.remove(firstArg<TrackEntity>()); Unit }
    }
    private val repository = mockk<MusicRepository> {
        coEvery { insertTrack(any()) } answers {
            val t = firstArg<Track>()
            rows += TrackEntity(id = rows.size + 1L, title = t.title, artist = t.artist, source = t.source, filePath = t.filePath, isDownloaded = t.isDownloaded, metadataEmbeddedAt = t.metadataEmbeddedAt)
            rows.last().id
        }
    }
    private val guard = mockk<BlocklistGuard> { coEvery { isBlocked(any(), any(), any(), any()) } answers { secondArg<String>() in blocked } }

    private val sync by lazy { ScannedLibrarySync(context, scannedDao, trackDao, repository, ScannedCoverStore(File(tmp.root, "art")), guard) }

    @Before fun fresh() {
        RemovedDeviceFiles.forgetUnder(context, "content://")
    }

    @Test fun `a scanned song gets one row that points at the file itself`() = runTest {
        scanned += song("Creep")
        sync.sync()
        sync.sync()

        val row = rows.single()
        assertThat(row.source).isEqualTo(MusicSource.DEVICE)
        assertThat(row.filePath).isEqualTo(address("Creep"))
        assertThat(row.isDownloaded).isTrue()
        assertThat(row.metadataEmbeddedAt).isNotNull() // or the tag pass would write into the file
    }

    @Test fun `a download isn't listed twice, whichever folder it was reached through`() = runTest {
        rows += TrackEntity(id = 1, title = "Creep", artist = "Radiohead", source = MusicSource.SPOTIFY, isDownloaded = true,
            filePath = "$PROVIDER/tree/primary%3AMusic%2FStash/document/primary%3AMusic%2FStash%2FCreep.flac")
        scanned += song("Stash%2FCreep")

        sync.sync()

        assertThat(rows.map { it.source }).containsExactly(MusicSource.SPOTIFY)
    }

    @Test fun `a file that is gone takes its row along, and no other`() = runTest {
        scanned += listOf(song("Creep"), song("Lucky"))
        sync.sync()
        scanned.removeAt(0)

        sync.sync()

        assertThat(rows.map { it.title }).containsExactly("Lucky")
    }

    @Test fun `a song taken out of the library or blocked isn't brought back by the next scan`() = runTest {
        scanned += listOf(song("Creep"), song("Lucky"), song("Just"))
        RemovedDeviceFiles.add(context, address("Creep"))
        blocked += "Lucky"

        sync.sync()

        assertThat(rows.map { it.title }).containsExactly("Just")
    }

    @Test fun `a removed folder takes its songs, and added again it brings them all`() = runTest {
        scanned += listOf(song("Creep"), song("Lucky"))
        RemovedDeviceFiles.add(context, address("Creep"))
        sync.sync()

        sync.removeFolder(folder)
        assertThat(rows).isEmpty()

        sync.sync()
        assertThat(rows.map { it.title }).containsExactly("Creep", "Lucky")
    }

    private fun address(file: String) = "$MUSIC/document/primary%3AMusic%2F$file.flac"

    private fun song(file: String) = ScannedSongEntity(
        folderId = 1, uri = address(file), title = file, artist = "Radiohead", album = "", durationMs = 1000,
        fileFormat = "flac", fileSizeBytes = 1, lastModified = 0, dateAdded = 1,
    )

    private companion object {
        const val PROVIDER = "content://com.android.externalstorage.documents"
        const val MUSIC = "$PROVIDER/tree/primary%3AMusic"
    }
}
