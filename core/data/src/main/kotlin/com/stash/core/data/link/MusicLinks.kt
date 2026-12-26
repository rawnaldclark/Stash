package com.stash.core.data.link

import java.net.URI
import java.net.URLDecoder

/** A Spotify, YouTube, Deezer or other music link a listener pasted or shared, as far as the link alone says what it is. */
sealed interface MusicLink {
    data class SoundCloud(val url: String) : MusicLink
    data class SpotifyPlaylist(val id: String) : MusicLink
    data class SpotifyAlbum(val id: String) : MusicLink
    data class SpotifyTrack(val id: String) : MusicLink

    /** A `spotify.link` / `spotify.app.link` short link: what it is shows once it is followed. */
    data class SpotifyShort(val url: String) : MusicLink

    /** A playlist (`PL…`), an album's own playlist (`OLAK5uy_…`), a radio (`RD…`) or a listener's mix. */
    data class YouTubePlaylist(val id: String) : MusicLink

    /** An album page (`browse/MPREb_…`). */
    data class YouTubeAlbum(val browseId: String) : MusicLink

    /** A Tidal album (`tidal.com/album/<id>`): opens on the album page. [trackId] is the song the link names, to scroll to. */
    data class TidalAlbum(val albumId: String, val trackId: String? = null) : MusicLink

    /** A Tidal song with no album in its link (`tidal.com/track/<id>`): its album is asked of the add-on. */
    data class TidalTrack(val trackId: String) : MusicLink

    /** A Tidal link of a kind that is not supported yet: [kind] is `playlist`, `artist`, `mix` or `video`. */
    data class TidalUnsupported(val kind: String) : MusicLink

    /** One song (`watch?v=`, `youtu.be/`, `/shorts/`); [listId] is the playlist it was opened from, when it names one worth importing. */
    data class YouTubeSong(val videoId: String, val listId: String?) : MusicLink

    /** A ListenBrainz playlist (`listenbrainz.org/playlist/<mbid>`): Weekly Jams, Weekly Exploration, or anyone's (issue #1113). */
    data class ListenBrainzPlaylist(val mbid: String) : MusicLink

    /** A public Deezer playlist (`deezer.com/playlist/<id>`), album or song. */
    data class DeezerPlaylist(val id: String) : MusicLink
    data class DeezerAlbum(val id: String) : MusicLink
    data class DeezerTrack(val id: String) : MusicLink

    /** A `link.deezer.com` short link, what Deezer's app shares: what it is shows once it is followed. */
    data class DeezerShort(val url: String) : MusicLink
}

/**
 * Finds a music link in pasted or shared text ("Check this out https://open.spotify.com/playlist/…?si=…"): the first URL in it
 * that is a Spotify playlist, album or track, a YouTube (Music) or Deezer playlist, album or song, or a ListenBrainz playlist. Pure, so it can be tested off-device.
 */
object MusicLinks {

    /** The first music link in [text], or null. */
    fun find(text: String?): MusicLink? = findUrl(text)?.let(::parse)

    /** The first music link in [text] as it is written there (a URL, or a `spotify:` URI), or null. */
    fun findUrl(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val t = text.take(MAX_TEXT)
        SPOTIFY_URI.find(t)?.let { return it.value }
        return URL.findAll(t).map { it.value.trimEnd('.', ',', ')', '!', '?', ';', ':') }.firstOrNull { parse(it) != null }
    }

