package com.stash.core.data.navigation

import com.stash.core.common.TrackCanonical
import com.stash.core.common.pageArtist
import com.stash.core.common.primaryArtist
import com.stash.core.data.prefs.StreamingPreference
import com.stash.core.data.repository.MusicRepository
import com.stash.core.model.MusicPageQuery
import com.stash.core.model.SCANNED_UNKNOWN_ARTIST
import com.stash.core.model.weblink.SongKey
import com.stash.data.ytmusic.YTMusicApiClient
import com.stash.data.ytmusic.YTSong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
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
 * A song that came without its album's name (Daily Discover's and Last.fm's finds, Stash Bot's, a YouTube video) has it
 * looked up from the song: only online, since the library lists albums by name. So has one whose album the catalog
 * lists in another version only ("Blinding Lights (Instrumental)" for "Blinding Lights"). A song looked up that way whose
 * recording is kept on its own one-track single opens the album it is on too, "After Hours" ([albumRatherThanSingle]).
 *
 * A song credited to several artists opens its first act ([pageArtist]).
 */
@Singleton
class MusicPageFinder @Inject constructor(
    private val ytMusicApiClient: YTMusicApiClient,
    private val streamingPreference: StreamingPreference,
    private val musicRepository: MusicRepository,
) {
    /** Whether pages are looked up online: not in Download mode, where a song without an album's name has no album to open. */
    val looksUp: Flow<Boolean> get() = streamingPreference.enabled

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
        if (album.isEmpty()) return unnamedAlbumPage(song)
        // The album's own artist, else the song's: what the lookup has always been narrowed to.
        val artist = song.albumArtist.ifBlank { song.artist }.trim()
        val found = if (onlineAllowed()) withTimeoutOrNull(ONLINE_LOOKUP_MS) { onlineAlbum(song, album, artist) } else null
        val online = found?.let { if (it.ofSong) albumRatherThanSingle(song, it.page) else it.page }
        // The library page matches its artist by credit, so a collaboration's first act lists the whole album.
        val libraryArtist = artist.primaryArtist()
        return online ?: libraryPageOr(MusicPage.LibraryAlbum(album, libraryArtist), MusicPage.Kind.ALBUM) {
            musicRepository.getTracksByAlbum(album, libraryArtist).first().isNotEmpty()
        }
    }

    /** The page of the album a song is on when the song came without its name. */
    private suspend fun unnamedAlbumPage(song: MusicPageQuery): MusicPage {
        val online = if (knownBy(song) != null && onlineAllowed()) withTimeoutOrNull(ONLINE_LOOKUP_MS) { albumOfSong(song) } else null
        return online?.let { albumRatherThanSingle(song, it) } ?: MusicPage.NotFound(MusicPage.Kind.ALBUM)
    }

    /** An album's [page] as the lookup found it; [ofSong] when the song itself named it, not the album's name. */
    private class FoundAlbum(val page: MusicPage.OnlineAlbum, val ofSong: Boolean)

    /** The act [song] can be looked up by, or null for a song without a title or by nobody known. */
    private fun knownBy(song: MusicPageQuery): String? =
        pageArtist(song.artist, song.albumArtist).takeIf { it.isNotBlank() && it != SCANNED_UNKNOWN_ARTIST && song.title.isNotBlank() }

    /**
     * The album [song]'s own video names; else, for a song with no video kept or a plain upload (which names no album), the
     * album of the catalogue's recording of it, found the way playback finds it and only when it is that song.
     */
    private suspend fun albumOfSong(song: MusicPageQuery): MusicPage.OnlineAlbum? {
        val name = knownBy(song) ?: return null
        val own = song.videoId?.takeIf { it.isNotBlank() }
        own?.let { id -> askSafely { ytMusicApiClient.getSong(id) } }?.toAlbumPage(name)?.let { return it }
        val match = askSafely { ytMusicApiClient.searchCanonicalVideoId(name, song.title) }?.takeIf { it != own } ?: return null
        return askSafely { ytMusicApiClient.getSong(match) }?.takeIf { isSong(it.title, it.artist, song.title, name) }?.toAlbumPage(name)
    }

    /**
     * [page], or, when it is [song]'s own single with nothing else on it, the album the song is on as well: YouTube keeps
     * many a hit's recording on its single, a page of the one song just tapped. The single stands when the catalogue
     * names no such album, or doesn't answer within [ALBUM_BEHIND_SINGLE_MS].
     */
    private suspend fun albumRatherThanSingle(song: MusicPageQuery, page: MusicPage.OnlineAlbum): MusicPage.OnlineAlbum {
        val name = knownBy(song) ?: return page
        if (!isSong(page.title, name, song.title, name)) return page // named after something else: an album
        return withTimeoutOrNull(ALBUM_BEHIND_SINGLE_MS) { albumBehindSingle(song, name, page) } ?: page
    }

    /** The album of the first recording of [song] the catalogue lists on one, when [single] has one track; else null. */
    private suspend fun albumBehindSingle(song: MusicPageQuery, name: String, single: MusicPage.OnlineAlbum): MusicPage.OnlineAlbum? {
        if (askSafely { ytMusicApiClient.getAlbum(single.id) }?.tracks?.size != 1) return null
        fun isAnother(album: String?) = !album.isNullOrBlank() && SongKey.fold(album) != SongKey.fold(single.title) &&
            TrackCanonical.version(album).words.none { it in OTHER_TAKES }
        val row = askSafely { ytMusicApiClient.searchSongs("$name ${song.title}") }.orEmpty().firstOrNull {
            isAnother(it.album) && isSong(it.title, it.artist, song.title, name) &&
                TrackCanonical.version(it.title).words == TrackCanonical.version(song.title).words
        } ?: return null
        return askSafely { ytMusicApiClient.getSong(row.videoId) }?.toAlbumPage(name)?.takeIf { isAnother(it.title) }
    }

    private fun YTSong.toAlbumPage(name: String): MusicPage.OnlineAlbum? {
        val id = albumId ?: return null
        val title = album?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return MusicPage.OnlineAlbum(id, title, thumbnailUrl, name)
    }

    /**
     * Whether [foundTitle] by [foundArtist], a search's answer, is [title] by [name] and not a song near it: the same act
     * and the same title, or an upload's title that holds both ("My Bloody Valentine - Sometimes (Official Video)").
     */
    private fun isSong(foundTitle: String, foundArtist: String, title: String, name: String): Boolean {
        fun words(s: String) = " ${SongKey.fold(s)} "
        val act = words(name)
        val foundAct = words(foundArtist)
        if (act.isBlank() || foundAct.isBlank() || (act !in foundAct && foundAct !in act)) return false
        val wanted = words(SongKey.bareTitle(title))
        val found = words(SongKey.bareTitle(foundTitle))
        return wanted.isNotBlank() && found.isNotBlank() && (wanted == found || (found in wanted && act in wanted))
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

    /**
     * [album]'s page by its name. When the catalog lists it in another version only, the album [song] itself is on: a
     * single's songs are often kept on their album alone, while its instrumental has a page of its own. That other
     * version is the last resort, and never when it isn't the act's own take of it ([OTHER_TAKES]).
     */
    private suspend fun onlineAlbum(song: MusicPageQuery, album: String, artist: String): FoundAlbum? {
        val found = askSafely { ytMusicApiClient.resolveAlbum(album, artist) } ?: return null
        val page = MusicPage.OnlineAlbum(found.id, found.title, found.thumbnailUrl, artist)
        val asked = TrackCanonical.version(album).words
        val named = TrackCanonical.version(found.title).words
        if (named == asked) return FoundAlbum(page, ofSong = false)
        return albumOfSong(song)?.let { FoundAlbum(it, ofSong = true) }
            ?: page.takeIf { (named - asked).none { it in OTHER_TAKES } }?.let { FoundAlbum(it, ofSong = false) }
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

        /**
         * The most looking for the album behind a one-track single may take, on top of [ONLINE_LOOKUP_MS]: a page is found
         * by then, so a slow answer costs the better page, never that one.
         */
        const val ALBUM_BEHIND_SINGLE_MS = 2_500L

        /**
         * What a release may not name unasked ([com.stash.core.common.VersionWords]' spelling): no singer, or someone
         * else's hand on the song. The library's page, or "couldn't find it", is the better answer. A live or an
         * acoustic album of that name may be the one meant.
         */
        private val OTHER_TAKES = setOf("instrumental", "karaoke", "mix", "mashup", "cover", "nightcore", "sped", "slowed", "lofi", "8d")
    }
}
