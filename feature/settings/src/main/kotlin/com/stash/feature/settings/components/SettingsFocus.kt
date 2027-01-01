package com.stash.feature.settings.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.runtime.withFrameNanos
import com.stash.core.ui.ambient.rememberReducedMotion
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Every setting a search result can land on. A row (or switch, or section) that is findable in Settings' search
 * carries `Modifier.settingsTarget(SettingsKey.X)`; its search entry names the same key, so tapping the result opens
 * the page scrolled to that row with a short highlight ([SettingsFocusRequest]).
 */
enum class SettingsKey {
    // Playback: song taps
    SONG_TAP_RADIO,
    // Playback
    STREAM_ON_CELLULAR, ONLINE_OR_OFFLINE, AUTOPLAY_RADIO, RADIO_START_AT_ONCE, RADIO_REACH, CROSSFADE, OTHER_APP_SOUND, HEADPHONE_RESUME, LYRICS,
    BATTERY_SAVER, LYRICS_RECHECK, LYRICS_TRANSLATE,
    // Audio & Quality
    BLUETOOTH_CODEC,
    LOSSLESS, STREAMING_ON_WIFI, STREAMING_ON_CELLULAR, SAVE_DATA, PREFER_TIDAL_AAC, PREFER_CLOUD_COPIES, PLAY_OWN_FILES, DOWNLOAD_QUALITY,
    FLAC_QUALITY, AUTO_FLAC_UPGRADE, TIDAL_AAC_FALLBACK, LOSSY_FALLBACK, YOUTUBE_QUALITY, HIRES_OUTPUT, TUNING, VOLUME_BOOST, LOUDNESS, STREAM_LOUDNESS,
    // Equalizer, Lossless sources, Add-ons
    EQUALIZER, LOSSLESS_SOURCES, TIDAL_APP, QOBUZ_ACCOUNT, SUPPORTER_OFFER, ADDONS, ADDONS_ORDER, ADDONS_LINK,
    // Accounts & Sync
    SPOTIFY, YOUTUBE_MUSIC, DISCORD, LASTFM, LISTENBRAINZ, SYNC_LIKES, YT_SYNC, CLOUD_STORAGE, GDRIVE_BACKUP,
    // Library & Storage
    DOWNLOAD_LOCATION, FOLDER_STRUCTURE, MOVE_LIBRARY, REORGANIZE, BACKUP, AUTO_BACKUP, SEND_TO_COMPUTER, DOWNLOAD_RECOMMENDATIONS,
    STASH_MIXES, STASH_BOT, QOBUZ_DISCOVERY, LIBRARY_HEALTH, LISTENING_HISTORY, RECORD_IN_MIXES, CLOUD_FOLDERS, STORAGE_USED, SHRINK_LIBRARY, CACHE_LIMIT,
    // Your Stash
    YOUR_STASH, WEB_LINK, YS_DEVICES, YS_HANDOFF, YS_MIRROR, YS_ACCOUNT_LIKES, YS_SEND_LIBRARY, YS_SUPPORTER, YS_COMING, YS_UNLINK,
    // Appearance and Home layout
    THEME, AMOLED, ALBUM_COLOURS, HOME_LAYOUT, HOME_SHOW_LIKED, MIX_ROTATION, UNPLAYED_MIXES_FIRST, SEARCH_BROWSE,
    UI_SCALE, AMBIENT_MOTION, COVER_ANIMATION, NAV_ORDER, OPEN_STASH_ON, LANGUAGE,
    // About & Help
    CHECK_UPDATES, DIAGNOSTICS, LATEST_CRASH, LICENSE, OPEN_SOURCE_NOTICES, ABOUT_STAR,
}

/**
 * The setting a search result asked for, until a page has scrolled to it. Set by the hub when a result is tapped,
 * read by the page that holds the row (by `settingsTarget`, and by a page that must open a collapsed section or
 * sheet first), and cleared by the hub the next time it is shown, so a key that no page showed never lingers.
 */
