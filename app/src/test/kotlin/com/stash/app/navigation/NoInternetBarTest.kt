package com.stash.app.navigation

import com.stash.core.data.discovery.HomeDiscoveryRepository
import com.stash.core.model.discovery.QobuzDiscoveryStatus
import com.stash.data.ytmusic.model.AlbumSummary
import com.stash.data.ytmusic.model.PlaylistSummary
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** The "No internet connection" bar: there while the phone is offline, gone once it isn't, without opening Home. */
@OptIn(ExperimentalCoroutinesApi::class)
class NoInternetBarTest {

    private class Discovery(status: QobuzDiscoveryStatus) : HomeDiscoveryRepository {
        override val status = MutableStateFlow(status)
        override val reconnects = MutableStateFlow(0)
        override fun connectionBack() {
            if (status.value == QobuzDiscoveryStatus.NO_INTERNET) {
                status.value = QobuzDiscoveryStatus.OK
                reconnects.value++
            }
        }
        override suspend fun newReleases(genreId: Int?): List<AlbumSummary> = emptyList()
        override suspend fun topAlbums(genreId: Int?): List<AlbumSummary> = emptyList()
        override suspend fun communityPlaylists(genreId: Int?): List<PlaylistSummary> = emptyList()
        override suspend fun browsePlaylists(genreId: Int?, offset: Int, limit: Int): List<PlaylistSummary> = emptyList()
        override suspend fun searchPlaylists(query: String, offset: Int, limit: Int): List<PlaylistSummary> = emptyList()
    }

    private val enabled = MutableStateFlow(true)
    private val connected = MutableStateFlow(false)
    private var bar: QobuzDiscoveryStatus? = null

    private fun TestScope.show(discovery: Discovery) {
        backgroundScope.launch { noInternetBar(discovery, enabled, connected).collect { bar = it } }
        runCurrent()
    }

    @Test fun `offline after a failed load it shows, and back online it goes and Home is asked to load again`() = runTest {
        val discovery = Discovery(QobuzDiscoveryStatus.NO_INTERNET)
        show(discovery)
        assertEquals(QobuzDiscoveryStatus.NO_INTERNET, bar)

        connected.value = true
        runCurrent()

        assertEquals(QobuzDiscoveryStatus.OK, bar)
        assertEquals(1, discovery.reconnects.value)
    }

    @Test fun `a load that fails while the phone is online doesn't say there's no internet`() = runTest {
        connected.value = true
        val discovery = Discovery(QobuzDiscoveryStatus.OK)
        show(discovery)

        discovery.status.value = QobuzDiscoveryStatus.NO_INTERNET
        runCurrent()

        assertEquals(QobuzDiscoveryStatus.OK, bar)
        assertEquals("asked for once at each reconnect, not over and over", 0, discovery.reconnects.value)
    }

    @Test fun `with Home's Qobuz rows off there's no bar`() = runTest {
        enabled.value = false
        show(Discovery(QobuzDiscoveryStatus.NO_INTERNET))

        assertEquals(QobuzDiscoveryStatus.OK, bar)
    }
}
