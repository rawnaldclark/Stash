package com.stash.feature.community.sessions

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.stash.core.model.community.Station
import com.stash.core.model.community.StationLive
import com.stash.core.model.share.ShareConfig
import com.stash.core.ui.ambient.AccentRoles
import com.stash.core.ui.ambient.rememberCoverRoles
import com.stash.core.ui.components.bottomChromePadding
import com.stash.core.ui.components.personColor
import com.stash.feature.community.CommunitySnackbar
import com.stash.feature.community.CoverStage
import com.stash.feature.community.ErrorCard
import com.stash.feature.community.Kicker
import com.stash.feature.community.LitSentence
import com.stash.feature.community.Piece
import com.stash.feature.community.R
import com.stash.feature.community.RowSkeleton
import com.stash.feature.community.SEP
import com.stash.feature.community.SentenceStyle
import com.stash.feature.community.StageButton
import com.stash.feature.community.StageTop
import com.stash.feature.community.StateCard
import com.stash.feature.community.hereText
import com.stash.feature.community.host
import com.stash.feature.community.liveSentence
import com.stash.feature.community.onCover
import com.stash.feature.community.sessionsNoteText
import com.stash.feature.community.stageHeight
import com.stash.feature.community.words
import java.time.ZoneId

/**
 * A station's page (Sessions step 2, redrawn 2026-12-26 as Front row's inside): where its `stashfm.app/s/…` link lands.
 * On the air, the cover of the song playing fills the top and the sentence says who's live and what's on, with Tune in.
 * Off the air it's the station's own colour, its name, and when it's next on if it keeps hours. Either way Follow, its
 * score, its vibe line, host and followers. A station that's gone, hidden, or asked for while Sessions is off says "This
 * station isn't available". Your own opens Your station from here.
 */
@Composable
fun StationScreen(
    onBack: () -> Unit,
    onOpenPlayer: () -> Unit,
    onYourStation: () -> Unit,
    viewModel: StationViewModel = hiltViewModel(),
    sessions: SessionsViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val sessionsState by sessions.state.collectAsStateWithLifecycle()
    // Back from the room, or from the background: whether it's still on the air.
    LifecycleResumeEffect(Unit) { viewModel.load(); onPauseOrDispose {} }
    CommunitySnackbar(message, viewModel::messageShown)
    CommunitySnackbar(sessionsNoteText(sessionsState.note), sessions::noteShown)
    FirstTuneIn(sessionsState.naming, onTuneIn = sessions::confirmName, onDismiss = sessions::cancelName)

    Box(Modifier.fillMaxSize()) {
        val gutter = Modifier.padding(horizontal = 20.dp)
        when (val s = state) {
            is StationViewModel.UiState.Loaded -> StationPage(
                station = s.station,
                live = s.live,
                tuning = sessionsState.tuningIn == s.station.id,
                onTuneIn = { sessions.tuneIn(s.station.copy(live = s.live), onOpenPlayer) },
                onFollow = viewModel::follow,
                onYourStation = onYourStation,
            )
            else -> Column(Modifier.fillMaxSize().statusBarsPadding().padding(top = 60.dp)) {
                when (s) {
                    StationViewModel.UiState.Failed -> ErrorCard(onRetry = viewModel::load, modifier = gutter)
                    StationViewModel.UiState.Unavailable -> StateCard(
                        icon = Icons.Rounded.CloudOff,
                        title = stringResource(R.string.station_unavailable),
                        body = stringResource(R.string.station_unavailable_body),
                        action = null,
                        onAction = null,
                        modifier = gutter,
                    )
                    else -> repeat(3) { RowSkeleton() }
                }
            }
        }
        StageButton(
            Icons.AutoMirrored.Filled.ArrowBack,
            stringResource(R.string.community_back),
            onBack,
            Modifier.statusBarsPadding().padding(horizontal = 6.dp, vertical = 4.dp),
        )
    }
}

