package com.stash.core.ui.components

import androidx.compose.runtime.staticCompositionLocalOf
import com.stash.core.common.pageArtist
import com.stash.core.model.MusicPageQuery
import com.stash.core.model.SCANNED_UNKNOWN_ARTIST
import com.stash.core.model.Track
import com.stash.core.model.toPageQuery

/**
 * Opens a song's artist or album page from a menu ("View Artist", "View Album"). The app's scaffold provides one for
 * every screen, the player and the queue (feature modules can't see the app's routes). It opens the online page a
 * lookup finds, or the library's own page when the phone is in Download mode or the lookup finds nothing; a tap while
 * a lookup is running is ignored.
 */
interface MusicPages {
    /** Whether a page is looked up online now, so a song that came without its album's name can still find it. */
    val looksUp: Boolean get() = false

    fun viewArtist(song: MusicPageQuery)
    fun viewAlbum(song: MusicPageQuery)
}

/** The app's [MusicPages]; null (a preview, a test) hides every View Artist and View Album entry. */
val LocalMusicPages = staticCompositionLocalOf<MusicPages?> { null }

/** A [TrackOptionsSheet]'s View Album: opens the track's album page, then [andThen] (closing the menu). Null without pages. */
fun MusicPages?.viewAlbumOf(andThen: () -> Unit = {}): ((Track) -> Unit)? =
    this?.let { pages -> { track -> pages.viewAlbum(track.toPageQuery()); andThen() } }

/** A [TrackOptionsSheet]'s View Artist: opens the track's artist page, then [andThen] (closing the menu). Null without pages. */
fun MusicPages?.viewArtistOf(andThen: () -> Unit = {}): ((Track) -> Unit)? =
    this?.let { pages -> { track -> pages.viewArtist(track.toPageQuery()); andThen() } }

/**
 * Whether a menu shows "View Album" and "View Artist" for a song: only when the song names one to open (an album can be
 * looked up from the song instead), and not on that album's or artist's own page.
 */
object MusicPageLinks {
    /**
     * [onAlbumPage]: the menu is on this song's album page, where View Album would open the page itself. [looksUp]
     * ([MusicPages.looksUp]): a song without its album's name (Daily Discover's finds, a YouTube video) still offers it,
     * found from its title and artist; in Download mode nothing could find it, so the row stays away.
     */
    fun showAlbum(song: MusicPageQuery, onAlbumPage: Boolean = false, looksUp: Boolean = false): Boolean =
        !onAlbumPage && (song.album.isNotBlank() || (looksUp && song.title.isNotBlank() && showArtist(song)))

    /**
     * [onArtistPage]: the artist whose page the menu is on, or null elsewhere. A song there by someone else (the
     * first act credited on a collaboration) still offers its own artist.
     */
    fun showArtist(song: MusicPageQuery, onArtistPage: String? = null): Boolean {
        val name = pageArtist(song.artist, song.albumArtist)
        return name.isNotBlank() &&
            name != SCANNED_UNKNOWN_ARTIST &&
            (onArtistPage == null || !name.equals(onArtistPage.trim(), ignoreCase = true))
    }
}