    /** [url] (or a `spotify:` URI) as a music link, or null. */
    fun parse(url: String): MusicLink? {
        com.stash.data.soundcloud.SoundCloudLinks.parse(url)?.let { return MusicLink.SoundCloud(it.url) }
        SPOTIFY_URI.matchEntire(url.trim())?.let { m -> return spotify(m.groupValues[1], m.groupValues[2]) }
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return null
        if (uri.scheme?.lowercase() in setOf("http", "https") && uri.host?.lowercase() in TIDAL_HOSTS) {
            // A name@ or :port in front of the path is not a link Tidal gives out.
            if (uri.userInfo != null || uri.port != -1) return null
            return tidal(uri.rawPath.orEmpty().split('/').filter { it.isNotEmpty() })
        }
        val host = uri.host?.lowercase()?.removePrefix("www.")?.removePrefix("m.") ?: return null
        val segments = uri.rawPath.orEmpty().split('/').filter { it.isNotEmpty() }
        val query = queryOf(uri.rawQuery)
        return when (host) {
            "open.spotify.com", "play.spotify.com" -> {
                // `intl-de/` and `embed/` sit in front of the kind on some links.
                val rest = segments.dropWhile { it.startsWith("intl-") || it == "embed" }
                if (rest.size >= 2) spotify(rest[0], rest[1]) else null
            }
            "spotify.link", "spotify.app.link" -> if (segments.isNotEmpty()) MusicLink.SpotifyShort("https://$host${uri.rawPath}") else null
            "youtube.com", "music.youtube.com" -> youtube(segments, query)
            "youtu.be" -> segments.firstOrNull()?.takeIf { VIDEO_ID.matches(it) }?.let { MusicLink.YouTubeSong(it, importableList(query["list"])) }
            "listenbrainz.org", "beta.listenbrainz.org" -> listenBrainz(uri, segments)
            "deezer.com" -> deezer(segments)
            "link.deezer.com" -> if (segments.isNotEmpty()) MusicLink.DeezerShort("https://$host${uri.rawPath}") else null
            else -> null
        }
    }

    /**
     * A Tidal link's path ([segments], the query and fragment already gone with the URI's own path): a trailing `/u`, a
     * leading locale (`en`, `pt-br`) and a leading `/browse` are set aside, then `album/<id>` (or `album/<slug>/<id>`, the
     * id the last all-digit segment before any `track`), `album/<id>/track/<id>` and `track/<id>`. Playlists, artists, mixes and videos are
     * [MusicLink.TidalUnsupported]. An id is 1 to 10 digits with no leading zero; anything else is no link at all.
     */
    private fun tidal(segments: List<String>): MusicLink? {
        var s = segments
        if (s.lastOrNull() == "u") s = s.dropLast(1)
        if (s.firstOrNull()?.let { LOCALE.matches(it) } == true) s = s.drop(1)
        if (s.firstOrNull() == "browse") s = s.drop(1)
        val kind = s.firstOrNull() ?: return null
        val rest = s.drop(1)
        return when (kind) {
            "album" -> {
                // The album id is the last all-digit segment before any `track`: a slug may itself be digits ("1989").
                val trackAt = rest.indexOf("track").takeIf { it >= 0 } ?: rest.size
                val at = rest.subList(0, trackAt).indexOfLast { DIGITS.matches(it) }
                val albumId = rest.getOrNull(at)?.takeIf { TIDAL_ID.matches(it) } ?: return null
                val trackId = if (trackAt < rest.size) rest.getOrNull(trackAt + 1)?.takeIf { TIDAL_ID.matches(it) } else null
                MusicLink.TidalAlbum(albumId, trackId)
            }
            "track" -> rest.firstOrNull()?.takeIf { TIDAL_ID.matches(it) }?.let { MusicLink.TidalTrack(it) }
            "playlist", "artist", "mix", "video" -> if (rest.isNotEmpty()) MusicLink.TidalUnsupported(kind) else null
            else -> null
        }
    }

    /** `listenbrainz.org/playlist/<mbid>/` (the page's address, and the `identifier` of its JSPF export), over https only. */
    private fun listenBrainz(uri: URI, segments: List<String>): MusicLink? {
        if (uri.scheme?.lowercase() != "https" || uri.userInfo != null || uri.port != -1) return null
        if (segments.size != 2 || segments[0] != "playlist") return null
        return segments[1].takeIf { MBID.matches(it) }?.let { MusicLink.ListenBrainzPlaylist(it.lowercase()) }
    }

