package com.stash.core.data.navigation

import com.stash.core.common.pageArtist
import com.stash.core.common.primaryArtist
import com.stash.core.data.prefs.StreamingPreference
import com.stash.core.data.repository.MusicRepository
import com.stash.core.model.MusicPageQuery
import com.stash.core.model.SCANNED_UNKNOWN_ARTIST
import com.stash.data.ytmusic.YTMusicApiClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/** The page a song's "View Artist" or "View Album" opens, as [MusicPageFinder] found it. */
sealed interface MusicPage {
    /** The artist's online page. [focusAlbum]: the song's album, which that page scrolls to. */
    data class OnlineArtist(val id: String, val name: String, val avatarUrl: String?, val focusAlbum: String?) : MusicPage

    /** The album's online page. [artist]: the artist the lookup was narrowed to. */
    data class OnlineAlbum(val id: String, val title: String, val artUrl: String?, val artist: String) : MusicPage

    /** The library's own artist page (it lists this artist's songs by name). */
    data class LibraryArtist(val name: String) : MusicPage

    /** The library's own album page: [album]'s songs credited to [artist]. */
    data class LibraryAlbum(val album: String, val artist: String) : MusicPage

    /** Nothing to open: no online page was found, and the library has no songs of it either. */
    data class NotFound(val kind: Kind) : MusicPage

    enum class Kind { ARTIST, ALBUM }
}

/**
 * The one place a song's artist or album page is looked up, for every menu's "View Artist" and "View Album" (the app
 * opens what it returns).
 *
 * It finds the online page first, as Now Playing's artist tap and the old View Album did: the artist from the song
 * itself (two acts can share a name), then by name; the album by name, narrowed to its artist. When that finds nothing
 * (the phone is offline, or the catalog has no match) it falls back to the library's own page if the library lists
 * songs of it, which in Download mode means downloaded songs. In Download mode (fully offline) it never goes online:
 * straight to the library's page. A lookup that hasn't answered within [ONLINE_LOOKUP_MS] counts as finding nothing.
 *
 * A song credited to several artists opens its first act ([pageArtist]).
 */
@Singleton
class MusicPageFinder @Inject constructor(
    private val ytMusicApiClient: YTMusicApiClient,
    private val streamingPreference: StreamingPreference,
    private val musicRepository: MusicRepository,
) {
    suspend fun artistPage(song: MusicPageQuery): MusicPage {
        val name = pageArtist(song.artist, song.albumArtist)
        if (name.isBlank() || name == SCANNED_UNKNOWN_ARTIST) return MusicPage.NotFound(MusicPage.Kind.ARTIST)
        val online = if (onlineAllowed()) withTimeoutOrNull(ONLINE_LOOKUP_MS) { onlineArtist(song, name) } else null
        return online ?: libraryPageOr(MusicPage.LibraryArtist(name), MusicPage.Kind.ARTIST) {
            musicRepository.getTracksByArtist(name).first().isNotEmpty()
        }
    }

    suspend fun albumPage(song: MusicPageQuery): MusicPage {
        val album = song.album.trim()
        if (album.isEmpty()) return MusicPage.NotFound(MusicPage.Kind.ALBUM)
        // The album's own artist, else the song's: what the lookup has always been narrowed to.
        val artist = song.albumArtist.ifBlank { song.artist }.trim()
        val online = if (onlineAllowed()) withTimeoutOrNull(ONLINE_LOOKUP_MS) { onlineAlbum(album, artist) } else null
        // The library page matches its artist by credit, so a collaboration's first act lists the whole album.
        val libraryArtist = artist.primaryArtist()
        return online ?: libraryPageOr(MusicPage.LibraryAlbum(album, libraryArtist), MusicPage.Kind.ALBUM) {
            musicRepository.getTracksByAlbum(album, libraryArtist).first().isNotEmpty()
        }
    }

    /**
     * Download mode (the mode switch on Offline) plays only what is on the phone: no lookups from it either. A setting
     * that can't be read counts as Download mode, the side that sends nothing.
     */
    private suspend fun onlineAllowed(): Boolean = askSafely { streamingPreference.current() } ?: false

    private suspend fun libraryPageOr(page: MusicPage, kind: MusicPage.Kind, hasSongs: suspend () -> Boolean): MusicPage =
        if (askSafely { hasSongs() } == true) page else MusicPage.NotFound(kind)

    private suspend fun onlineArtist(song: MusicPageQuery, name: String): MusicPage? {
        // The song's own artist first; a song with no video id kept is found the way playback finds it. No song at all
        // (an album's artist): by name only.
        val ofSong = askSafely {
            val id = song.videoId?.takeIf { it.isNotBlank() }
                ?: song.title.takeIf { it.isNotBlank() }?.let { ytMusicApiClient.searchCanonicalVideoId(name, it) }
            id?.let { ytMusicApiClient.resolveArtistOfSong(it, name) }
        }
        val artist = ofSong ?: askSafely { ytMusicApiClient.resolveArtist(name) } ?: return null
        return MusicPage.OnlineArtist(artist.id, artist.name, artist.avatarUrl, focusAlbum = song.album.ifBlank { null })
    }

    private suspend fun onlineAlbum(album: String, artist: String): MusicPage? {
        val found = askSafely { ytMusicApiClient.resolveAlbum(album, artist) } ?: return null
        return MusicPage.OnlineAlbum(found.id, found.title, found.thumbnailUrl, artist)
    }

    /**
     * [block]'s answer, or null when it failed (offline, a broken answer): the caller falls back. A cancel goes on up,
     * the time limit's included: [withTimeoutOrNull] turns its own into "nothing found".
     */
    private suspend fun <T> askSafely(block: suspend () -> T?): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    internal companion object {
        /**
         * The most the online part of a lookup may take (all its requests together). A network that never answers
         * would otherwise leave the tap waiting for good, and every later View Artist and View Album behind it; past
         * this the library's page opens, as when the lookup fails.
         */
        const val ONLINE_LOOKUP_MS = 6_000L
    }
}
