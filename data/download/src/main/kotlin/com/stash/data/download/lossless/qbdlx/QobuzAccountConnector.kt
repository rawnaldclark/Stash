package com.stash.data.download.lossless.qbdlx

import android.util.Log
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException

/**
 * Connects a user's own Qobuz account to qbdlx: log in, and on success persist
 * the token together with the app_id/secret it was minted under so every later
 * request signs correctly. This is the "bring your own account" path — the one
 * credential guaranteed to serve real FLAC because it's the user's own paid
 * subscription, not a shared pool token that rotates and dies.
 *
 * Thin orchestration over [QobuzLoginClient] + [QbdlxCredentialStore]; the login
 * math and signing live in those, so this stays trivial.
 */
@Singleton
class QobuzAccountConnector @Inject constructor(
    private val loginClient: QobuzLoginClient,
    private val credentialStore: QbdlxCredentialStore,
) {
    /** Log in and, on success, persist the connected account. Returns the raw result for the UI. */
    suspend fun connect(email: String, password: String): QobuzLoginResult {
        val result = loginClient.login(email, password)
        return if (result is QobuzLoginResult.Success) saved(result, email.trim()) else result
    }

    /** Validate a pasted user_auth_token and, on success, persist it like a password login. */
    suspend fun connectWithToken(token: String): QobuzLoginResult {
        val result = loginClient.loginWithToken(token)
        return if (result is QobuzLoginResult.Success) saved(result, result.email) else result
    }

    /** [result] once it is stored; [QobuzLoginResult.NotSaved] when the phone could not seal or write it. */
    private suspend fun saved(result: QobuzLoginResult.Success, email: String?): QobuzLoginResult = try {
        credentialStore.setUserCredential(result.token, result.appId, result.appSecret, email)
        result
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("QobuzConnect", "sign-in not saved: ${e.javaClass.simpleName}")
        QobuzLoginResult.NotSaved
    }

    /** Forget the connected account. */
    suspend fun disconnect() = credentialStore.clearUserCredential()

    /** The connected account's email, or null when none is connected. */
    suspend fun connectedEmail(): String? = credentialStore.connectedEmail()
}
