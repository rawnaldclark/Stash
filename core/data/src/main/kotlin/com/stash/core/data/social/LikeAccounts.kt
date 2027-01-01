package com.stash.core.data.social

import android.util.Log
import com.stash.core.auth.TokenManager
import com.stash.core.auth.model.YouTubeIdentity
import com.stash.core.auth.spotify.SpotifyAccounts
import com.stash.core.auth.youtube.YouTubeCookieHelper
import com.stash.core.data.lastfm.LastFmSessionPreference
import com.stash.data.ytmusic.InnerTubeClient
import com.stash.data.ytmusic.YouTubeProfiles
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/**
 * Which account a heart goes to on each service. An account is a short mark here: the same one for the same account, and it
 * doesn't say whose it is. A like Stash made in one account may be the listener's own in the next, so what is remembered about
 * likes goes with the account ([LikeOwnership.noteAccount]).
 */
interface LikeAccounts {
    /**
     * Who hearts on [destination] go to now, noted as such ([LikeOwnership.noteAccount]). Null when nobody is signed in there, or
     * when it can't be told. Without [ask] only what is known on the phone, never the network.
     */
    suspend fun current(destination: Destination, ask: Boolean = true): String?

    /**
     * Who a heart given now is meant for, answered at once and without the network: whoever is signed in, or while nobody is,
     * the one who was last. Null when that isn't known.
     */
    suspend fun meantFor(destination: Destination): String?
}

/**
 * Told apart by:
 *  - **Spotify**: the main account's id, which Stash learns when it is connected (or at the next sync).
 *  - **YouTube Music**: a Brand Account by its page id. The Google account's own profile by its handle, which YouTube Music is
 *    asked for once per sign-in: the cookies don't say whose they are, and signing in again gives the same account new ones.
 *  - **Last.fm**: the user name.
 */
@Singleton
class ServiceLikeAccounts @Inject constructor(
    private val spotifyAccounts: SpotifyAccounts,
    private val tokenManager: TokenManager,
    private val cookieHelper: YouTubeCookieHelper,
    private val innerTubeClient: InnerTubeClient,
    private val lastFmSessionPreference: LastFmSessionPreference,
    private val ownership: LikeOwnership,
) : LikeAccounts {

    override suspend fun current(destination: Destination, ask: Boolean): String? = orNull(destination) {
        known(destination, ask).mark?.also { ownership.noteAccount(destination, it, System.currentTimeMillis()) }
    }

    override suspend fun meantFor(destination: Destination): String? = orNull(destination) {
        known(destination, ask = false).let { now -> if (now.signedIn) now.mark else ownership.account(destination) }
    }

    private suspend fun orNull(destination: Destination, look: suspend () -> String?): String? = try {
        look()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "couldn't tell which account $destination hearts go to: ${e.javaClass.simpleName}")
        null
    }

    private class Known(val signedIn: Boolean, val mark: String?)

    private suspend fun known(destination: Destination, ask: Boolean): Known = when (destination) {
        Destination.SPOTIFY -> Known(
            signedIn = spotifyAccounts.isSpotifyAuthenticated(),
            mark = spotifyAccounts.getSpotifyMainAccountKey()?.let { markOf("spotify:$it") },
        )
        Destination.YT_MUSIC -> youTube(ask)
        Destination.LAST_FM -> lastFmSessionPreference.session.first()?.username.let { name ->
            Known(signedIn = name != null, mark = name?.let { markOf("lastfm:${it.trim().lowercase()}") })
        }
        Destination.STASH -> Known(signedIn = true, mark = null)
    }

    private suspend fun youTube(ask: Boolean): Known {
        val signIn = tokenManager.getYouTubeCookie()?.let(cookieHelper::extractSapiSid)?.takeIf { it.isNotBlank() }
            ?: return Known(signedIn = false, mark = null)
        val identity = tokenManager.getYouTubeIdentity()
        // A page id is one profile's alone, whichever sign-in it is reached by.
        identity.pageId?.let { return Known(signedIn = true, mark = markOf("youtube:page:$it")) }
        val signInMark = markOf("youtube:signin:$signIn:${identity.authUser}")
        val mark = ownership.youTubeAccountOf(signInMark)
            ?: if (ask) ownProfile(identity)?.also { ownership.rememberYouTubeAccount(signInMark, it) } else null
        return Known(signedIn = true, mark = mark)
    }

    /**
     * The account's own profile, by its handle or address; null when YouTube Music gives neither. Two accounts can have one name,
     * and the line under it can also be a number of subscribers, so those say nothing.
     */
    private suspend fun ownProfile(identity: YouTubeIdentity): String? {
        val profiles = try {
            innerTubeClient.accountsList()?.let(YouTubeProfiles::parse)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        return profiles?.firstOrNull { it.pageId == null && it.authUser == identity.authUser }?.handle
            ?.takeIf { '@' in it }?.let { markOf("youtube:own:${it.lowercase()}") }
    }

    companion object {
        private const val TAG = "LikeAccounts"

        /** [id] as it is kept: enough to see the same account again, and nothing that says whose it is. */
        internal fun markOf(id: String): String =
            MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).take(8).joinToString("") { "%02x".format(it) }
    }
}