@Composable
private fun StationPage(
    station: Station,
    live: StationLive?,
    tuning: Boolean,
    onTuneIn: () -> Unit,
    onFollow: () -> Unit,
    onYourStation: () -> Unit,
) {
    val res = words()
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val own = personColor(station.id)
    val cover = live?.track?.artUrl?.takeIf(ShareConfig::isAllowedCover)
    val roles = rememberCoverRoles(cover)
    BoxWithConstraints(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = bottomChromePadding(120.dp))) {
        val height = stageHeight(maxWidth, StageTop.BACK)
        val wordsAt = height * 0.68f
        val wordsAtPx = with(LocalDensity.current) { wordsAt.toPx() }
        CoverStage(cover, { wordsAtPx }, StageTop.BACK, own, Modifier.fillMaxWidth().height(height))
        // Without a song's cover, the station's own face on its own colour.
        if (cover == null) StationFace(station, 112.dp, Modifier.align(Alignment.TopCenter).padding(top = height * 0.26f))
        Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = wordsAt)) {
            Kicker(
                if (live != null) listOf(stringResource(R.string.sessions_live_now), res.hereText(live.listeners)).joinToString(SEP)
                else stringResource(R.string.station_off_air),
                live = live != null,
            )
            val says = if (live != null) res.liveSentence(station.host(), live.track?.title) else listOf(Piece(station.name, strong = true))
            LitSentence(
                says,
                Modifier.padding(top = 4.dp, bottom = 4.dp).semantics { heading() },
                style = SentenceStyle.copy(fontSize = 32.sp, lineHeight = 36.sp),
                maxLines = 4,
            )
            val next = onAirLabel(station.next, System.currentTimeMillis(), ZoneId.systemDefault(), LocalConfiguration.current.locales[0])
            Text(
                when {
                    live != null -> listOfNotNull(live.track?.artist?.takeIf { it.isNotBlank() }, station.name).joinToString(SEP)
                    next != null -> stringResource(R.string.station_next_on, next)
                    else -> stringResource(R.string.station_off_air_body)
                },
                style = MaterialTheme.typography.bodyMedium.onCover(),
                color = muted,
            )
            Spacer(Modifier.height(16.dp))
            StationGo(station, live, tuning, roles, onTuneIn, onFollow, onYourStation)

            if (live != null && live.crowd.isNotEmpty()) {
                Row(Modifier.padding(top = 20.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Faces(live.crowd, size = 30.dp)
                    Text(res.hereText(live.listeners), style = MaterialTheme.typography.bodyMedium, color = muted)
                }
            }
            station.vibe?.takeIf { it.isNotBlank() }?.let { vibe ->
                Text(
                    stringResource(R.string.sessions_vibe, vibe),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.padding(top = 20.dp),
                )
            }
            Text(
                listOfNotNull(
                    station.hostName?.takeIf { it.isNotBlank() }?.let { stringResource(R.string.station_hosted_by, it) },
                    pluralStringResource(R.plurals.station_followers, station.followers, station.followers),
                ).joinToString(SEP),
                style = MaterialTheme.typography.bodyMedium,
                color = muted,
                modifier = Modifier.padding(top = 14.dp),
            )
        }
    }
}

/** Tune in while it's on the air (the join, as a row's tap is; a full session waits), Follow, and its score. */
@Composable
private fun StationGo(
    station: Station,
    live: StationLive?,
    tuning: Boolean,
    roles: AccentRoles,
    onTuneIn: () -> Unit,
    onFollow: () -> Unit,
    onYourStation: () -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (live != null && !station.mine) {
            Button(
                onClick = onTuneIn,
                enabled = !live.full && !tuning,
                colors = ButtonDefaults.buttonColors(containerColor = roles.accent, contentColor = roles.onAccent),
                contentPadding = PaddingValues(start = 18.dp, end = 24.dp),
                shape = CircleShape,
                modifier = Modifier.height(48.dp),
            ) {
                if (tuning) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onBackground)
                else Icon(Icons.Rounded.Sensors, contentDescription = null, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(if (live.full) R.string.sessions_full else R.string.sessions_tune_in), style = MaterialTheme.typography.titleSmall)
            }
        }
        // Follow; your own station opens its page instead.
        OutlinedButton(
            onClick = if (station.mine) onYourStation else onFollow,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.onBackground.copy(alpha = if (station.following) 0.14f else 0.28f)),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onBackground),
            contentPadding = PaddingValues(horizontal = 20.dp),
            shape = CircleShape,
            modifier = Modifier.height(48.dp),
        ) {
            Text(
                stringResource(
                    when {
                        station.mine -> R.string.sessions_your_station
                        station.following -> R.string.sessions_following
                        else -> R.string.station_follow
                    },
                ),
                style = MaterialTheme.typography.titleSmall,
            )
        }
        Spacer(Modifier.weight(1f))
        Score(station.score)
    }
}
