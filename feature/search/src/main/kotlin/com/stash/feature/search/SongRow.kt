package com.stash.feature.search

import com.stash.core.ui.components.buttons.IconButton
import com.stash.core.ui.components.isTv
import com.stash.core.ui.components.tvFocusRing
import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PlaylistAdd
import androidx.compose.material.icons.filled.PlaylistAddCheck
import androidx.compose.material.icons.filled.PlaylistPlay
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.stash.core.ui.components.tvInnerButtons
import com.stash.core.ui.components.tvOkKeys
import com.stash.core.ui.theme.StashTheme
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Person
import androidx.compose.ui.res.stringResource
import com.stash.core.model.MusicPageQuery
import com.stash.core.ui.components.LocalMusicPages
import com.stash.core.ui.components.MusicPageLinks

/** What a row says (and a screen reader announces) when it is the song a Tidal link named. */
internal const val FROM_YOUR_LINK = "From your link"

/**
 * A row is the now-playing row iff it has a non-blank videoId equal to the player's
 * current youtubeId. Blank-videoId (Qobuz-native) rows never match — their videoId
 * is "", so they can't collide with a real playing id.
 */
fun isRowPlaying(rowVideoId: String, currentPlayingYoutubeId: String?): Boolean =
    rowVideoId.isNotBlank() && rowVideoId == currentPlayingYoutubeId

