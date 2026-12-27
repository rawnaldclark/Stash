package com.stash.core.data.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.common.TrackCanonical
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.DiscoveryQueueEntity
import com.stash.core.data.db.entity.ListeningEventEntity
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.PlaylistTrackCrossRef
import com.stash.core.data.db.entity.StashMixRecipeEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.sync.DownloadJobRegistry
import com.stash.core.data.sync.SyncPreferencesManager
import com.stash.core.model.MusicSource
import com.stash.core.model.PlaylistType
import io.mockk.coEvery
import io.mockk.mockk
import java.io.File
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
 * Home's "Delete mix". A mix picks songs the listener already has, many of them in no playlist (a file imported from the
 * phone never is in one), so only the mix goes: its songs, their files and their plays stay, also after the next Refresh
 * cleanup. Real Room, real files, real repository.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class MusicRepositoryDeleteMixTest {

    @get:Rule val folder = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: StashDatabase

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, StashDatabase::class.java).allowMainThreadQueries().build()
    }

    @After fun tearDown() = db.close()

    @Test fun `the songs that are only in the mix stay, with their files and their plays`() = runTest {
        val mix = mix("Night drive")
        val download = member(mix, song("Older download", file = true))
        val imported = member(mix, song("Imported from the phone", file = true, source = MusicSource.LOCAL))
        val streamed = member(mix, song("Streamed and played"))
        play(download)
        play(streamed)

        deleteMix(repo(), mix)

        assertThat(db.playlistDao().getById(mix)).isNull()
        assertThat(db.stashMixRecipeDao().getByName("Night drive")).isNull()
        assertThat(onPhone(download, imported)).containsExactly(download, imported)
        assertThat(plays(download)).isEqualTo(1)
        assertThat(plays(streamed)).isEqualTo(1)
    }

    @Test fun `the next Refresh cleanup takes none of them either`() = runTest {
        val mix = mix("Night drive")
        val inMix = member(mix, song("In the mix", file = true))
        // A song the mix found that was on the phone already, and that a later refresh swapped out.
        val swappedOut = song("Swapped out", file = true)
        db.discoveryQueueDao().insertIfNew(
            DiscoveryQueueEntity(
                recipeId = db.stashMixRecipeDao().findByPlaylistId(mix)!!.id, artist = ARTIST, title = "Swapped out", seedArtist = ARTIST,
                status = DiscoveryQueueEntity.STATUS_DONE, trackId = swappedOut, completedAt = 1L,
            ),
        )
        val repo = repo()

        deleteMix(repo, mix)

        assertThat(repo.cleanOrphanedMixTracks()).isEqualTo(0)
        assertThat(onPhone(inMix, swappedOut)).containsExactly(inMix, swappedOut)
    }

    /** Up to 0.9.129 Delete mix took the songs too: one the app died in the middle of is finished without them. */
    @Test fun `a mix delete an older version left half way is finished without its songs`() = runTest {
        val mix = mix("Cut short")
        val left = member(mix, song("Not reached yet", file = true))
        val repo = repo()
        repo.recordDeleteStarted(mix, alsoBlacklist = false)
        db.playlistDao().setActiveById(mix, false)

        assertThat(repo.finishInterruptedPlaylistDeletes()).isEqualTo(1)

        assertThat(db.playlistDao().getById(mix)).isNull()
        assertThat(onPhone(left)).containsExactly(left)
        assertThat(repo.finishInterruptedPlaylistDeletes()).isEqualTo(0) // done once
    }

    /** What Home does on "Delete mix". */
    private suspend fun deleteMix(repo: MusicRepositoryImpl, mix: Long) {
        val recipe = db.stashMixRecipeDao().findByPlaylistId(mix)
        repo.deletePlaylistWithCascade(mix, alsoBlacklist = false)
        recipe?.let { db.stashMixRecipeDao().deleteCustom(it.id) }
    }

    // ── Fixtures ───────────────────────────────────────────────────────────

    /** A mix the listener made: its playlist, and the recipe that points at it. */
    private suspend fun mix(name: String): Long {
        val playlist = db.playlistDao().insert(
            PlaylistEntity(name = name, source = MusicSource.BOTH, sourceId = "stash_mix_$name", type = PlaylistType.STASH_MIX),
        )
        db.stashMixRecipeDao().insert(StashMixRecipeEntity(name = name, playlistId = playlist))
        return playlist
    }

    /** A row as the library stores it; [file] makes it a download, with a real file. */
    private suspend fun song(title: String, file: Boolean = false, source: MusicSource = MusicSource.SPOTIFY): Long =
        db.trackDao().insert(
            TrackEntity(
                title = title,
                artist = ARTIST,
                filePath = if (file) folder.newFile("$title.flac").apply { writeText("audio") }.absolutePath else null,
                isDownloaded = file,
                isStreamable = !file,
                source = source,
                canonicalTitle = TrackCanonical.title(title),
                canonicalArtist = TrackCanonical.artist(ARTIST),
            ),
        )

    private suspend fun member(playlist: Long, track: Long): Long {
        db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(playlistId = playlist, trackId = track, position = track.toInt()))
        return track
    }

    private suspend fun play(track: Long) {
        db.listeningEventDao().insert(ListeningEventEntity(trackId = track, startedAt = 1_000L))
    }

    private fun plays(track: Long): Int =
        db.query("SELECT COUNT(*) FROM listening_events WHERE track_id = $track", null).use { it.moveToFirst(); it.getInt(0) }

    /** Which of [tracks] are still downloads whose file is there. */
    private suspend fun onPhone(vararg tracks: Long): List<Long> = tracks.filter { id ->
        val row = db.trackDao().getById(id)
        row != null && row.isDownloaded && File(row.filePath!!).exists()
    }

    private fun repo(): MusicRepositoryImpl {
        val refresh = mockk<SyncPreferencesManager>(relaxed = true) { coEvery { anyAccumulate() } returns false }
        return MusicRepositoryImpl(
            context = context,
            trackDao = db.trackDao(),
            playlistDao = db.playlistDao(),
            syncHistoryDao = mockk(relaxed = true),
            downloadQueueDao = db.downloadQueueDao(),
            discoveryQueueDao = db.discoveryQueueDao(),
            blocklistGuard = mockk(relaxed = true),
            trackMatcher = mockk(relaxed = true),
            stashMixRecipeDao = db.stashMixRecipeDao(),
            downloadNetworkPreference = mockk(relaxed = true),
            streamingPreference = mockk(relaxed = true),
            libraryScopePreference = mockk(relaxed = true),
            localFileOps = mockk(relaxed = true),
            syncPreferencesManager = refresh,
            singleTrackDownloadEnqueuer = mockk(relaxed = true),
            lastFmRecommendationSource = mockk(relaxed = true),
            sharedMixDao = db.sharedMixDao(),
            downloadJobs = DownloadJobRegistry(),
        )
    }

    private companion object {
        const val ARTIST = "The Lantern Keepers"
    }
}
