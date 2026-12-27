package com.stash.core.media.streaming

import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import com.stash.core.common.ArtUrlUpgrader
import com.stash.core.media.queueTrackId
import com.stash.core.model.CatalogDetails
import com.stash.core.model.CatalogDisplay
import com.stash.core.model.ShownDetails

/**
 * What is known of the audio a queue slot plays, for deciding what the slot shows: who answered it
 * ([origin]), what that catalog says the recording is ([catalog], only from a catalog Stash trusts
 * to describe its own audio), and the cover its source gave ([cover], from any source).
 */
internal data class Heard(val origin: String?, val catalog: CatalogDetails?, val cover: String?) {
    companion object {
        /** Audio that names nothing: a downloaded file with the row's own tags, a YouTube stream with no cover. The row is shown. */
        val ROW = Heard(origin = null, catalog = null, cover = null)

        fun of(stream: StreamUrl): Heard = Heard(stream.origin, stream.catalog, stream.coverArtUrl?.takeIf { it.isNotBlank() })
    }
}

/**
 * What a queue slot's item shows, and the row's own words kept beside it.
 *
 * A song's item is built from its row: the row's title, artist, album and cover. While the audio
 * heard comes from a trusted catalog match, the item shows that catalog's details instead
 * ([CatalogDisplay], the one rule), because the notification, the lock screen, the widget, a car
 * and a Bluetooth display all read the item's own metadata and nothing else. The row's words then
 * move into extras ([EXTRA_ROW_TITLE] and its neighbours), so everything that NAMES the song (a
 * like, a share, a scrobble, a radio seed, a search for another version, a resolve of a song with
 * no row) still reads the row's ([rowTitle], [rowArtist], [rowAlbum]), and so the row's words can
 * be shown again the moment the audio is no longer the catalog's (a re-resolve that lands on
 * YouTube).
 *
 * Without the row extras an item shows its row: that is every item as it is built, and an item
 * rebuilt from the database by the session.
 */
internal object PlayingAs {

    /** The row's title, kept while the item shows a catalog's. Present = the item shows something other than its row. */
    const val EXTRA_ROW_TITLE = "stash_row_title"
    const val EXTRA_ROW_ARTIST = "stash_row_artist"
    const val EXTRA_ROW_ALBUM = "stash_row_album"

    /** The row's cover, as the item's artwork URI was (an address or a kept file), absent when the row has none. */
    const val EXTRA_ROW_ART = "stash_row_art"

    /**
     * What the stream this slot's URL is says the recording is ([StreamUrl.catalog]), written with
     * the other stream stamps ([StreamStamp]) wherever a slot's item becomes a stream's URL, and
     * dropped with them when the slot is put back.
     */
    const val EXTRA_CATALOG_TITLE = "stash_catalog_title"
    const val EXTRA_CATALOG_ARTIST = "stash_catalog_artist"
    const val EXTRA_CATALOG_ALBUM = "stash_catalog_album"
    const val EXTRA_CATALOG_COVER = "stash_catalog_cover"

    /** The cover the stream's source gave, whoever it is ([StreamUrl.coverArtUrl]); a stream stamp like the above. */
    const val EXTRA_STREAM_COVER = "stash_stream_cover"

    /** The stream stamps this object writes ([stampOnto]); [StreamStamp.KEYS] lists them with its own. */
    val STREAM_KEYS: List<String> = listOf(
        EXTRA_CATALOG_TITLE, EXTRA_CATALOG_ARTIST, EXTRA_CATALOG_ALBUM, EXTRA_CATALOG_COVER, EXTRA_STREAM_COVER,
    )

    private val ROW_KEYS = listOf(EXTRA_ROW_TITLE, EXTRA_ROW_ARTIST, EXTRA_ROW_ALBUM, EXTRA_ROW_ART)

    /** On a slot whose song was edited while it was queued: the row's words, or its cover, are what it shows ([edited]). */
    private const val EXTRA_OWN_WORDS = "stash_own_words"
    private const val EXTRA_OWN_COVER = "stash_own_cover"

    /**
     * Whether the listener gave a song (by its row's id) its title, artist or album (Edit details): their words are shown
     * whatever plays, a catalog's match included. The playback service keeps it from
     * [com.stash.core.data.library.SongEdits], and [hasOwnCover] too.
     */
    @Volatile
    var hasOwnWords: (trackId: Long) -> Boolean = { false }

