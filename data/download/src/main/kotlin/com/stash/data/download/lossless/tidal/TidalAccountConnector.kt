package com.stash.data.download.lossless.tidal

import javax.inject.Inject
import javax.inject.Singleton

/** Outcome of connecting a Tidal account by refresh token. */
sealed interface TidalConnectResult {
    /** Connected: the account is stored. [quality] is Tidal's highest sound quality for it, when it said. */
    data class Success(val userId: Long, val quality: String?) : TidalConnectResult

    /** Not a token this can use: empty, or not a JWT. Checked here, before anything is sent. */
    object Malformed : TidalConnectResult

    /** Tidal refused the token: revoked, or not a refresh token (an access token pasted by mistake lands here). */
    object Rejected : TidalConnectResult

    /** The account has no plan that plays full songs: Tidal would serve it previews or AAC only. */
    object NoLossless : TidalConnectResult

    /** No Tidal add-on to send the token to, or it or Tidal could not be reached. */
    object Error : TidalConnectResult
}

/**
 * Connects the listener's own Tidal account: trades a pasted Tidal **refresh token** for an access token through the
 * first-party Tidal add-on (which asks Tidal who it belongs to and what plan it has), and keeps it on success, the way
 * [com.stash.data.download.lossless.qbdlx.QobuzAccountConnector] does for Qobuz.
 *
 * Unlike Qobuz the phone cannot ask Tidal itself (a refresh needs the OAuth client credentials the add-on holds, and
 * the audio path is the add-on's), so the refresh token goes to Stash's Tidal add-on to connect and each time the
 * access token is renewed (a few hours apart). Settings says so. After that only the short-lived access token goes
 * with each Tidal request.
 */
@Singleton
class TidalAccountConnector @Inject constructor(
    private val exchange: TidalTokenExchange,
    private val store: TidalAccountStore,
) {
    suspend fun connectWithToken(raw: String): TidalConnectResult {
        val refresh = TidalJwt.clean(raw) ?: return TidalConnectResult.Malformed
        return when (val r = exchange.exchange(refresh)) {
            is TidalExchange.Granted -> {
                store.connect(refresh, r)
                TidalConnectResult.Success(r.userId, r.quality)
            }
            TidalExchange.NoLossless -> TidalConnectResult.NoLossless
            TidalExchange.Refused -> TidalConnectResult.Rejected
            TidalExchange.Unavailable -> TidalConnectResult.Error
        }
    }

    suspend fun disconnect() = store.clear()
}
