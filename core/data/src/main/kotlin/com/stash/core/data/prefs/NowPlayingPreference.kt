package com.stash.core.data.prefs

import android.content.Context
import androidx.datastore.core.DataMigration
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.stash.core.model.CoverTransition
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.nowPlayingDataStore by preferencesDataStore(
    name = "now_playing_preference",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
    produceMigrations = { listOf(DiscogsWithoutServer()) },
)

private val discogsArtKey = booleanPreferencesKey("discogs_art")
private val discogsArtOnSinceKey = longPreferencesKey("discogs_art_on_since")

/**
 * A phone that comes from 0.9.130, the one version with no server to ask Discogs through: with Discogs art on, it noted
 * that Discogs had turned Stash away and stored what the archive alone gave. Neither says anything about Discogs, so the
 * note goes, and those albums are asked again as they play. Without this, Discogs art would read as on and do nothing for
 * them for up to 30 days.
 */
internal class DiscogsWithoutServer(private val now: () -> Long = System::currentTimeMillis) : DataMigration<Preferences> {
    private val noted = longPreferencesKey("discogs_refused_at")

    override suspend fun shouldMigrate(currentData: Preferences): Boolean = noted in currentData

    override suspend fun migrate(currentData: Preferences): Preferences = currentData.toMutablePreferences().apply {
        remove(noted)
        this[discogsArtOnSinceKey] = now()
    }.toPreferences()

    override suspend fun cleanUp() = Unit
}

/** How Now Playing's ambient moves (Settings > Appearance > Ambient style). */
enum class AmbientStyle {
    /** The default: the web player's soft orbs. */
    SOFT_GLOW,

    /** The app's original ambient. */
    CLASSIC,
}

/** Where Now Playing's title and artist sit (Settings > Appearance > Title alignment). */
enum class NpTitleAlign {
    CENTER,
    START,
    ;

    companion object {
        /** At the leading edge, as the owner set Now Playing up (2026-10-26). */
        val DEFAULT = START
    }
}

/**
 * What sits beside Now Playing's title, opposite the like heart (Settings > Appearance > Button
 * beside the title): the sleep timer (the default), nothing, or one of Now Playing's actions.
 */
enum class TitleButton(val action: NowPlayingAction?) {
    SLEEP_TIMER(null),
    NONE(null),
    LYRICS(NowPlayingAction.LYRICS),
    QUEUE(NowPlayingAction.QUEUE),
    RADIO(NowPlayingAction.RADIO),
    PLAYBACK_SPEED(NowPlayingAction.PLAYBACK_SPEED),
    SAVE_TO_PLAYLIST(NowPlayingAction.SAVE_TO_PLAYLIST),
    SHARE(NowPlayingAction.SHARE),
    DOWNLOAD(NowPlayingAction.DOWNLOAD),
    VIEW_ALBUM(NowPlayingAction.VIEW_ALBUM),
}

/** What full art melts into under the controls (Settings > Appearance > Full art blend). */
enum class FullArtBlend {
    /** The page itself, blurred. */
    BLURRED,

    /** A color from the page's bottom edge, darkened. */
    SOLID,
    ;

    companion object {
        /** A solid color, as the owner set Now Playing up (2026-10-26). */
        val DEFAULT = SOLID
    }
}

/** How fast full art's pages pan across what their crop hides (Settings > Appearance > Full art pan). */
enum class FullArtPan(val dpPerSecond: Float) {
    OFF(0f),
    SLOW(8f),

    /** As approved on the mockup (2026-10-26). */
    NORMAL(16f),
    FAST(28f),
    ;

    companion object {
        /** Slow, as the owner set Now Playing up (2026-10-26). */
        val DEFAULT = SLOW
    }
}

@Singleton
class NowPlayingPreference @Inject constructor(@ApplicationContext private val context: Context) {
    private val ambientAnimationKey = booleanPreferencesKey("ambient_animation_enabled")
    val ambientAnimationEnabled = context.nowPlayingDataStore.data.map { it[ambientAnimationKey] ?: true }

    suspend fun setAmbientAnimationEnabled(enabled: Boolean) {
        context.nowPlayingDataStore.edit { it[ambientAnimationKey] = enabled }
    }

    private val cycleAlbumArtKey = booleanPreferencesKey("cycle_album_art")

    /**
     * Settings > Appearance > Cycle album art: Now Playing's art turns slowly through the album's
     * back and inside pages, when it has them. On unless turned off.
     */
    val cycleAlbumArt = context.nowPlayingDataStore.data.map { it[cycleAlbumArtKey] ?: true }

