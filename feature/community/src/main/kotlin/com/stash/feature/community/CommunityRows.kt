package com.stash.feature.community

import android.content.res.Resources
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.stash.core.model.community.CommunityPost
import com.stash.core.model.community.LiveSession
import com.stash.core.model.share.ShareConfig
import com.stash.core.ui.components.LocalAppSnackbar
import com.stash.core.ui.theme.StashTheme

/** Between the facts on one line: "Playlist · 42 songs". */
internal const val SEP = " · "

/** The resources Community's words come from, read in composition (and again when the configuration changes). */
@Composable
@ReadOnlyComposable
internal fun words(): Resources {
    LocalConfiguration.current
    return LocalContext.current.resources
}

/** [age] as a list shows it ("3d"), or spelled out ([long]: "3 days ago") for TalkBack and a post's page. */
internal fun Resources.ageText(age: Age, long: Boolean = false): String = when (age) {
    Age.JustNow -> getString(R.string.community_age_just_now)
    is Age.Minutes ->
        if (long) getQuantityString(R.plurals.community_age_minutes, age.n, age.n) else getString(R.string.community_age_minutes_short, age.n)
    is Age.Hours ->
        if (long) getQuantityString(R.plurals.community_age_hours, age.n, age.n) else getString(R.string.community_age_hours_short, age.n)
    is Age.Days ->
        if (long) getQuantityString(R.plurals.community_age_days, age.n, age.n) else getString(R.string.community_age_days_short, age.n)
}

/** What the post is: "Playlist · 42 songs", "Mix · 34 songs", or a song's "Song · Death Plus". */
internal fun Resources.postFacts(post: CommunityPost): String {
    val what = if (post.kind == "song") post.artist.orEmpty() else getQuantityString(R.plurals.community_songs, post.count, post.count)
    return listOf(getString(kindLabel(post.kind)), what).filter { it.isNotBlank() }.joinToString(SEP)
}

/** A post as a sentence: "Maya made Late night drive", "Sam posted Climb", and yours as "You made" and "You posted". */
internal fun Resources.sentenceOf(post: CommunityPost): List<Piece> {
    val song = post.kind == "song"
    return if (post.mine) {
        sentence(getString(if (song) R.string.community_you_posted else R.string.community_you_made), post.title)
    } else {
        sentence(getString(if (song) R.string.community_who_posted else R.string.community_who_made), post.name, post.title)
    }
}

/** A station on the air as a sentence: "Jo is live, playing Let It Happen", or "Jo is live" between songs. */
internal fun Resources.liveSentence(who: String, song: String?): List<Piece> =
    if (!song.isNullOrBlank()) sentence(getString(R.string.community_live_playing), who, song) else sentence(getString(R.string.community_live), who)

internal fun Resources.sentenceOf(session: LiveSession): List<Piece> = liveSentence(session.station.host(), session.track?.title)

internal fun Resources.sentenceOf(item: FrontItem): List<Piece> = when (item) {
    is FrontItem.Post -> sentenceOf(item.post)
    is FrontItem.Live -> sentenceOf(item.session)
}

/** Under a sentence: "Playlist · 42 songs", a song's artist, or a session's "Tame Impala · 14 here". */
internal fun Resources.factsOf(item: FrontItem): String = when (item) {
    is FrontItem.Post -> if (item.post.kind == "song") item.post.artist.orEmpty() else postFacts(item.post)
    is FrontItem.Live -> listOfNotNull(item.session.track?.artist?.takeIf { it.isNotBlank() }, hereText(item.session.listeners)).joinToString(SEP)
}

/** How many are there with the host: "14 here", or "Just the host". */
internal fun Resources.hereText(listeners: Int): String =
    if (listeners <= 0) getString(R.string.sessions_just_host) else getQuantityString(R.plurals.community_here, listeners, listeners)

/** A playlist's length: "5 min", "1 h", "2 h 11 min"; null when no song says how long it is. */
internal fun Resources.postLength(minutes: Long): String? = when {
    minutes <= 0 -> null
    minutes < 60 -> getString(R.string.community_length_minutes, minutes.toInt())
    minutes % 60 == 0L -> getString(R.string.community_length_hours, (minutes / 60).toInt())
    else -> getString(R.string.community_length_hours_minutes, (minutes / 60).toInt(), (minutes % 60).toInt())
}

/** A post's page: "Playlist · 42 songs · 2 h 11 min", "Mix · 34 songs", or a song's artist (spec 2026-09-26 §3). */
internal fun Resources.postHeadline(post: CommunityPost): String {
    if (post.kind == "song") return post.track?.artist ?: post.artist.orEmpty()
    return listOfNotNull(postFacts(post), postLength(post.lengthMinutes())).joinToString(SEP)
}

/**
 * When it went up: "3d". On Yours ([ownList]) also how long it has left: "3d · Leaves in 26 days".
 */
internal fun Resources.whenLine(post: CommunityPost, now: Long, ownList: Boolean = false): String {
    val left = daysLeft(post.expiresAt, now)
    val leaves = when {
        !ownList || left == null -> null
        left == 0 -> getString(R.string.community_leaves_today)
        else -> getQuantityString(R.plurals.community_leaves_in, left, left)
    }
    return listOfNotNull(ageText(ageOf(post.createdAt, now)), leaves).joinToString(SEP)
}

/**
 * One cover, or a 2×2 mosaic when there are four (spec 2026-09-26 §3). Only cover-host links are ever loaded.
 * The note sits underneath, so it shows while a cover loads or when its link is dead.
 */
@Composable
internal fun CoverArt(urls: List<String>, modifier: Modifier = Modifier, corner: Dp = 6.dp) {
    val safe = urls.filter(ShareConfig::isAllowedCover)
    Box(
        modifier.clip(RoundedCornerShape(corner)).background(StashTheme.extendedColors.glassBackground),
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Default.MusicNote, contentDescription = null, tint = StashTheme.extendedColors.textTertiary)
        when {
            safe.size >= 4 -> Column(Modifier.fillMaxSize()) {
                for (pair in safe.take(4).chunked(2)) Row(Modifier.fillMaxWidth().weight(1f)) {
                    for (url in pair) AsyncImage(url, null, Modifier.weight(1f).fillMaxHeight(), contentScale = ContentScale.Crop)
                }
            }
            safe.isNotEmpty() -> AsyncImage(safe.first(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
    }
}

/** A list row's cover: big enough to tell posts apart at a glance. */
internal val RowCoverSize = 58.dp

/** [note]'s line, for [CommunitySnackbar]. */
@Composable
internal fun voteNoteText(note: VoteNote?): String? = when (note) {
    VoteNote.LISTEN_FIRST -> stringResource(R.string.community_listen_first_note)
    VoteNote.TRY_AGAIN -> stringResource(R.string.community_vote_try_again)
    null -> null
}

/**
 * Shows [message] once on the app's snackbar (above the bottom chrome), then clears it. Outside the scaffold
 * (a preview) it falls back to a toast. The snackbar shows from the scaffold's scope, so clearing the message
 * (which restarts this effect) never cuts it short.
 */
@Composable
internal fun CommunitySnackbar(message: String?, onShown: () -> Unit) {
    val snackbar = LocalAppSnackbar.current
    val context = LocalContext.current
    val shown by rememberUpdatedState(onShown)
    LaunchedEffect(message) {
        if (message == null) return@LaunchedEffect
        if (snackbar != null) snackbar.show(message) else Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        shown()
    }
}