    /** `deezer.com/us/playlist/<id>`: a language or country may sit in front of the kind. */
    private fun deezer(segments: List<String>): MusicLink? {
        val s = if (segments.firstOrNull()?.let { LOCALE.matches(it) } == true) segments.drop(1) else segments
        val id = s.getOrNull(1)?.takeIf { DEEZER_ID.matches(it) } ?: return null
        return when (s[0]) {
            "playlist" -> MusicLink.DeezerPlaylist(id)
            "album" -> MusicLink.DeezerAlbum(id)
            "track" -> MusicLink.DeezerTrack(id)
            else -> null
        }
    }

    private fun spotify(kind: String, id: String): MusicLink? {
        if (!SPOTIFY_ID.matches(id)) return null
        return when (kind) {
            "playlist" -> MusicLink.SpotifyPlaylist(id)
            "album" -> MusicLink.SpotifyAlbum(id)
            "track" -> MusicLink.SpotifyTrack(id)
            else -> null
        }
    }

    private fun youtube(segments: List<String>, query: Map<String, String>): MusicLink? = when (segments.firstOrNull()) {
        "playlist" -> query["list"]?.takeIf { LIST_ID.matches(it) }?.let { MusicLink.YouTubePlaylist(it) }
        "watch" -> query["v"]?.takeIf { VIDEO_ID.matches(it) }?.let { MusicLink.YouTubeSong(it, importableList(query["list"])) }
        "shorts" -> segments.getOrNull(1)?.takeIf { VIDEO_ID.matches(it) }?.let { MusicLink.YouTubeSong(it, null) }
        "browse" -> segments.getOrNull(1)?.let { id ->
            when {
                id.startsWith("MPREb_") && LIST_ID.matches(id) -> MusicLink.YouTubeAlbum(id)
                id.startsWith("VL") && LIST_ID.matches(id.removePrefix("VL")) -> MusicLink.YouTubePlaylist(id.removePrefix("VL"))
                else -> null
            }
        }
        else -> null
    }

    /**
     * The playlist a song link was opened from, when it is one to offer importing: a playlist or an album. A radio (`RD…`,
     * YouTube's endless "Mix" behind most watch links) or the listener's own queue/likes (`LL`, `WL`) is not.
     */
    private fun importableList(list: String?): String? =
        list?.takeIf { LIST_ID.matches(it) && (it.startsWith("PL") || it.startsWith("OLAK5uy_")) }

    private fun queryOf(raw: String?): Map<String, String> =
        raw.orEmpty().split('&').mapNotNull { p ->
            val i = p.indexOf('=')
            if (i <= 0) null else p.substring(0, i) to runCatching { URLDecoder.decode(p.substring(i + 1), "UTF-8") }.getOrDefault("")
        }.toMap()

    private val TIDAL_HOSTS = setOf("tidal.com", "www.tidal.com", "listen.tidal.com")
    private val LOCALE = Regex("""[A-Za-z]{2}(-[A-Za-z]{2})?""")
    private val DIGITS = Regex("""[0-9]+""")
    private val TIDAL_ID = Regex("""[1-9][0-9]{0,9}""")
    private val DEEZER_ID = Regex("""[1-9][0-9]{0,18}""")
    private const val MAX_TEXT = 4_000
    private val URL = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)
    private val SPOTIFY_URI = Regex("""spotify:(playlist|album|track):([A-Za-z0-9]{22})""")
    private val SPOTIFY_ID = Regex("""[A-Za-z0-9]{22}""")
    private val VIDEO_ID = Regex("""[A-Za-z0-9_-]{11}""")
    private val LIST_ID = Regex("""[A-Za-z0-9_-]{2,64}""")
    private val MBID = Regex("""[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}""")
}