    suspend fun setCycleAlbumArt(enabled: Boolean) {
        context.nowPlayingDataStore.edit { it[cycleAlbumArtKey] = enabled }
    }

    private val fullArtKey = booleanPreferencesKey("full_art")

    /**
     * Now Playing's full art layout: the art across the whole width and down behind the controls,
     * the album's pages taking turns as the song plays (the toggle in its top row). Kept, so Now
     * Playing opens as it was left. On unless turned off: the layout the owner set Now Playing up
     * with (2026-10-26).
     */
    val fullArt = context.nowPlayingDataStore.data.map { it[fullArtKey] ?: true }

    suspend fun setFullArt(on: Boolean) {
        context.nowPlayingDataStore.edit { it[fullArtKey] = on }
    }

    /**
     * Turns [fullArt] over in one DataStore edit, which reads and writes together: two quick taps are
     * two flips (each used to read the same not-yet-updated value and write the same answer).
     */
    suspend fun toggleFullArt() {
        context.nowPlayingDataStore.edit { it[fullArtKey] = !(it[fullArtKey] ?: true) }
    }

    private val titleAlignKey = stringPreferencesKey("title_align")

    /** Unset or unknown reads as [NpTitleAlign.DEFAULT]. */
    val titleAlign = context.nowPlayingDataStore.data.map { prefs ->
        prefs[titleAlignKey]?.let { name -> NpTitleAlign.entries.firstOrNull { it.name == name } } ?: NpTitleAlign.DEFAULT
    }

    suspend fun setTitleAlign(align: NpTitleAlign) {
        context.nowPlayingDataStore.edit { it[titleAlignKey] = align.name }
    }

    private val titleButtonKey = stringPreferencesKey("title_button")

    /** Unset or unknown reads as [TitleButton.SLEEP_TIMER], the button Now Playing always had. */
    val titleButton = context.nowPlayingDataStore.data.map { prefs ->
        prefs[titleButtonKey]?.let { name -> TitleButton.entries.firstOrNull { it.name == name } } ?: TitleButton.SLEEP_TIMER
    }

    suspend fun setTitleButton(button: TitleButton) {
        context.nowPlayingDataStore.edit { it[titleButtonKey] = button.name }
    }

    private val fullArtBlendKey = stringPreferencesKey("full_art_blend")

    /** Unset or unknown reads as [FullArtBlend.DEFAULT]. */
    val fullArtBlend = context.nowPlayingDataStore.data.map { prefs ->
        prefs[fullArtBlendKey]?.let { name -> FullArtBlend.entries.firstOrNull { it.name == name } } ?: FullArtBlend.DEFAULT
    }

    suspend fun setFullArtBlend(blend: FullArtBlend) {
        context.nowPlayingDataStore.edit { it[fullArtBlendKey] = blend.name }
    }

    /**
     * Settings > Appearance > Discogs art: Discogs fills in the back covers and inside pages the
     * Cover Art Archive lacks. Its images are its users' photos and scans, some of them poor, so
     * it can be turned off for the archive's alone. On unless turned off.
     */
    val discogsArt = context.nowPlayingDataStore.data.map { it[discogsArtKey] ?: true }

    /** When Discogs art was last turned on (0: never turned off): answers from before are asked again. */
    val discogsArtOnSince = context.nowPlayingDataStore.data.map { it[discogsArtOnSinceKey] ?: 0L }

    suspend fun setDiscogsArt(on: Boolean) {
        context.nowPlayingDataStore.edit {
            it[discogsArtKey] = on
            if (on) {
                it[discogsArtOnSinceKey] = System.currentTimeMillis()
                // Asking for it again is reason enough to try Discogs now, even if it turned Stash away a while ago.
                it.remove(discogsRefusedAtKey)
            }
        }
    }

    // Not "discogs_refused_at", which 0.9.130 wrote ([DiscogsWithoutServer]).
    private val discogsRefusedAtKey = longPreferencesKey("discogs_turned_away_at")

    /** When Discogs last turned Stash away (0: it answers). Not a setting: the back cover lookup's own note. */
    val discogsRefusedAt = context.nowPlayingDataStore.data.map { it[discogsRefusedAtKey] ?: 0L }

    suspend fun discogsRefused(at: Long) {
        context.nowPlayingDataStore.edit { it[discogsRefusedAtKey] = at }
    }

    /** Discogs answers again: the albums looked up without it are asked again, as when it is turned on. */
    suspend fun discogsAnswered(at: Long) {
        context.nowPlayingDataStore.edit {
            it.remove(discogsRefusedAtKey)
            it[discogsArtOnSinceKey] = at
        }
    }

    private val fullArtZoomKey = floatPreferencesKey("full_art_zoom")

