package com.stash.core.ui.components

import androidx.compose.runtime.staticCompositionLocalOf
import com.stash.core.common.pageArtist
import com.stash.core.model.MusicPageQuery
import com.stash.core.model.SCANNED_UNKNOWN_ARTIST

/**
 * Opens a song's artist or album page from a menu ("View Artist", "View Album"). The app's scaffold provides one for
 * every screen, the player and the queue (feature modules can't see the app's routes). It opens the online page a
 * lookup finds, or the library's own page when the phone is in Download mode or the lookup finds nothing; a tap while
 * a lookup is running is ignored.
 */
interface MusicPages {
    fun viewArtist(song: MusicPageQuery)
    fun viewAlbum(song: MusicPageQuery)
}

/** The app's [MusicPages]; null (a preview, a test) hides every View Artist and View Album entry. */
val LocalMusicPages = staticCompositionLocalOf<MusicPages?> { null }

/**
 * Whether a menu shows "View Album" and "View Artist" for a song: only when the song names one to open, and not on
 * that album's or artist's own page.
 */
object MusicPageLinks {
    /** [onAlbumPage]: the menu is on this song's album page, where View Album would open the page itself. */
    fun showAlbum(song: MusicPageQuery, onAlbumPage: Boolean = false): Boolean =
        !onAlbumPage && song.album.isNotBlank()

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