    /** Whether the listener chose a song's cover. Its names stay a catalog's when they left those alone. */
    @Volatile
    var hasOwnCover: (trackId: Long) -> Boolean = { false }

    /**
     * [item] with its song's row as it is now: what the listener just gave it, or its first words and cover put back.
     * [words] and [cover]: which of them this slot shows whatever plays. They do so too for a song put back while its file
     * still says otherwise, since a file's names are read once, as it starts. The same media at the same URI, so a player
     * takes it in place.
     */
    fun edited(item: MediaItem, title: String, artist: String, album: String, art: String?, words: Boolean, cover: Boolean): MediaItem {
        val meta = item.mediaMetadata
        val extras = Bundle(meta.extras ?: Bundle.EMPTY)
        ROW_KEYS.forEach(extras::remove)
        if (words) extras.putBoolean(EXTRA_OWN_WORDS, true) else extras.remove(EXTRA_OWN_WORDS)
        if (cover) extras.putBoolean(EXTRA_OWN_COVER, true) else extras.remove(EXTRA_OWN_COVER)
        return item.buildUpon().setMediaMetadata(
            meta.buildUpon().setTitle(title).setArtist(artist).setAlbumTitle(album).setArtworkUri(art?.let(Uri::parse)).setExtras(extras).build(),
        ).build()
    }

    private fun showsOwnWords(item: MediaItem): Boolean =
        item.mediaMetadata.extras?.getBoolean(EXTRA_OWN_WORDS) == true || hasOwnWords(item.queueTrackId())

    private fun showsOwnCover(item: MediaItem): Boolean =
        item.mediaMetadata.extras?.getBoolean(EXTRA_OWN_COVER) == true || hasOwnCover(item.queueTrackId())

    /** [extras], changed in place, saying what [stream] says it is. An earlier stream's words never stay. */
    fun stampOnto(extras: Bundle, stream: StreamUrl) {
        STREAM_KEYS.forEach(extras::remove)
        stream.catalog?.let { c ->
            extras.putString(EXTRA_CATALOG_TITLE, c.title)
            extras.putString(EXTRA_CATALOG_ARTIST, c.artist)
            c.album?.let { extras.putString(EXTRA_CATALOG_ALBUM, it) }
            c.coverArtUrl?.let { extras.putString(EXTRA_CATALOG_COVER, it) }
        }
        stream.coverArtUrl?.takeIf { it.isNotBlank() }?.let { extras.putString(EXTRA_STREAM_COVER, it) }
    }

    /**
     * What an item that IS a stream's URL plays, from the stamps on it: its origin, its catalog's
     * details and its cover. Null when nothing on the item names a stream (no origin: a queue-fill
     * URL, another app's item), so nothing is known and nothing is changed.
     */
    fun heardOn(item: MediaItem): Heard? {
        val extras = item.mediaMetadata.extras ?: return null
        val origin = extras.getString(com.stash.core.media.service.StashPlaybackService.EXTRA_STREAM_ORIGIN) ?: return null
        val catalog = CatalogDetails.of(
            title = extras.getString(EXTRA_CATALOG_TITLE),
            artist = extras.getString(EXTRA_CATALOG_ARTIST),
            album = extras.getString(EXTRA_CATALOG_ALBUM),
            coverArtUrl = extras.getString(EXTRA_CATALOG_COVER),
        )
        return Heard(origin, catalog, extras.getString(EXTRA_STREAM_COVER))
    }

    /** True while [item] shows something other than its row. */
    fun isShowingOther(item: MediaItem): Boolean = item.mediaMetadata.extras?.containsKey(EXTRA_ROW_TITLE) == true

    /** The row's title of [metadata]'s song: what names the song, whatever the item shows. */
    fun rowTitle(metadata: MediaMetadata): CharSequence? {
        val extras = metadata.extras
        return if (extras?.containsKey(EXTRA_ROW_TITLE) == true) extras.getString(EXTRA_ROW_TITLE) else metadata.title
    }

    /** The row's artist of [metadata]'s song. */
    fun rowArtist(metadata: MediaMetadata): CharSequence? {
        val extras = metadata.extras
        return if (extras?.containsKey(EXTRA_ROW_TITLE) == true) extras.getString(EXTRA_ROW_ARTIST) else metadata.artist
    }

    /** The row's album of [metadata]'s song. */
    fun rowAlbum(metadata: MediaMetadata): CharSequence? {
        val extras = metadata.extras
        return if (extras?.containsKey(EXTRA_ROW_TITLE) == true) extras.getString(EXTRA_ROW_ALBUM) else metadata.albumTitle
    }

