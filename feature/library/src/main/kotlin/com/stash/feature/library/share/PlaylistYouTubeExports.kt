package com.stash.feature.library.share

import android.util.Log
import com.stash.core.common.extensions.pluralize
import com.stash.core.data.library.FirstNames
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.youtube.ExportedYouTubePlaylists
import com.stash.core.model.Track
import com.stash.data.ytmusic.YouTubeExportMiss
import com.stash.data.ytmusic.YouTubeExportMiss.Why
import com.stash.data.ytmusic.YouTubeExportSong
import com.stash.data.ytmusic.YouTubeMusicExportResult
import com.stash.data.ytmusic.YouTubeMusicPlaylistExport
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The share sheet's "Add to YouTube Music" (issue #1111). [available]: Stash holds a YouTube sign-in. While [working], [done]
 * of [total] songs have been looked up. [playlistUrl]: the playlist made, to open. [missing]: the songs that aren't in it, as
 * "Artist - Title", under [missingTitle].
 */
data class YouTubeExportUiState(
    val available: Boolean = false,
    val working: Boolean = false,
    val done: Int = 0,
    val total: Int = 0,
    val message: String? = null,
    val isError: Boolean = false,
    val playlistUrl: String? = null,
    val missing: List<String> = emptyList(),
    val missingTitle: String? = null,
)

/**
 * The exports to YouTube Music under way, and how each playlist's last one ended (issue #1111).
 *
 * Looking up a long playlist takes a while, so an export belongs to neither the sheet nor the page it was started on: it goes
 * on when either is left, and the sheet shows how far it is, or what came of it, when it is opened again. In memory only.
 */
@Singleton
class PlaylistYouTubeExports internal constructor(
    private val youTube: YouTubeMusicPlaylistExport,
    private val musicRepository: MusicRepository,
    private val exported: ExportedYouTubePlaylists,
    private val scope: CoroutineScope,
) {
    @Inject constructor(youTube: YouTubeMusicPlaylistExport, musicRepository: MusicRepository, exported: ExportedYouTubePlaylists) :
        this(youTube, musicRepository, exported, CoroutineScope(SupervisorJob() + Dispatchers.Default))

    private val runs = MutableStateFlow<Map<Long, YouTubeExportUiState>>(emptyMap())

    /** Playlist [playlistId]'s export, or null when none was started. */
    fun of(playlistId: Long): Flow<YouTubeExportUiState?> = runs.map { it[playlistId] }.distinctUntilChanged()

    /** Makes playlist [playlistId] a private playlist named [playlistName] on YouTube Music, unless that is under way already. */
    fun start(playlistId: Long, playlistName: String) {
        var begins = false
        runs.update { all ->
            begins = all[playlistId]?.working != true
            if (begins) all + (playlistId to YouTubeExportUiState(available = true, working = true)) else all
        }
        if (!begins) return
        scope.launch {
            val result = try {
                // A song the listener renamed is looked for by the names it came with; the sheet calls it what they do.
                val songs = musicRepository.getSongsByPlaylist(playlistId).first().map { forExport(FirstNames.asItCame(it)) to forExport(it) }
                if (songs.isEmpty()) null
                else youTube.export(
                    playlistName, songs.map { it.first },
                    onMade = { remember(it, playlistId) },
                    onProgress = { done, total -> progress(playlistId, done, total) },
                ).calling(songs.toMap())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                YouTubeMusicExportResult.Failed
            }
            runs.update { it + (playlistId to stateFor(result)) }
        }
    }

    private fun forExport(song: Track) = YouTubeExportSong(song.artist, song.title, song.youtubeId, song.explicit, song.durationMs)

    private fun YouTubeMusicExportResult.calling(names: Map<YouTubeExportSong, YouTubeExportSong>): YouTubeMusicExportResult {
        fun List<YouTubeExportMiss>.called() = map { it.copy(song = names[it.song] ?: it.song) }
        return when (this) {
            is YouTubeMusicExportResult.Created -> copy(missing = missing.called())
            is YouTubeMusicExportResult.NothingMatched -> copy(missing = missing.called())
            YouTubeMusicExportResult.NotSignedIn, YouTubeMusicExportResult.Failed -> this
        }
    }

    /** Keeps the sync from bringing the new playlist back as a double. When that fails, the export still goes on. */
    private suspend fun remember(youTubeId: String, playlistId: Long) {
        try {
            exported.remember(youTubeId, playlistId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("YTMusicExport", "couldn't remember the new playlist: ${e.javaClass.simpleName}")
        }
    }

    private fun progress(playlistId: Long, done: Int, total: Int) = runs.update { all ->
        all[playlistId]?.takeIf { it.working }?.let { all + (playlistId to it.copy(done = done, total = total)) } ?: all
    }

    private fun stateFor(result: YouTubeMusicExportResult?): YouTubeExportUiState {
        val base = YouTubeExportUiState(available = true)
        return when (result) {
            null -> base.copy(message = "This playlist has no songs to add.", isError = true)
            is YouTubeMusicExportResult.Created -> base.copy(
                message = "Added ${pluralize(result.added, "song")} to a private playlist on YouTube Music.${reasons(result.missing)}",
                playlistUrl = result.url,
                missing = result.missing.map(::line),
                missingTitle = titleOf(result.missing),
            )
            YouTubeMusicExportResult.NotSignedIn ->
                YouTubeExportUiState(message = "Sign in to YouTube in Stash's settings to add playlists there.", isError = true)
            is YouTubeMusicExportResult.NothingMatched -> if (result.missing.all { it.why == Why.FAILED }) {
                base.copy(message = "Couldn't reach YouTube Music. Check your connection and try again.", isError = true)
            } else {
                base.copy(
                    message = "None of these songs were found on YouTube Music, so no playlist was made.${reasons(result.missing)}",
                    isError = true,
                    missing = result.missing.map(::line),
                    missingTitle = titleOf(result.missing),
                )
            }
            YouTubeMusicExportResult.Failed ->
                base.copy(message = "YouTube Music didn't make the playlist. Try again later.", isError = true)
        }
    }

    /** What to say of songs that are missing for another reason than that YouTube Music has no match for them. */
    private fun reasons(missing: List<YouTubeExportMiss>): String = buildString {
        val count = missing.groupingBy { it.why }.eachCount()
        count[Why.REFUSED]?.let { append(" YouTube Music didn't take ${pluralize(it, "other song")}.") }
        count[Why.FAILED]?.let { append(" ${pluralize(it, "song")} couldn't be looked up or added just now.") }
        count[Why.PAST_LIMIT]?.let { append(" ${pluralize(it, "song")} didn't fit: a playlist there holds 5,000.") }
    }

    private fun titleOf(missing: List<YouTubeExportMiss>): String =
        if (missing.all { it.why == Why.NOT_FOUND }) "Not found on YouTube Music" else "Not added"

    private fun line(miss: YouTubeExportMiss) =
        if (miss.song.artist.isBlank()) miss.song.title else "${miss.song.artist} - ${miss.song.title}"
}
