package com.stash.feature.library.share

import com.stash.core.common.extensions.pluralize
import com.stash.core.data.repository.MusicRepository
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
 * of [total] songs have been looked up. [playlistUrl]: the playlist made, to open. [notFound]: songs with no match, as
 * "Artist - Title".
 */
data class YouTubeExportUiState(
    val available: Boolean = false,
    val working: Boolean = false,
    val done: Int = 0,
    val total: Int = 0,
    val message: String? = null,
    val isError: Boolean = false,
    val playlistUrl: String? = null,
    val notFound: List<String> = emptyList(),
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
    private val scope: CoroutineScope,
) {
    @Inject constructor(youTube: YouTubeMusicPlaylistExport, musicRepository: MusicRepository) :
        this(youTube, musicRepository, CoroutineScope(SupervisorJob() + Dispatchers.Default))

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
                val songs = musicRepository.getSongsByPlaylist(playlistId).first()
                    .map { YouTubeExportSong(it.artist, it.title, it.youtubeId, it.explicit) }
                if (songs.isEmpty()) null
                else youTube.export(playlistName, songs) { done, total -> progress(playlistId, done, total) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                YouTubeMusicExportResult.Failed
            }
            runs.update { it + (playlistId to stateFor(result)) }
        }
    }

    private fun progress(playlistId: Long, done: Int, total: Int) = runs.update { all ->
        all[playlistId]?.takeIf { it.working }?.let { all + (playlistId to it.copy(done = done, total = total)) } ?: all
    }

    private fun stateFor(result: YouTubeMusicExportResult?): YouTubeExportUiState {
        val base = YouTubeExportUiState(available = true)
        return when (result) {
            null -> base.copy(message = "This playlist has no songs to add.", isError = true)
            is YouTubeMusicExportResult.Created -> {
                val refused = if (result.notAdded > 0) " YouTube Music didn't take ${pluralize(result.notAdded, "other song")}." else ""
                base.copy(
                    message = "Added ${pluralize(result.added, "song")} to a private playlist on YouTube Music.$refused",
                    playlistUrl = result.url,
                    notFound = result.notFound.map(::line),
                )
            }
            YouTubeMusicExportResult.NotSignedIn ->
                YouTubeExportUiState(message = "Sign in to YouTube in Stash's settings to add playlists there.", isError = true)
            is YouTubeMusicExportResult.NothingMatched -> base.copy(
                message = if (result.offline) "Couldn't reach YouTube Music. Check your connection and try again."
                else "None of these songs were found on YouTube Music, so no playlist was made.",
                isError = true,
                notFound = if (result.offline) emptyList() else result.notFound.map(::line),
            )
            YouTubeMusicExportResult.Failed ->
                base.copy(message = "YouTube Music didn't make the playlist. Try again later.", isError = true)
        }
    }

    private fun line(song: YouTubeExportSong) = if (song.artist.isBlank()) song.title else "${song.artist} - ${song.title}"
}
