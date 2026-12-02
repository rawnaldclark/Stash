package com.stash.data.download.files

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.prefs.AlbumCoverStoragePreference
import com.stash.core.model.AlbumCoverStorageMode
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * The pure half of the album-cover storage setting (#928): which mode
 * writes a durable copy for a track whose file already carries its own
 * picture. [AlbumArtCache.addressForNewCover] (see its test) turns this
 * into the address a row records; this is the truth table it stands on.
 */
class DownloadedCoverPolicyTest {

    /** A real policy over a stubbed preference, so [DownloadedCoverPolicy.mode] is exercised too. */
    private fun policy(mode: AlbumCoverStorageMode): DownloadedCoverPolicy {
        val preference = mockk<AlbumCoverStoragePreference>()
        coEvery { preference.current() } returns mode
        return DownloadedCoverPolicy(preference)
    }

    @Test
    fun `permanent copies are written even when the file carries the picture`() = runTest {
        assertThat(policy(AlbumCoverStorageMode.PERMANENT).wantsDurableCopy(AlbumCoverStorageMode.PERMANENT, hasEmbeddedArt = true)).isTrue()
    }

    @Test
    fun `read-from-audio-files never writes a copy`() = runTest {
        assertThat(policy(AlbumCoverStorageMode.ORIGINAL).wantsDurableCopy(AlbumCoverStorageMode.ORIGINAL, hasEmbeddedArt = true)).isFalse()
        assertThat(policy(AlbumCoverStorageMode.ORIGINAL).wantsDurableCopy(AlbumCoverStorageMode.ORIGINAL, hasEmbeddedArt = false)).isFalse()
    }

    @Test
    fun `combined writes a copy only for files without their own picture`() = runTest {
        assertThat(policy(AlbumCoverStorageMode.COMBINED).wantsDurableCopy(AlbumCoverStorageMode.COMBINED, hasEmbeddedArt = true)).isFalse()
        assertThat(policy(AlbumCoverStorageMode.COMBINED).wantsDurableCopy(AlbumCoverStorageMode.COMBINED, hasEmbeddedArt = false)).isTrue()
    }

    @Test
    fun `mode reads the preference it was given`() = runTest {
        assertThat(policy(AlbumCoverStorageMode.COMBINED).mode()).isEqualTo(AlbumCoverStorageMode.COMBINED)
    }

    @Test
    fun `an unreadable preference answers permanent, the fix's original behaviour`() = runTest {
        val preference = mockk<AlbumCoverStoragePreference>()
        coEvery { preference.current() } throws RuntimeException("datastore broken")
        val subject = DownloadedCoverPolicy(preference)
        assertThat(subject.mode()).isEqualTo(AlbumCoverStorageMode.PERMANENT)
    }
}
