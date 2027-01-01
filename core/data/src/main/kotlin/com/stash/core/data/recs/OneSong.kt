package com.stash.core.data.recs

import com.stash.core.common.TrackCanonical
import com.stash.core.common.VersionWords

/**
 * One song as a mix counts it: its radio edit, remaster, single version or live take is the same song, so a mix holds one of
 * them. A remix is another track, and may stand beside the original or another remix.
 *
 * [SongKey] can't say that. It reads "Song (Radio Edit)" as "Song" but not "Song - Radio Edit", the way Spotify writes it, and it
 * takes "Song (X Remix)" for "Song". Its words can't change: stored rows and the blocklist are keyed by them.
 *
 * A song has a key for every artist it is credited to, and two are one song when they share a key: Last.fm's "Stardust" is
 * Spotify's "Stardust, Alan Braxe, Benjamin Diamond". Without a version or a second artist a key is the song's [SongKey].
 */
object OneSong {
    private val BRACKETED = Regex("""[(\[]([^)\]]*)[)\]]""")
    private val DASH = Regex("""\s+[-\x{2013}\x{2014}]\s+""")
    private val CREDIT = Regex("""\s*\b(?:feat\.?|ft\.?|featuring)\s+""")

    /** What a part behind a dash has to say to be a version ("- 2011 Remaster"), beside [VersionWords]. Another ("- Part 2") is the title's. */
    private val VERSION = Regex("""\b(?:re-?master(?:ed)?|versions?|edit|edition|mono|stereo|single|explicit|clean|extended|original|bonus track|official|lyrics?|visuali[sz]er|deluxe|take \d+)\b""")

    /** A version nothing sets apart from the title: "Song Radio Edit", "Song 2011 Remaster". */
    private val BARE = Regex("""\s(?:(?:radio|single|album|extended|original)\s(?:edit|version|mix)|(?:\d{4}\s)?(?:digital(?:ly)?\s)?remaster(?:ed)?(?:\s\d{4})?)$""")

    /** Words that make another track of a song, whoever did it, and the two that do only with a name: "Radio Edit" is a version, "Todd Terje Edit" a remix. */
    private val REMIX = Regex("""\b(?:(remix(?:ed)?|re-?edit|rework(?:ed)?|refix|bootleg|flip|vip|mash-?up)|mix|edit)\b""")
    private val WORD = Regex("""[\p{L}\p{N}]+""")

    /** What a mix or an edit is called when it is nobody's: the length, the format, the use it was cut for. */
    private val NOBODYS = setOf(
        "a", "the", "and", "new", "radio", "single", "album", "original", "extended", "club", "dance", "main", "full", "length", "long", "short", "video", "tv",
        "film", "movie", "vocal", "dub", "stereo", "mono", "lp", "ep", "inch", "us", "uk", "clean", "explicit", "dirty", "remastered", "remaster", "digital",
        "digitally", "official", "audio", "version", "deluxe", "edition", "bonus", "track", "live", "acoustic", "instrumental", "demo", "sped", "up", "slowed",
        "reverb", "final", "alternate", "alternative", "early", "rough", "special",
    )

    /** The song's keys. None when it has no title or no artist: such songs can't be told apart. */
    fun keys(artist: String, title: String): List<String> {
        val stored = TrackCanonical.title(title).ifEmpty { title.trim().lowercase() }
        val bare = BRACKETED.replace(title, " ").trim().lowercase()
        val parts = BRACKETED.findAll(title).flatMap { DASH.split(it.groupValues[1].trim().lowercase()) }.toList() + behindDash(bare)
        return keys(TrackCanonical.artist(artist), stored, parts)
    }

    /** The keys of a song the library has the [SongKey] of. What stood in brackets is not in it, so "Song (X Remix)" is "Song" here. */
    fun keysOfStored(key: String): List<String> {
        val title = key.substringAfter('|')
        return keys(key.substringBefore('|'), title, behindDash(title))
    }

    /**
     * Whether a song is one of [known], in this version or another: [SongKey]s, with [keysOfStored] of each. A song [known] has by its
     * stored words alone may be a remix there, so a remix in brackets counts as known with the original.
     */
    fun isKnown(known: Set<String>, artist: String, title: String): Boolean =
        SongKey.of(artist, title) in known || keys(artist, title).any { it in known }

    /** Lets each song in once, the first version of it that comes. */
    class Once {
        private val keys = HashSet<String>()

        fun has(artist: String, title: String): Boolean = keys(artist, title).any { it in keys }

        /** False: it was in already. A song without a key always goes in. */
        fun add(artist: String, title: String): Boolean {
            val its = keys(artist, title)
            if (its.any { it in keys }) return false
            keys += its
            return true
        }

        fun forget(artist: String, title: String) {
            keys -= keys(artist, title).toSet()
        }
    }

    private fun behindDash(title: String): List<String> = if (dashed(title)) DASH.split(title).drop(1) else emptyList()

    private fun dashed(title: String) = title.any { it == '-' || it == '\u2013' || it == '\u2014' }

    /** [artist] and [title] as they are stored; [parts]: what the whole title says in brackets and behind a dash. */
    private fun keys(artist: String, title: String, parts: List<String>): List<String> {
        val artists = artist.split(", ").flatMap { CREDIT.split(it) }.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        val song = song(title, artists)
        if (song.isEmpty()) return emptyList()
        val remixes = parts.flatMapTo(sortedSetOf()) { remixes(it) }
        val key = if (remixes.isEmpty()) song else song + "#" + remixes.joinToString("+")
        return artists.map { "$it|$key" }
    }

    /** The title without its versions, and without the artist some uploads start with ("Stardust - Song"). */
    private fun song(title: String, artists: List<String>): String {
        var song = title
        if (dashed(title)) {
            val said = DASH.split(title)
            val head = if (said.size > 1 && said[0] in artists && !isVersion(said[1])) 1 else 0
            song = (listOf(said[head]) + said.drop(head + 1).filterNot { isVersion(it) }).joinToString(" - ")
        }
        return BARE.replace(song, "").ifBlank { title }.trim()
    }

    private fun isVersion(part: String) = VERSION.containsMatchIn(part) || REMIX.containsMatchIn(part) || VersionWords.of(part).isNotEmpty()

    /** Whose remixes [part] names: "Bob Sinclar Extended Remix" is "bob sinclar"; one that names nobody is "remix". */
    private fun remixes(part: String): List<String> {
        if (CREDIT.matchesAt(part, 0)) return emptyList()
        var from = 0
        return REMIX.findAll(part).mapNotNull { said ->
            val by = WORD.findAll(part.substring(from, said.range.first)).map { it.value }.filterNot { it in NOBODYS || it.all(Char::isDigit) }.joinToString(" ")
            from = said.range.last + 1
            by.ifEmpty { if (said.groupValues[1].isEmpty()) null else "remix" }
        }.toList()
    }
}
