package com.stash.data.download.lossless

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.stash.core.data.db.dao.DownloadQueueDao
import com.stash.core.model.DownloadMode
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** DataStore for lossless-source preferences (play order, min quality, etc). */
private val Context.losslessDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "lossless_source_preferences",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)

/**
 * Persists user preferences for the lossless-source resolver chain:
 *
 *  - The play order (which source both chains ask first, second, etc.), read through `PlayOrder`
 *  - Minimum quality threshold (skip sources whose stated format is lower)
 *
 * Per-source enable/disable lives on the [LosslessSource] implementation
 * itself (typically gated on whether the user has provided required
 * credentials or a configured URL template), except the Tidal rung and the
 * default add-ons, which Settings › Add-ons can switch off ([playOrderOff]).
 *
 * The order is stored as a comma-joined string of keys: it survives across
 * app versions, tolerates unknown keys (the chains skip them), and keeps the
 * schema trivially debuggable.
 */
@Singleton
class LosslessSourcePreferences @Inject constructor(
    @ApplicationContext private val context: Context,
    private val downloadQueueDao: DownloadQueueDao,
) {
    // The play order (add-ons phase 4 §2.8): the saved order's keys, and the rows switched off.
    private val playOrderKey = stringPreferencesKey("play_order")
    private val playOrderOffKey = stringPreferencesKey("play_order_off")
    private val minQualityKey = stringPreferencesKey("min_quality")
    private val enabledKey = booleanPreferencesKey("enabled")
    private val bitchordEndpointKey = stringPreferencesKey("bitchord_endpoint")
    private val bitchordAccessTokenKey = stringPreferencesKey("bitchord_access_token")
    private val bannerDismissedKey = booleanPreferencesKey("home_banner_dismissed")
    private val losslessOfflineDismissedKey = booleanPreferencesKey("lossless_offline_dismissed")
    private val qualityTierKey = stringPreferencesKey("lossless_quality_tier")
    // Shrink my library's "New downloads too" for the two levels that are no quality tier, and since when.
    private val smallerDownloadsKey = stringPreferencesKey("smaller_downloads")
    private val smallerSinceKey = longPreferencesKey("smaller_downloads_since")
    private val youtubeFallbackKey = booleanPreferencesKey("youtube_fallback_enabled")
    private val tidalAacFallbackKey = booleanPreferencesKey("tidal_aac_fallback")
    private val downloadModeKey = stringPreferencesKey("download_mode")
    // Retained only so [purgeRetiredSourceKeys] can delete them from existing
    // installs; the antra, arcod and squid.wtf sources and the custom endpoint were removed.
    private val antraSessionKey = stringPreferencesKey("antra_session_cookie")
    private val antraCfClearanceKey = stringPreferencesKey("antra_cf_clearance_cookie")
    private val antraUsernameKey = stringPreferencesKey("antra_username")
    private val arcodRescueDismissedKey = booleanPreferencesKey("arcod_rescue_dismissed")
    // The custom relay endpoint, retired with the shared Qobuz relay (2026-11).
    private val customLosslessEndpointKey = stringPreferencesKey("custom_lossless_endpoint")
    // The squid.wtf captcha cookie and when it was set, retired with squid.wtf (2026-11).
    private val squidCaptchaCookieKey = stringPreferencesKey("squid_wtf_captcha_verified_at")
    private val squidCaptchaSetAtKey = longPreferencesKey("squid_wtf_captcha_set_at_ms")
    // The priority list no screen ever wrote, replaced by the play order (add-ons phase 4 §2.8).
    private val retiredPriorityKey = stringPreferencesKey("priority_order")

    /**
     * Master switch for the lossless-source pipeline. When false, the
     * download path skips the registry entirely and goes straight to
     * yt-dlp — same behaviour as before the lossless feature shipped.
     *
     * Defaults to true (v0.9.8+): fresh installs land lossless-ready;
     * existing v0.9.7 users who explicitly toggled it off keep their
     * saved value (DataStore preserves explicit writes). Users who
     * never opened the toggle pick up the new default.
     *
     * The toggle lives on this preferences class (rather than its own
     * DataStore) so all lossless-related settings stay in one place
     * and the schema can evolve together.
     *
     * Deduped, and caught so a read error cannot terminate the chain: this feeds
     * two of Home's banner combines, and a DataStore IOException that killed the
     * flow would leave Home stuck in `isLoading` forever.
     *
     * The catch fails OPEN — `emit(true)`, the same default the `map` documents
     * above. Deliberate: failing to `false` would switch lossless off for a
     * paying user on one transient IOException. (Contrast [bitchordEndpoint]
     * and the dismissal flags below, whose defaults happen to be the closed ones.)
     * Note `catch {}` COMPLETES the flow: after an error these emit their fallback
     * once and never re-emit for the process lifetime.
     */
    val enabled: Flow<Boolean> = context.losslessDataStore.data.map { prefs ->
        prefs[enabledKey] ?: true
    }.distinctUntilChanged().catch { emit(true) }

    suspend fun enabledNow(): Boolean = enabled.first()

    /**
     * The OLD place of the user's own Tidal server: the Custom Tidal server field kept its base
     * here in plain text (https, normalised by [normaliseEndpoint]; BitChord's
     * `https://host/<ACCESS_TOKEN>` form kept its path). Add-ons phase 4 §2.10 moves it into the
     * sealed add-on store ([com.stash.data.download.lossless.tidal.OwnTidalServerMigration]), and
     * nothing writes it any more. Read only by that move and by
     * [com.stash.data.download.lossless.tidal.OwnTidalServer], which falls back to it until the
     * move has happened. Deduped and fail-closed.
     */
    val bitchordEndpoint: Flow<String?> = context.losslessDataStore.data.map { prefs ->
        prefs[bitchordEndpointKey]?.takeIf { it.isNotBlank() }
    }.distinctUntilChanged().catch { emit(null) }

    suspend fun bitchordEndpointNow(): String? = bitchordEndpoint.first()

    /**
     * The OLD place of that server's `ACCESS_TOKEN` (sent as `X-Access-Token`), as for
     * [bitchordEndpoint]. A secret: never logged, never in the diagnostics bundle, never in a
     * backup (`DatabaseBackupManager` drops it on export and on import).
     */
    val bitchordAccessToken: Flow<String?> = context.losslessDataStore.data.map { prefs ->
        prefs[bitchordAccessTokenKey]?.takeIf { it.isNotBlank() }
    }.distinctUntilChanged().catch { emit(null) }

    suspend fun bitchordAccessTokenNow(): String? = bitchordAccessToken.first()

    /** Deletes both old keys in one edit: after the move, or when the user removes their server. */
    suspend fun clearBitchordServer() {
        context.losslessDataStore.edit { prefs ->
            prefs.remove(bitchordEndpointKey)
            prefs.remove(bitchordAccessTokenKey)
        }
    }

    /**
     * The Lossless switch, which now governs STREAMING only: downloads follow [downloadMode].
     * The download mode is pinned first, in the same edit, so turning lossless streaming
     * off or on never changes what a download saves (a user who never had a stored mode
     * would otherwise have it follow this switch through [legacyDownloadMode]). It no longer
     * releases waiting downloads: they wait under the download mode, which this doesn't touch.
     */
    suspend fun setEnabled(value: Boolean) {
        context.losslessDataStore.edit { prefs ->
            if (prefs[downloadModeKey] == null) prefs[downloadModeKey] = legacyDownloadMode(prefs).name
            prefs[enabledKey] = value
        }
    }

    /**
     * What a download saves: Lossless, AAC 320 or Opus ([DownloadMode]). One setting for every
     * download path; streaming keeps [enabled].
     *
     * Before this setting, the Lossless switch decided downloads too: on = FLAC first, off = the
     * lossy chain. Until a mode is stored it reads from that switch ([legacyDownloadMode]), and
     * [migrateDownloadMode] stores it once at app start, so an existing user's downloads carry
     * on as they were.
     */
    val downloadMode: Flow<DownloadMode> = context.losslessDataStore.data.map { prefs ->
        DownloadMode.fromName(prefs[downloadModeKey]) ?: legacyDownloadMode(prefs)
    }.distinctUntilChanged().catch { emit(DownloadMode.LOSSLESS) }

    suspend fun downloadModeNow(): DownloadMode = downloadMode.first()

    suspend fun setDownloadMode(mode: DownloadMode) {
        context.losslessDataStore.edit { prefs -> prefs[downloadModeKey] = mode.name }
    }

    /**
     * Stores the download mode the old Lossless switch implied (on = [DownloadMode.LOSSLESS],
     * off = [DownloadMode.OPUS]) when none is stored yet. Once, silently; a no-op afterwards.
     * Returns the stored mode.
     */
    suspend fun migrateDownloadMode(): DownloadMode {
        var mode = DownloadMode.LOSSLESS
        context.losslessDataStore.edit { prefs ->
            val stored = DownloadMode.fromName(prefs[downloadModeKey])
            mode = stored ?: legacyDownloadMode(prefs).also { prefs[downloadModeKey] = it.name }
        }
        return mode
    }

    /** The mode the old Lossless switch meant for downloads: on (the default) = Lossless, off = Opus. */
    private fun legacyDownloadMode(prefs: Preferences): DownloadMode =
        if (prefs[enabledKey] ?: true) DownloadMode.LOSSLESS else DownloadMode.OPUS

    /** Tests only: write keys as an older build stored them, bypassing today's setters. No app code may call it. */
    @androidx.annotation.VisibleForTesting
    internal suspend fun writeRawForTest(block: (androidx.datastore.preferences.core.MutablePreferences) -> Unit) {
        context.losslessDataStore.edit { block(it) }
    }

    /**
     * When the lossless registry can't serve a track, whether to fall
     * through to the yt-dlp pipeline (m4a / Opus) instead of deferring
     * the download. Defaults to `false` (v0.9.17+) — strict FLAC is the
     * new contract.
     *
     * Existing v0.9.16 users who flip this to true match the previous
     * silent-fallback behaviour exactly; the legacy yt-dlp tier picker
     * (MAX/BEST/HIGH/NORMAL/LOW) governs the fallback's quality.
     */
    /**
     * Tidal's 320 kbps AAC when a song has no lossless version, for streaming and
     * downloads. Default ON; OFF keeps Tidal FLAC-only.
     */
    val tidalAacFallback: Flow<Boolean> = context.losslessDataStore.data.map { prefs ->
        prefs[tidalAacFallbackKey] ?: true
    }

    suspend fun tidalAacFallbackNow(): Boolean = tidalAacFallback.first()

    suspend fun setTidalAacFallback(value: Boolean) {
        context.losslessDataStore.edit { prefs -> prefs[tidalAacFallbackKey] = value }
    }

    val youtubeFallbackEnabled: Flow<Boolean> = context.losslessDataStore.data.map { prefs ->
        prefs[youtubeFallbackKey] ?: false
    }

    suspend fun youtubeFallbackEnabledNow(): Boolean = youtubeFallbackEnabled.first()

    suspend fun setYoutubeFallbackEnabled(value: Boolean) {
        context.losslessDataStore.edit { prefs -> prefs[youtubeFallbackKey] = value }
        // Enabling YouTube fallback means deferred rows can now be
        // satisfied via the legacy yt-dlp pipeline — release them back
        // to PENDING. Disabling fallback is a no-op for the queue.
        if (value) downloadQueueDao.requeueWaitingForLossless()
    }

    /**
     * One-shot cleanup for removed sources: deletes the harvested antra.hoshi.cfd
     * session cookie, cf_clearance cookie and username, arcod's retired banner
     * flag, the retired custom relay endpoint, the squid.wtf captcha cookie
     * with its timestamp and the priority list the play order replaced, so no
     * stale login state or dead setting lingers on disk. Called once at startup (see StashApplication).
     * No-op when the keys are absent.
     */
    suspend fun purgeRetiredSourceKeys() {
        context.losslessDataStore.edit { prefs ->
            prefs.remove(antraSessionKey)
            prefs.remove(antraCfClearanceKey)
            prefs.remove(antraUsernameKey)
            prefs.remove(arcodRescueDismissedKey)
            prefs.remove(customLosslessEndpointKey)
            prefs.remove(squidCaptchaCookieKey)
            prefs.remove(squidCaptchaSetAtKey)
            prefs.remove(retiredPriorityKey)
        }
    }

    /**
     * Whether the user has dismissed the "Try lossless audio" Home
     * banner. Once dismissed, the banner never shows again — same
     * forever-dismissed semantics as `LastFmSessionPreference.bannerDismissed`.
     *
     * Defaults to false. Only read by [com.stash.feature.home.HomeViewModel];
     * Settings has no UI for un-dismissing. Deduped and fail-closed for the
     * same reason as [enabled] — it feeds Home's banner combine.
     */
    val bannerDismissed: Flow<Boolean> = context.losslessDataStore.data.map { prefs ->
        prefs[bannerDismissedKey] ?: false
    }.distinctUntilChanged().catch { emit(false) }

    suspend fun setBannerDismissed(dismissed: Boolean) {
        context.losslessDataStore.edit { prefs -> prefs[bannerDismissedKey] = dismissed }
    }

    /**
     * Whether the user has dismissed the "No lossless right now" Home banner.
     * Forever-dismissed. Deduped and fail-closed for the same reason as [enabled].
     */
    val losslessOfflineDismissed: Flow<Boolean> = context.losslessDataStore.data.map { prefs ->
        prefs[losslessOfflineDismissedKey] ?: false
    }.distinctUntilChanged().catch { emit(false) }

    suspend fun setLosslessOfflineDismissed(dismissed: Boolean) {
        context.losslessDataStore.edit { prefs -> prefs[losslessOfflineDismissedKey] = dismissed }
    }

    /**
     * User-selected lossless quality tier. Default behaviour:
     *   - Fresh installs (no `enabled` key written) → [LosslessQualityTier.HI_RES]
     *     (sensible-storage middle ground; ~70 MB / 4 min vs MAX's ~140 MB).
     *   - v0.9.8+ users with `enabled` explicitly true → [LosslessQualityTier.MAX]
     *     (matches v0.9.10 historical behaviour for users who opted in).
     *   - v0.9.8+ users with `enabled` explicitly false → [LosslessQualityTier.HI_RES]
     *     (they're not downloading lossless anyway; sensible default if they
     *     later flip the switch).
     *
     * Once the user picks a tier in Settings, [setQualityTier] writes the key
     * and this default logic is no longer consulted.
     */
    val qualityTier: Flow<LosslessQualityTier> = context.losslessDataStore.data.map { prefs ->
        pickedTier(prefs) ?: defaultQualityTier(prefs)
    }

    suspend fun qualityTierNow(): LosslessQualityTier = qualityTier.first()

    /**
     * The tier whose sample rate a download is held to ([LosslessQualityTier.holds]): the one the
     * user picked, or [LosslessQualityTier.MAX], which holds everything, while they have picked
     * none. The default [qualityTier] is Stash's choice, not theirs, so it limits nothing: a song
     * a source has at 192 kHz isn't brought down unasked.
     */
    val rateCeiling: Flow<LosslessQualityTier> = context.losslessDataStore.data.map { prefs ->
        pickedTier(prefs) ?: LosslessQualityTier.MAX
    }

    suspend fun rateCeilingNow(): LosslessQualityTier = rateCeiling.first()

    /** Whether the user has picked a tier, so that [qualityTier] is also the [rateCeiling]. */
    val qualityTierPicked: Flow<Boolean> = context.losslessDataStore.data.map { prefs -> pickedTier(prefs) != null }

    private fun pickedTier(prefs: Preferences): LosslessQualityTier? =
        prefs[qualityTierKey]?.let { runCatching { LosslessQualityTier.valueOf(it) }.getOrNull() }

    /** Picking a tier also ends [smallerDownloads]: FLAC quality is one choice. */
    suspend fun setQualityTier(tier: LosslessQualityTier) {
        context.losslessDataStore.edit { prefs ->
            prefs[qualityTierKey] = tier.name
            prefs.remove(smallerDownloadsKey)
            prefs.remove(smallerSinceKey)
        }
    }

    /**
     * What new FLAC downloads are made into once they are in the library: a light FLAC or an Opus file (Shrink my
     * library's `ShrinkLevel` by name), or null to keep them at the [rateCeiling].
     */
    val smallerDownloads: Flow<SmallerDownloads?> = context.losslessDataStore.data.map { prefs ->
        prefs[smallerDownloadsKey]?.let { SmallerDownloads(it, prefs[smallerSinceKey] ?: Long.MAX_VALUE) }
    }.distinctUntilChanged().catch { emit(null) }

    /** @property since when it was asked for, in epoch ms: songs that were there before stay as they are. */
    data class SmallerDownloads(val level: String, val since: Long)

    suspend fun setSmallerDownloads(level: String?, now: Long = System.currentTimeMillis()) {
        context.losslessDataStore.edit { prefs ->
            if (level == null) {
                prefs.remove(smallerDownloadsKey)
                prefs.remove(smallerSinceKey)
            } else {
                // Asked for again, it goes on from where it was.
                if (prefs[smallerDownloadsKey] == null) prefs[smallerSinceKey] = now
                prefs[smallerDownloadsKey] = level
            }
        }
    }

    private fun defaultQualityTier(prefs: Preferences): LosslessQualityTier {
        val enabledExplicitlyTrue = prefs[enabledKey] == true
        return if (enabledExplicitlyTrue) LosslessQualityTier.MAX else LosslessQualityTier.HI_RES
    }

    /**
     * The saved play order (add-ons phase 4 §2.8): the keys of `PlayOrder`, in the order the user
     * dragged them into. Null until the first drag: the order is automatic until then. One order
     * for streaming and downloads. Deduped and fail-open to automatic: a read error must never
     * leave the chains without an order.
     */
    val playOrder: Flow<List<String>?> = context.losslessDataStore.data.map { prefs ->
        prefs[playOrderKey]?.let(::keys)?.takeIf { it.isNotEmpty() }
    }.distinctUntilChanged().catch { emit(null) }

    suspend fun playOrderNow(): List<String>? = playOrder.first()

    /** Saves the whole order; null goes back to automatic. */
    suspend fun setPlayOrder(order: List<String>?) {
        context.losslessDataStore.edit { prefs ->
            if (order.isNullOrEmpty()) prefs.remove(playOrderKey) else prefs[playOrderKey] = order.distinct().joinToString(",")
        }
    }

    /**
     * The rows of the play order the user switched off in Settings › Add-ons: `tidal` (the Tidal
     * rung) and `addon:<id>` for an add-on Stash turns on by default. An add-on the user added
     * carries its switch in its own sealed entry. Fail-open to "everything on".
     */
    val playOrderOff: Flow<Set<String>> = context.losslessDataStore.data.map { prefs ->
        prefs[playOrderOffKey]?.let(::keys)?.toSet().orEmpty()
    }.distinctUntilChanged().catch { emit(emptySet()) }

    suspend fun setPlayOrderOff(key: String, off: Boolean) {
        context.losslessDataStore.edit { prefs ->
            val now = prefs[playOrderOffKey]?.let(::keys)?.toSet().orEmpty()
            val next = if (off) now + key else now - key
            if (next.isEmpty()) prefs.remove(playOrderOffKey) else prefs[playOrderOffKey] = next.joinToString(",")
        }
    }

    private fun keys(raw: String): List<String> = raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }

    /**
     * Minimum acceptable quality. Sources whose [SourceResult.format]
     * doesn't meet this threshold are skipped during resolve, so the
     * chain never accidentally swaps a user's AAC 128 for an AAC 128
     * from a different host. Defaults to [MinQuality.LOSSLESS] — opt-in
     * to lossy sources via Settings if you want them.
     */
    val minQuality: Flow<MinQuality> = context.losslessDataStore.data.map { prefs ->
        val raw = prefs[minQualityKey]
        raw?.let { runCatching { MinQuality.valueOf(it) }.getOrNull() }
            ?: MinQuality.LOSSLESS
    }

    suspend fun minQualityNow(): MinQuality = minQuality.first()

    suspend fun setMinQuality(value: MinQuality) {
        context.losslessDataStore.edit { prefs -> prefs[minQualityKey] = value.name }
    }

    /**
     * Threshold an [AudioFormat] must meet to be accepted by the chain.
     *
     *  - [LOSSLESS]: codec must be in [AudioFormat.LOSSLESS_CODECS]
     *  - [HIGH_LOSSY]: bitrate >= 256 kbps OR lossless
     *  - [ANY]: anything goes (lossy or lossless)
     */
    enum class MinQuality {
        LOSSLESS, HIGH_LOSSY, ANY;

        fun accepts(format: AudioFormat): Boolean = when (this) {
            LOSSLESS -> format.isLossless
            HIGH_LOSSY -> format.isLossless || format.bitrateKbps >= 256
            ANY -> true
        }
    }

    companion object {
        /**
         * Validates + normalises a relay base URL: must parse as an https URL
         * (OkHttp's rules — a bad host is rejected here, never at request time),
         * scheme/host lower-cased, query and fragment dropped, trailing slashes
         * trimmed. A path prefix is kept (a relay behind a reverse-proxy subpath
         * is legitimate). Null when unusable.
         */
        fun normaliseEndpoint(raw: String?): String? {
            val u = raw?.trim()?.toHttpUrlOrNull()?.takeIf { it.scheme == "https" } ?: return null
            return u.newBuilder().query(null).fragment(null).build().toString().trimEnd('/')
        }
    }
}
