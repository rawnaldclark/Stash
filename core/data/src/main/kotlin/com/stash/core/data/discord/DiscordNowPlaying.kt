package com.stash.core.data.discord

/*
 * The song playing, as the card on the listener's Discord profile. The same card the desktop app shows
 * (stash-desktop, crates/stashd/src/discord.rs), so Stash reads the same wherever it plays:
 *
 *   Listening to Santeria            the song, also the short status in the member list
 *   Santeria
 *   Sublime
 *   Sublime · on Stash               the album, and always that it plays in Stash
 *   [ Listen on Stash ]              to stashfm.app (Discord shows a card's button to everyone but its owner)
 *
 * with Stash's mark on the cover's corner. There is nothing to set: what the card says about Stash is Stash's.
 */

/** Stash's mark: on a cover's corner, and the picture of a song whose cover Discord can't fetch. */
internal const val STASH_MARK = "https://play.stashfm.app/icons/icon-512.png"
private const val STASH = "Stash"
private const val ON_STASH = "on Stash"
private const val SITE = "https://stashfm.app"
private const val SITE_WORDS = "Listen on Stash"

/** Discord takes 2 to 128 characters a line, and refuses long picture addresses. */
private const val LINE_MIN = 2
private const val LINE_MAX = 128
private const val IMAGE_URL_MAX = 300

/** Discord shows this one as nothing: it fills out a title of a single character. */
private const val BLANK = "\u2800"

/**
 * @param album may be blank (not every source has it): the third line then says "on Stash" alone.
 * @param albumArtUrl the cover's address on the web, or null for a song that has none.
 * @param timestamps null while the song's length isn't known yet.
 */
internal fun nowPlayingActivity(
    title: String,
    artist: String,
    album: String,
    albumArtUrl: String?,
    timestamps: DiscordActivity.Timestamps?,
): DiscordActivity {
    val song = line(title)
    // Discord fetches the picture itself: only an address anyone can open, and one it takes.
    val cover = albumArtUrl?.takeIf { it.startsWith("https://", ignoreCase = true) && it.length <= IMAGE_URL_MAX }
    return DiscordActivity(
        applicationId = DiscordRpcConfig.CLIENT_ID,
        name = song,
        platform = "android",
        type = DiscordActivityType.Listening.value,
        statusDisplayType = STATUS_IS_THE_SONG,
        details = song,
        state = artist.takeIf { it.isNotBlank() }?.let(::line),
        assets = DiscordActivity.Assets(
            largeImage = cover ?: STASH_MARK,
            largeText = thirdLine(album),
            // Without a cover the mark is the picture itself.
            smallImage = STASH_MARK.takeIf { cover != null },
            smallText = STASH.takeIf { cover != null },
        ),
        timestamps = timestamps,
        buttons = listOf(SITE_WORDS),
        metadata = DiscordActivity.Metadata(buttonUrls = listOf(SITE)),
    )
}

/** Which line the short status takes: 2 is `details`, the song. */
private const val STATUS_IS_THE_SONG = 2

/**
 * The ways to say this song, best first, for a Discord that refuses one: as it is, then without the button, then with only
 * the fields Stash always sent (the card's top line and the short status say "Listening to Stash").
 */
internal fun DiscordActivity.wordings(): List<DiscordActivity> {
    val noButton = copy(buttons = null, metadata = null)
    return listOf(this, noButton, noButton.copy(name = STASH, statusDisplayType = null)).distinct()
}

/** The album and "on Stash", or "on Stash" alone. A long album's name is cut, never "on Stash". */
private fun thirdLine(album: String): String {
    val name = album.trim()
    if (name.isEmpty()) return ON_STASH
    val tail = " · $ON_STASH"
    return name.cutTo(LINE_MAX - tail.length) + tail
}

private fun line(words: String): String = words.trim().cutTo(LINE_MAX).let { if (it.length < LINE_MIN) it + BLANK else it }

/** At most [max] characters, the last one "…" when some were cut. Never half an emoji. */
private fun String.cutTo(max: Int): String {
    if (length <= max) return this
    val end = if (this[max - 2].isHighSurrogate()) max - 2 else max - 1
    return substring(0, end).trimEnd() + "…"
}
