package com.stash.core.data.backcover

import com.stash.core.data.navigation.MusicPage
import com.stash.core.data.navigation.MusicPageFinder
import com.stash.core.model.Track
import com.stash.core.model.toPageQuery
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The albums of songs that came without one: a YouTube video, a Search result's top card, a song
 * from Last.fm or a mix. Without an album there is no back cover to look for, and in one library of
 * 9,884 songs that was one song in five, nine in ten of those from YouTube (2027-01-01).
 */
interface SongAlbums {
    /** The albums found so far, by [songKey]: [of] changes when this does. */
    val found: StateFlow<Map<String, BackCoverAlbum>>

    /** [track]'s album: its own ([BackCoverAlbum.of]), else the one found for it, null while none is known. */
    fun of(track: Track): BackCoverAlbum? = BackCoverAlbum.of(track) ?: found.value[songKey(track)]

    /** Finds the album of a [track] that names none, and returns it; null when none was found. */
    suspend fun lookUp(track: Track): BackCoverAlbum?

    /** Finds none: the default of a ViewModel under test. */
    object None : SongAlbums {
        override val found: StateFlow<Map<String, BackCoverAlbum>> = MutableStateFlow(emptyMap())
        override suspend fun lookUp(track: Track): BackCoverAlbum? = null
    }
}

/** One song, whichever row or queue entry it comes from. */
internal fun songKey(track: Track): String =
    track.youtubeId?.takeIf { it.isNotBlank() } ?: backCoverAlbumKey(track.artist, track.title)

/**
 * Asks YouTube Music, the way "View Album" does ([MusicPageFinder]): the album the song's own video
 * names, else its catalogue recording's, taken only when that is the very song, and the album behind
 * a single's page. Never a guess by popularity: the album Last.fm names is often a compilation. In
 * Download mode nothing is asked.
 *
 * Kept in memory, for the back cover alone: the song's row, and what the library lists, stay as they
 * are. A song with no album to be found is left alone for [NOT_FOUND_MS]; the app's ViewModels asking
 * for one song at once ask once.
 */
@Singleton
class CatalogSongAlbums @Inject constructor(private val pages: MusicPageFinder) : SongAlbums {
    private val albums = MutableStateFlow<Map<String, BackCoverAlbum>>(emptyMap())
    override val found: StateFlow<Map<String, BackCoverAlbum>> = albums.asStateFlow()

    private val notFoundAt = ConcurrentHashMap<String, Long>()
    private val asking = Mutex()

    /** Test seam: the clock songs without an album are aged on. */
    internal var now: () -> Long = System::currentTimeMillis

    override suspend fun lookUp(track: Track): BackCoverAlbum? = asking.withLock {
        of(track)?.let { return it }
        val key = songKey(track)
        notFoundAt[key]?.let { if (now() - it < NOT_FOUND_MS) return null }
        val page = pages.albumPage(track.toPageQuery()) as? MusicPage.OnlineAlbum
        val album = page?.let { BackCoverAlbum.of(track, title = it.title, artist = it.artist) }
        if (album == null) {
            notFoundAt[key] = now()
            return null
        }
        notFoundAt.remove(key)
        albums.update { (it + (key to album)).let { all -> if (all.size > KEPT) all - all.keys.first() else all } }
        album
    }

    private companion object {
        /** Songs kept: a long day's listening. */
        const val KEPT = 500

        /** A song without an album to be found is asked about again after half an hour. */
        const val NOT_FOUND_MS = 30L * 60 * 1000
    }
}
