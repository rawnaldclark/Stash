package com.stash.feature.settings

import android.content.Context
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import com.stash.core.auth.model.AuthState
import com.stash.core.auth.model.UserInfo
import com.stash.core.model.QualityTier
import com.stash.core.model.ThemeMode
import com.stash.data.download.lossless.LosslessQualityTier
import com.stash.data.download.shrink.ShrinkLevel
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Tests for [settingsHubSummaries] — the pure derivation of the Settings-hub
 * row subtitles from current app state. Kept pure (no BuildConfig / Context)
 * precisely so it can be unit-tested here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsHubSummariesTest {

    private fun connected(name: String = "user") =
        AuthState.Connected(UserInfo(id = name, displayName = name))
    /** The module's own strings: what the app shows, not a copy of it. */
    private val res: Resources = ApplicationProvider.getApplicationContext<Context>().resources

    private fun summaries(
        state: SettingsUiState,
        versionName: String = "0.9.51",
        streamingEnabled: Boolean = true,
        streamOnCellular: Boolean = false,
        otherAccounts: List<String> = emptyList(),
        smallerDownloads: ShrinkLevel? = null,
    ) = settingsHubSummaries(state, versionName, streamingEnabled, streamOnCellular, otherAccounts, res, smallerDownloads)

    @Test fun `audio quality names what new songs are turned into, not the FLAC quality they aren't saved in`() {
        val lossless = SettingsUiState(downloadMode = com.stash.core.model.DownloadMode.LOSSLESS)
        fun line(smaller: ShrinkLevel?, state: SettingsUiState = lossless) = summaries(state, "1", smallerDownloads = smaller).audioQuality
        assertEquals("Opus 192", line(ShrinkLevel.OPUS))
        assertEquals("Light FLAC", line(ShrinkLevel.LIGHT))
        assertEquals("AAC 320", line(ShrinkLevel.OPUS, lossless.copy(downloadMode = com.stash.core.model.DownloadMode.AAC)))
    }

    // --- playback ---------------------------------------------------------

    @Test fun `playback Online + cellular off`() {
        val s = summaries(
            state = SettingsUiState(),
            versionName = "0.9.51",
            streamingEnabled = true,
            streamOnCellular = false,
        )
        assertEquals("Online · Cellular off", s.playback)
    }

    @Test fun `playback Offline + cellular on`() {
        val s = summaries(
            state = SettingsUiState(),
            versionName = "0.9.51",
            streamingEnabled = false,
            streamOnCellular = true,
        )
        assertEquals("Offline · Cellular on", s.playback)
    }

    // --- audioQuality -----------------------------------------------------

    @Test fun `audio lossless on with MAX tier → Lossless · Max`() {
        val s = summaries(
            state = SettingsUiState(
                losslessEnabled = true,
                losslessQualityTier = LosslessQualityTier.MAX,
            ),
            versionName = "0.9.51",
            streamingEnabled = true,
            streamOnCellular = false,
        )
        assertEquals("Lossless · Max", s.audioQuality)
    }

    @Test fun `audio lossless on with HI_RES tier → Lossless · Hi-Res`() {
        val s = summaries(
            state = SettingsUiState(
                losslessEnabled = true,
                losslessQualityTier = LosslessQualityTier.HI_RES,
            ),
            versionName = "0.9.51",
            streamingEnabled = true,
            streamOnCellular = false,
        )
        assertEquals("Lossless · Hi-Res", s.audioQuality)
    }

    @Test fun `audio lossless on with HI_RES_48 tier → Lossless · Hi-Res 48`() {
        val s = summaries(
            state = SettingsUiState(
                losslessEnabled = true,
                losslessQualityTier = LosslessQualityTier.HI_RES_48,
            ),
            versionName = "0.9.51",
            streamingEnabled = true,
            streamOnCellular = false,
        )
        assertEquals("Lossless · Hi-Res 48", s.audioQuality)
    }

    @Test fun `Opus downloads → Opus and the YouTube quality`() {
        val s = summaries(
            state = SettingsUiState(
                losslessEnabled = false,
                downloadMode = com.stash.core.model.DownloadMode.OPUS,
                audioQuality = QualityTier.MAX,
            ),
            versionName = "0.9.51",
            streamingEnabled = true,
            streamOnCellular = false,
        )
        assertEquals("Opus · Max", s.audioQuality)
    }

    @Test fun `AAC downloads → AAC 320, whatever the streaming switch says`() {
        val s = summaries(
            state = SettingsUiState(
                losslessEnabled = true,
                downloadMode = com.stash.core.model.DownloadMode.AAC,
            ),
            versionName = "0.9.51",
            streamingEnabled = true,
            streamOnCellular = false,
        )
        assertEquals("AAC 320", s.audioQuality)
    }

    // --- accounts ---------------------------------------------------------

    @Test fun `accounts Spotify + YouTube connected → joined`() {
        val s = summaries(
            state = SettingsUiState(
                spotifyAuthState = connected("spotify"),
                youTubeAuthState = connected("yt"),
            ),
            versionName = "0.9.51",
            streamingEnabled = true,
            streamOnCellular = false,
        )
        assertEquals("Spotify · YouTube", s.accounts)
    }

    @Test fun `accounts all three connected → ordered join`() {
        val s = summaries(
            state = SettingsUiState(
                spotifyAuthState = connected("spotify"),
                youTubeAuthState = connected("yt"),
                lastFmState = LastFmAuthState.Connected(username = "scrobbler", pendingScrobbles = 0),
            ),
            versionName = "0.9.51",
            streamingEnabled = true,
            streamOnCellular = false,
        )
        assertEquals("Spotify · YouTube · Last.fm", s.accounts)
    }

    @Test fun `accounts cloud storage alone counts as connected`() {
        val s = summaries(
            state = SettingsUiState(),
            versionName = "0.9.51",
            streamingEnabled = true,
            streamOnCellular = false,
            otherAccounts = listOf("Dropbox"),
        )
        assertEquals("Dropbox", s.accounts)
    }

    @Test fun `accounts past three become a count`() {
        val s = summaries(
            state = SettingsUiState(
                spotifyAuthState = connected("spotify"),
                youTubeAuthState = connected("yt"),
            ),
            versionName = "0.9.51",
            streamingEnabled = true,
            streamOnCellular = false,
            otherAccounts = listOf("ListenBrainz", "OneDrive"),
        )
        assertEquals("4 connected", s.accounts)
    }

    @Test fun `accounts none connected → Not connected`() {
        val s = summaries(
            state = SettingsUiState(),
            versionName = "0.9.51",
            streamingEnabled = true,
            streamOnCellular = false,
        )
        assertEquals("Not connected", s.accounts)
    }

    // --- libraryStorage ---------------------------------------------------

    @Test fun `libraryStorage default → 0 tracks 0 B`() {
        val s = summaries(
            state = SettingsUiState(),
            versionName = "0.9.51",
            streamingEnabled = true,
            streamOnCellular = false,
        )
        assertEquals("0 tracks · 0 B", s.libraryStorage)
    }

    @Test fun `libraryStorage single track is singular`() {
        val s = summaries(
            state = SettingsUiState(totalTracks = 1, totalStorageBytes = 1536L),
            versionName = "0.9.51",
            streamingEnabled = true,
            streamOnCellular = false,
        )
        assertEquals("1 track · 1.5 KB", s.libraryStorage)
    }

    // --- appearance -------------------------------------------------------

    @Test fun `appearance SYSTEM → Follow system`() {
        val s = summaries(
            state = SettingsUiState(themeMode = ThemeMode.SYSTEM, amoledDark = false),
            versionName = "0.9.51",
            streamingEnabled = true,
            streamOnCellular = false,
        )
        assertEquals("Follow system", s.appearance)
    }

    @Test fun `appearance DARK → Dark`() {
        val s = summaries(
            state = SettingsUiState(themeMode = ThemeMode.DARK, amoledDark = false),
            versionName = "0.9.51",
            streamingEnabled = true,
            streamOnCellular = false,
        )
        assertEquals("Dark", s.appearance)
    }

    @Test fun `appearance DARK plus AMOLED → Dark · Pure black`() {
        val s = summaries(
            state = SettingsUiState(themeMode = ThemeMode.DARK, amoledDark = true),
            versionName = "0.9.51",
            streamingEnabled = true,
            streamOnCellular = false,
        )
        assertEquals("Dark · Pure black", s.appearance)
    }

    @Test fun `appearance LIGHT hides dormant AMOLED flag`() {
        val s = summaries(
            state = SettingsUiState(themeMode = ThemeMode.LIGHT, amoledDark = true),
            versionName = "0.9.51",
            streamingEnabled = true,
            streamOnCellular = false,
        )
        assertEquals("Light", s.appearance)
    }

    // --- about ------------------------------------------------------------

    @Test fun `about prefixes v to versionName`() {
        val s = summaries(
            state = SettingsUiState(),
            versionName = "0.9.51",
            streamingEnabled = true,
            streamOnCellular = false,
        )
        assertEquals("v0.9.51", s.about)
    }
}