    /** The row's cover of [metadata]'s song, as its artwork URI's text. */
    fun rowArt(metadata: MediaMetadata): String? {
        val extras = metadata.extras
        return if (extras?.containsKey(EXTRA_ROW_TITLE) == true) extras.getString(EXTRA_ROW_ART) else metadata.artworkUri?.toString()
    }

    /**
     * The catalog details [metadata] shows in place of its row's, or null when it shows its row.
     * For the app's own view of the playing song ([com.stash.core.model.Track.playingAs]).
     */
    fun shownOver(metadata: MediaMetadata): CatalogDetails? {
        if (metadata.extras?.containsKey(EXTRA_ROW_TITLE) != true) return null
        return CatalogDetails.of(
            title = metadata.title?.toString(),
            artist = metadata.artist?.toString(),
            album = metadata.albumTitle?.toString(),
            coverArtUrl = metadata.artworkUri?.toString(),
        )
    }

    /**
     * What [item]'s song shows while [heard] is what plays: the catalog's details by the one rule
     * ([CatalogDisplay.shown]); with no catalog, the row, its cover swapped for the source's own
     * when the row has none or only a YouTube video frame (the cover rule streams always had).
     * A song the listener named shows its row, and one they chose a cover for shows that.
     */
    fun shownFor(item: MediaItem, heard: Heard): ShownDetails {
        val meta = item.mediaMetadata
        val rowArt = rowArt(meta)
        val row = ShownDetails(
            title = rowTitle(meta)?.toString().orEmpty(),
            artist = rowArtist(meta)?.toString().orEmpty(),
            album = rowAlbum(meta)?.toString().orEmpty(),
            art = heard.cover?.takeIf { rowArt.isNullOrBlank() || ArtUrlUpgrader.isYouTubeVideoThumbnail(rowArt) } ?: rowArt,
        )
        if (showsOwnWords(item)) return row
        val shown = CatalogDisplay.shown(row, heard.catalog, heard.origin)
        return if (showsOwnCover(item)) shown.copy(art = row.art) else shown
    }

    /**
     * [item] showing what [heard] says, or null when it already does: the same song at the same
     * URI with other words and cover, so a player takes it in place (no new source, no restart).
     * The row's own words are kept in extras while anything else is shown, and dropped when the
     * row is shown again.
     */
    fun showing(item: MediaItem, heard: Heard): MediaItem? {
        val meta = item.mediaMetadata
        val rowTitle = rowTitle(meta)
        val rowArtist = rowArtist(meta)
        val rowAlbum = rowAlbum(meta)
        val rowArt = rowArt(meta)
        val shown = shownFor(item, heard)
        val showsRow = shown.title == rowTitle?.toString().orEmpty() &&
            shown.artist == rowArtist?.toString().orEmpty() &&
            shown.album == rowAlbum?.toString().orEmpty() &&
            shown.art == rowArt
        val now = ShownDetails(
            title = meta.title?.toString().orEmpty(),
            artist = meta.artist?.toString().orEmpty(),
            album = meta.albumTitle?.toString().orEmpty(),
            art = meta.artworkUri?.toString(),
        )
        if (now == shown && isShowingOther(item) == !showsRow) return null

        val extras = Bundle(meta.extras ?: Bundle.EMPTY)
        ROW_KEYS.forEach(extras::remove)
        val builder = meta.buildUpon()
        if (showsRow) {
            builder.setTitle(rowTitle).setArtist(rowArtist).setAlbumTitle(rowAlbum).setArtworkUri(rowArt?.let(Uri::parse))
        } else {
            extras.putString(EXTRA_ROW_TITLE, rowTitle?.toString())
            extras.putString(EXTRA_ROW_ARTIST, rowArtist?.toString())
            extras.putString(EXTRA_ROW_ALBUM, rowAlbum?.toString())
            rowArt?.let { extras.putString(EXTRA_ROW_ART, it) }
            builder.setTitle(shown.title).setArtist(shown.artist).setAlbumTitle(shown.album).setArtworkUri(shown.art?.let(Uri::parse))
        }
        return item.buildUpon().setMediaMetadata(builder.setExtras(extras).build()).build()
    }

    /** [item] showing its row again: for a copy of the slot that will play other audio (another version, a put-back). */
    fun showingRow(item: MediaItem): MediaItem = showing(item, Heard.ROW) ?: item
}
