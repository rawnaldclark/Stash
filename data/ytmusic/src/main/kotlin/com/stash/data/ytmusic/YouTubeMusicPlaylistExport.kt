package com.stash.data.ytmusic

import android.util.Log
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicInteger

/** A song to put on YouTube Music: its words, and its YouTube video when Stash already knows it. */
data class YouTubeExportSong(
    val artist: String,
    val title: String,
    val youtubeId: String? = null,
    val explicit: Boolean? = null,
)

/** How an export to YouTube Music went. */
sealed interface YouTubeMusicExportResult {
    /**
     * The playlist was made ([playlistId]) with [added] songs. [notFound]: songs YouTube Music had no match for, or whose
     * search didn't answer. [notAdded]: songs that were matched but that YouTube refused to add.
     */
    data class Created(
        val playlistId: String,
        val added: Int,
        val notFound: List<YouTubeExportSong>,
        val notAdded: Int = 0,
    ) : YouTubeMusicExportResult {
        val url: String get() = YouTubeMusicPlaylistExport.playlistUrl(playlistId)
    }

    /** No YouTube sign-in in Stash: nothing was made. */
    data object NotSignedIn : YouTubeMusicExportResult

    /** No song could be matched, so no playlist was made. [offline]: every search failed rather than found nothing. */
    data class NothingMatched(val notFound: List<YouTubeExportSong>, val offline: Boolean) : YouTubeMusicExportResult

    /** YouTube refused to make the playlist. */
    data object Failed : YouTubeMusicExportResult
}

/**
 * A playlist's page › Share › Add to YouTube Music (issue #1111): a private playlist of the same name in the signed-in
 * YouTube Music profile, its songs in order. A song Stash already plays from YouTube keeps that video; any other is found the
 * way the sync's matcher finds it ([InnerTubeClient.searchCanonicalLookup]: the official audio, else the official video,
 * signed out so the searches stay out of the account's history). Songs with no match are listed back, never guessed.
 */
@Singleton
class YouTubeMusicPlaylistExport @Inject constructor(
    private val client: InnerTubeClient,
) {
    /** Whether Stash holds a YouTube sign-in to export with. */
    suspend fun canExport(): Boolean = runCatching { client.isSignedIn() }.getOrElse {
        if (it is CancellationException) throw it
        false
    }

    /**
     * Makes playlist [name] from [songs]. [onProgress] is told (songs looked at, of all) as matching goes; it is called from
     * worker threads.
     */
    suspend fun export(
        name: String,
        songs: List<YouTubeExportSong>,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): YouTubeMusicExportResult {
        if (!canExport()) return YouTubeMusicExportResult.NotSignedIn
        val matches = match(songs, onProgress)
        val notFound = songs.filterIndexed { i, _ -> matches[i] !is Match.Found }
        val videoIds = matches.filterIsInstance<Match.Found>().map { it.videoId }.distinct().take(MAX_PLAYLIST_SIZE)
        if (videoIds.isEmpty()) {
            return YouTubeMusicExportResult.NothingMatched(notFound, offline = matches.isNotEmpty() && matches.all { it is Match.Failed })
        }
        val first = videoIds.take(CHUNK)
        val playlistId = client.createPlaylist(name.trim().ifEmpty { "Stash playlist" }.take(MAX_TITLE), DESCRIPTION, first)
            ?: return YouTubeMusicExportResult.Failed
        var notAdded = 0
        for (chunk in videoIds.drop(CHUNK).chunked(CHUNK)) {
            if (!client.addToPlaylist(playlistId, chunk)) notAdded += chunk.size
        }
        Log.i(TAG, "made a playlist: ${videoIds.size - notAdded} added, ${notFound.size} not found, $notAdded refused")
        return YouTubeMusicExportResult.Created(playlistId, videoIds.size - notAdded, notFound, notAdded)
    }

    private sealed interface Match {
        data class Found(val videoId: String) : Match
        data object NoMatch : Match
        data object Failed : Match
    }

    /** Each song's video, in order: its own, else a search's, [PARALLEL] searches at a time. */
    private suspend fun match(songs: List<YouTubeExportSong>, onProgress: (Int, Int) -> Unit): List<Match> = coroutineScope {
        val gate = Semaphore(PARALLEL)
        val done = AtomicInteger(0)
        val total = songs.size
        songs.map { song ->
            async {
                val known = song.youtubeId?.takeIf(::isVideoId)
                val match = if (known != null) {
                    Match.Found(known)
                } else if (song.artist.isBlank() || song.title.isBlank()) {
                    Match.NoMatch
                } else {
                    gate.withPermit { search(song) }
                }
                onProgress(done.incrementAndGet(), total)
                match
            }
        }.awaitAll()
    }

    private suspend fun search(song: YouTubeExportSong): Match = try {
        when (val r = client.searchCanonicalLookup(song.artist, song.title, song.explicit)) {
            is CanonicalLookup.Found -> Match.Found(r.match.videoId)
            CanonicalLookup.NoMatch -> Match.NoMatch
            CanonicalLookup.Failed -> Match.Failed
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "search failed: ${e.javaClass.simpleName}")
        Match.Failed
    }

    companion object {
        private const val TAG = "YTMusicExport"

        /** How many videos one create or add call carries. */
        internal const val CHUNK = 50

        /** YouTube's own limit on a playlist. */
        internal const val MAX_PLAYLIST_SIZE = 5_000

        private const val MAX_TITLE = 150
        private const val PARALLEL = 4
        private const val DESCRIPTION = "Exported from Stash"

        /** YouTube Music's page for playlist [playlistId]. */
        fun playlistUrl(playlistId: String): String = "https://music.youtube.com/playlist?list=${playlistId.removePrefix("VL")}"

        /** An 11-character YouTube video id ("dQw4w9WgXcQ"). */
        internal fun isVideoId(id: String): Boolean = VIDEO_ID.matches(id)

        private val VIDEO_ID = Regex("[A-Za-z0-9_-]{11}")
    }
}
