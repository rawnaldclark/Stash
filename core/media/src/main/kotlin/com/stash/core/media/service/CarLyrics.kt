package com.stash.core.media.service

import android.content.Context
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.media.streaming.PlayingAs
import com.stash.data.lyrics.LyricsRepository
import com.stash.data.lyrics.parser.LrcLine
import com.stash.data.lyrics.parser.LrcParser
import com.stash.data.lyrics.source.LyricsQuery
import com.stash.data.lyrics.source.SpotifyTrackId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Lyrics for Android Auto. The car draws its own player from the session's metadata, so the sung
 * line goes in the item's display subtitle (title and artist are left alone). Runs only while a car
 * is connected. Main thread.
 */
internal class CarLyrics(
    context: Context,
    private val scope: CoroutineScope,
    private val repository: LyricsRepository,
    private val trackDao: TrackDao,
    private val master: () -> Player?,
    private val onLinesChanged: (Int) -> Unit,
) {
    private val prefs = context.getSharedPreferences("car_lyrics", Context.MODE_PRIVATE)
    private val cars = HashSet<String>()
    private var ticker: Job? = null
    private var loader: Job? = null
    private var loadedFor: String? = null
    private var offsetMs = 0L

    var lines: List<LrcLine> = emptyList()
        private set

    /** True while our own metadata write is being delivered to the player's listeners. */
    var writing = false
        private set

    val connected: Boolean get() = cars.isNotEmpty()

    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, true)
        set(value) {
            prefs.edit().putBoolean(KEY_ENABLED, value).apply()
            tick()
        }

    fun onCarConnected(packageName: String) {
        cars += packageName
        if (ticker?.isActive == true) return
        ticker = scope.launch {
            while (isActive) {
                tick()
                delay(TICK_MS)
            }
        }
    }

    fun onCarDisconnected(packageName: String) {
        if (!cars.remove(packageName) || connected) return
        ticker?.cancel()
        loader?.cancel()
        loadedFor = null
        lines = emptyList()
        master()?.let { clearAll(it) }
    }

    /** Where to seek for the line stamped [timestampMs], with the song's sync offset applied. */
    fun seekPositionFor(timestampMs: Long): Long = (timestampMs + offsetMs).coerceAtLeast(0L)

    private fun tick() {
        val player = master() ?: return
        val item = player.currentMediaItem ?: return
        val key = item.mediaId
        if (key != loadedFor) {
            loadedFor = key
            clearAll(player)
            load(item)
            return
        }
        val position = player.currentPosition - offsetMs
        val line = if (enabled) lines.lastOrNull { it.timestampMs <= position }?.text?.ifBlank { null } else null
        show(player, player.currentMediaItemIndex, line)
    }

    private fun load(item: MediaItem) {
        loader?.cancel()
        lines = emptyList()
        offsetMs = 0L
        onLinesChanged(0)
        loader = scope.launch {
            try {
                lines = fetch(item)
                onLinesChanged(lines.size)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w("CarLyrics", "No lyrics for ${item.mediaId}", e)
            }
        }
    }

    private suspend fun fetch(item: MediaItem): List<LrcLine> {
        val meta = item.mediaMetadata
        val id = item.mediaId.toLongOrNull() ?: return emptyList()
        val row = trackDao.getById(id)
        val query = LyricsQuery(
            trackId = id,
            title = row?.title ?: PlayingAs.rowTitle(meta)?.toString().orEmpty(),
            artist = row?.artist ?: PlayingAs.rowArtist(meta)?.toString().orEmpty(),
            album = (row?.album ?: PlayingAs.rowAlbum(meta)?.toString())?.ifBlank { null },
            albumArtist = (row?.albumArtist ?: meta.albumArtist?.toString())?.ifBlank { null },
            durationMs = row?.durationMs?.takeIf { it > 0 },
            youtubeVideoId = row?.youtubeId
                ?: meta.extras?.getString(StashPlaybackService.EXTRA_TRACK_YOUTUBE_ID),
            isrc = row?.isrc?.takeIf { it.isNotBlank() },
            spotifyTrackId = SpotifyTrackId.parse(row?.spotifyUri),
            interactive = true,
            onDemand = true,
        )
        if (query.title.isBlank()) return emptyList()
        // A song with no row (stream only) can't be stored against.
        val synced = if (row == null) {
            repository.resolveTransient(query)?.syncedLrc
        } else {
            offsetMs = repository.observeSyncOffsetMs(id).first() ?: 0L
            (repository.get(id) ?: repository.resolveAndStore(query, skipIfStamped = true))?.syncedLrc
        }
        return LrcParser.parse(synced.orEmpty())
    }

    private fun clearAll(player: Player) {
        for (i in 0 until player.mediaItemCount) show(player, i, null)
    }

    /** Same media, same URI, new words: the player takes it in place (as PlayingAsKeeper does). */
    private fun show(player: Player, index: Int, line: String?) {
        if (index !in 0 until player.mediaItemCount) return
        val item = player.getMediaItemAt(index)
        val meta = item.mediaMetadata
        val ours = meta.extras?.getBoolean(KEY_SHOWING) == true
        if (line == null && !ours) return
        val title = if (line == null) null else meta.title
        if (ours && line != null && meta.subtitle?.toString() == line &&
            meta.displayTitle?.toString() == title?.toString()
        ) return
        val extras = Bundle(meta.extras ?: Bundle.EMPTY)
        if (line == null) extras.remove(KEY_SHOWING) else extras.putBoolean(KEY_SHOWING, true)
        val updated = item.buildUpon()
            .setMediaMetadata(
                meta.buildUpon().setDisplayTitle(title).setSubtitle(line).setExtras(extras).build(),
            )
            .build()
        writing = true
        try {
            player.replaceMediaItem(index, updated)
        } finally {
            writing = false
        }
    }

    companion object {
        const val BROWSE_ID = "CAR_LYRICS"
        const val LINE_PREFIX = "CAR_LYRIC_"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_SHOWING = "stash_car_lyric"
        private const val TICK_MS = 250L
    }
}
