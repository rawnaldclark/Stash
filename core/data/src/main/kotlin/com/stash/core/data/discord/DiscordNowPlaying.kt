package com.stash.core.data.discord

import com.stash.core.data.prefs.DiscordStatusLine
import com.stash.core.data.prefs.DiscordStatusOptions
import com.stash.core.data.prefs.DiscordStatusVerb

/** The song playing, as the Discord status needs it. Kept so a changed option can be shown without waiting for the next song. */
internal data class DiscordNowPlaying(
    val title: String,
    val artist: String,
    /** May be blank (not every source has it): the card's third line is then left out. */
    val album: String,
    val albumArtUrl: String?,
    /** When the song began and will end (Unix time, ms); null while its length isn't known yet. */
    val timestamps: DiscordActivity.Timestamps?,
)

/**
 * The song as a Discord activity, worded by [options].
 *
 * The short status is `status_display_type`: which of the activity's lines Discord puts after "Listening to". With
 * the default options it is left out, so the activity is exactly what Stash always sent. An artist that isn't known
 * can't be shown there, so the song stands in for it.
 *
 * There is no option for a custom status (type 4): Discord lets an app set only playing, listening, watching and
 * competing. A custom status belongs to the account's own settings.
 */
internal fun DiscordNowPlaying.toActivity(options: DiscordStatusOptions): DiscordActivity = DiscordActivity(
    applicationId = DiscordRpcConfig.CLIENT_ID,
    name = options.title.ifBlank { DEFAULT_NAME },
    platform = "android",
    type = when (options.verb) {
        DiscordStatusVerb.LISTENING -> DiscordActivityType.Listening
        DiscordStatusVerb.PLAYING -> DiscordActivityType.Playing
    }.value,
    statusDisplayType = when (options.line) {
        DiscordStatusLine.TITLE -> null
        DiscordStatusLine.SONG -> DiscordStatusDisplayType.Details
        DiscordStatusLine.ARTIST ->
            if (artist.isBlank()) DiscordStatusDisplayType.Details else DiscordStatusDisplayType.State
    }?.value,
    details = title,
    state = artist,
    assets = DiscordActivity.Assets(
        largeImage = albumArtUrl ?: FALLBACK_ICON_URL,
        largeText = album.takeIf { it.isNotBlank() },
    ),
    timestamps = timestamps,
)

private const val DEFAULT_NAME = "Stash"
private const val FALLBACK_ICON_URL =
    "https://raw.githubusercontent.com/rawnaldclark/Stash/refs/heads/master/app/src/main/res/drawable/ic_launcher_foreground.png"