/**
 * Canonical tap-to-play song row for Search results, artist "Popular", and album
 * tracklists — the SAME composable everywhere (no fork). The whole row is the play
 * affordance: tapping it plays the track (full stream when Online, 30s preview when
 * Offline), and tapping it again while a preview plays stops it (inheriting the old
 * ▶/⏹ toggle). Download stays a one-tap control on the row.
 *
 * The download control cycles through three visual states:
 *  - Default: download arrow icon (tappable)
 *  - Downloading: circular progress indicator
 *  - Downloaded: green checkmark icon
 *
 * The outer Row is tagged `"SongRow"` so a Compose UI test can lock the non-fork.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SongRow(
    item: SearchResultItem,
    isDownloading: Boolean,
    isDownloaded: Boolean,
    isPreviewLoading: Boolean,
    isPreviewPlaying: Boolean,
    onPlay: () -> Unit,
    onStopPreview: () -> Unit,
    onDownload: () -> Unit,
    modifier: Modifier = Modifier,
    /**
     * v0.9.17: Track is queued under WAITING_FOR_LOSSLESS — lossless source
     * was unavailable AND the user has yt-dlp fallback off. Renders an
     * outlined-clock icon in the download slot to distinguish from a hard
     * Failed state. Defaults to `false` so the param is backward compatible
     * for callers (PopularTracksSection, AlbumDiscoveryScreen) that haven't
     * threaded the new state yet.
     */
    isWaitingForLossless: Boolean = false,
    /**
     * v0.9.x extract-coalescing: this row's track is currently being resolved
     * for streaming (lossless URL fetch / YT fallback). Reuses the existing
     * preview-button spinner branch so the user sees instant feedback the
     * moment they tap. Defaults to `false` for back-compat with callers that
     * don't thread the resolving state yet.
     */
    isResolving: Boolean = false,
    onPlayNext: () -> Unit = {},
    onAddToQueue: () -> Unit = {},
    onAddToPlaylist: () -> Unit = {},
    onStartRadio: () -> Unit = {},
    /** The row is on its album's page: its menu offers no View Album (see [SearchTrackMenu]). */
    onAlbumPage: Boolean = false,
    /** The row is on this artist's page: its menu offers View Artist only for another act's song. */
    onArtistPage: String? = null,
    /** True when this row's track is the one currently playing — renders the
     *  accent tint + equalizer glyph. See [isRowPlaying]. */
    isPlaying: Boolean = false,
    /** Whether the one-tap download control shows. False for Qobuz-native album
     *  tracks (no videoId → no download-by-id in Phase 1). */
    downloadSupported: Boolean = true,
    /** The song's place on its album ("3"), shown before the art; null on every other list. */
    trackNumber: Int? = null,
    /** The song a pasted or shared Tidal link named: tinted, labelled "From your link" and announced so. */
    fromLink: Boolean = false,
) {
    val extendedColors = StashTheme.extendedColors
    // Dim the art behind the loading spinner / stop glyph so it reads clearly.
    val scrim = MaterialTheme.colorScheme.scrim.copy(alpha = 0.55f)
    // Now-playing rows get a subtle primary wash so the active track stands out.
    val rowBackground = if (isPlaying) {
        MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
    } else if (fromLink) {
        MaterialTheme.colorScheme.secondary.copy(alpha = 0.14f)
    } else {
        extendedColors.glassBackground
    }
    val menu = remember { mutableStateOf(false) }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .testTag("SongRow")
            .then(
                if (fromLink) {
                    Modifier.semantics { stateDescription = FROM_YOUR_LINK }
                } else {
                    Modifier
                },
            )
            .clip(RoundedCornerShape(12.dp))
            .background(rowBackground)
            // Whole row = play affordance. Tapping while a 30s preview plays stops it
            // (inherits the old ▶/⏹ button toggle) so a running preview is never
            // orphaned. The download button + ⋮ below consume their own taps.
            .tvInnerButtons()
            .tvFocusRing(RoundedCornerShape(12.dp))
            // Holding a row opens its menu on a TV, where nothing taps the dots at its end.
            .combinedClickable(onLongClick = if (isTv()) ({ menu.value = true }) else null) {
                if (isPreviewPlaying) onStopPreview() else onPlay()
            }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (trackNumber != null) {
            androidx.compose.material3.Text(
                text = trackNumber.toString(),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                modifier = Modifier.widthIn(min = 26.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
        }
        // Album art or fallback music note, with a spinner (resolving/loading) or a
        // stop hint (preview playing) overlaid so the row-tap state is visible now
        // that the standalone ▶ button is gone.
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(extendedColors.elevatedSurface),
            contentAlignment = Alignment.Center,
        ) {
            if (item.thumbnailUrl != null) {
                AsyncImage(
                    model = item.thumbnailUrl,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            } else {
                Icon(
                    imageVector = Icons.Default.MusicNote,
                    contentDescription = null,
                    modifier = Modifier.size(24.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
            when {
                isPreviewLoading || isResolving -> Box(
                    modifier = Modifier.fillMaxSize().background(scrim),
                    contentAlignment = Alignment.Center,
                ) {
                    // White on the dark scrim (onPrimary is near-black on the dark themes now).
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                        color = androidx.compose.ui.graphics.Color.White,
                    )
                }
                isPreviewPlaying -> Box(
                    modifier = Modifier.fillMaxSize().background(scrim),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Default.Stop,
                        contentDescription = "Stop preview",
                        tint = androidx.compose.ui.graphics.Color.White,
                    )
                }
            }
        }

        Spacer(modifier = Modifier.width(12.dp))

        // Title and artist column -- takes up remaining space
        Column(
            modifier = Modifier.weight(1f),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (isPlaying) {
                    Icon(
                        imageVector = Icons.Default.GraphicEq,
                        contentDescription = "Now playing",
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                }
                // Playing (or previewing) also reads in weight, not only colour: with nothing playing the
                // accent is near-white, as the title already is.
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (isPlaying || isPreviewPlaying) androidx.compose.ui.text.font.FontWeight.SemiBold else null,
                    color = if (isPlaying) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = item.artist,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (fromLink) {
                // A cue that is not colour alone: the words, in the secondary text style.
                Text(
                    text = FROM_YOUR_LINK,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.secondary,
                    // The row already announces it as its state: said once, not twice.
                    modifier = Modifier.clearAndSetSemantics {},
                )
            }
        }

        Spacer(modifier = Modifier.width(8.dp))

        // Duration label. Flat YouTube Music search rows carry no length, so an
        // unknown (0) duration shows nothing rather than a false "0:00".
        if (item.durationSeconds > 0) {
            Text(
                text = formatDuration(item.durationSeconds),
                style = MaterialTheme.typography.bodySmall,
                color = extendedColors.textTertiary,
            )

            Spacer(modifier = Modifier.width(8.dp))
        }

        // Download action button (hidden where download-by-id isn't supported).
        if (downloadSupported) {
        Box(
            modifier = Modifier.size(40.dp),
            contentAlignment = Alignment.Center,
        ) {
            when {
                isDownloaded -> {
                    Icon(
                        imageVector = Icons.Default.CheckCircle,
                        contentDescription = "Downloaded",
                        modifier = Modifier.size(24.dp),
                        tint = extendedColors.success,
                    )
                }
                isDownloading -> {
                    CircularProgressIndicator(
                        modifier = Modifier.size(24.dp),
                        strokeWidth = 2.5.dp,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                isWaitingForLossless -> {
                    // v0.9.17: deferred — lossless unavailable, fallback off.
                    // Outlined clock signals "queued for retry," distinct from
                    // the red Failed treatment. Tint with onSurfaceVariant so
                    // it reads as informational rather than alerting.
                    Icon(
                        imageVector = Icons.Outlined.Schedule,
                        contentDescription = "Waiting to download",
                        modifier = Modifier.size(24.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                else -> {
                    IconButton(onClick = onDownload) {
                        Icon(
                            imageVector = Icons.Default.Download,
                            contentDescription = "Download",
                            modifier = Modifier.size(24.dp),
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }
        }
        }

        // Overflow menu — shared with the Top-result card so both stay in sync.
        SearchTrackMenu(
            onPlayNext = onPlayNext,
            onAddToQueue = onAddToQueue,
            onAddToPlaylist = onAddToPlaylist,
            onStartRadio = onStartRadio,
            page = item.toPageQuery(),
            onAlbumPage = onAlbumPage,
            onArtistPage = onArtistPage,
            open = menu,
        )
    }
}

/**
 * The per-track ⋮ overflow menu shared by [SongRow] and the Top-result card, so
 * every search track surface offers the same actions (the promise was broken
 * when the Top-result card had no menu at all).
 *
 * [page]: the song as View Album and View Artist look it up (the app's [LocalMusicPages]); null offers neither. Each
 * shows only for a song that names one, and not on that album's page ([onAlbumPage]) or that artist's ([onArtistPage]).
 */
@Composable
fun SearchTrackMenu(
    onPlayNext: () -> Unit,
    onAddToQueue: () -> Unit,
    onAddToPlaylist: () -> Unit,
    onStartRadio: () -> Unit,
    modifier: Modifier = Modifier,
    page: MusicPageQuery? = null,
    onAlbumPage: Boolean = false,
    onArtistPage: String? = null,
    /** Whether the menu shows: the row opens it too (held with a TV's remote). */
    open: MutableState<Boolean> = remember { mutableStateOf(false) },
) {
    Box(modifier) {
        val role = com.stash.core.ui.components.LocalListenTogetherRole.current
        val musicPages = LocalMusicPages.current
        var menuOpen by open
        IconButton(onClick = { menuOpen = true }, modifier = Modifier.size(40.dp)) {
            Icon(
                imageVector = Icons.Default.MoreVert,
                contentDescription = "More actions",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }, modifier = Modifier.tvOkKeys()) {
            DropdownMenuItem(
                text = { Text(com.stash.core.ui.components.playNextLabel(role, "Play next")) },
                leadingIcon = { Icon(Icons.Default.PlaylistPlay, contentDescription = null) },
                onClick = { menuOpen = false; onPlayNext() },
            )
            if (role.canQueue) {
                DropdownMenuItem(
                    text = { Text("Add to queue") },
                    leadingIcon = { Icon(Icons.Default.PlaylistAdd, contentDescription = null) },
                    onClick = { menuOpen = false; onAddToQueue() },
                )
            }
            DropdownMenuItem(
                text = { Text("Add to playlist") },
                leadingIcon = { Icon(Icons.Default.PlaylistAddCheck, contentDescription = null) },
                onClick = { menuOpen = false; onAddToPlaylist() },
            )
            if (role == com.stash.core.ui.components.ListenTogetherRole.NONE) {
                DropdownMenuItem(
                    text = { Text("Start radio") },
                    leadingIcon = { Icon(com.stash.core.ui.icons.RadioSignal.Icon, contentDescription = null) },
                    onClick = { menuOpen = false; onStartRadio() },
                )
            }
            if (musicPages != null && page != null && MusicPageLinks.showAlbum(page, onAlbumPage, looksUp = musicPages.looksUp)) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.search_track_view_album)) },
                    leadingIcon = { Icon(Icons.Default.Album, contentDescription = null) },
                    onClick = { menuOpen = false; musicPages.viewAlbum(page) },
                )
            }
            if (musicPages != null && page != null && MusicPageLinks.showArtist(page, onArtistPage)) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.search_track_view_artist)) },
                    leadingIcon = { Icon(Icons.Default.Person, contentDescription = null) },
                    onClick = { menuOpen = false; musicPages.viewArtist(page) },
                )
            }
        }
    }
}

/**
 * Formats a duration in seconds to "m:ss" or "h:mm:ss" display string.
 *
 * Internal to the search package so both [SongRow] and any
 * callers that surface a row can share a single formatter.
 */
internal fun formatDuration(seconds: Double): String {
    val totalSeconds = seconds.toLong()
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val secs = totalSeconds % 60
    return if (hours > 0) {
        "%d:%02d:%02d".format(hours, minutes, secs)
    } else {
        "%d:%02d".format(minutes, secs)
    }
}