object SettingsFocusRequest {
    var pending: SettingsKey? by mutableStateOf(null)
        internal set

    fun request(key: SettingsKey?) {
        pending = key
    }

    fun clear() {
        pending = null
    }
}

/** What a settings page's scrolling column tells its rows: where the viewport is and how to scroll it. */
class SettingsFocusHost internal constructor(private val scroll: ScrollState) {
    internal var viewport: LayoutCoordinates? = null

    /** Scrolls so [target] sits a comfortable way down the viewport (a quarter of it), never past either end. */
    internal suspend fun reveal(target: LayoutCoordinates, animate: Boolean) {
        val vp = viewport ?: return
        if (!vp.isAttached || !target.isAttached) return
        val top = vp.localPositionOf(target, Offset.Zero).y
        val dest = revealScrollOffset(scroll.value, top, vp.size.height.toFloat(), scroll.maxValue)
        if (animate) scroll.animateScrollTo(dest, tween(380, easing = FastOutSlowInEasing)) else scroll.scrollTo(dest)
    }
}

/** The scroll offset that puts a row whose top is [rowTop] (in the viewport now) a quarter of [viewportHeight] down. */
internal fun revealScrollOffset(current: Int, rowTop: Float, viewportHeight: Float, max: Int): Int =
    (current + rowTop - viewportHeight * 0.25f).roundToInt().coerceIn(0, max)

internal val LocalSettingsFocusHost = staticCompositionLocalOf<SettingsFocusHost?> { null }

/** Makes [scroll]'s column a place settings rows can be scrolled to; apply [settingsViewport] to that column. */
@Composable
internal fun rememberSettingsFocusHost(scroll: ScrollState): SettingsFocusHost =
    remember(scroll) { SettingsFocusHost(scroll) }

/** Marks the scrolling column itself (before its `verticalScroll`) as the viewport. */
internal fun Modifier.settingsViewport(host: SettingsFocusHost): Modifier =
    onGloballyPositioned { host.viewport = it }

/** Provides [host] to [content]'s rows. */
@Composable
internal fun ProvideSettingsFocusHost(host: SettingsFocusHost, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalSettingsFocusHost provides host, content = content)
}

/**
 * Marks a row as the place [key] lives. When a search result asked for [key], the page scrolls the row into view and
 * the row's background pulses the accent once and fades. With the system's animations removed the scroll jumps and the
 * highlight just shows, still, for a moment. Does nothing when no one asked for it (every other visit to the page).
 * Used the same on a lazy or plain column: it only needs the page's [SettingsFocusHost].
 */
@Composable
fun Modifier.settingsTarget(key: SettingsKey): Modifier {
    val host = LocalSettingsFocusHost.current
    val reduced = rememberReducedMotion()
    val glow = remember { Animatable(0f) }
    var coords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val scope = rememberCoroutineScope()
    val wanted = SettingsFocusRequest.pending == key
    LaunchedEffect(wanted, coords != null, host) {
        val target = coords
        if (!wanted || target == null || host == null) return@LaunchedEffect
        // Two frames, so rows above that were still loading have their height before the offset is worked out.
        withFrameNanos { }
        withFrameNanos { }
        if (SettingsFocusRequest.pending != key) return@LaunchedEffect
        SettingsFocusRequest.clear()
        scope.launch {
            host.reveal(target, animate = !reduced)
            if (reduced) {
                glow.snapTo(1f)
                delay(1200)
                glow.snapTo(0f)
            } else {
                glow.animateTo(1f, tween(260))
                glow.animateTo(0f, tween(1300))
            }
        }
    }
    val accent = MaterialTheme.colorScheme.primary
    return this
        .onGloballyPositioned { coords = it }
        .drawBehind {
            val a = glow.value * 0.18f
            if (a > 0f) drawRect(accent.copy(alpha = a))
        }
}
