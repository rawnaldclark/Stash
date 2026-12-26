package com.stash.core.data.weblink.mirror

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.data.db.StashDatabase
import com.stash.core.data.db.entity.ListeningEventEntity
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.PlaylistTrackCrossRef
import com.stash.core.data.db.entity.StashMixRecipeEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.social.stash.StashLikedPlaylistRepository
import com.stash.core.data.weblibrary.WebLibraryFile
import com.stash.core.data.weblibrary.computerIdOf
import com.stash.core.data.weblibrary.fromOf
import com.stash.core.data.weblink.handoff.HandoffSongMatcher
import com.stash.core.data.weblink.merge.PlayRec
import com.stash.core.model.MusicSource
import com.stash.core.model.PlaylistType
import com.stash.core.model.share.SharedTrack
import io.mockk.coEvery
import io.mockk.mockk
import java.time.Instant
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The mirror's writes into a real in-memory library (spec §7.1, §7.2): a mirrored like is a Stash like and an unlike clears only
 * a Stash like; a play from another device lands in History with its origin and never moves play counts or the mix inputs; a
 * mirrored playlist is written in order and starts no downloads.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class RoomMirrorLibraryTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var db: StashDatabase
    private lateinit var lib: RoomMirrorLibrary
    private lateinit var music: MusicRepository

    @Before fun setUp() {
        db = Room.inMemoryDatabaseBuilder(context, StashDatabase::class.java).allowMainThreadQueries().build()
        music = mockk<MusicRepository>()
        // As MusicRepositoryImpl.ensureExactTrackPersisted does: an existing row by YouTube id, Spotify id or ISRC (its ISRC
        // backfilled when missing), else a new stream-only row.
        coEvery { music.ensureExactTrackPersisted(any()) } coAnswers {
            val s = firstArg<SharedTrack>()
            val t = db.trackDao()
            val existing = s.youtubeId?.let { t.findByYoutubeId(it) }
                ?: s.spotifyId?.let { t.findBySpotifyUri("spotify:track:$it") }
                ?: s.isrc?.let { t.findByIsrc(it) }
            if (existing != null) {
                s.isrc?.let { t.backfillIsrcIfMissing(existing.id, it) }
                existing.id
            } else {
                t.insert(TrackEntity(title = s.title, artist = s.artist, isrc = s.isrc, youtubeId = s.youtubeId, spotifyUri = s.spotifyId?.let { "spotify:track:$it" }, isStreamable = true, canonicalTitle = canonTitle(s.title), canonicalArtist = canonArtist(s.artist)))
            }
        }
        coEvery { music.addTrackToPlaylist(any(), any()) } coAnswers {
            db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(playlistId = secondArg(), trackId = firstArg(), position = db.playlistDao().getNextPosition(secondArg())))
        }
        coEvery { music.removeTrackFromPlaylist(any(), any()) } coAnswers {
            db.playlistDao().removeTrackFromPlaylist(secondArg(), firstArg())
        }
        lib = RoomMirrorLibrary(db, HandoffSongMatcher(db.trackDao(), music, db), StashLikedPlaylistRepository(db.playlistDao(), db.trackDao(), music))
    }

    @After fun tearDown() = db.close()

    @Test fun `SoundCloud account playlists mirror read only while imported copies remain editable`() = runTest {
        val synced = db.playlistDao().insert(PlaylistEntity(name = "My set", source = MusicSource.SOUNDCLOUD,
            sourceId = "soundcloud_playlist_7_11", type = PlaylistType.CUSTOM))
        val imported = db.playlistDao().insert(PlaylistEntity(name = "Imported set", source = MusicSource.SOUNDCLOUD,
            sourceId = "custom_link_soundcloud_playlist_11", type = PlaylistType.CUSTOM))
        val member = track("Member")
        db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(synced, member, 0))
        db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(imported, member, 0))

        assertThat(lib.playlist(synced)!!.ro).isTrue()
        assertThat(lib.playlists().single { it.id == synced }.ro).isTrue()
        assertThat(lib.playlist(imported)!!.ro).isFalse()
    }

    @Test fun `issue 1110 - a playlist the mirror wrote here says which mirror id it is a copy of, the phone's own and a service's say none`() = runTest {
        track("1")
        val copy = lib.putPlaylist(null, "m_AAAAAAAAAAAAAAAA", "Chill", listOf(song("1"))).id
        val own = db.playlistDao().insert(PlaylistEntity(name = "Mine", source = MusicSource.BOTH, sourceId = "custom_123", type = PlaylistType.CUSTOM, isActive = true))
        val spotify = db.playlistDao().insert(PlaylistEntity(name = "Chill", source = MusicSource.SPOTIFY, sourceId = "37i9dQZF1E39vTG3GurFPW", type = PlaylistType.CUSTOM, isActive = true, syncEnabled = true))
        val read = lib.playlists().associateBy { it.id }
        assertThat(read.getValue(copy).copyOf).isEqualTo("m_AAAAAAAAAAAAAAAA")
        assertThat(read.getValue(own).copyOf).isNull()
        assertThat(read.getValue(spotify).let { it.copyOf to it.ro }).isEqualTo(null to true)
    }

    @Test fun `issue 1110 - a playlist here says whether its Download switch is on`() = runTest {
        track("1")
        val copy = lib.putPlaylist(null, "m_AAAAAAAAAAAAAAAA", "Chill", listOf(song("1"))).id
        assertThat(lib.playlists().single { it.id == copy }.keepOffline).isFalse()
        db.playlistDao().setKeepOffline(copy, true)
        assertThat(lib.playlists().single { it.id == copy }.keepOffline).isTrue()
    }

    /** The library of a phone in Stream only while [streamOnly] says so, else in Download mode. */
    private fun libIn(streamOnly: () -> Boolean) = RoomMirrorLibrary(
        db, HandoffSongMatcher(db.trackDao(), music, db), StashLikedPlaylistRepository(db.playlistDao(), db.trackDao(), music),
        MemoryAliasStore(), streamOnly = { streamOnly() },
    )

    @Test fun `issue 1110 - a computer's name for a list finds the lists here the mirror never sends, shown or not, and never this phone's own`() = runTest {
        val lib = libIn { true } // Stream only: every list in the library with a song on it shows
        val member = track("Member")
        suspend fun list(source: MusicSource, sourceId: String, type: PlaylistType = PlaylistType.CUSTOM, active: Boolean = true) =
            db.playlistDao().insert(PlaylistEntity(name = "p", source = source, sourceId = sourceId, type = type, isActive = active))
                .also { db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(it, member, 0)) }
        list(MusicSource.SPOTIFY, "5QzYhZ4vJkq0q8bQp2n7Lw")
        // A mix Spotify offered once and doesn't now stays as a hidden row.
        list(MusicSource.SPOTIFY, "37i9dQZF1E35w5OSqpLQLs", PlaylistType.DAILY_MIX, active = false)
        list(MusicSource.YOUTUBE, "VLPLrAXtmErZgOeiKm4sgNOknGvNjby9efdf")
        list(MusicSource.SOUNDCLOUD, "soundcloud_playlist_7_11")
        list(MusicSource.SPOTIFY, "album:spotify:6dVIqQ8qmQ5GBnJ9shOYGE")
        list(MusicSource.BOTH, "album:qobuz:0060254735180")
        list(MusicSource.BOTH, "custom_123")
        list(MusicSource.SPOTIFY, "custom_link_5QzYhZ4vJkq0q8bQp2n7Lw")
        list(MusicSource.BOTH, "album:qobuz_playlist:4711")
        suspend fun mix(name: String, builtin: Boolean, createdAt: Long, active: Boolean) = db.stashMixRecipeDao().insert(
            StashMixRecipeEntity(name = name, isBuiltin = builtin, createdAt = createdAt, playlistId = list(MusicSource.BOTH, "stash_mix_$createdAt", PlaylistType.STASH_MIX, active)),
        )
        mix("Daily Discover", builtin = true, createdAt = 1, active = true)
        mix("Gym mix", builtin = false, createdAt = 1_700_000_000_000, active = false)
        val here = mapOf(
            "spotify-5QzYhZ4vJkq0q8bQp2n7Lw" to true, "spotify-37i9dQZF1E35w5OSqpLQLs" to false, "youtube-PLrAXtmErZgOeiKm4sgNOknGvNjby9efdf" to true,
            "soundcloud-playlist_7_11" to true, "spotify-album-6dVIqQ8qmQ5GBnJ9shOYGE" to true, "qobuz-album-0060254735180" to true,
            // Every phone makes the built-in Stash Mixes itself, also one it hasn't got now.
            "stash-mix-daily-discover" to true, "stash-mix-throwbacks" to false,
            "stash-mix-c1700000000000" to false,
        )
        val not = setOf(
            "custom_123", "custom_link_5QzYhZ4vJkq0q8bQp2n7Lw", "qobuz-playlist-4711", "spotify-another", "stash-mix-c1760000000000",
        )
        assertThat(lib.listsHere(here.keys + not)).isEqualTo(here)
        assertThat(lib.listsHere(emptySet())).isEmpty()
    }

    @Test fun `issue 1110 - a list here is shown only while the listener sees it in the phone's mode, with songs on it`() = runTest {
        var streamOnly = false
        val lib = libIn { streamOnly }
        val streams = track("Streams")
        val streams2 = track("Streams too")
        val onPhone = db.trackDao().insert(
            TrackEntity(title = "On the phone", artist = "Artist", source = MusicSource.SPOTIFY, isDownloaded = true, filePath = "/music/a.flac", canonicalTitle = "on the phone", canonicalArtist = "artist"),
        )
        /** Adds a Spotify list holding [songs]; the id a computer names it by. */
        suspend fun list(
            id: String, vararg songs: Long, type: PlaylistType = PlaylistType.CUSTOM, on: Boolean = false, active: Boolean = true, hidden: Boolean = false,
        ): String {
            val album = id.startsWith("album")
            val pid = db.playlistDao().insert(
                PlaylistEntity(name = id, source = MusicSource.SPOTIFY, sourceId = if (album) "album:spotify:$id" else id, type = type, isActive = active, syncEnabled = on, hideFromHome = hidden),
            )
            songs.forEachIndexed { i, song -> db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(pid, song, i)) }
            return if (album) "spotify-album-$id" else "spotify-$id"
        }
        // As a sync in Download mode leaves a list it finds: switched off, its songs not linked. Or linked since Stream only.
        val found = list("found")
        val off = list("off", streams, streams2)
        val someOnPhone = list("someOnPhone", streams, onPhone)
        val saved = list("saved", streams, on = true)
        // Its songs come with the next sync: until then Library shows an empty list.
        val justSaved = list("justSaved", on = true)
        val takenOut = list("takenOut", onPhone, active = false)
        val mix = list("mix", streams, type = PlaylistType.DAILY_MIX)
        val mixOnPhone = list("mixOnPhone", onPhone, type = PlaylistType.DAILY_MIX)
        val mixHidden = list("mixHidden", onPhone, type = PlaylistType.DAILY_MIX, hidden = true)
        // The Albums tab has an album in Download mode once it is whole on the phone, whatever its switch says.
        val albumInPart = list("albumInPart", streams2, onPhone, on = true)
        val albumWhole = list("albumWhole", onPhone)
        val stashMix = "stash-mix-c1700000000000"
        val stashMixList = db.playlistDao().insert(PlaylistEntity(name = "Gym mix", source = MusicSource.BOTH, sourceId = "stash_mix_9", type = PlaylistType.STASH_MIX))
        db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(stashMixList, streams, 0))
        db.stashMixRecipeDao().insert(StashMixRecipeEntity(name = "Gym mix", isBuiltin = false, createdAt = 1_700_000_000_000, playlistId = stashMixList))

        val all = setOf(found, off, someOnPhone, saved, justSaved, takenOut, mix, mixOnPhone, mixHidden, albumInPart, albumWhole, stashMix)
        suspend fun shown() = lib.listsHere(all).also { assertThat(it.keys).isEqualTo(all) }.filterValues { it }.keys
        assertThat(shown()).containsExactly(someOnPhone, saved, mixOnPhone, albumWhole)
        streamOnly = true
        assertThat(shown()).containsExactly(off, someOnPhone, saved, mix, mixOnPhone, albumInPart, albumWhole, stashMix)
    }

    @Test fun `SoundCloud uploads reach mirror as phone only without playable substitute identifiers`() = runTest {
        val id = db.trackDao().insert(TrackEntity(title = "Exact remix", artist = "Artist",
            source = MusicSource.SOUNDCLOUD, soundCloudId = "123", soundCloudPermalink = "https://soundcloud.com/artist/remix",
            spotifyUri = "spotify:track:other", youtubeId = "AAAAAAAAAAA", stashLikedAt = 5L,
            canonicalTitle = "exact remix", canonicalArtist = "artist"))
        val pid = db.playlistDao().insert(PlaylistEntity(name = "Set", source = MusicSource.SOUNDCLOUD,
            sourceId = "soundcloud_playlist_7_11", type = PlaylistType.CUSTOM))
        db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(pid, id, 0))

        val song = lib.playlist(pid)!!.items.single()
        assertThat(song.phoneOnly).isTrue()
        assertThat(song.spotifyId).isNull()
        assertThat(song.youtubeId).isNull()
        assertThat(lib.likes().single().s).isEqualTo(song)
    }

    private suspend fun track(title: String, stashLiked: Boolean = false) = db.trackDao().insert(
        TrackEntity(title = title, artist = "Artist", stashLikedAt = if (stashLiked) 5L else null, source = MusicSource.SPOTIFY, isStreamable = true, canonicalTitle = canonTitle(title), canonicalArtist = "artist"),
    )

    // -- A browser's live changes, sent on through the phone's switches ------------------------------------------------------

    /** Stands for the phone's switches: records the likes handed on, and says whether YouTube history is on. */
    private class Onward(var historySince: Long? = 0L) : PhoneOnward {
        val likes = mutableListOf<Pair<Long, Boolean>>()
        override suspend fun like(trackId: Long, liked: Boolean) {
            likes += trackId to liked
        }
        override suspend fun youTubeHistorySince(): Long? = historySince
    }

    private fun sendingLib(onward: PhoneOnward) = RoomMirrorLibrary(
        db, HandoffSongMatcher(db.trackDao(), music, db), StashLikedPlaylistRepository(db.playlistDao(), db.trackDao(), music),
        MemoryAliasStore(), onward,
    ) { NOW }

    private fun idOf(title: String): Long =
        db.query("SELECT id FROM tracks WHERE title = ?", arrayOf(title)).use { it.moveToFirst(); it.getLong(0) }

    private suspend fun titleOf(id: Long) = db.trackDao().getById(id)!!.title

    @Test fun `a like write says which rows were newly liked and which Stash likes it cleared, and only sendOn sends`() = runTest {
        val onward = Onward()
        val lib = sendingLib(onward)
        track("Already here", stashLiked = true)
        val spotifyLiked = db.playlistDao().insert(PlaylistEntity(name = "Liked Songs", source = MusicSource.SPOTIFY, sourceId = "spotify_liked", type = PlaylistType.LIKED_SONGS))
        db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(playlistId = spotifyLiked, trackId = track("From Spotify"), position = 0))

        val liked = lib.setLikes(on = listOf(song("New one"), song("Already here")), off = emptyList(), at = 99)
        // A Stash like already here isn't new: its heart went on when it was made here
        assertThat(liked.liked.map { it.first.title to it.second }).containsExactly("New one" to idOf("New one"))
        assertThat(liked.unliked).isEmpty()

        val unliked = lib.setLikes(on = emptyList(), off = listOf(song("New one"), song("From Spotify")), at = 100)
        // The Spotify-only like stays liked here and there
        assertThat(unliked.unliked.map { it.first.title to it.second }).containsExactly("New one" to idOf("New one"))
        assertThat(lib.likes().map { it.s.title }).containsExactly("From Spotify", "Already here")

        // Writing sends nothing; the mirror decides what goes, once a run
        assertThat(onward.likes).isEmpty()
        lib.sendOn(listOf(idOf("New one") to true, idOf("New one") to false))
        assertThat(onward.likes).containsExactly(idOf("New one") to true, idOf("New one") to false).inOrder()
    }

    @Test fun `each like says where it is liked, the services with a Liked Songs list are the ones it decides, and a cleared heart stays on its list`() = runTest {
        val spotifyLiked = db.playlistDao().insert(PlaylistEntity(name = "Liked Songs", source = MusicSource.SPOTIFY, sourceId = "spotify_liked", type = PlaylistType.LIKED_SONGS))
        // An empty list still says this phone syncs that service's likes.
        db.playlistDao().insert(PlaylistEntity(name = "Liked Music", source = MusicSource.YOUTUBE, sourceId = "yt_liked", type = PlaylistType.LIKED_SONGS))
        db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(playlistId = spotifyLiked, trackId = track("Heart and Spotify", stashLiked = true), position = 0))
        db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(playlistId = spotifyLiked, trackId = track("Spotify only"), position = 1))
        track("Heart only", stashLiked = true)
        track("Not liked")

        assertThat(lib.likes().associate { it.s.title to (it.likedOn to it.external) }).containsExactly(
            "Heart and Spotify", listOf("stash", "spotify") to false,
            "Spotify only", listOf("spotify") to true,
            "Heart only", listOf("stash") to false,
        )
        assertThat(lib.likeServices()).containsExactly("spotify", "youtube")

        // A like from another device without `stash` (sync-v1 §7.1 rule 7): the Stash like goes, the Spotify list keeps the song.
        val digest = db.mirrorDao().likesDigest()
        val w = lib.setLikes(on = emptyList(), off = listOf(song("Heart and Spotify"), song("Spotify only")), at = 100)
        // No like came or went, but where one is liked did: the change signal sees it (a run sends the new origins).
        assertThat(db.mirrorDao().likesDigest()).isNotEqualTo(digest)
        assertThat(w.unliked.map { it.first.title }).containsExactly("Heart and Spotify")
        assertThat(lib.likes().associate { it.s.title to it.likedOn }).containsExactly(
            "Heart and Spotify", listOf("spotify"),
            "Spotify only", listOf("spotify"),
            "Heart only", listOf("stash"),
        )
    }

    @Test fun `a browser's live play under an hour old is owed to YouTube history while that is on, and nothing else is`() = runTest {
        val onward = Onward(historySince = NOW - 10 * HOUR)
        val lib = sendingLib(onward)
        val web = "d_web000000000001"
        lib.addPlays(listOf(PlayRec(song("Fresh"), NOW - 30 * MINUTE, web), PlayRec(song("Too old"), NOW - 2 * HOUR, web)), live = true)
        lib.addPlays(listOf(PlayRec(song("Merged"), NOW - 20 * MINUTE, web))) // a first merge or a snapshot
        onward.historySince = null // the switch turned off
        lib.addPlays(listOf(PlayRec(song("Switch off"), NOW - 10 * MINUTE, web)), live = true)
        onward.historySince = NOW - 5 * MINUTE // turned on again since
        lib.addPlays(listOf(PlayRec(song("Before the switch"), NOW - 10 * MINUTE, web)), live = true)

        val events = db.listeningEventDao()
        assertThat(events.pendingYtScrobbles(sinceMs = 0).map { titleOf(it.trackId) }).containsExactly("Fresh")
        assertThat(db.query("SELECT COUNT(*) FROM listening_events", null).use { it.moveToFirst(); it.getInt(0) }).isEqualTo(5)
        // Never to Last.fm from here: the web scrobbles its own plays
        assertThat(events.pendingScrobbles()).isEmpty()
    }

    @Test fun `a mirrored like is a Stash like, and an unlike leaves a Spotify like alone`() = runTest {
        val spotifyLiked = db.playlistDao().insert(PlaylistEntity(name = "Liked Songs", source = MusicSource.SPOTIFY, sourceId = "spotify_liked", type = PlaylistType.LIKED_SONGS))
        val s = track("From Spotify")
        db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(playlistId = spotifyLiked, trackId = s, position = 0))
        track("Here", stashLiked = true)

        assertThat(lib.likes().map { it.s.title to it.external }).containsExactly("From Spotify" to true, "Here" to false)
        lib.setLikes(on = listOf(song("New one")), off = listOf(song("From Spotify"), song("Here")), at = 99)
        assertThat(lib.likes().map { it.s.title }).containsExactly("From Spotify", "New one")
        assertThat(lib.likes().single { it.s.title == "New one" }.external).isFalse()
    }

    @Test fun `two songs that share a YouTube id stay two songs (the mirror never likes one in place of the other)`() = runTest {
        db.trackDao().insert(TrackEntity(title = "Nights", artist = "Frank Ocean", youtubeId = "dQw4w9WgXcQ", stashLikedAt = 5L, isStreamable = true, canonicalTitle = "nights", canonicalArtist = "frank ocean"))
        lib.setLikes(on = listOf(com.stash.core.data.weblink.handoff.WireSong("Pink + White", "Frank Ocean", refs = mapOf("youtube" to "dQw4w9WgXcQ"))), off = emptyList(), at = 99)
        assertThat(lib.likes().map { it.s.title }).containsExactly("Nights", "Pink + White")
    }

    @Test fun `B1 - a song whose YouTube id names another song with no ISRC gets its own row, and the other song keeps no ISRC`() = runTest {
        val nights = db.trackDao().insert(TrackEntity(title = "Nights", artist = "Frank Ocean", youtubeId = "dQw4w9WgXcQ", stashLikedAt = 5L, isStreamable = true, canonicalTitle = "nights", canonicalArtist = "frank ocean"))
        val pink = com.stash.core.data.weblink.handoff.WireSong("Pink + White", "Frank Ocean", isrc = "USUM71607009", refs = mapOf("youtube" to "dQw4w9WgXcQ"))
        lib.setLikes(on = listOf(pink), off = emptyList(), at = 99)
        assertThat(db.trackDao().getById(nights)!!.isrc).isNull()
        assertThat(lib.likes().map { it.s.title }).containsExactly("Nights", "Pink + White")
        // The next diff against a base holding both sends nothing.
        val base = listOf(
            com.stash.core.data.weblink.merge.LikeRec(com.stash.core.data.weblink.handoff.WireSong("Nights", "Frank Ocean"), true, com.stash.core.model.weblink.Hlc(1, 0, "d_00000000")),
            com.stash.core.data.weblink.merge.LikeRec(pink, true, com.stash.core.model.weblink.Hlc(1, 0, "d_00000000")),
        )
        assertThat(com.stash.core.data.weblink.merge.LikesMerge.diff(base, lib.likes(), com.stash.core.model.weblink.Hlc(2, 0, "d_00000000"))).isEmpty()
        // A later song with that ISRC lands on Pink + White, never on Nights.
        lib.setLikes(on = listOf(com.stash.core.data.weblink.handoff.WireSong("Pink + White", "Frank Ocean", isrc = "USUM71607009")), off = emptyList(), at = 100)
        assertThat(lib.likes()).hasSize(2)
    }

    @Test fun `S4, R-S3 - a loosely matched row is one song here, and keeps the web's identity both ways`() = runTest {
        val a = db.trackDao().insert(TrackEntity(title = "Song A", artist = "The Band", youtubeId = "AAAAAAAAAAA", isStreamable = true, canonicalTitle = "song a", canonicalArtist = "the band"))
        val web = com.stash.core.data.weblink.handoff.WireSong("Song A - Remastered 2011", "The Band feat. Someone", refs = mapOf("youtube" to "AAAAAAAAAAA"))
        val h = com.stash.core.model.weblink.Hlc(1, 0, "d_00000000")
        lib.setLikes(on = listOf(web), off = emptyList(), at = 99)
        assertThat(db.query("SELECT COUNT(*) FROM tracks", null).use { it.moveToFirst(); it.getInt(0) }).isEqualTo(1)
        assertThat(db.trackDao().getById(a)!!.stashLikedAt).isNotNull()
        // Read back as the web's song: the next diff sends no second like.
        assertThat(lib.likes().map { it.s.title }).containsExactly("Song A - Remastered 2011")
        val base = listOf(com.stash.core.data.weblink.merge.LikeRec(web, true, h))
        assertThat(com.stash.core.data.weblink.merge.LikesMerge.diff(base, lib.likes(), h)).isEmpty()
        // An unlike from the web finds the row.
        lib.setLikes(on = emptyList(), off = listOf(web), at = 100)
        assertThat(db.trackDao().getById(a)!!.stashLikedAt).isNull()
        // An unlike here goes back as the web's song.
        lib.setLikes(on = listOf(web), off = emptyList(), at = 101)
        StashLikedPlaylistRepository(db.playlistDao(), db.trackDao(), music).remove(a)
        assertThat(com.stash.core.data.weblink.merge.LikesMerge.diff(base, lib.likes(), h).map { it.s.title to it.on }).containsExactly("Song A - Remastered 2011" to false)
        // A mirrored playlist entry reads back as the web's song too: nothing to push over the web's details.
        val put = lib.putPlaylist(null, "m_BBBBBBBBBBBBBBBB", "P", listOf(web))
        assertThat(lib.playlist(put.id)!!.items.map { it.title to it.artist }).containsExactly("Song A - Remastered 2011" to "The Band feat. Someone")
    }

    // ------------------------------------------------------------------------------------------------ final check F-B1

    private val variant = com.stash.core.data.weblink.handoff.WireSong("Song A - Remastered 2011", "The Band", refs = mapOf("youtube" to "AAAAAAAAAAA"))
    private val own = com.stash.core.data.weblink.handoff.WireSong("Song A", "The Band", refs = mapOf("youtube" to "AAAAAAAAAAA"))
    private val hlc = com.stash.core.model.weblink.Hlc(1, 0, "d_00000000")

    private suspend fun rowA() = db.trackDao().insert(
        TrackEntity(title = "Song A", artist = "The Band", youtubeId = "AAAAAAAAAAA", isStreamable = true, canonicalTitle = "song a", canonicalArtist = "the band"),
    )

    private fun trackCount() = db.query("SELECT COUNT(*) FROM tracks", null).use { it.moveToFirst(); it.getInt(0) }

    @Test fun `F-B1 - a liked row never takes a variant's identity - no unlike of it, no like nobody made`() = runTest {
        val a = rowA()
        lib.setLikes(on = listOf(own), off = emptyList(), at = 1) // Song A liked and mirrored as itself
        val before = trackCount()
        lib.setLikes(on = listOf(variant), off = emptyList(), at = 2) // a web like of the variant with A's video
        assertThat(trackCount()).isEqualTo(before + 1) // a row of its own
        assertThat(lib.likes().map { it.s.title }).containsExactly("Song A", "Song A - Remastered 2011")
        val base = listOf(com.stash.core.data.weblink.merge.LikeRec(own, true, hlc), com.stash.core.data.weblink.merge.LikeRec(variant, true, hlc))
        assertThat(com.stash.core.data.weblink.merge.LikesMerge.diff(base, lib.likes(), hlc)).isEmpty()
        assertThat(db.trackDao().getById(a)!!.title).isEqualTo("Song A")
    }

    @Test fun `F-B1 - a played row never takes a variant's identity - its plays are not sent again`() = runTest {
        val a = rowA()
        db.listeningEventDao().recordCompletedListen(ListeningEventEntity(trackId = a, startedAt = 1_000, completedAt = 1_200))
        val ownBefore = lib.ownPlays(0).map { com.stash.core.data.weblink.merge.PlaysMerge.playId(it.s, it.playedAt) }
        lib.addPlays(listOf(PlayRec(variant, 5_000, "d_web000000000001"))) // a web play of the variant
        assertThat(lib.ownPlays(0).map { com.stash.core.data.weblink.merge.PlaysMerge.playId(it.s, it.playedAt) }).isEqualTo(ownBefore)
    }

    @Test fun `F-B1 - a playlist of A and its variant onto one row stays A and the variant, nothing to push`() = runTest {
        rowA()
        val put = lib.putPlaylist(null, "m_CCCCCCCCCCCCCCCC", "Mix", listOf(own, variant))
        assertThat(put.held).containsExactly(true, true).inOrder()
        assertThat(lib.playlist(put.id)!!.items.map { it.title }).containsExactly("Song A", "Song A - Remastered 2011").inOrder()
    }

    @Test fun `F-B1 - a row in a playlist never takes a variant's identity`() = runTest {
        val a = rowA()
        val other = lib.putPlaylist(null, "m_DDDDDDDDDDDDDDDD", "Other", listOf(own))
        lib.setLikes(on = listOf(variant), off = emptyList(), at = 2)
        assertThat(lib.playlist(other.id)!!.items.map { it.title }).containsExactly("Song A")
        assertThat(db.trackDao().getById(a)!!.stashLikedAt).isNull()
    }

    @Test fun `F-B1 - a row already standing for the variant never takes the original too`() = runTest {
        val a = rowA()
        lib.addPlays(listOf(PlayRec(variant, 5_000, "d_web000000000001"))) // no history: the row stands for the variant
        lib.setLikes(on = listOf(own), off = emptyList(), at = 2)          // then the original arrives
        assertThat(db.trackDao().getById(a)!!.stashLikedAt).isNull()
        assertThat(lib.likes().map { it.s.title }).containsExactly("Song A")
        lib.setLikes(on = listOf(own), off = emptyList(), at = 3)          // again: the same second row, no third
        assertThat(trackCount()).isEqualTo(2)
    }

    @Test fun `F-N9 - an alias goes with its row, and when the row's words become another song`() = runTest {
        val a = rowA()
        lib.addPlays(listOf(PlayRec(variant, 5_000, "d_web000000000001")))
        db.query("UPDATE tracks SET title = 'Something Else' WHERE id = $a", null).use { it.moveToFirst() }
        db.listeningEventDao().recordCompletedListen(ListeningEventEntity(trackId = a, startedAt = 9_000, completedAt = 9_200))
        assertThat(lib.ownPlays(0).map { it.s.title }).containsExactly("Something Else")
    }

    @Test fun `L-N5 - a deleted row's alias is pruned`() = runTest {
        val store = MemoryAliasStore()
        val lib = RoomMirrorLibrary(db, HandoffSongMatcher(db.trackDao(), music, db), StashLikedPlaylistRepository(db.playlistDao(), db.trackDao(), music), store)
        val a = rowA()
        lib.addPlays(listOf(PlayRec(variant, 5_000, "d_web000000000001")))
        assertThat(store.keys()).containsExactly(a)
        db.query("DELETE FROM listening_events", null).use { it.moveToFirst() }
        db.trackDao().delete(db.trackDao().getById(a)!!)
        lib.setLikes(on = listOf(com.stash.core.data.weblink.handoff.WireSong("Other", "Someone")), off = emptyList(), at = 3)
        assertThat(store.keys()).isEmpty()
    }

    @Test fun `L-N5 - a variant listed before the original takes a row with no history, the original gets its own`() = runTest {
        val a = rowA()
        val put = lib.putPlaylist(null, "m_EEEEEEEEEEEEEEEE", "Mix", listOf(variant, own))
        assertThat(put.held).containsExactly(true, true).inOrder()
        assertThat(lib.playlist(put.id)!!.items.map { it.title }).containsExactly("Song A - Remastered 2011", "Song A").inOrder()
        val rows = db.playlistDao().getOrderedTrackIdsForPlaylist(put.id)
        assertThat(rows.first()).isEqualTo(a) // the variant took the row and its video
        assertThat(db.trackDao().getById(rows.last())!!.youtubeId).isNull() // the original: a row of its own, no id taken
        assertThat(trackCount()).isEqualTo(2)
    }

    @Test fun `plays from another device go to History with their origin, once, and never touch play counts or mix inputs`() = runTest {
        val mine = track("Mine")
        db.listeningEventDao().recordCompletedListen(ListeningEventEntity(trackId = mine, startedAt = 1_000, completedAt = 1_200))
        lib.addPlays(listOf(PlayRec(song("Mine"), 2_000, "d_web000000000001"), PlayRec(song("Other"), 3_000, "d_web000000000001")))
        lib.addPlays(listOf(PlayRec(song("Other"), 3_000, "d_web000000000001"))) // again: skipped
        val events = db.query("SELECT origin_device, scrobbled FROM listening_events ORDER BY started_at", null).use { c ->
            buildList { while (c.moveToNext()) add((c.getString(0) ?: "own") to c.getInt(1)) }
        }
        assertThat(events).containsExactly("own" to 0, "d_web000000000001" to 1, "d_web000000000001" to 1).inOrder()
        assertThat(db.trackDao().getById(mine)!!.playCount).isEqualTo(1)
        // What Stash Mixes read sees only this phone's own play.
        assertThat(db.listeningEventDao().getPlayCountsSince(0).associate { it.trackId to it.plays }).containsExactly(mine, 1)
        assertThat(lib.ownPlays(0).map { it.s.title to it.playedAt }).containsExactly("Mine" to 1_000L)

        lib.dropPlaysFrom("d_web000000000001", 2_500)
        assertThat(db.query("SELECT COUNT(*) FROM listening_events", null).use { it.moveToFirst(); it.getInt(0) }).isEqualTo(2)
    }

    @Test fun `a mirrored playlist is written in order, renamed and replaced in place, and set not to download`() = runTest {
        track("1")
        track("2")
        val put = lib.putPlaylist(null, "m_AAAAAAAAAAAAAAAA", "Night drive", listOf(song("2"), song("1"), song("Brand new"), song("1")))
        val id = put.id
        // A repeat is held once here; the engine carries the other (review B2).
        assertThat(put.held).containsExactly(true, true, true, false).inOrder()
        val p = db.playlistDao().getById(id)!!
        assertThat(p.sourceId).isEqualTo("custom_sync_m_AAAAAAAAAAAAAAAA")
        assertThat(p.syncEnabled).isFalse()
        assertThat(lib.playlist(id)!!.items.map { it.title }).containsExactly("2", "1", "Brand new").inOrder()
        assertThat(lib.playlists().map { it.name }).contains("Night drive")

        assertThat(lib.putPlaylist(id, "m_AAAAAAAAAAAAAAAA", "Night drive 2", listOf(song("1"))).id).isEqualTo(id)
        assertThat(lib.playlist(id)!!.let { it.name to it.items.map { s -> s.title } }).isEqualTo("Night drive 2" to listOf("1"))
        lib.deletePlaylist(id)
        assertThat(lib.playlist(id)).isNull()
        assertThat(db.trackDao().getById(1)).isNotNull() // the songs stay
    }

    // -- Edit order (three-way proof, 2026-11-30: a move on the phone never reached the computer or the web) -------------------

    /** A playlist the mirror wrote, songs "1", "2", "3" in that order. */
    private suspend fun mirrored(mid: String = "m_OOOOOOOOOOOOOOOO"): Long {
        for (t in listOf("1", "2", "3")) track(t)
        return lib.putPlaylist(null, mid, "Road trip", listOf(song("1"), song("2"), song("3"))).id
    }

    @Test fun `a move in Edit order is the order the mirror reads, the order the screen shows`() = runTest {
        val id = mirrored()
        // "3" dragged to the top (above "1"), as the screen's drop calls it.
        assertThat(db.playlistOrderDao().move(id, idOf("3"), beforeTrackId = idOf("1"), afterTrackId = null)).isTrue()

        assertThat(db.playlistOrderDao().memberIdsInOrder(id)).containsExactly(idOf("3"), idOf("1"), idOf("2")).inOrder()
        assertThat(lib.playlist(id)!!.items.map { it.title }).containsExactly("3", "1", "2").inOrder()
    }

    @Test fun `a move in Edit order moves the mirror's playlist digest, and the order tables are watched`() = runTest {
        val id = mirrored()
        val before = db.mirrorDao().playlistsDigest(listOf(id))
        db.playlistOrderDao().move(id, idOf("3"), beforeTrackId = idOf("1"), afterTrackId = null)
        val seeded = db.mirrorDao().playlistsDigest(listOf(id))
        assertThat(seeded).isNotEqualTo(before)
        // A second move on an order already its own: only a rank changes.
        db.playlistOrderDao().move(id, idOf("1"), beforeTrackId = null, afterTrackId = idOf("2"))
        assertThat(db.mirrorDao().playlistsDigest(listOf(id))).isNotEqualTo(seeded)
        assertThat(MirrorTriggers.TABLES.toList()).containsAtLeast("playlist_order", "playlist_order_entries")
        // Every watched name is a table of this database (Room refuses an observer naming one that isn't).
        val observer = object : androidx.room.InvalidationTracker.Observer(MirrorTriggers.TABLES) {
            override fun onInvalidated(tables: Set<String>) = Unit
        }
        db.invalidationTracker.addObserver(observer)
        db.invalidationTracker.removeObserver(observer)
    }

    @Test fun `a merged order written over a listener's own order is the order shown, and read back`() = runTest {
        val id = mirrored()
        db.playlistOrderDao().move(id, idOf("3"), beforeTrackId = idOf("1"), afterTrackId = null) // shown: 3 1 2
        // The engine's merge (this phone's move and another device's) wrote 2 3 1; the positions held 1 2 3 before.
        lib.putPlaylist(id, "m_OOOOOOOOOOOOOOOO", "Road trip", listOf(song("2"), song("3"), song("1")))

        assertThat(db.playlistOrderDao().memberIdsInOrder(id)).containsExactly(idOf("2"), idOf("3"), idOf("1")).inOrder()
        assertThat(lib.playlist(id)!!.items.map { it.title }).containsExactly("2", "3", "1").inOrder()
        // The same merged order as the positions already hold, under a listener's order that differs: the shown one goes too.
        db.playlistOrderDao().move(id, idOf("1"), beforeTrackId = idOf("2"), afterTrackId = null) // shown: 1 2 3
        lib.putPlaylist(id, "m_OOOOOOOOOOOOOOOO", "Road trip", listOf(song("2"), song("3"), song("1")))
        assertThat(lib.playlist(id)!!.items.map { it.title }).containsExactly("2", "3", "1").inOrder()
    }

    @Test fun `M-g - a move in Edit order made while a run merged stays, and is the order read next`() = runTest {
        val id = mirrored()
        val read = lib.playlist(id)!! // what the run read: 1 2 3
        // Meanwhile the listener drags 3 to the top.
        db.playlistOrderDao().move(id, idOf("3"), beforeTrackId = idOf("1"), afterTrackId = null)
        // The run writes its merge of what it read (another device renamed it only).
        lib.putPlaylist(id, "m_OOOOOOOOOOOOOOOO", "Road trip!", listOf(song("1"), song("2"), song("3")), shown = read.order)

        assertThat(lib.playlist(id)!!.items.map { it.title }).containsExactly("3", "1", "2").inOrder()
        assertThat(db.playlistDao().getById(id)!!.name).isEqualTo("Road trip!")
        // Nothing moved since the read: the merged order is the one shown, as before.
        val again = lib.playlist(id)!!
        lib.putPlaylist(id, "m_OOOOOOOOOOOOOOOO", "Road trip!", listOf(song("2"), song("3"), song("1")), shown = again.order)
        assertThat(lib.playlist(id)!!.items.map { it.title }).containsExactly("2", "3", "1").inOrder()
    }

    // -- Rows the mirror doesn't carry (review M4: another device's edit took them out of the playlist here) --------------------

    /** A playlist the mirror made (as mirror id [mid]), holding [rows] (track ids) in that order. */
    private suspend fun playlistOf(vararg rows: Long, mid: String = "m_HHHHHHHHHHHHHHHH"): Long {
        val id = db.playlistDao().insert(
            PlaylistEntity(name = "Road trip", source = MusicSource.BOTH, sourceId = "custom_sync_$mid", type = PlaylistType.CUSTOM),
        )
        rows.forEachIndexed { i, t -> db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(id, t, i)) }
        return id
    }

    /** A file with no tags: no title, no artist. The mirror can't describe it, so no other device could ever find it. */
    private suspend fun untagged(file: String) =
        db.trackDao().insert(TrackEntity(title = "", artist = "", source = MusicSource.LOCAL, isDownloaded = true, filePath = file))

    @Test fun `M4 - a file with no tags stays in a mirrored playlist another device edits, after the song it followed`() = runTest {
        for (t in listOf("1", "2", "3")) track(t)
        val x = untagged("/music/x.mp3")
        val y = untagged("/music/y.mp3")
        // Shown here: 1, X, 2, Y, 3. The mirror carries 1, 2, 3 only.
        val id = playlistOf(idOf("1"), x, idOf("2"), y, idOf("3"))
        assertThat(lib.playlist(id)!!.let { it.items.map { s -> s.title } to it.held }).isEqualTo(listOf("1", "2", "3") to 2)

        // Another device's version: 2 removed, a new song at the end. X stays after 1; Y, whose song (2) went, after 1 too.
        lib.putPlaylist(id, "m_HHHHHHHHHHHHHHHH", "Road trip", listOf(song("1"), song("3"), song("New")))
        assertThat(db.playlistOrderDao().memberIdsInOrder(id)).containsExactly(idOf("1"), x, y, idOf("3"), idOf("New")).inOrder()
        assertThat(lib.playlist(id)!!.items.map { it.title }).containsExactly("1", "3", "New").inOrder()
        assertThat(db.playlistDao().getById(id)!!.trackCount).isEqualTo(5)

        // Moved first by another device: X goes with the song it followed.
        lib.putPlaylist(id, "m_HHHHHHHHHHHHHHHH", "Road trip", listOf(song("3"), song("1"), song("New")))
        assertThat(db.playlistOrderDao().memberIdsInOrder(id)).containsExactly(idOf("3"), idOf("1"), x, y, idOf("New")).inOrder()
    }

    @Test fun `M4 - songs past the cap stay when another device's version is written, and the playlist says it is over`() = runTest {
        val capped = RoomMirrorLibrary(db, HandoffSongMatcher(db.trackDao(), music, db), StashLikedPlaylistRepository(db.playlistDao(), db.trackDao(), music), MemoryAliasStore(), cap = 3)
        for (t in listOf("1", "2", "3", "4", "5")) track(t)
        val id = playlistOf(idOf("1"), idOf("2"), idOf("3"), idOf("4"), idOf("5"))
        val v = capped.playlist(id)!!
        assertThat(v.items.map { it.title }).containsExactly("1", "2", "3").inOrder()
        assertThat(v.held).isEqualTo(2)
        assertThat(v.overCap).isTrue()

        capped.putPlaylist(id, "m_HHHHHHHHHHHHHHHH", "Road trip", listOf(song("2"), song("1"), song("3")))
        assertThat(db.playlistOrderDao().memberIdsInOrder(id)).containsExactly(idOf("2"), idOf("1"), idOf("3"), idOf("4"), idOf("5")).inOrder()
        // Under the cap, nothing is held.
        val short = playlistOf(idOf("1"), idOf("2"), mid = "m_UUUUUUUUUUUUUUUU")
        assertThat(capped.playlist(short)!!.let { it.held to it.overCap }).isEqualTo(0 to false)
    }

    // -- A sign-out and back in (three-way proof, 2026-11-30: a copy with one song more was overwritten by the account's) -------

    @Test fun `while signed in, a playlist the mirror made is found again by its mirror id (a lost mapping makes no second copy)`() = runTest {
        for (t in listOf("1", "2")) track(t)
        val first = lib.putPlaylist(null, "m_VVVVVVVVVVVVVVVV", "Evening", listOf(song("1"), song("2"))).id
        assertThat(lib.putPlaylist(null, "m_VVVVVVVVVVVVVVVV", "Evening", listOf(song("2"))).id).isEqualTo(first)
    }

    @Test fun `after a sign-out a mirrored copy is this phone's own - the account's version arriving again goes beside it`() = runTest {
        for (t in listOf("1", "2", "3")) track(t)
        val mine = lib.putPlaylist(null, "m_VVVVVVVVVVVVVVVV", "Evening", listOf(song("1"), song("2"))).id
        lib.forget() // signed out: the mapping goes with the mirror's state
        // Edited while signed out: one song more, so the first merge keeps it as a playlist of its own (a new mirror id).
        db.playlistDao().insertCrossRef(PlaylistTrackCrossRef(mine, idOf("3"), 2))

        // Signed in again: the account's Evening arrives, mapped to no playlist here.
        val theirs = lib.putPlaylist(null, "m_VVVVVVVVVVVVVVVV", "Evening", listOf(song("1"), song("2"))).id

        assertThat(theirs).isNotEqualTo(mine)
        assertThat(lib.playlist(mine)!!.items.map { it.title }).containsExactly("1", "2", "3").inOrder()
        assertThat(lib.playlist(theirs)!!.items.map { it.title }).containsExactly("1", "2").inOrder()
        assertThat(db.playlistDao().getById(mine)!!.sourceId).startsWith("custom_")
        assertThat(db.playlistDao().getById(mine)!!.sourceId).doesNotContain("sync")
    }

    @Test fun `a first merge begins - a mirrored copy is this phone's own, and has its lasting id again once it is known to be that one`() = runTest {
        for (t in listOf("1", "2")) track(t)
        val mine = lib.putPlaylist(null, "m_VVVVVVVVVVVVVVVV", "Evening", listOf(song("1"), song("2"))).id
        suspend fun read() = lib.playlists().associate { it.id to (it.copyOf to it.was) }
        suspend fun key(id: Long) = db.playlistDao().getById(id)!!.sourceId
        lib.release()
        assertThat(read()).containsExactly(mine, null to "m_VVVVVVVVVVVVVVVV")
        val between = key(mine)

        // Meanwhile it is what every playlist made here is to the rest of the app: in Library, its own to edit, and no service's.
        assertThat(db.playlistDao().getAllVisible(includeStreamable = true).first().map { it.id }).containsExactly(mine)
        assertThat(lib.playlists().single().ro).isFalse()
        assertThat(fromOf(db.playlistDao().getById(mine)!!)).isNull()
        assertThat(computerIdOf(db.playlistDao().getById(mine)!!, null, WebLibraryFile.KIND_PLAYLIST, fallback = "none")).isEqualTo(between)

        // It never was another: nothing to give back. Nor while another playlist has that id.
        lib.takeKeyBack(mine, "m_UUUUUUUUUUUUUUUU")
        assertThat(key(mine)).isEqualTo(between)
        val arrived = lib.putPlaylist(null, "m_VVVVVVVVVVVVVVVV", "Evening", listOf(song("1"))).id
        assertThat(arrived).isNotEqualTo(mine)
        lib.takeKeyBack(mine, "m_VVVVVVVVVVVVVVVV")
        assertThat(key(mine)).isEqualTo(between)
        lib.deletePlaylist(arrived)

        lib.release() // a second restore, before the first was done with
        lib.takeKeyBack(mine, "m_VVVVVVVVVVVVVVVV")
        assertThat(key(mine)).isEqualTo("custom_sync_m_VVVVVVVVVVVVVVVV")
        assertThat(read()).containsExactly(mine, "m_VVVVVVVVVVVVVVVV" to null)
    }

    @Test fun `no other playlist's id reads as one a first merge let go of`() {
        val mid = "m_VVVVVVVVVVVVVVVV"
        val others = listOf(
            "custom_sync_$mid", "custom_123", "custom_0123456789abcdef0123456789abcdef", // let go by a sign-out, or by 0.9.128
            "custom_1b4e28ba-2fa1-11d2-883f-0016d3cca427", "custom_web_0123456789abcdef", "custom_spotify_37i9dQZF1E39vTG3GurFPW",
            "custom_link_37i9dQZF1E39vTG3GurFPW", "custom_link_file_0123456789abcdef", "custom_link_lb_0123456789abcdef",
            "custom_link_soundcloud_playlist_11", "37i9dQZF1E39vTG3GurFPW", "custom_0123456789abcdef_", "custom_0123456789ABCDEF_$mid",
        )
        for (id in others) assertWithMessage(id).that(RoomMirrorLibrary.releasedFrom(id)).isNull()
        assertThat(RoomMirrorLibrary.releasedFrom("custom_0123456789abcdef_$mid")).isEqualTo(mid)
    }

    @Test fun `a sign-out forgets what a song held under other words is known as elsewhere, a first merge doesn't`() = runTest {
        rowA()
        val id = lib.putPlaylist(null, "m_BBBBBBBBBBBBBBBB", "P", listOf(variant)).id
        lib.release()
        assertThat(lib.playlist(id)!!.items.map { it.title }).containsExactly("Song A - Remastered 2011")
        lib.forget()
        assertThat(lib.playlist(id)!!.items.map { it.title }).containsExactly("Song A")
    }

    @Test fun `a first merge drops what songs of another library were known as in one write, however many, and keeps what still fits`() = runTest {
        val store = MemoryAliasStore()
        var writes = 0
        val counted = object : AliasStore by store {
            override fun remove(ids: Collection<Long>) {
                if (ids.isNotEmpty()) writes++
                store.remove(ids)
            }
        }
        val lib = RoomMirrorLibrary(db, HandoffSongMatcher(db.trackDao(), music, db), StashLikedPlaylistRepository(db.playlistDao(), db.trackDao(), music), counted)
        val a = rowA()
        val others = (1..600).map { track("Here $it", stashLiked = true) } // more than one read of the library takes
        store.put(others.associateWith { com.stash.core.data.weblink.handoff.WireSong("Another $it", "Somebody") } + (a to variant) + (9_999L to variant))
        lib.release()
        assertThat(lib.likes().map { it.s.title }).containsExactlyElementsIn((1..600).map { "Here $it" })
        assertThat(writes).isEqualTo(1)
        assertThat(store.keys()).containsExactly(a)
    }

    @Test fun `a Spotify-synced playlist is read-only for the mirror`() = runTest {
        val sp = db.playlistDao().insert(PlaylistEntity(name = "Discover Weekly", source = MusicSource.SPOTIFY, sourceId = "37i9dQZEVXcJ", type = PlaylistType.CUSTOM, syncEnabled = true))
        val mine = db.playlistDao().insert(PlaylistEntity(name = "Mine", source = MusicSource.BOTH, sourceId = "custom_1", type = PlaylistType.CUSTOM, syncEnabled = true))
        val byId = lib.playlists().associateBy { it.id }
        assertThat(byId.getValue(sp).ro).isTrue()
        assertThat(byId.getValue(mine).ro).isFalse()
    }

    // -- Playlist covers: the phone's own cover file is the tile's art_url (sync-v1 §12), a service's picture is not carried ---

    private fun jpegBytes(tag: Int) =
        byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xc0.toByte(), 0, 8, 8, 2, 0, 2, 0, 0) + ByteArray(30) { tag.toByte() }

    @Test fun `a cover set by the mirror is the playlist's art url, read back as the same picture, and a removal clears only an own cover`() = runTest {
        val dir = java.io.File(context.cacheDir, "covers-${System.nanoTime()}")
        val lib = RoomMirrorLibrary(
            db, HandoffSongMatcher(db.trackDao(), music, db), StashLikedPlaylistRepository(db.playlistDao(), db.trackDao(), music),
            MemoryAliasStore(), coverDir = dir,
        )
        val own = db.playlistDao().insert(PlaylistEntity(name = "Own", source = MusicSource.SPOTIFY, sourceId = "cover_Own", type = PlaylistType.CUSTOM))
        val service = db.playlistDao().insert(PlaylistEntity(name = "Service", source = MusicSource.SPOTIFY, sourceId = "cover_Service", type = PlaylistType.CUSTOM, artUrl = "https://i.scdn.co/image/x"))
        val none = db.playlistDao().insert(PlaylistEntity(name = "None", source = MusicSource.SPOTIFY, sourceId = "cover_None", type = PlaylistType.CUSTOM))

        assertThat(lib.cover(none)).isEqualTo(LocalCover.None)
        assertThat(lib.cover(service)).isEqualTo(LocalCover.Other) // never uploaded, never a removal
        assertThat(lib.cover(9_999L)).isNull() // the playlist is gone

        val a = jpegBytes(1)
        assertThat(lib.setCover(own, a, LocalCover.None)).isTrue()
        assertThat(db.playlistDao().getById(own)!!.artUrl).startsWith("file:")
        val c = lib.cover(own) as LocalCover.Jpeg
        assertThat(c.size).isEqualTo(a.size)
        assertThat(c.w).isEqualTo(512) // the frame header above: 8 high, 512 wide
        assertThat(lib.coverBytes(own)).isEqualTo(a)
        // Changed: the cache follows the art url.
        val firstFile = java.io.File(db.playlistDao().getById(own)!!.artUrl!!.substringBefore('?').removePrefix("file://"))
        assertThat(lib.setCover(own, jpegBytes(2), c)).isTrue()
        assertThat(firstFile.exists()).isFalse() // the file it replaced is nobody's
        assertThat((lib.cover(own) as LocalCover.Jpeg).sha).isNotEqualTo(c.sha)

        assertThat(lib.setCover(service, null, LocalCover.Other)).isTrue() // a service's picture stays
        assertThat(db.playlistDao().getById(service)!!.artUrl).isEqualTo("https://i.scdn.co/image/x")
        assertThat(lib.setCover(own, null, lib.cover(own)!!)).isTrue()
        assertThat(db.playlistDao().getById(own)!!.artUrl).isNull()
        assertThat(lib.cover(own)).isEqualTo(LocalCover.None)
        assertThat(lib.coverBytes(own)).isNull()
    }

    @Test fun `a cover is written only while the playlist's cover is still what the run decided on - a photo picked meanwhile stays`() = runTest {
        val dir = java.io.File(context.cacheDir, "covers-${System.nanoTime()}")
        val lib = RoomMirrorLibrary(
            db, HandoffSongMatcher(db.trackDao(), music, db), StashLikedPlaylistRepository(db.playlistDao(), db.trackDao(), music),
            MemoryAliasStore(), coverDir = dir,
        )
        val id = db.playlistDao().insert(PlaylistEntity(name = "P", source = MusicSource.SPOTIFY, sourceId = "cover_race", type = PlaylistType.CUSTOM))
        val decidedOn = lib.cover(id)!! // None: the run decided to take the space's cover
        // The listener picks a photo (the picker writes <id>.jpg in place and sets the art url) while the cover downloads.
        dir.mkdirs()
        val picked = java.io.File(dir, "$id.jpg").also { it.writeBytes(jpegBytes(9)) }
        db.playlistDao().updateArtUrl(id, "file://${picked.absolutePath}?v=1")

        assertThat(lib.setCover(id, jpegBytes(1), decidedOn)).isFalse()
        assertThat(picked.readBytes()).isEqualTo(jpegBytes(9))
        assertThat(db.playlistDao().getById(id)!!.artUrl).isEqualTo("file://${picked.absolutePath}?v=1")
        assertThat(dir.listFiles()!!.map { it.name }).containsExactly("$id.jpg") // the downloaded file was dropped, no .tmp left
        assertThat(lib.coverBytes(id)).isEqualTo(jpegBytes(9))
        // The picker's own file is an own cover: a removal from the space takes it.
        assertThat(lib.setCover(id, null, lib.cover(id)!!)).isTrue()
        assertThat(db.playlistDao().getById(id)!!.artUrl).isNull()
    }

    @Test fun `a mix's art replacing a cover picture deletes its file`() = runTest {
        val dir = java.io.File(context.cacheDir, "playlist_covers")
        dir.mkdirs()
        val f = java.io.File(dir, "7-abc.jpg").also { it.writeBytes(jpegBytes(3)) }
        com.stash.core.data.db.PlaylistCoverFiles.deleteIfOwn("https://i.scdn.co/x") // not ours: nothing
        assertThat(f.exists()).isTrue()
        com.stash.core.data.db.PlaylistCoverFiles.deleteIfOwn("file://${f.absolutePath}?v=1")
        assertThat(f.exists()).isFalse()
    }

    @Test fun `a picked photo in a file of its own is the user's cover, and so is an older id jpg`() = runTest {
        val dir = java.io.File(context.filesDir, "playlist_covers-${System.nanoTime()}").also { it.mkdirs() }
        val lib = RoomMirrorLibrary(
            db, HandoffSongMatcher(db.trackDao(), music, db), StashLikedPlaylistRepository(db.playlistDao(), db.trackDao(), music),
            MemoryAliasStore(), coverDir = dir,
        )
        val id = db.playlistDao().insert(PlaylistEntity(name = "P", source = MusicSource.SPOTIFY, sourceId = "cover_pick", type = PlaylistType.CUSTOM))
        val name = com.stash.core.data.db.PlaylistCoverFiles.uniqueName(id)
        assertThat(com.stash.core.data.db.PlaylistCoverFiles.namesOf(id).matches(name)).isTrue()
        val picked = java.io.File(dir, name).also { it.writeBytes(jpegBytes(4)) }
        db.playlistDao().updateArtUrl(id, "file://${picked.absolutePath}?v=1")
        assertThat(lib.cover(id)).isInstanceOf(LocalCover.Jpeg::class.java)
        assertThat(lib.coverBytes(id)).isEqualTo(jpegBytes(4))
        // A pick on a phone from before: <id>.jpg.
        val old = java.io.File(dir, "$id.jpg").also { it.writeBytes(jpegBytes(5)) }
        db.playlistDao().updateArtUrl(id, "file://${old.absolutePath}?v=2")
        assertThat(lib.coverBytes(id)).isEqualTo(jpegBytes(5))
        // Another playlist's file name is not this one's.
        val other = java.io.File(dir, "${id + 1}-ab.jpg").also { it.writeBytes(jpegBytes(6)) }
        db.playlistDao().updateArtUrl(id, "file://${other.absolutePath}?v=3")
        assertThat(lib.cover(id)).isEqualTo(LocalCover.Other)
    }

    @Test fun `a changed cover deletes the file the old art url named unless it is the new one, and a delete takes them all`() = runTest {
        val dir = java.io.File(context.filesDir, "playlist_covers").also { it.mkdirs() }
        val id = db.playlistDao().insert(PlaylistEntity(name = "P", source = MusicSource.SPOTIFY, sourceId = "cover_leak", type = PlaylistType.CUSTOM))
        val taken = java.io.File(dir, "$id-aa11.jpg").also { it.writeBytes(jpegBytes(1)) } // taken from the web account
        val pick = java.io.File(dir, "$id-bb22.jpg").also { it.writeBytes(jpegBytes(2)) }
        db.playlistDao().updateArtUrl(id, "file://${taken.absolutePath}?v=1")
        // The user picks: the art url swaps, the taken file is deleted, the new one stays.
        val old = db.playlistDao().swapArtUrl(id, "file://${pick.absolutePath}?v=2")
        assertThat(old).isEqualTo("file://${taken.absolutePath}?v=1")
        com.stash.core.data.db.PlaylistCoverFiles.deleteIfOwn(old, "file://${pick.absolutePath}?v=2")
        assertThat(taken.exists()).isFalse()
        assertThat(pick.exists()).isTrue()
        // The same file under a new ?v= is still the new one.
        com.stash.core.data.db.PlaylistCoverFiles.deleteIfOwn("file://${pick.absolutePath}?v=2", "file://${pick.absolutePath}?v=3")
        assertThat(pick.exists()).isTrue()
        // A service's picture or a mosaic is never a file to delete.
        com.stash.core.data.db.PlaylistCoverFiles.deleteIfOwn("https://i.scdn.co/x|https://i.scdn.co/y", null)
        // The playlist goes: every file of it.
        val extra = java.io.File(dir, "$id.jpg").also { it.writeBytes(jpegBytes(3)) }
        val others = java.io.File(dir, "${id + 1}-cc.jpg").also { it.writeBytes(jpegBytes(3)) }
        com.stash.core.data.db.PlaylistCoverFiles.deleteAllFor(dir, id)
        assertThat(pick.exists()).isFalse()
        assertThat(extra.exists()).isFalse()
        assertThat(others.exists()).isTrue() // another playlist's
        others.delete()
    }

    private companion object {
        const val NOW = 1_800_000_000_000L
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE

        /** The library's canonical_title / canonical_artist: the one loose rule every writer uses. */
        fun canonTitle(s: String) = com.stash.core.common.TrackCanonical.title(s)
        fun canonArtist(s: String) = com.stash.core.common.TrackCanonical.artist(s)
    }
}
