package com.stash.core.data.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A fresh sign-in (or a disconnect) settles that source's expired flag at once
 * via [SyncStateManager.clearAuthExpiry], leaving the other source's flag for
 * the next sync's probe to decide. Until then the flag stays, over a restart too.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class AuthExpiryClearTest {

    /** The app starting: a new manager over what the last one kept. */
    private fun started() = SyncStateManager(ApplicationProvider.getApplicationContext<Context>())

    @Test fun `what a background sync found is still there when the app opens`() {
        started().onAuthExpiryProbed(AuthExpiryState(spotifyExpired = false, youtubeExpired = true))

        assertEquals(AuthExpiryState(spotifyExpired = false, youtubeExpired = true), started().authExpiry.value)
    }

    @Test fun `a new sign-in and a sync that finds all well are kept too`() {
        started().onAuthExpiryProbed(AuthExpiryState(spotifyExpired = true, youtubeExpired = true))

        started().clearAuthExpiry(youtube = true)
        assertEquals(AuthExpiryState(spotifyExpired = true, youtubeExpired = false), started().authExpiry.value)

        started().onAuthExpiryProbed(AuthExpiryState(spotifyExpired = false, youtubeExpired = false))
        assertFalse(started().authExpiry.value.anyExpired)
    }

    @Test fun `nothing is expired on a first start`() {
        assertFalse(started().authExpiry.value.anyExpired)
    }

    @Test fun `clearing Spotify keeps YouTube's flag`() {
        val manager = SyncStateManager()
        manager.onAuthExpiryProbed(AuthExpiryState(spotifyExpired = true, youtubeExpired = true))

        manager.clearAuthExpiry(spotify = true)

        assertEquals(AuthExpiryState(spotifyExpired = false, youtubeExpired = true), manager.authExpiry.value)
    }

    @Test fun `clearing YouTube keeps Spotify's flag`() {
        val manager = SyncStateManager()
        manager.onAuthExpiryProbed(AuthExpiryState(spotifyExpired = true, youtubeExpired = true))

        manager.clearAuthExpiry(youtube = true)

        assertEquals(AuthExpiryState(spotifyExpired = true, youtubeExpired = false), manager.authExpiry.value)
    }

    @Test fun `clearing a source that was never flagged changes nothing`() {
        val manager = SyncStateManager()
        manager.onAuthExpiryProbed(AuthExpiryState(spotifyExpired = false, youtubeExpired = true))

        manager.clearAuthExpiry(spotify = true)

        assertEquals(AuthExpiryState(spotifyExpired = false, youtubeExpired = true), manager.authExpiry.value)
    }

    @Test fun `clearing both leaves nothing expired`() {
        val state = AuthExpiryState(spotifyExpired = true, youtubeExpired = true).cleared(spotify = true, youtube = true)

        assertFalse(state.anyExpired)
    }

    @Test fun `a later probe still wins over a clear`() {
        // The clear is a shortcut, not a latch: the next sync's probe reports the truth.
        val manager = SyncStateManager()
        manager.clearAuthExpiry(spotify = true)

        manager.onAuthExpiryProbed(AuthExpiryState(spotifyExpired = true, youtubeExpired = false))

        assertEquals(AuthExpiryState(spotifyExpired = true, youtubeExpired = false), manager.authExpiry.value)
    }
}
