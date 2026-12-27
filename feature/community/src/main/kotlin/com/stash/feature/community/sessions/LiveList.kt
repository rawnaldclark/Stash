package com.stash.feature.community.sessions

import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Podcasts
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.stash.core.model.community.LiveSession
import com.stash.core.model.community.Station
import com.stash.core.model.listen.SessionRecap
import com.stash.core.ui.components.personColor
import com.stash.feature.community.CoverArt
import com.stash.feature.community.ErrorCard
import com.stash.feature.community.Piece
import com.stash.feature.community.R
import com.stash.feature.community.RowCoverSize
import com.stash.feature.community.RowSkeleton
import com.stash.feature.community.SEP
import com.stash.feature.community.SentenceRow
import com.stash.feature.community.StateCard
import com.stash.feature.community.hereText
import com.stash.feature.community.sentenceOf
import com.stash.feature.community.words
import java.time.ZoneId
import java.util.Locale

/** What the Live list needs beside its sessions. */
internal class LiveListActions(
    val onTuneIn: (LiveSession) -> Unit,
    val onStation: (Station) -> Unit,
    val onYourStation: () -> Unit,
    /** Go live, or the booth while this phone is on the air. */
    val onGoLive: () -> Unit,
    val onRecap: (SessionRecap) -> Unit,
    val onRetry: () -> Unit,
)

/**
 * The Community page's Live list: who's on the air (the ones you follow first), your own station, the stations you
 * follow that are off the air, the ones that go live on their own soon, and the recaps this phone kept. A session's row
 * is the join; a station's opens its page.
 */
internal fun LazyListScope.liveList(
    state: SessionsViewModel.UiState,
    upcoming: List<Station>,
    recaps: List<SessionRecap>,
    now: Long,
    onAir: Boolean,
    actions: LiveListActions,
) {
    val gutter = Modifier.padding(horizontal = 20.dp)
    val ui = sessionsList(state)
    when (ui) {
        SessionsListUi.Loading -> items(SKELETON_ROWS) { RowSkeleton() }
        SessionsListUi.Failed -> item(key = "live_error") { ErrorCard(onRetry = actions.onRetry, modifier = gutter.padding(top = 8.dp)) }
        SessionsListUi.Off -> item(key = "live_off") {
            StateCard(
                icon = Icons.Rounded.CloudOff,
                title = stringResource(R.string.sessions_off_title),
                body = stringResource(R.string.sessions_off_body),
                action = null,
                onAction = null,
                modifier = gutter.padding(top = 8.dp),
            )
        }
        SessionsListUi.Empty -> item(key = "live_empty") {
            StateCard(
                icon = Icons.Rounded.Podcasts,
                title = stringResource(R.string.sessions_nobody_live),
                body = stringResource(R.string.sessions_empty_body),
                action = stringResource(if (onAir) R.string.sessions_on_air else R.string.sessions_go_live),
                onAction = actions.onGoLive,
                modifier = gutter.padding(top = 8.dp),
            )
        }
        is SessionsListUi.Ready -> {
            if (ui.following.isNotEmpty()) {
                item(key = "following_label") { ListLabel(stringResource(R.string.sessions_you_follow)) }
                items(ui.following, key = { "f" + it.station.id }) { SessionRow(it, state.tuningIn == it.station.id, onClick = { actions.onTuneIn(it) }) }
            }
            if (ui.everyone.isNotEmpty()) {
                // With none you follow on the air, the one list is simply who's live.
                item(key = "everyone_label") {
                    ListLabel(stringResource(if (ui.following.isEmpty()) R.string.sessions_live_now else R.string.sessions_everyone))
                }
                items(ui.everyone, key = { "e" + it.station.id }) { SessionRow(it, state.tuningIn == it.station.id, onClick = { actions.onTuneIn(it) }) }
            }
        }
    }
    if (ui == SessionsListUi.Loading || ui == SessionsListUi.Off) return

    // Yours, and the ones you follow that aren't on the air: their pages.
    val resting = state.following.filter { it.live == null && !it.mine }
    if (state.mine != null || resting.isNotEmpty()) {
        item(key = "stations_label") { ListLabel(stringResource(R.string.sessions_your_stations)) }
        state.mine?.let { mine ->
            item(key = "mine") { StationRow(mine, facts = stringResource(R.string.sessions_your_station), onClick = actions.onYourStation) }
        }
        items(resting, key = { "s" + it.id }) { station ->
            val next = onAirLabel(station.next, now, ZoneId.systemDefault(), currentLocale())
            StationRow(
                station,
                facts = next?.let { stringResource(R.string.station_next_on, it) } ?: stringResource(R.string.sessions_off_air),
                onClick = { actions.onStation(station) },
            )
        }
    }
    // Stations that go live on their own within a day, but for the ones above.
    val soon = upcoming.filter { u -> resting.none { it.id == u.id } }
    if (soon.isNotEmpty()) {
        item(key = "upcoming_label") { ListLabel(stringResource(R.string.sessions_upcoming)) }
        items(soon, key = { "u" + it.id }) { station ->
            StationRow(
                station,
                facts = station.next?.let { stringResource(R.string.sessions_upcoming_at, nextOnText(it.start, ZoneId.systemDefault(), currentLocale())) }.orEmpty(),
                onClick = { actions.onStation(station) },
            )
        }
    }
    // The recaps this phone kept (a week), to open again.
    if (recaps.isNotEmpty()) {
        item(key = "recent_label") { ListLabel(stringResource(R.string.sessions_recent)) }
        items(recaps, key = { "r" + it.id }) { recap -> RecapRow(recap, now, onClick = { actions.onRecap(recap) }) }
    }
}

