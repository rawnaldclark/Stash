package com.stash.core.data.madeforyou

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.ArtistGenreEntity
import com.stash.core.data.db.entity.ListeningEventEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.model.MusicSource
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The three ways to start that Stash Bot reads from the listener's own plays. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class OpeningsTest {

    private lateinit var db: StashDatabase
    private val day = 86_400_000L
    private fun at(year: Int, month: Int, dayOfMonth: Int) = LocalDateTime.of(year, month, dayOfMonth, 12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    private val now = at(2026, 12, 20)

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), StashDatabase::class.java).allowMainThreadQueries().build()
    }

    @After fun tearDown() = db.close()

    private suspend fun song(title: String, artist: String, plays: List<Long> = emptyList(), hour: Int = 15, likedAt: Long? = null, source: MusicSource = MusicSource.YOUTUBE) {
        val id = db.trackDao().insert(TrackEntity(title = title, artist = artist, source = source, isDownloaded = true, stashLikedAt = likedAt, albumArtUrl = "https://art/$title"))
        for (p in plays) db.listeningEventDao().insert(ListeningEventEntity(trackId = id, startedAt = p, localMinute = hour * 60 + 20))
    }

    private suspend fun soul(last: Long) {
        for (n in 1..3) for (artist in listOf("Al Green", "Ann Peebles")) song("$artist $n", artist, plays = List(3) { last - it * day })
        db.artistGenreDao().upsertAll(listOf("Al Green", "Ann Peebles").map { ArtistGenreEntity(artistName = it, genres = """[{"g":"soul","w":1.0}]""", status = "TAGGED", fetchedAt = now) })
    }

    /** The page has the real words; here an opening says its kind, and the genre and month it is about. */
    private suspend fun read() = Openings(db.listeningSummaryDao()).read(now) { kind, genre, since -> listOf(kind.name, genre, since).filter { it.isNotEmpty() }.joinToString(" ") }

    @Test fun `with nothing played there are none`() = runBlocking<Unit> {
        assertThat(read()).isEmpty()
    }

    @Test fun `after midnight, never played, and a genre left alone, each with its songs`() = runBlocking<Unit> {
        for (n in 1..7) song("Night $n", "Portishead", plays = listOf(now - n * day), hour = 1)
        song("Noon", "Portishead", plays = List(9) { now - day }, hour = 12)
        for (n in 1..9) song("Saved $n", "Various", likedAt = now - 300 * day)
        soul(last = at(2026, 8, 15))

        val all = read()
        assertThat(all.map { it.words }).containsExactly("AfterMidnight", "LikedNeverPlayed", "Untouched Soul August").inOrder()
        assertThat(all[0].songs.map { it.title }).containsExactlyElementsIn((1..7).map { "Night $it" })
        assertThat(all[2].songs.map { it.artist }.toSet()).containsExactly("Al Green", "Ann Peebles")
        assertThat(all.mapNotNull { it.cover }.toSet()).hasSize(3)
        assertThat(all.flatMap { it.songs }.all { it.fromLibrary && it.trackId != null }).isTrue()
    }

    @Test fun `a genre played last month is not one left alone, and one from long ago says the year`() = runBlocking<Unit> {
        soul(last = now - 20 * day)
        assertThat(read().map { it.words }.filter { "Soul" in it }).isEmpty()
        db.clearAllTables()
        soul(last = at(2025, 11, 3))
        assertThat(read().map { it.words }).contains("Untouched Soul November 2025")
    }

    @Test fun `what is in the listener's own cloud storage opens nothing`() = runBlocking<Unit> {
        for (n in 1..9) song("Drive $n", "Drive Band", plays = List(3) { now - day }, hour = 2, likedAt = now, source = MusicSource.CLOUD)
        for (n in 1..9) song("Shelf $n", "Drive Band", likedAt = now, source = MusicSource.CLOUD)
        assertThat(read()).isEmpty()
    }
}
