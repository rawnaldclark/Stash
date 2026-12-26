package com.stash.data.ytmusic

import android.util.Log
import com.stash.data.ytmusic.YouTubeExportMiss.Why
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.atomic.AtomicInteger

/** A song to put on YouTube Music: its words, its length (0: unknown), and its YouTube video when Stash already knows it. */
data class YouTubeExportSong(
    val artist: String,
    val title: String,
    val youtubeId: String? = null,
    val explicit: Boolean? = null,
    val durationMs: Long = 0,
)

/** A song that isn't in the new playlist, and why. */
data class YouTubeExportMiss(val song: YouTubeExportSong, val why: Why) {
    enum class Why {
        /** YouTube Music has no match for it. */
        NOT_FOUND,

        /** YouTube wouldn't add its video (deleted or private), or one beside it that wasn't told apart. */
        REFUSED,

        /** Its search or its adding failed (offline, too many requests, trouble at YouTube): another try may bring it. */
        FAILED,

        /** Past YouTube's own limit on a playlist. */
        PAST_LIMIT,
    }
}

/** How an export to YouTube Music went. */
sealed interface YouTubeMusicExportResult {
    /** The playlist was made ([playlistId]) with [added] songs. [missing]: the songs that aren't in it, in their order. */
    data class Created(
        val playlistId: String,
        val added: Int,
        val missing: List<YouTubeExportMiss>,
    ) : YouTubeMusicExportResult {
        val url: String get() = YouTubeMusicPlaylistExport.playlistUrl(playlistId)
    }

    /** No YouTube sign-in in Stash: nothing was made. */
    data object NotSignedIn : YouTubeMusicExportResult

    /** No song could be matched, so no playlist was made. */
    data class NothingMatched(val missing: List<YouTubeExportMiss>) : YouTubeMusicExportResult

    /** YouTube refused to make the playlist. */
    data object Failed : YouTubeMusicExportResult
}

/**
 * A playlist's page › Share › Add to YouTube Music (issue #1111): a private playlist of the same name in the signed-in
 * YouTube Music profile, its songs in order. A song Stash already plays from YouTube keeps that video; any other is found the
 * way the sync's matcher finds it ([InnerTubeClient.searchCanonicalLookup]: the official audio, else the official video,
 * signed out so the searches stay out of the account's history) and must be that song ([isSongAskedFor]). Songs with no match
 * are listed back, never guessed.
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
     * Makes playlist [name] from [songs]. [onMade] gets the new playlist's id as soon as there is one, before most of the songs
     * are in it. [onProgress] is told (songs looked at, of all) as matching goes; it is called from worker threads.
     */
    suspend fun export(
        name: String,
        songs: List<YouTubeExportSong>,
        onMade: suspend (playlistId: String) -> Unit = {},
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): YouTubeMusicExportResult {
        if (!canExport()) return YouTubeMusicExportResult.NotSignedIn
        val matches = match(songs, onProgress)
        val videoIds = matches.filterIsInstance<Match.Found>().map { it.videoId }.distinct()
        if (videoIds.isEmpty()) return YouTubeMusicExportResult.NothingMatched(missing(songs, matches, emptyMap()))
        val fits = videoIds.take(MAX_PLAYLIST_SIZE)
        // YouTube refuses a title with < or > in it: look-alikes keep "songs <3" readable.
        val title = name.trim().ifEmpty { "Stash playlist" }.replace('<', '‹').replace('>', '›').take(MAX_TITLE)
        var made = client.createPlaylist(title, DESCRIPTION, fits.take(CHUNK))
        var rest = fits.drop(CHUNK)
        if (made == PlaylistEdit.Refused) {
            // One of its first songs, most likely: made empty, and all are added below, where the one refused is found.
            made = client.createPlaylist(title, DESCRIPTION, emptyList())
            rest = fits
        }
        val playlistId = (made as? PlaylistEdit.Done)?.playlistId ?: return YouTubeMusicExportResult.Failed
        onMade(playlistId)
        val adding = Adding(playlistId)
        rest.chunked(CHUNK).forEach { adding.add(it) }
        val left = adding.left + videoIds.drop(MAX_PLAYLIST_SIZE).associateWith { Why.PAST_LIMIT }
        val missing = missing(songs, matches, left)
        Log.i(TAG, "made a playlist: ${videoIds.size - left.size} added, missing ${missing.groupingBy { it.why }.eachCount()}")
        return YouTubeMusicExportResult.Created(playlistId, videoIds.size - left.size, missing)
    }

    /** Puts videos into a new playlist, and keeps the ones that didn't go in ([left]). */
    private inner class Adding(private val playlistId: String) {
        val left = HashMap<String, Why>()
        private var splitCalls = 0

        /**
         * Adds [videoIds] to the end of the playlist, in order. One deleted or private video makes YouTube refuse all of them,
         * so a refused batch goes again in halves until that video is alone, within [MAX_SPLIT_CALLS]. Any other failure says
         * nothing about the videos, and splitting wouldn't help.
         */
        suspend fun add(videoIds: List<String>) {
            when (client.addToPlaylist(playlistId, videoIds)) {
                is PlaylistEdit.Done -> Unit
                PlaylistEdit.Failed -> videoIds.associateWithTo(left) { Why.FAILED }
                PlaylistEdit.Refused -> if (videoIds.size == 1 || splitCalls + 2 > MAX_SPLIT_CALLS) {
                    videoIds.associateWithTo(left) { Why.REFUSED }
                } else {
                    splitCalls += 2
                    val half = (videoIds.size + 1) / 2
                    add(videoIds.take(half))
                    add(videoIds.drop(half))
                }
            }
        }
    }

    /** The songs that aren't in the playlist: no video for them, or one that is in [left]. */
    private fun missing(songs: List<YouTubeExportSong>, matches: List<Match>, left: Map<String, Why>): List<YouTubeExportMiss> =
        songs.zip(matches).mapNotNull { (song, match) ->
            val why = when (match) {
                is Match.Found -> left[match.videoId]
                Match.NoMatch -> Why.NOT_FOUND
                Match.Failed -> Why.FAILED
            }
            why?.let { YouTubeExportMiss(song, it) }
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
            is CanonicalLookup.Found -> if (isSongAskedFor(song, r.match)) Match.Found(r.match.videoId) else Match.NoMatch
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

        /**
         * How many more add calls an export may make to find the videos YouTube refuses. One among 50 takes 12 at most; a
         * playlist full of them must not cause hundreds.
         */
        internal const val MAX_SPLIT_CALLS = 100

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