@Composable
private fun currentLocale(): Locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()

/** A list's small label: "This week", "Live now". */
@Composable
internal fun ListLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onBackground,
        modifier = modifier.padding(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 6.dp).semantics { heading() },
    )
}

/**
 * One session on the air: the song's cover, "Jo is live, playing Let It Happen", the station and how many are there, and
 * its score. A tap is the join. A full one says Full and takes none.
 */
@Composable
private fun SessionRow(session: LiveSession, tuning: Boolean, onClick: () -> Unit) {
    val res = words()
    SentenceRow(
        lead = {
            Box(Modifier.size(RowCoverSize)) {
                CoverArt(listOfNotNull(session.track?.artUrl), Modifier.fillMaxSize(), corner = 8.dp)
                if (tuning) {
                    Box(Modifier.fillMaxSize().clip(MaterialTheme.shapes.small).background(Color.Black.copy(alpha = 0.5f)), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(22.dp), color = Color.White, strokeWidth = 2.dp)
                    }
                }
            }
        },
        pieces = res.sentenceOf(session),
        facts = listOf(session.station.name, if (session.full) stringResource(R.string.sessions_full) else res.hereText(session.listeners)).joinToString(SEP),
        live = true,
        clickLabel = stringResource(R.string.sessions_tune_in),
        onClick = onClick,
        enabled = !session.full,
        maxLines = 2,
        modifier = Modifier.listRow().alpha(if (session.full) 0.6f else 1f),
        trailing = { Score(session.station.score, Modifier.padding(end = 4.dp)) },
    )
}

/** A station that isn't on the air: its face, its name and when it's next on. */
@Composable
private fun StationRow(station: Station, facts: String, onClick: () -> Unit) {
    SentenceRow(
        lead = { Box(Modifier.width(RowCoverSize), contentAlignment = Alignment.Center) { StationFace(station, 46.dp) } },
        pieces = listOf(Piece(station.name, strong = true)),
        facts = facts,
        live = false,
        clickLabel = stringResource(R.string.sessions_open_station),
        onClick = onClick,
        modifier = Modifier.listRow(),
    )
}

/** One kept recap: the station (or "Your session"), and when it ended. */
@Composable
private fun RecapRow(recap: SessionRecap, now: Long, onClick: () -> Unit) {
    val title = when {
        recap.wasHost -> stringResource(R.string.sessions_recent_yours)
        else -> recap.stationName ?: recap.hostName ?: stringResource(R.string.sessions_recent_session)
    }
    val ended = DateUtils.getRelativeTimeSpanString(recap.endedAt, maxOf(now, recap.endedAt), DateUtils.MINUTE_IN_MILLIS).toString()
    SentenceRow(
        lead = null,
        pieces = listOf(Piece(title, strong = true)),
        facts = pluralStringResource(R.plurals.sessions_recent_songs, recap.songs, recap.songs, ended),
        live = false,
        clickLabel = null,
        onClick = onClick,
        modifier = Modifier.listRow(min = 56.dp),
    )
}

/** A list row's place: its ripple 8 dp in from the edge, its content on the page's 20 dp. */
internal fun Modifier.listRow(min: Dp = 74.dp): Modifier = padding(horizontal = 8.dp).heightIn(min = min)

/** A station's own face: its colour and its name's first letter. TalkBack has its name beside it. */
@Composable
internal fun StationFace(station: Station, size: Dp, modifier: Modifier = Modifier) {
    Box(modifier.size(size).clip(CircleShape).background(personColor(station.id)).clearAndSetSemantics { }, contentAlignment = Alignment.Center) {
        val letter = (size.value * 0.4f).sp
        Text(station.initial(), color = FaceInk, fontWeight = FontWeight.Bold, fontSize = letter, lineHeight = letter * 1.2f, maxLines = 1)
    }
}

/** Skeleton rows while the list loads. */
private const val SKELETON_ROWS = 5
