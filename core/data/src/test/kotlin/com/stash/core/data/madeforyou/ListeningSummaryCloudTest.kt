package com.stash.core.data.madeforyou

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.ArtistGenreEntity
import com.stash.core.data.db.entity.ListeningEventEntity
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.PlaylistTrackCrossRef
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.db.entity.TrackSkipEventEntity
import com.stash.core.model.MusicSource
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What is sent of a library with songs in Dropbox, OneDrive or Google Drive: nothing of those. Each kind of thing the summary
 * lists (plays, likes, skips, times of day, artists left alone) is filled from a cloud song and from one that is not.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class ListeningSummaryCloudTest {

    private companion object {
        const val GENRE = """[{"g":"sea shanty","w":1.0}]"""
    }

    private lateinit var db: StashDatabase
    private val now = 1_700_000_000_000L
    private val day = 86_400_000L

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), StashDatabase::class.java).allowMainThreadQueries().build()
    }

    @After fun tearDown() = db.close()

    private suspend fun song(title: String, artist: String, source: MusicSource, likedAt: Long? = null, plays: List<Long> = emptyList(), skips: Int = 0): Long {
        val id = db.trackDao().insert(TrackEntity(title = title, artist = artist, source = source, isDownloaded = true, stashLikedAt = likedAt))
        for (at in plays) db.listeningEventDao().insert(ListeningEventEntity(trackId = id, startedAt = at, localMinute = 23 * 60))
        repeat(skips) { db.trackSkipEventDao().insert(TrackSkipEventEntity(trackId = id, skippedAt = now - day, positionMs = 5_000)) }
        return id
    }

    private fun lately(n: Int) = List(n) { now - day - it * 1_000L }
    private fun longAgo(n: Int) = List(n) { now - 200 * day - it * 1_000L }

    /** The same listening twice over, once in the cloud and once not, told apart by the names. */
    private suspend fun fill(source: MusicSource, tag: String) {
        song("$tag Repeat", "$tag Band", source, plays = lately(6))
        song("$tag Loved", "$tag Singer", source, likedAt = now - day, plays = lately(2))
        song("$tag Forgotten", "$tag Quiet", source, likedAt = now - 300 * day, plays = longAgo(9))
        song("$tag Unplayed", "$tag Shelf", source, likedAt = now - 300 * day)
        song("$tag Skipped", "$tag Noise", source, plays = lately(1), skips = 3)
    }

    @Test fun `a cloud song is neither named nor counted, wherever the summary would list it`() = runBlocking<Unit> {
        fill(MusicSource.YOUTUBE, "Own")
        val before = ListeningSummary(db.listeningSummaryDao()).read(now)
        for (word in listOf("Own Repeat", "Own Band", "Own Loved", "Own Singer", "Own Forgotten", "Own Quiet", "Own Unplayed", "Own Shelf", "Own Skipped", "Own Noise", "Evening")) {
            assertThat(before.text).contains(word)
        }
        assertThat(before.hasCloudSongs).isFalse()

        fill(MusicSource.CLOUD, "Drive")
        // The genres are stored by artist, so a cloud artist's would show without a name.
        db.artistGenreDao().upsertAll(listOf(ArtistGenreEntity(artistName = "Drive Band", genres = GENRE, status = "TAGGED", fetchedAt = now)))
        val after = ListeningSummary(db.listeningSummaryDao()).read(now)

        assertThat(after.text).doesNotContain("Drive")
        assertThat(after.text).doesNotContain("shanty")
        // Word for word what it was without them, the counts included.
        assertThat(after.text.lines().sorted()).isEqualTo(before.text.lines().sorted())
        assertThat(listOf(after.songs, after.liked, after.plays)).isEqualTo(listOf(before.songs, before.liked, before.plays))
        assertThat(after.forgotten.count).isEqualTo(before.forgotten.count)
        // Nor offered to build around
        assertThat(after.artists.filter { it.startsWith("Drive") }).isEmpty()
        assertThat(after.artistsLately.filter { it.startsWith("Drive") }).isEmpty()
        assertThat(after.hasCloudSongs).isTrue()
    }

    @Test fun `a song also had from elsewhere is told by that copy's own plays`() = runBlocking<Unit> {
        song("Halah", "Mazzy Star", MusicSource.YOUTUBE, plays = lately(3))
        song("Halah", "Mazzy Star", MusicSource.CLOUD, plays = lately(40))
        val read = ListeningSummary(db.listeningSummaryDao()).read(now)
        assertThat(read.text).contains("Halah — Mazzy Star (3)")
        assertThat(read.plays).isEqualTo(3)
    }

    @Test fun `a library of cloud songs alone is too little to make anything from`() = runBlocking<Unit> {
        song("Drive Repeat", "Drive Band", MusicSource.CLOUD, likedAt = now, plays = lately(50))
        val read = ListeningSummary(db.listeningSummaryDao()).read(now)
        assertThat(read.thin).isTrue()
        assertThat(read.hasCloudSongs).isTrue()
        assertThat(read.since).isNull()
    }

    @Test fun `only a playlist with nothing but cloud songs is not offered to build around`() = runBlocking<Unit> {
        val own = song("Halah", "Mazzy Star", MusicSource.YOUTUBE)
        val cloud = song("Drive Repeat", "Drive Band", MusicSource.CLOUD)
        suspend fun playlist(name: String, vararg songs: Long): Long {
            val id = db.playlistDao().insert(PlaylistEntity(name = name, source = MusicSource.BOTH, sourceId = "custom_$name"))
            songs.forEachIndexed { at, track -> db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(playlistId = id, trackId = track, position = at)) }
            return id
        }
        playlist("own", own)
        playlist("mixed", own, cloud)
        val drive = playlist("drive", cloud)
        assertThat(ListeningSummary(db.listeningSummaryDao()).read(now).cloudOnlyPlaylists).containsExactly(drive)
    }
}
