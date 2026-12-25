package com.stash.core.data.sync.auth

import android.util.Log
import com.stash.data.ytmusic.YTMusicApiClient
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Whether the stored YouTube sign-in still works, asked once at the head of a sync (ParaliyzedEvo/Stash#481).
 *
 * A dead sign-in isn't refused: YouTube answers as it would a visitor, with an empty library, so the sync "worked"
 * and found nothing new, sync after sync, and nothing said why. [YTMusicApiClient.isSignInExpired] reads the mark
 * YouTube puts on the answer.
 *
 * Two things the earlier versions got wrong stay out:
 *  - An empty library is NOT an expired sign-in: many people connect YouTube only as a download source. Taking it for
 *    one stopped their whole sync, Spotify included, behind a "sign in again" no new sign-in could clear.
 *  - One request, never the whole library: it used to walk every page and then ignore the answer.
 *
 * Unlike Spotify's sp_dc there is no way to renew a YouTube sign-in without the user.
 */
@Singleton
class YoutubeAuthHealthProbe @Inject constructor(
    private val ytMusicApiClient: YTMusicApiClient,
) : AuthHealthProbe {
    override val source: AuthSource = AuthSource.YOUTUBE

    override suspend fun isExpired(): Boolean = try {
        ytMusicApiClient.isSignInExpired()
    } catch (ce: kotlinx.coroutines.CancellationException) {
        throw ce
    } catch (e: Throwable) {
        Log.w(TAG, "probe failed conservatively", e)
        false
    }

    private companion object {
        const val TAG = "YoutubeAuthProbe"
    }
}
