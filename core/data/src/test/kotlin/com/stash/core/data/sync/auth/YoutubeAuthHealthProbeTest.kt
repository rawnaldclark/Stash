package com.stash.core.data.sync.auth

import com.stash.data.ytmusic.YTMusicApiClient
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** What counts as a dead sign-in is [YTMusicApiClient.isSignInExpired]'s own test (SignInExpiredTest, :data:ytmusic). */
class YoutubeAuthHealthProbeTest {

    private val youTube = mockk<YTMusicApiClient>()
    private val probe = YoutubeAuthHealthProbe(youTube)

    @Test fun `reports what YouTube says, and never walks the library for it`() = runTest {
        coEvery { youTube.isSignInExpired() } returns true
        assertTrue(probe.isExpired())
        coEvery { youTube.isSignInExpired() } returns false
        assertFalse(probe.isExpired())

        coVerify(exactly = 0) { youTube.getUserPlaylists() }
    }

    @Test fun `a check that fails is not an expired sign-in`() = runTest {
        coEvery { youTube.isSignInExpired() } throws IllegalStateException("an answer nobody expected")
        assertFalse(probe.isExpired())
    }

    @Test fun `a stopped sync stops the check`() = runTest {
        coEvery { youTube.isSignInExpired() } throws CancellationException("stopped")
        try {
            probe.isExpired()
            fail("the stop was swallowed")
        } catch (_: CancellationException) {
            // Expected.
        }
    }

    @Test fun `probes the YouTube source`() {
        assertEquals(AuthSource.YOUTUBE, probe.source)
    }
}
