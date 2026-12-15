package com.stash.core.media.radio

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RadioFavouritesTest {
    @get:Rule val folder = TemporaryFolder()

    private val fm = InternetStation("City FM", "https://fm.example.org/live", "Pop", hls = true)
    private val other = fm.copy(url = "https://other.example.org/radio", hls = false)

    // Close and reopen the real data file to simulate a fresh app process.
    private suspend fun withStore(block: suspend (RadioFavourites) -> Unit) {
        val job = Job()
        val data = PreferenceDataStoreFactory.create(scope = CoroutineScope(Dispatchers.IO + job)) {
            folder.root.resolve("radio_favourites.preferences_pb")
        }
        try {
            block(RadioFavourites(data))
        } finally {
            job.cancelAndJoin()
        }
    }

    @Test fun `favourites retain playback details across restarts and removal works across filters`() = runBlocking {
        val direct = requireNotNull(InternetStation.direct("https://radio.example.org:8443/play?id=1"))
        withStore { registry ->
            assertThat(registry.stations.first()).isEmpty()
            registry.setFavourite(fm, true)
            registry.setFavourite(fm.copy(detail = "English"), true)
            registry.setFavourite(other, true)
            registry.setFavourite(direct, true)
        }
        withStore { registry ->
            assertThat(registry.stations.first()).containsExactly(direct, other, fm).inOrder()
            registry.setFavourite(fm.copy(detail = "English"), false)
        }
        withStore { registry ->
            assertThat(registry.stations.first()).containsExactly(direct, other).inOrder()
        }
    }

    @Test fun `toggling different stations together preserves both changes`() = runBlocking {
        withStore { registry ->
            kotlinx.coroutines.coroutineScope {
                launch { registry.setFavourite(fm, true) }
                launch { registry.setFavourite(other, true) }
            }
            assertThat(registry.stations.first()).containsExactly(fm, other)
            registry.setFavourite(fm, false)
            registry.setFavourite(other, false)
            assertThat(registry.stations.first()).isEmpty()
        }
    }
}