    /**
     * How close full art shows the album (Settings > Appearance > Full art zoom): a square cover is
     * this many screen widths across. 1.0 fits the whole cover across the screen; more crops it,
     * and the pan shows what the crop hides.
     */
    val fullArtZoom = context.nowPlayingDataStore.data.map {
        (it[fullArtZoomKey] ?: FULL_ART_ZOOM_DEFAULT).coerceIn(FULL_ART_ZOOM_MIN, FULL_ART_ZOOM_MAX)
    }

    suspend fun setFullArtZoom(zoom: Float) {
        context.nowPlayingDataStore.edit { it[fullArtZoomKey] = zoom.coerceIn(FULL_ART_ZOOM_MIN, FULL_ART_ZOOM_MAX) }
    }

    private val coverTransitionKey = stringPreferencesKey("cover_transition")

    /** Settings > Appearance > Cover animation: how a new song's cover takes over. Null is off, as unset or unknown. */
    val coverTransition = context.nowPlayingDataStore.data.map { CoverTransition.named(it[coverTransitionKey]) }

    suspend fun setCoverTransition(transition: CoverTransition?) {
        context.nowPlayingDataStore.edit {
            if (transition == null) it.remove(coverTransitionKey) else it[coverTransitionKey] = transition.name
        }
    }

    private val fullArtPanKey = stringPreferencesKey("full_art_pan")

    /** Unset or unknown reads as [FullArtPan.DEFAULT]. */
    val fullArtPan = context.nowPlayingDataStore.data.map { prefs ->
        prefs[fullArtPanKey]?.let { name -> FullArtPan.entries.firstOrNull { it.name == name } } ?: FullArtPan.DEFAULT
    }

    suspend fun setFullArtPan(pan: FullArtPan) {
        context.nowPlayingDataStore.edit { it[fullArtPanKey] = pan.name }
    }

    companion object {
        const val FULL_ART_ZOOM_MIN = 1f
        const val FULL_ART_ZOOM_MAX = 2f

        /** The whole cover, no crop: the owner's pick after living with 1.1 (2026-10-31). */
        const val FULL_ART_ZOOM_DEFAULT = 1f
    }

    private val ambientStyleKey = stringPreferencesKey("ambient_style")

    /** Unset or unknown reads as [AmbientStyle.SOFT_GLOW], so existing installs get the default. */
    val ambientStyle = context.nowPlayingDataStore.data.map { prefs ->
        prefs[ambientStyleKey]?.let { name -> AmbientStyle.entries.firstOrNull { it.name == name } }
            ?: AmbientStyle.SOFT_GLOW
    }

    suspend fun setAmbientStyle(style: AmbientStyle) {
        context.nowPlayingDataStore.edit { it[ambientStyleKey] = style.name }
    }

    private val pinnedActionsKey = stringSetPreferencesKey("pinned_actions")

    /**
     * The actions pinned to Now Playing's top row (edited from the ⋮ menu). Unset reads as
     * [NowPlayingAction.DefaultPins]; an empty set is kept as empty (the user unpinned all).
     * Unknown names are ignored, see [NowPlayingAction.parsePins].
     */
    val pinnedActions = context.nowPlayingDataStore.data.map { prefs ->
        NowPlayingAction.parsePins(prefs[pinnedActionsKey])
    }

    suspend fun setPinnedActions(pins: Set<NowPlayingAction>) {
        context.nowPlayingDataStore.edit { it[pinnedActionsKey] = pins.mapTo(HashSet()) { a -> a.name } }
    }

    /**
     * Pins or unpins [action] in one DataStore transaction: the read, the
     * [NowPlayingAction.togglePin] rule (with its [NowPlayingAction.MAX_PINS] cap) and the
     * write happen inside a single edit, which DataStore serialises. Two quick taps therefore
     * both land, rather than the second overwriting the first from a stale read, and the cap
     * holds in storage whatever the UI believed. Returns false when the row was full.
     */
    suspend fun togglePin(action: NowPlayingAction): Boolean {
        var changed = false
        context.nowPlayingDataStore.edit { prefs ->
            val next = NowPlayingAction.togglePin(NowPlayingAction.parsePins(prefs[pinnedActionsKey]), action)
            if (next != null) {
                prefs[pinnedActionsKey] = next.mapTo(HashSet()) { a -> a.name }
                changed = true
            }
        }
        return changed
    }

    /** Back to Radio · ⋮ · Queue (and to whatever a later release makes the default). */
    suspend fun resetPinnedActions() {
        context.nowPlayingDataStore.edit { it.remove(pinnedActionsKey) }
    }
}
