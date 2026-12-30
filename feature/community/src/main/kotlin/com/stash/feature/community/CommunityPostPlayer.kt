package com.stash.feature.community

import com.stash.core.data.radio.RadioSeed
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.share.SharedMixRepository
import com.stash.core.data.social.LikeCoordinator
import com.stash.core.media.PlayerRepository
import com.stash.core.model.PlaybackSource
import com.stash.core.model.RadioStartResult
import com.stash.core.model.Track
import com.stash.core.model.community.CommunityPost
import com.stash.core.model.share.toTrack
import javax.inject.Inject
import kotlinx.coroutines.flow.first

/**
 * Playing and keeping an opened post, the same from its page and from Front row: its frozen songs are kept as hidden
 * stream-only rows first, as a shared mix's Play does. 30 s of a post's songs played from here lets you vote on it
 * ([CommunityListenTracker]).
 */
class CommunityPostPlayer @Inject constructor(
    private val sharedMixRepository: SharedMixRepository,
    private val musicRepository: MusicRepository,
    private val playerRepository: PlayerRepository,
    private val likeCoordinator: LikeCoordinator,
    private val listenTracker: CommunityListenTracker,
) {
    /**
     * Plays [post] (opened, so it carries its songs) and returns the songs queued; empty when it has none. A song plays
     * and then a radio grows from it (the song keeps playing while the station fills in). [heard], asked as the
     * queue is set: it may be voted on already, so nothing counts toward it. [onSong] gets a song post's row before it plays (it says whether it's liked).
     */
    suspend fun play(post: CommunityPost, shuffle: Boolean, heard: () -> Boolean, onSong: (Track) -> Unit = {}): List<Track> {
        if (post.kind != "song") {
            val tracks = sharedMixRepository.tracksFor(post.toDocument()).let { if (shuffle) it.shuffled() else it }
            if (tracks.isNotEmpty()) queue(post, tracks, heard)
            return tracks
        }
        val row = songRow(post) ?: return emptyList()
        onSong(row)
        queue(post, listOf(row), heard)
        // The radio about to grow around the song is the post's own: the song counts on there, and on no other
        // radio (one started from Library on the same song is playback from elsewhere).
        listenTracker.expectRadio(post.id)
        var started = false
        try {
            // Best effort: offline or with streaming off, the song still plays on its own.
            started = playerRepository.startRadio(
                RadioSeed.Song(title = row.title, artist = row.artist, ytVideoId = row.youtubeId),
                keepCurrent = true,
            ) == RadioStartResult.Started
        } finally {
            if (!started) listenTracker.noRadio(post.id)
        }
        return listOf(row)
    }

    /** Plays [tracks] as the post's queue ("Playing from" its title), counting toward a listen unless it's yours or heard. */
    private suspend fun queue(post: CommunityPost, tracks: List<Track>, heard: () -> Boolean) {
        if (!post.mine && !heard()) listenTracker.begin(post.id, tracks.map { it.id })
        playerRepository.setQueue(tracks, 0, PlaybackSource.Community(post.id, post.title))
    }

    /** A playlist or mix post as an ordinary playlist in the library; its id. */
    suspend fun saveCopy(post: CommunityPost): Long = sharedMixRepository.saveCopy(post.toDocument())

    /** Likes a song post's song. False when the post carries none. */
    suspend fun like(post: CommunityPost): Boolean {
        val song = post.track ?: return false
        likeCoordinator.setLiked(musicRepository.ensureTrackPersisted(song.toTrack()), true)
        return true
    }

    /** The song post's library row, for Play: saved like a song link's (SharedTrackViewModel), then read back. */
    private suspend fun songRow(post: CommunityPost): Track? {
        val song = post.track ?: return null
        return musicRepository.observeTrackById(musicRepository.ensureTrackPersisted(song.toTrack())).first()
    }
}
