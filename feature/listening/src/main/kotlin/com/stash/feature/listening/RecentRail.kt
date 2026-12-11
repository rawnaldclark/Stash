package com.stash.feature.listening

import com.stash.core.data.listening.PlayedFrom
import com.stash.core.data.listening.RecentPlay
import com.stash.core.data.mapper.toDomain
import com.stash.core.model.PlaybackSource
import com.stash.core.model.Track
import com.stash.feature.listening.stats.ListeningInsights
import java.util.Locale

/**
 * One card of Home's "Your listening" rail (owner's option A, 2026-12-10): an album, a playlist (a mix, Liked
 * songs) or a song, whichever was heard most recently, each once.
 */
data class RecentItem(
    val play: RecentPlay,
    /** The song of its newest listen: a song card's song, an album card's cover. */
    val track: Track,
    /** What plays now: the card wears "Playing". */
    val playing: Boolean = false,
) {
    /** Unique on the rail (the row's key). */
    val key: String
        get() = when (play) {
            is RecentPlay.Song -> "song:${track.id}"
            is RecentPlay.Album -> "album:${albumKey(play.name, play.artist)}"
            is RecentPlay.Playlist -> "playlist:${play.playlistId}"
            is RecentPlay.Liked -> "liked"
        }

    /**
     * The queue it starts: an album, a playlist or the Liked list plays as its page does, so Now Playing names it
     * and the next listens count as it again. A song card's queue is the rail's ([YourListeningViewModel.playRecent]).
     */
    val source: PlaybackSource
        get() = when (play) {
            is RecentPlay.Song -> PlaybackSource.Listening(YourListeningViewModel.RECENT_LABEL)
            is RecentPlay.Album -> PlaybackSource.Album(play.name, play.artist, play.albumId)
            is RecentPlay.Playlist -> PlaybackSource.Playlist(play.playlistId, play.name)
            is RecentPlay.Liked -> PlaybackSource.Liked(PlayedFrom.LIKED_ALL)
        }

    /** The player's queue is this album, playlist or Liked list ([source] is what it plays from). Never a song card. */
    fun isQueueOf(source: PlaybackSource?): Boolean = when (play) {
        is RecentPlay.Song -> false
        is RecentPlay.Album -> source is PlaybackSource.Album && (
            (play.albumId != null && source.albumId == play.albumId) ||
                (albumKey(source.name, source.artist) == albumKey(play.name, play.artist))
            )
        is RecentPlay.Playlist -> source is PlaybackSource.Playlist && source.playlistId == play.playlistId
        is RecentPlay.Liked -> source is PlaybackSource.Liked
    }
}

/** What plays now, as the rail reads it: what the song is played from, the song, and whether it plays. */
internal data class NowOn(val source: PlaybackSource?, val track: Track?, val playing: Boolean) {
    companion object {
        val NOTHING = NowOn(null, null, false)
    }
}

/** How many cards the rail shows. */
internal const val RECENT_CARDS = 12

private fun albumKey(name: String, artist: String): String =
    "${name.trim().lowercase(Locale.ROOT)}|${artist.trim().lowercase(Locale.ROOT)}"

/**
 * The rail from what was heard ([plays], newest first, each album, playlist and song once): library duplicates
 * of one song show once (the newest), at most [RECENT_CARDS] cards, and the one that plays [now] is marked. That
 * is the album, playlist or Liked list the queue plays from when the song playing came with it; else the song's
 * own card, when it has one.
 */
internal fun recentRail(plays: List<RecentPlay>, now: NowOn): List<RecentItem> {
    val items = plays
        .map { RecentItem(it, it.track.toDomain()) }
        .distinctBy { item ->
            if (item.play is RecentPlay.Song) "song:" + ListeningInsights.songKey(item.track.title, item.track.artist) else item.key
        }
        .take(RECENT_CARDS)
    if (!now.playing) return items
    val container = items.indexOfFirst { it.isQueueOf(now.source) }
    val playing = if (container >= 0) {
        container
    } else {
        val track = now.track ?: return items
        val key = ListeningInsights.songKey(track.title, track.artist)
        items.indexOfFirst {
            it.play is RecentPlay.Song &&
                (it.track.id == track.id || ListeningInsights.songKey(it.track.title, it.track.artist) == key)
        }
    }
    if (playing < 0) return items
    return items.mapIndexed { i, item -> if (i == playing) item.copy(playing = true) else item }
}
