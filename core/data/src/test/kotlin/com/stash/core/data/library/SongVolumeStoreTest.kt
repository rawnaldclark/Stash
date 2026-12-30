package com.stash.core.data.library

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.LibraryBoundStore
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.db.entity.TrackMergeLogEntity
import com.stash.core.data.library.duplicates.TrackMerger
import com.stash.core.model.scannedTrackId
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The volumes given to single songs, on a real library: what they stay with, and what they leave with. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class SongVolumeStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var db: StashDatabase
    private lateinit var file: DataStore<Preferences>
    private lateinit var volumes: SongVolumeStore

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), StashDatabase::class.java).allowMainThreadQueries().build()
        file = PreferenceDataStoreFactory.create { File(tmp.root, "song_volumes.preferences_pb") }
        volumes = SongVolumeStore(file, db.trackDao())
    }

    @After fun tearDown() = db.close()

    private suspend fun song(title: String, youtubeId: String? = null, file: String? = null) = db.trackDao().insert(
        TrackEntity(
            title = title, artist = "Mira", durationMs = 200_000, youtubeId = youtubeId, filePath = file, isDownloaded = file != null,
            canonicalTitle = title.lowercase(), canonicalArtist = "mira", isStreamable = true,
        ),
    )

    private suspend fun merge(kept: Long, gone: Long) =
        assertThat(TrackMerger(db).merge(kept, gone, TrackMergeLogEntity.REASON_USER_MERGE)).isInstanceOf(TrackMerger.Merged::class.java)

    @Test fun `a volume is kept for its song, louder or quieter, and 0 takes it away`() = runBlocking<Unit> {
        val loud = song("Loud")
        val quiet = song("Quiet")
        assertThat(volumes.all.first()).isEmpty()
        volumes.set(loud, -4)
        volumes.set(quiet, 7)
        assertThat(volumes.all.first()).containsExactly(loud, -4, quiet, 7)
        // Another start of the app reads the same file.
        assertThat(SongVolumeStore(file, db.trackDao()).all.first()).containsExactly(loud, -4, quiet, 7)
        volumes.set(loud, 0)
        assertThat(volumes.all.first()).containsExactly(quiet, 7)
    }

    @Test fun `a new download leaves it alone, and a file of All Songs has one by its own number`() = runBlocking<Unit> {
        val id = song("Paper Lanterns", youtubeId = "abc", file = "/music/a.opus")
        val scanned = scannedTrackId(12)
        volumes.set(id, 3)
        volumes.set(scanned, -2)
        db.trackDao().update(db.trackDao().getById(id)!!.copy(filePath = "/music/a.flac", fileFormat = "flac", loudnessLufs = null))
        volumes.forgetGone()
        val all = volumes.all.first()
        assertThat(all[id]).isEqualTo(3)
        assertThat(all[scanned]).isEqualTo(-2)
    }

    @Test fun `a stream queued by its video alone plays at its song's volume, but never lends it to another song's row`() = runBlocking<Unit> {
        val id = song("Paper Lanterns", youtubeId = "abcdefghijk")
        volumes.set(id, 3)
        assertThat(volumes.all.first()).containsExactly(id, 3, "abcdefghijk".hashCode().toLong(), 3)

        // "a" has the number 97: a library with that many songs has a row of its own there.
        val short = song("Short", youtubeId = "a")
        volumes.set(short, 5)
        db.trackDao().insert(TrackEntity(id = 97, title = "The 97th", artist = "Someone else"))
        assertThat(SongVolumeStore(file, db.trackDao()).all.first()).doesNotContainKey(97L)
    }

    @Test fun `two copies merged - the one that stays keeps its own volume`() = runBlocking<Unit> {
        val kept = song("Paper Lanterns", youtubeId = "one", file = "/music/a.flac")
        val gone = song("Paper Lanterns", youtubeId = "two")
        volumes.set(kept, 2)
        volumes.set(gone, -6)
        merge(kept, gone)
        val all = volumes.all.first()
        assertThat(all[kept]).isEqualTo(2)
        assertThat(volumes.all.first { it[gone] == 2 }[gone]).isEqualTo(2) // a queue that still holds the other copy
    }

    @Test fun `two copies merged - with none of its own it takes the other's, for good`() = runBlocking<Unit> {
        val kept = song("Paper Lanterns", youtubeId = "one", file = "/music/a.flac")
        val gone = song("Paper Lanterns", youtubeId = "two")
        volumes.set(gone, -6)
        merge(kept, gone)
        assertThat(volumes.all.first()[kept]).isEqualTo(-6)
        volumes.all.first { it[gone] == -6 && it[kept] == -6 }

        // Set through the number an old queue still holds, it is the song's; back at 0, nothing of the other copy's returns.
        volumes.set(gone, 4)
        assertThat(volumes.all.first()[kept]).isEqualTo(4)
        volumes.set(kept, 0)
        assertThat(volumes.all.first()).isEmpty()
    }

    @Test fun `a merge is noticed while the app runs`() = runBlocking<Unit> {
        val kept = song("Paper Lanterns", youtubeId = "one", file = "/music/a.flac")
        val gone = song("Paper Lanterns", youtubeId = "two")
        volumes.set(gone, 5)
        val listening = CompletableDeferred<Unit>()
        val heard = async(Dispatchers.Default) {
            volumes.all.first { listening.complete(Unit); it[kept] == 5 }
        }
        listening.await() // it has the volumes from before the merge
        merge(kept, gone)
        assertThat(withTimeout(10_000) { heard.await() }[kept]).isEqualTo(5)
    }

    @Test fun `songs that left the library are forgotten`() = runBlocking<Unit> {
        val here = song("Here")
        val left = song("Left")
        volumes.set(here, 1)
        volumes.set(left, 1)
        db.trackDao().deleteById(left)
        volumes.forgetGone()
        assertThat(volumes.all.first()).containsExactly(here, 1)
        volumes.set(left, 3) // no such song: nothing to keep it by
        assertThat(volumes.all.first()).containsExactly(here, 1)
    }

    @Test fun `after a restore the numbers are other songs', and none has a volume`() = runBlocking<Unit> {
        val id = song("Paper Lanterns")
        var restores = 0L
        SongVolumeStore(LibraryBoundStore(file, { restores }), db.trackDao()).set(id, 3)
        restores = 1
        assertThat(SongVolumeStore(LibraryBoundStore(file, { restores }), db.trackDao()).all.first()).isEmpty()
    }
}
