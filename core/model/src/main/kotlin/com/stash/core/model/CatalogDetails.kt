package com.stash.core.model

/**
 * What a music catalog says a recording is: its own title (version words included, exactly as the
 * catalog writes them), its artist, its album when the catalog said, and its cover.
 *
 * They travel with a match from a catalog Stash trusts to describe its own audio: Tidal, the user's
 * own Qobuz, and an official add-on. YouTube, JioSaavn and an unofficial add-on give none (the same
 * rule that keeps an unofficial add-on's cover out). While that match's audio is what is heard,
 * these are what is shown ([CatalogDisplay]); the song's row keeps its own words for everything
 * that names the song (likes, sharing, scrobbles, history, playlists).
 *
 * Nothing here is ever "cleaned": a catalog's "Song (Live at Wembley)" is shown as that. If the
 * match is the wrong version, the listener sees which version is playing and can flag it.
 */
data class CatalogDetails(
    val title: String,
    val artist: String = "",
    /** Null when the catalog did not say (Tidal's cached match keeps no album). */
    val album: String? = null,
    val coverArtUrl: String? = null,
) {
    companion object {
        /**
         * The details a catalog gave, or null when it gave no title: without one there is nothing
         * to show in place of the row's. Blank parts count as not said.
         */
        fun of(title: String?, artist: String?, album: String? = null, coverArtUrl: String? = null): CatalogDetails? {
            val t = title?.trim().orEmpty()
            if (t.isEmpty()) return null
            return CatalogDetails(
                title = t,
                artist = artist?.trim().orEmpty(),
                album = album?.trim()?.takeIf { it.isNotEmpty() },
                coverArtUrl = coverArtUrl?.trim()?.takeIf { it.isNotEmpty() },
            )
        }
    }
}

/** The four things a playing song shows. [art] is an address or a file path, as its reader takes it. */
data class ShownDetails(
    val title: String,
    val artist: String,
    val album: String,
    val art: String?,
)

/**
 * The one rule for what a playing song shows.
 *
 * When the audio being heard came from a trusted catalog match ([catalog] non-null and its [origin]
 * one a catalog answers from), show that catalog's title, its artist, its album when known and its
 * cover when it has one. Otherwise show the row. Each part the catalog did not give stays the row's.
 *
 * Pure: no Android, no clock, no lookups. The row is only read, never changed: who calls this keeps
 * the row's words for likes, sharing, scrobbles and history.
 */
object CatalogDisplay {

    /** The origin a downloaded file's own catalog tags are shown under ([ShownDetails] from its tags). */
    const val ORIGIN_FILE = "file"

    /**
     * The tag that marks a downloaded file as tagged from a catalog: a Vorbis comment whose value
     * names the source that gave the file. A file that carries it says what its audio is in its own
     * TITLE, ARTIST and ALBUM tags, and those are shown while it plays; a file without it was
     * tagged from its row (or by somebody else), and the row is shown.
     */
    const val FILE_TAG = "STASH_CATALOG"

    /**
     * Whether [origin] (a stream's origin, or [ORIGIN_FILE]) is one whose details may be shown:
     * Tidal, the user's own Qobuz, an add-on (an unofficial one hands no details over in the first
     * place), or a downloaded file tagged from one of those. Never YouTube, JioSaavn, SoundCloud, a
     * cloud file, or a stream nobody named.
     */
    fun isCatalogOrigin(origin: String?): Boolean = when {
        origin == null -> false
        origin == "tidal" || origin == "qbdlx" || origin == ORIGIN_FILE -> true
        origin.startsWith("addon:") -> origin.length > "addon:".length
        else -> false
    }

    /** What to show for [row] while the audio heard is [catalog]'s, answered by [origin]. */
    fun shown(row: ShownDetails, catalog: CatalogDetails?, origin: String?): ShownDetails {
        if (catalog == null || !isCatalogOrigin(origin)) return row
        val title = catalog.title.trim()
        if (title.isEmpty()) return row
        return ShownDetails(
            title = title,
            artist = catalog.artist.trim().ifEmpty { row.artist },
            album = catalog.album?.trim()?.takeIf { it.isNotEmpty() } ?: row.album,
            art = catalog.coverArtUrl?.trim()?.takeIf { it.isNotEmpty() } ?: row.art,
        )
    }
}
