package com.stash.core.media.streaming

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.stash.core.addons.HttpAddonClient

/**
 * How the player reads a stream an add-on answered (add-ons plan phase 4 §2.6; review-882 B1): on
 * the add-on client's guarded media client ([HttpAddonClient.mediaClient]) and on nothing else.
 * One place builds that source and names such a stream, so the playback service and the wiring
 * test (`AddonPlaybackWiringTest`) use the same two things.
 */
@OptIn(UnstableApi::class)
object AddonPlayback {

    /**
     * The HTTP source for `addon:` streams, their DASH manifests and segments included: every
     * request and every redirect hop is held to the base rules by the media client's guard.
     */
    fun dataSourceFactory(client: HttpAddonClient, mornye: DataSource.Factory? = null): DataSource.Factory {
        val http = OkHttpDataSource.Factory(client.mediaClient).setUserAgent(client.mediaUserAgent)
        // A Mornye extension's song is read from the engine, not fetched: its own address takes its own source.
        return if (mornye == null) http else SchemeRoutingDataSource.Factory(http, mapOf(MORNYE_SCHEME to mornye))
    }

    /** The address scheme of a song a Mornye extension downloaded ([com.stash.core.mornye.MornyePlays.SCHEME]). */
    const val MORNYE_SCHEME = com.stash.core.mornye.MornyePlays.SCHEME

    /** Whether a media item's address is one an add-on's stream can have: HTTP(S), or a Mornye song's own. */
    fun isAddonScheme(scheme: String?): Boolean = scheme == "http" || scheme == "https" || scheme == MORNYE_SCHEME

    /** A stream origin ([StreamUrl.origin], the media item's origin extra) an add-on answered. */
    fun isAddonOrigin(origin: String?): Boolean = origin?.startsWith(AddonStreamRung.ORIGIN_PREFIX) == true

    /**
     * Whether the player resolves a `stash-resolve://` placeholder before it picks the media
     * source ([StashMediaSourceFactory]'s `resolveBeforeSourcePick`): while a Tidal server is
     * configured, as before, and also while an add-on that is on can answer a DASH manifest
     * (review-882 round 2, F9). With neither, a placeholder gets the progressive source and
     * resolves inside it. That source cannot read a manifest: an add-on's DASH answer failed
     * there, the retry asked the add-on's `/stream` a second time and failed the same way, and
     * the song was skipped, unless a Tidal server happened to be set.
     */
    fun resolveBeforeSourcePick(tidalConfigured: Boolean, addons: AddonStreamRungs): Boolean =
        tidalConfigured || addons.mayAnswerDash()
}
