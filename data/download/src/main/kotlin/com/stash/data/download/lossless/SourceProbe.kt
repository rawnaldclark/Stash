package com.stash.data.download.lossless

import com.stash.core.addons.InTreeAddonRegistry
import com.stash.data.download.lossless.addon.AddonOverview
import com.stash.data.download.lossless.quota.LosslessQuota
import com.stash.data.download.lossless.quota.LosslessQuotaRefresher
import com.stash.data.download.lossless.tidal.TidalClient
import com.stash.data.download.lossless.tidal.TidalWires
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * On-demand check of each ROUTING row (Settings › Lossless sources › Check again).
 * Rows themselves still describe configuration only; this is a snapshot layered on top.
 *
 * What each row's check proves:
 *  - **Your Qobuz account:** a login is stored, and it is not in its 60-second cooldown after a
 *    401 ("Paused"). No network call: a probe must never spend the user's account.
 *  - **Stash's Tidal:** the signed allowance read ([LosslessQuotaRefresher.refreshNow]). It proves
 *    the host, the key and the signature, spends nothing, and keeps "Limit reached" current.
 *  - **The user's own Tidal server:** a strict check, 2xx only. Its answers never touch Stash's
 *    allowance, so the allowance never applies to it.
 *  - **An add-on:** the status Settings › Add-ons shows ([AddonOverview]), so the two screens agree.
 *
 * Rows that are not set up are not probed: the caller keeps their configuration text.
 *
 * Never log a base URL, a token, or an exception message: an own server's base can carry its token.
 */
@Singleton
class SourceProbe @Inject constructor(
    private val availability: LosslessAvailability,
    private val wires: TidalWires,
    private val tidalClient: TidalClient,
    private val allowanceRead: LosslessQuotaRefresher,
    private val quota: LosslessQuota,
    private val registry: InTreeAddonRegistry,
    private val overview: AddonOverview,
    sharedClient: OkHttpClient,
) {
    private val http = sharedClient.newBuilder()
        .callTimeout(5, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    /** The verdict per probed row id. Rows that are not set up are left out. */
    suspend fun probeAll(rows: List<RoutingRow>): Map<String, ProbeState> = coroutineScope {
        val toProbe = rows.filter { it.state != RoutingState.NOT_CONFIGURED }
        if (toProbe.isEmpty()) return@coroutineScope emptyMap()
        // One manifest pass up front, for the add-on rows. Not forced, as Settings › Add-ons does
        // when it opens: a forced pass re-reads every manifest and restarts the retries of add-ons
        // that are not answering.
        try {
            registry.refresh(force = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The per-row verdicts below still say what is true; the manifests just stay as they were.
        }
        toProbe.map { row ->
            async {
                val state = try {
                    withTimeoutOrNull(ROW_TIMEOUT_MS) { probe(row) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                row.id to (state ?: ProbeState.NotAnswering)
            }
        }.awaitAll().toMap()
    }

    private suspend fun probe(row: RoutingRow): ProbeState = when (row.id) {
        // Credential check, not a ping. A connected row whose login is not live is inside its
        // cooldown after one 401: it comes back by itself, so it is paused, not broken.
        PlayOrder.QOBUZ ->
            if (availability.ownAccountLiveNow()) ProbeState.Ready else ProbeState.Paused
        PlayOrder.TIDAL -> tidal()
        else -> addon(row.id)
    }

    private suspend fun tidal(): ProbeState {
        if (wires.switchedOff()) return ProbeState.Off
        val route = wires.routeIfOn() ?: return ProbeState.Off
        // The user's own server: strict, and outside Stash's daily allowance (as TidalClient.lookup has it).
        if (route is TidalWires.Route.Relay && route.relay.userOwned) {
            return reachStrict(route.relay.base, route.relay.token)
        }
        // The listener's own Tidal account: outside Stash's allowance too. It is usable while its token is (an expired or
        // refused one is not routed at all), so there is no pool to ping.
        if (route is TidalWires.Route.Relay && route.relay.account != null) return ProbeState.Ready
        // Stash's Tidal: the signed allowance read. False = no answer that proves the host, key and signature.
        if (!allowanceRead.refreshNow()) return ProbeState.NotAnswering
        quota.awaitLoaded()
        return when {
            quota.isSpent() -> ProbeState.LimitReached
            tidalClient.isBusy() -> ProbeState.Paused
            else -> ProbeState.Ready
        }
    }

    /** Ready only on a 2xx. No redirect is followed, and a 3xx, 4xx or 5xx does not prove the server works. */
    private suspend fun reachStrict(base: String, token: String?): ProbeState = withContext(Dispatchers.IO) {
        val url = base.toHttpUrlOrNull() ?: return@withContext ProbeState.NotAnswering
        val req = Request.Builder().url(url).get()
            .apply { if (token != null) header("X-Access-Token", token) }
            .build()
        try {
            http.newCall(req).execute().use { r ->
                if (r.isSuccessful) ProbeState.Ready else ProbeState.NotAnswering
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ProbeState.NotAnswering
        }
    }

    /** The add-on row's status as Settings › Add-ons shows it, read from the same [AddonOverview]. */
    private suspend fun addon(key: String): ProbeState {
        val row = overview.state.first { it.loaded }.row(key) ?: return ProbeState.NotAnswering
        return when (row.status) {
            AddonOverview.Status.WORKING ->
                if (overview.paused(row)) ProbeState.Paused else ProbeState.Ready
            AddonOverview.Status.OFF -> ProbeState.Off
            // Set aside for a wrong file: it is tried again by itself.
            AddonOverview.Status.SENT_WRONG_FILE -> ProbeState.Paused
            // A 401 (needs a new link), not read, or held for what its manifest now says.
            AddonOverview.Status.NEEDS_NEW_LINK,
            AddonOverview.Status.NOT_REACHABLE,
            AddonOverview.Status.TURNED_OFF_BY_STASH,
            AddonOverview.Status.WANTS_MORE,
            AddonOverview.Status.NEEDS_NEWER_STASH,
            AddonOverview.Status.NEEDS_VERIFYING,
            AddonOverview.Status.NEEDS_SIGN_IN,
            AddonOverview.Status.NEEDS_SETTINGS,
            AddonOverview.Status.CHANGED,
            AddonOverview.Status.REPLACED,
            AddonOverview.Status.ONLY_BITCHORD -> ProbeState.NotAnswering
        }
    }

    private companion object {
        /** One row's whole check; the allowance read is the slowest. */
        const val ROW_TIMEOUT_MS = 6_000L
    }
}
