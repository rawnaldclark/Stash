package com.stash.core.media.streaming

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Metadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.extractor.metadata.vorbis.VorbisComment
import androidx.media3.test.utils.ExoPlayerTestRunner
import androidx.media3.test.utils.FakeMediaSource
import androidx.media3.test.utils.FakeTimeline
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.media.service.toAutoMediaItem
import com.stash.core.model.CatalogDetails
import com.stash.core.model.CatalogDisplay
import com.stash.core.model.ShownDetails
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The Qobuz rung's [StreamUrl.origin] (QbdlxStreamResolver keeps its constant private). */
private const val QOBUZ = "qbdlx"

/** How far a test player's reported position may sit before where the helper stopped it. */
private const val PLAYBACK_STEP_MS = 10L

/**
 * [PlayingAsKeeper] on a real ExoPlayer, as the playback service runs it: no controller, no app
 * screen. For each way a song comes to play, the item the player holds (what the notification, the
 * lock screen, the widget, a car and a Bluetooth display read) shows what the audio is, and it gets
 * there in place: no new source, the position kept, the same song.
 *
 * The sources are fakes (a minute of audio each); the player, its queue, its events and
 * `replaceMediaItem` are Media3's own.
 */
@androidx.annotation.OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlayingAsKeeperPlayerTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** The sources the players asked for, by URI: one per slot unless a replace made a new one. */
    private val built = mutableListOf<String>()

    /** The tags of the "files" the fake sources play, by the item's URI. */
    private val fileTags = mutableMapOf<String, Metadata>()

    private fun audio(item: MediaItem): MediaSource {
        val tags = fileTags[item.localConfiguration!!.uri.toString()]
        val format = ExoPlayerTestRunner.AUDIO_FORMAT.let { f -> if (tags == null) f else f.buildUpon().setMetadata(tags).build() }
        return FakeMediaSource(
            FakeTimeline(FakeTimeline.TimelineWindowDefinition.Builder().setDurationUs(60_000_000).setMediaItem(item).build()),
            format,
        ).apply { setCanUpdateMediaItems(true) }
    }

    /** Called on the playback thread as a placeholder is prepared, with its URI. */
    private var onResolve: (Uri) -> Unit = {}

    private val factory = object : MediaSource.Factory {
        override fun setDrmSessionManagerProvider(provider: DrmSessionManagerProvider) = this
        override fun setLoadErrorHandlingPolicy(policy: LoadErrorHandlingPolicy) = this
        override fun getSupportedTypes(): IntArray = intArrayOf()
        override fun createMediaSource(mediaItem: MediaItem): MediaSource {
            val uri = mediaItem.localConfiguration!!.uri
            built += uri.toString()
            // A placeholder plays through the source every streamed song has; anything else is played as it is.
            return if (uri.scheme == STASH_RESOLVE_SCHEME) {
                ResolveFirstMediaSource(mediaItem, CoroutineScope(Dispatchers.Unconfined), resolve = { onResolve(uri); null }, childFor = { item, _ -> audio(item) })
            } else {
                audio(mediaItem)
            }
        }
    }

    /** The player that is heard: what the keeper keeps. Null while casting or in a Listen Together session. */
    private var master: Player? = null

    /** What is known for free about a song before it opens (the look-ahead's link, Tidal's cached match), by track id. */
    private val known = mutableMapOf<Long, Heard>()
    private val asked = mutableListOf<Long>()

    private val keeper = PlayingAsKeeper(
        scope = CoroutineScope(Dispatchers.Unconfined),
        master = { master },
        guess = { id -> asked += id; known[id] },
    )

    /** Every title each song was seen with by a listener, as a session would publish them: "id:title". */
    private val seen = mutableListOf<String>()
    private var writes = 0

    private val players = mutableListOf<ExoPlayer>()

    private fun newPlayer(): ExoPlayer = TestExoPlayerBuilder(context).setMediaSourceFactory(factory).build().also { p ->
        players += p
        p.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) = keeper.onEvents(player, events)
        })
        // Added after the keeper's: it sees what a session would publish once the keeper has had its say.
        p.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (player !== master) return
                player.currentMediaItem?.let { seen += "${it.mediaId}:${it.mediaMetadata.title}" }
            }

            override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
                if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) writes++
            }

            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                // A song playing on into the next is the only jump expected; a removed-and-re-added item (a
                // replace not taken in place) reports REMOVE, a restart or a seek SEEK.
                if (reason != Player.DISCONTINUITY_REASON_AUTO_TRANSITION) jumps += "${p.currentMediaItem?.mediaId}:$reason"
            }
        })
    }

    /** Every position jump a player made other than playing on into the next song: "id:reason". */
    private val jumps = mutableListOf<String>()

    private val player: ExoPlayer = newPlayer().also { master = it }

    @After fun release() = players.forEach { it.release() }

    // ---- rows, streams and what is shown ----

    private fun frame(id: Long) = "https://i.ytimg.com/vi/video$id/maxresdefault.jpg"

    private fun cover(id: Long) = "https://covers.example/album/$id.jpg"

    /** A song's item as it is built from its row: a YouTube upload's words and its video frame. */
    private fun row(
        id: Long,
        uri: Uri = stashResolveUri(id),
        title: String = "Artist - Song $id (Official Video)",
        art: String? = frame(id),
        extras: Bundle = Bundle(),
    ): MediaItem = MediaItem.Builder().setMediaId("$id").setUri(uri)
        .setMediaMetadata(
            MediaMetadata.Builder().setTitle(title).setArtist("ArtistVEVO").setAlbumTitle("").setArtworkUri(art?.let(Uri::parse))
                .setExtras(extras).build(),
        ).build()

    private fun rowShown(id: Long, art: String? = frame(id)) = ShownDetails("Artist - Song $id (Official Video)", "ArtistVEVO", "", art)

    private fun catalogShown(id: Long, title: String = "Song $id") = ShownDetails(title, "Artist", "Album $id", cover(id))

    private fun stream(
        id: Long,
        origin: String,
        details: Boolean = true,
        title: String = "Song $id",
        codec: String = "flac",
        coverUrl: String? = cover(id),
    ) = StreamUrl(
        url = "https://cdn.example/$origin/$id",
        expiresAtMs = Long.MAX_VALUE,
        codec = codec,
        coverArtUrl = coverUrl,
        catalog = if (details) CatalogDetails(title, "Artist", "Album $id", coverUrl) else null,
        origin = origin,
    )

    private fun tidal(id: Long) = stream(id, TidalStreamResolver.ORIGIN)

    private fun shown(item: MediaItem) = item.mediaMetadata.let {
        ShownDetails(it.title?.toString().orEmpty(), it.artist?.toString().orEmpty(), it.albumTitle?.toString().orEmpty(), it.artworkUri?.toString())
    }

    private fun shownAt(index: Int, of: Player = player) = shown(of.getMediaItemAt(index))

    private fun settle(of: ExoPlayer = player) = TestPlayerRunHelper.run(of).untilPendingCommandsAreFullyHandled()

    private fun playTenSecondsOf(items: List<MediaItem>, of: ExoPlayer = player) {
        of.setMediaItems(items)
        of.prepare()
        playUntil(0, 10_000, of)
    }

    /**
     * Plays [of] to [positionMs] into song [index], then lets every event that made reach the
     * listeners (the keeper's writes included). The player is still playing, and stands still only
     * because the clock does: it moves while the main looper is run, and not between two calls.
     *
     * Not `playUntilPosition`, which blocks the playback thread at the position. Once that block is
     * let go (by the next wait), the fake clock hands out messages for both threads at once instead
     * of one at a time, and the player plays on while the test's own thread is busy. On a slow
     * machine it was then past the next position before that was asked for (a timeout), an event was
     * still on its way after [settle], or the clock ran on without the playback thread ("stuck").
     */
    private fun playUntil(index: Int, positionMs: Long, of: ExoPlayer = player) {
        TestPlayerRunHelper.play(of).untilPositionAtLeast(index, positionMs)
        settle(of)
    }

    /**
     * Nothing was prepared again and the song played on: what "in place" means. No source was built,
     * the player made no jump (a remove, a seek, a restart), and it is not behind where the helper
     * stopped it, give or take one of the playback thread's 10 ms steps.
     */
    private fun assertPlayedOn(index: Int = 0, from: Long = 10_000, of: Player = player) {
        assertThat(built).isEmpty()
        assertThat(jumps).isEmpty()
        assertThat(of.currentMediaItemIndex).isEqualTo(index)
        assertThat(of.currentPosition).isAtLeast(from - PLAYBACK_STEP_MS)
        assertThat(of.playWhenReady).isTrue()
    }

    // ---- a queued song (a placeholder), opened while it plays ----

    @Test fun `a placeholder shows its catalog's title and cover once its source opened Tidal, in place`() {
        playTenSecondsOf(listOf(row(1), row(2), row(3)))
        assertThat(shownAt(0)).isEqualTo(rowShown(1))
        built.clear()

        keeper.onSlotOpened(stashResolveUri(1), tidal(1))
        settle()

        assertPlayedOn()
        assertThat(shownAt(0)).isEqualTo(catalogShown(1))
        // What the session publishes (the player's own metadata) is the same answer.
        assertThat(player.mediaMetadata.title.toString()).isEqualTo("Song 1")
        assertThat(player.mediaMetadata.artist.toString()).isEqualTo("Artist")
        assertThat(player.mediaMetadata.albumTitle.toString()).isEqualTo("Album 1")
        assertThat(player.mediaMetadata.artworkUri.toString()).isEqualTo(cover(1))
        // The row's own words are still on the item, for everything that names the song.
        assertThat(PlayingAs.rowTitle(player.currentMediaItem!!.mediaMetadata).toString()).isEqualTo("Artist - Song 1 (Official Video)")
        assertThat(PlayingAs.rowArtist(player.currentMediaItem!!.mediaMetadata).toString()).isEqualTo("ArtistVEVO")
        assertThat(PlayingAs.rowArt(player.currentMediaItem!!.mediaMetadata)).isEqualTo(frame(1))
        assertThat(player.currentMediaItem!!.mediaId).isEqualTo("1")
        // The other songs are not touched.
        assertThat(shownAt(2)).isEqualTo(rowShown(3))
    }

    @Test fun `each trusted source shows its details, and no other source does`() {
        val qobuz = stream(1, QOBUZ, title = "Song 1 (Remastered 2011)")
        val official = stream(1, AddonStreamRung.ORIGIN_PREFIX + "official", title = "Song 1 (Live at Wembley)")
        val tidalAac = stream(1, TidalStreamResolver.ORIGIN, codec = "aac")
        // An unofficial add-on hands no details and no cover over (AddonRefs.catalogOf, keepsArtwork).
        val unofficial = stream(1, AddonStreamRung.ORIGIN_PREFIX + "someone", details = false, coverUrl = null)
        val youtube = stream(1, YouTubeStreamResolver.ORIGIN, details = false, codec = "opus", coverUrl = null)
        val jiosaavn = stream(1, JioSaavnStreamResolver.ORIGIN, details = false, codec = "aac", coverUrl = null)
        // Details that somehow ride on a source that is no catalog are not shown either: the rule decides.
        val youtubeWithDetails = stream(1, YouTubeStreamResolver.ORIGIN, codec = "opus")
        playTenSecondsOf(listOf(row(1), row(2)))
        built.clear()

        for ((opened, expected) in listOf(
            qobuz to catalogShown(1, "Song 1 (Remastered 2011)"),
            youtube to rowShown(1),
            official to catalogShown(1, "Song 1 (Live at Wembley)"),
            unofficial to rowShown(1),
            tidalAac to catalogShown(1),
            jiosaavn to rowShown(1),
            tidal(1) to catalogShown(1),
            // A cover alone from a source with no details still replaces a video frame (the rule streams always had).
            youtubeWithDetails to rowShown(1, art = cover(1)),
        )) {
            keeper.onSlotOpened(stashResolveUri(1), opened)
            settle()
            assertThat(shownAt(0)).isEqualTo(expected)
            assertThat(PlayingAs.rowTitle(player.currentMediaItem!!.mediaMetadata).toString()).isEqualTo("Artist - Song 1 (Official Video)")
        }
        assertPlayedOn()
    }

    @Test fun `a Tidal answer without a cover still shows its title, over the row's cover`() {
        playTenSecondsOf(listOf(row(1)))
        built.clear()

        keeper.onSlotOpened(stashResolveUri(1), stream(1, TidalStreamResolver.ORIGIN, coverUrl = null))
        settle()

        assertPlayedOn()
        assertThat(shownAt(0)).isEqualTo(ShownDetails("Song 1", "Artist", "Album 1", frame(1)))
    }

    @Test fun `a row whose cover is a kept file or an album cover takes the catalog's cover too`() {
        val keptFile = "/data/user/0/app/files/downloaded_art/art_1.jpg"
        playTenSecondsOf(listOf(row(1, art = keptFile), row(2, art = "https://i.scdn.co/image/abc")))
        built.clear()

        keeper.onSlotOpened(stashResolveUri(1), tidal(1))
        keeper.onSlotOpened(stashResolveUri(2), tidal(2))
        settle()

        assertPlayedOn()
        assertThat(shownAt(0).art).isEqualTo(cover(1))
        assertThat(shownAt(1).art).isEqualTo(cover(2))
        assertThat(PlayingAs.rowArt(player.getMediaItemAt(0).mediaMetadata)).isEqualTo(keptFile)
    }

    // ---- the next song, prepared ahead ----

    @Test fun `the next song shows what it is before it starts - no row title, no video frame first`() {
        playTenSecondsOf(listOf(row(1), row(2), row(3)))
        keeper.onSlotOpened(stashResolveUri(1), tidal(1))
        built.clear()

        // Its source opens while song 1 still plays (ExoPlayer prepares the next period ahead).
        keeper.onSlotOpened(stashResolveUri(2), tidal(2))
        settle()
        assertThat(player.currentMediaItemIndex).isEqualTo(0)
        assertThat(shownAt(1)).isEqualTo(catalogShown(2))
        seen.clear()

        playUntil(1, 5_000)

        assertThat(built).isEmpty()
        assertThat(seen.filter { it.startsWith("2:") }.toSet()).containsExactly("2:Song 2")
        assertThat(shownAt(1)).isEqualTo(catalogShown(2))
    }

    @Test fun `details learnt the moment the player moves on to the next song - it plays on, and its row never shows`() {
        playTenSecondsOf(listOf(row(1), row(2), row(3)))
        built.clear()
        seen.clear()
        // Asked of the main thread while the playback thread is at the very start of song 2: the write is made
        // before the main thread has heard that the player moved on.
        var writtenAt = -1
        val main = player.clock.createHandler(Looper.getMainLooper(), null)
        player.createMessage { _, _ ->
            main.post {
                writtenAt = player.currentMediaItemIndex
                keeper.onSlotOpened(stashResolveUri(1), tidal(1))
                keeper.onSlotOpened(stashResolveUri(2), tidal(2))
            }
        }.setPosition(1, 0).send()

        playUntil(1, 5_000)

        assertThat(writtenAt).isEqualTo(0)
        assertPlayedOn(index = 1, from = 5_000)
        assertThat(seen.filter { it.startsWith("2:") }.toSet()).containsExactly("2:Song 2")
        assertThat(shownAt(1)).isEqualTo(catalogShown(2))
    }

    @Test fun `details learnt while a song is still being prepared - it is prepared once, and plays`() {
        val main = player.clock.createHandler(Looper.getMainLooper(), null)
        onResolve = { uri -> main.post { keeper.onSlotOpened(uri, tidal(uri.lastPathSegment!!.toLong())) } }

        playTenSecondsOf(listOf(row(1), row(2), row(3)))
        assertThat(shownAt(0)).isEqualTo(catalogShown(1))
        assertThat(shownAt(1)).isEqualTo(catalogShown(2))
        playUntil(1, 5_000)

        assertThat(built).containsExactly("${stashResolveUri(1)}", "${stashResolveUri(2)}", "${stashResolveUri(3)}")
        assertThat(jumps).isEmpty()
        assertThat(seen.filter { it.startsWith("2:") }.toSet()).containsExactly("2:Song 2")
    }

    @Test fun `a song that is neither playing nor next is left as it is`() {
        playTenSecondsOf(listOf(row(1), row(2), row(3)))

        keeper.onSlotOpened(stashResolveUri(3), tidal(3))
        settle()

        assertThat(shownAt(2)).isEqualTo(rowShown(3))
        // Until it is the next one.
        playUntil(1, 1_000)
        assertThat(shownAt(2)).isEqualTo(catalogShown(3))
    }

    // ---- before the stream arrives: what is already known ----

    @Test fun `a match known before shows from the first moment, with nothing opened yet`() {
        known[1] = Heard.of(tidal(1))
        known[2] = Heard.of(tidal(2))

        player.setMediaItems(listOf(row(1), row(2), row(3)))
        player.prepare()
        settle()

        assertThat(shownAt(0)).isEqualTo(catalogShown(1))
        assertThat(shownAt(1)).isEqualTo(catalogShown(2))
        assertThat(shownAt(2)).isEqualTo(rowShown(3))
        assertThat(asked).containsExactly(1L, 2L)
    }

    @Test fun `what the source really opened corrects the guess`() {
        known[1] = Heard.of(tidal(1))
        playTenSecondsOf(listOf(row(1), row(2)))
        assertThat(shownAt(0)).isEqualTo(catalogShown(1))
        built.clear()

        // Tidal was busy: YouTube plays this once.
        keeper.onSlotOpened(stashResolveUri(1), stream(1, YouTubeStreamResolver.ORIGIN, details = false, codec = "opus", coverUrl = null))
        settle()

        assertPlayedOn()
        assertThat(shownAt(0)).isEqualTo(rowShown(1))
        assertThat(player.currentMediaItem!!.mediaMetadata.extras?.containsKey(PlayingAs.EXTRA_ROW_TITLE)).isNotEqualTo(true)
    }

    @Test fun `a song nothing is known about keeps its row`() {
        playTenSecondsOf(listOf(row(1), row(2)))

        assertThat(shownAt(0)).isEqualTo(rowShown(1))
        assertThat(shownAt(1)).isEqualTo(rowShown(2))
        assertThat(writes).isEqualTo(1) // the queue itself: the keeper wrote nothing
    }

    // ---- a second stream for the same play ----

    @Test fun `a slot resolved again after a busy fallback shows the details of its second stream`() {
        playTenSecondsOf(listOf(row(1), row(2)))
        keeper.onSlotOpened(stashResolveUri(1), stream(1, YouTubeStreamResolver.ORIGIN, details = false, codec = "opus", coverUrl = null))
        settle()
        assertThat(shownAt(0)).isEqualTo(rowShown(1))

        // The slot is put back as a placeholder under a new URI (its second resolve), and this time Tidal answers.
        val again = stashResolveUri(1).buildUpon().appendQueryParameter("again", "1").build()
        player.replaceMediaItem(0, row(1, uri = again))
        settle()
        keeper.onSlotOpened(again, tidal(1))
        settle()

        assertThat(shownAt(0)).isEqualTo(catalogShown(1))
        // And the first stream's answer does not come back for the new slot.
        keeper.onSlotOpened(stashResolveUri(1), stream(1, YouTubeStreamResolver.ORIGIN, details = false, codec = "opus", coverUrl = null))
        settle()
        assertThat(shownAt(0)).isEqualTo(catalogShown(1))
    }

    @Test fun `the same slot opened a second time by another source shows that one`() {
        playTenSecondsOf(listOf(row(1)))
        built.clear()

        keeper.onSlotOpened(stashResolveUri(1), tidal(1))
        settle()
        keeper.onSlotOpened(stashResolveUri(1), stream(1, QOBUZ, title = "Song 1 (2011 Remaster)"))
        settle()

        assertPlayedOn()
        assertThat(shownAt(0).title).isEqualTo("Song 1 (2011 Remaster)")
    }

    // ---- a tapped song (its item is the stream's URL) ----

    @Test fun `an item that is a stream's URL shows what its stamps say`() {
        val tapped = StreamStamp.of(row(1, uri = Uri.parse("https://cdn.example/tidal/1")), tidal(1))
        assertThat(shown(tapped)).isEqualTo(rowShown(1))

        playTenSecondsOf(listOf(tapped, row(2)))

        assertThat(shownAt(0)).isEqualTo(catalogShown(1))
        assertThat(built.count { it == "https://cdn.example/tidal/1" }).isEqualTo(1)
    }

    @Test fun `a stream's URL from YouTube, or one nobody stamped, shows its row`() {
        val youtube = StreamStamp.of(
            row(1, uri = Uri.parse("https://cdn.example/youtube/1")),
            stream(1, YouTubeStreamResolver.ORIGIN, details = false, codec = "opus", coverUrl = null),
        )
        val unstamped = row(2, uri = Uri.parse("https://cdn.example/unknown/2"))

        playTenSecondsOf(listOf(youtube, unstamped))

        assertThat(shownAt(0)).isEqualTo(rowShown(1))
        assertThat(shownAt(1)).isEqualTo(rowShown(2))
        assertThat(writes).isEqualTo(1)
    }

    // ---- playback started from a car: the session's own item, no controller, no app screen ----

    @Test fun `a song started from the car shows its catalog details with no app connected`() {
        val entity = TrackEntity(
            id = 7, title = "Artist - Song 7 (Official Video)", artist = "ArtistVEVO", album = "",
            youtubeId = "video7", albumArtUrl = frame(7),
        )
        val carItem = entity.toAutoMediaItem()
        val slot = carItem.localConfiguration!!.uri
        assertThat(slot.scheme).isEqualTo(STASH_RESOLVE_SCHEME)

        playTenSecondsOf(listOf(carItem))
        built.clear()
        keeper.onSlotOpened(slot, tidal(7))
        settle()

        assertPlayedOn()
        assertThat(shownAt(0)).isEqualTo(catalogShown(7))
        assertThat(player.mediaMetadata.title.toString()).isEqualTo("Song 7")
    }

    @Test fun `a resumed queue, rebuilt from the rows, shows a match known before at once`() {
        known[7] = Heard(TidalStreamResolver.ORIGIN, CatalogDetails("Song 7", "Artist", null, cover(7)), cover(7))
        val resumed = TrackEntity(id = 7, title = "Artist - Song 7 (Official Video)", artist = "ArtistVEVO", youtubeId = "video7", albumArtUrl = frame(7))
            .toAutoMediaItem()

        player.setMediaItems(listOf(resumed), 0, 42_000)
        player.prepare()
        settle()

        // Tidal's cached match keeps no album: the row's stays.
        assertThat(shownAt(0)).isEqualTo(ShownDetails("Song 7", "Artist", "", cover(7)))
        assertThat(player.currentPosition).isEqualTo(42_000)
    }

    // ---- downloaded files ----

    private fun tags(vararg comments: Pair<String, String>) = Metadata(comments.map { VorbisComment(it.first, it.second) })

    @Test fun `a downloaded FLAC tagged from a catalog shows its own tags, a file without the mark shows its row`() {
        val flac = "file:///music/ArtistVEVO/song1.flac"
        val opus = "file:///music/ArtistVEVO/song2.opus"
        fileTags[flac] = tags("TITLE" to "Song 1 (Remastered 2011)", "ARTIST" to "Artist", "ALBUM" to "Album 1", CatalogDisplay.FILE_TAG to "tidal")
        fileTags[opus] = tags("TITLE" to "Some other words", "ARTIST" to "Someone", "ALBUM" to "Something")
        val kept = "/data/user/0/app/files/downloaded_art/art_1.jpg"

        playTenSecondsOf(listOf(row(1, uri = Uri.parse(flac), art = kept), row(2, uri = Uri.parse(opus), art = kept)))

        // The file's cover is the one kept on the phone with it (the row's): the tags name no other.
        assertThat(shownAt(0)).isEqualTo(ShownDetails("Song 1 (Remastered 2011)", "Artist", "Album 1", kept))
        assertThat(PlayingAs.rowTitle(player.getMediaItemAt(0).mediaMetadata).toString()).isEqualTo("Artist - Song 1 (Official Video)")
        // Written while it played: no jump, and it played on to where the helper stopped it.
        assertThat(jumps).isEmpty()
        assertThat(player.currentPosition).isAtLeast(10_000 - PLAYBACK_STEP_MS)

        playUntil(1, 1_000)
        assertThat(shownAt(1)).isEqualTo(rowShown(2, art = kept))
        assertThat(built).containsExactly(flac, opus)
    }

    @Test fun `a placeholder that opened the row's downloaded file shows that file's tags`() {
        fileTags[stashResolveUri(1).toString()] = tags("title" to "Song 1", "artist" to "Artist", "stash_catalog" to "qbdlx")
        playTenSecondsOf(listOf(row(1), row(2)))
        built.clear()

        keeper.onSlotOpened(stashResolveUri(1), null)
        keeper.onSlotOpened(stashResolveUri(2), null) // no mark in that one
        settle()

        assertPlayedOn()
        assertThat(shownAt(0)).isEqualTo(ShownDetails("Song 1", "Artist", "", frame(1)))
        assertThat(shownAt(1)).isEqualTo(rowShown(2))
    }

    @Test fun `a file played before shows its tags from the first moment the next time`() {
        val flac = "file:///music/ArtistVEVO/song1.flac"
        fileTags[flac] = tags("TITLE" to "Song 1", "ARTIST" to "Artist", CatalogDisplay.FILE_TAG to "tidal")
        playTenSecondsOf(listOf(row(1, uri = Uri.parse(flac)), row(2)))
        playUntil(1, 1_000)

        // Queued again, as the next song this time: nothing of it is read yet, and it already shows what it is.
        player.addMediaItem(row(1, uri = Uri.parse(flac)))
        settle()

        assertThat(player.currentMediaItemIndex).isEqualTo(1)
        assertThat(shownAt(2).title).isEqualTo("Song 1")
    }

    // ---- a crossfade: another player becomes the one that is heard ----

    @Test fun `the player a crossfade hands over to shows the song's details before the session is pointed at it`() {
        playTenSecondsOf(listOf(row(1), row(2)))
        keeper.onSlotOpened(stashResolveUri(1), tidal(1))
        settle()
        // The spare player gets the queue as rows and plays the next song; its source opens while it fades in.
        val incoming = newPlayer()
        incoming.setMediaItems(listOf(row(1), row(2)), 1, 0)
        incoming.prepare()
        incoming.play()
        playUntil(1, 3_000, of = incoming)
        keeper.onSlotOpened(stashResolveUri(2), tidal(2))
        settle(incoming)
        // Not the master yet: the keeper leaves it alone.
        assertThat(shownAt(1, incoming)).isEqualTo(rowShown(2))
        built.clear()

        master = incoming
        keeper.onMaster(incoming)

        // No waiting for an event: the swap itself leaves the new master showing the right thing.
        assertThat(shownAt(1, incoming)).isEqualTo(catalogShown(2))
        settle(incoming)
        assertPlayedOn(index = 1, from = 3_000, of = incoming)
        assertThat(incoming.mediaMetadata.title.toString()).isEqualTo("Song 2")
    }

    // ---- nothing to keep, and never a loop ----

    @Test fun `while casting or in a Listen Together session nothing is changed`() {
        master = null
        known[1] = Heard.of(tidal(1))
        playTenSecondsOf(listOf(row(1), row(2)))

        keeper.onSlotOpened(stashResolveUri(1), tidal(1))
        settle()

        assertThat(shownAt(0)).isEqualTo(rowShown(1))
        assertThat(writes).isEqualTo(1)
    }

    @Test fun `a Listen Together item, which plays the host's recording, is left showing what it shows`() {
        val pinned = stashResolveUri(1).withRowOverride()
        playTenSecondsOf(listOf(row(1, uri = pinned)))

        keeper.onSlotOpened(pinned, tidal(1))
        settle()

        assertThat(shownAt(0)).isEqualTo(rowShown(1))
    }

    @Test fun `once an item shows what it should, nothing more is written`() {
        playTenSecondsOf(listOf(row(1), row(2)))
        keeper.onSlotOpened(stashResolveUri(1), tidal(1))
        keeper.onSlotOpened(stashResolveUri(2), tidal(2))
        settle()
        val after = writes
        assertThat(after).isEqualTo(3) // the queue, song 1, song 2

        repeat(5) { keeper.keep(player) }
        keeper.onSlotOpened(stashResolveUri(1), tidal(1))
        keeper.onMaster(player)
        settle()
        playUntil(0, 20_000)

        assertThat(writes).isEqualTo(after)
    }

    @Test fun `a writer that keeps putting the row back is not fought for ever`() {
        playTenSecondsOf(listOf(row(1)))
        // As a controller with a stale copy of the queue would: every catalog title is answered with the row's item.
        var undone = 0
        player.addListener(object : Player.Listener {
            override fun onEvents(p: Player, events: Player.Events) {
                if (PlayingAs.isShowingOther(p.getMediaItemAt(0)) && undone < 50) {
                    undone++
                    p.replaceMediaItem(0, row(1))
                }
            }
        })
        built.clear()

        keeper.onSlotOpened(stashResolveUri(1), tidal(1))
        settle()

        // The keeper gave up after a few tries; the other writer was not answered 50 times.
        assertThat(undone).isAtMost(3)
        assertThat(shownAt(0)).isEqualTo(rowShown(1))
        assertPlayedOn()
    }
}
