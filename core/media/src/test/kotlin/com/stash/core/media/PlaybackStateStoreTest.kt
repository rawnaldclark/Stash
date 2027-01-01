package com.stash.core.media

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.LibrarySwaps
import com.stash.core.model.PlaybackSource
import com.stash.core.model.RepeatMode
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What was playing last, at the next start: there as it was, and gone once a backup has replaced the library it is about. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class PlaybackStateStoreTest {

    @get:Rule val tmp = TemporaryFolder()

    private val phone: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The app started once more: a process has an application of its own, over the same files. */
    private class AppStart(phone: Context) : ContextWrapper(phone) {
        override fun getApplicationContext(): Context = this
    }

    @After fun tearDown() = scope.cancel()

    private fun playing(trackId: Long, positionMs: Long, index: Int, queue: List<Long>, source: PlaybackSource) = SavedPlaybackState(
        trackId = trackId, positionMs = positionMs, queueTrackIds = queue, queueIndex = index,
        isShuffled = false, repeatMode = RepeatMode.ALL, source = source,
    )

    private suspend fun PlaybackStateStore.save(state: SavedPlaybackState) {
        saveQueue(state.queueTrackIds, state.isShuffled, state.repeatMode, state.source)
        savePosition(state.trackId, state.positionMs, state.queueIndex)
    }

    @Test fun `after a restore nothing was playing last, whatever the app that restored still writes`() = runBlocking<Unit> {
        val first = AppStart(phone)
        try {
            val before = PlaybackStateStore(first)
            val roadTrip = playing(12L, 61_000L, 1, listOf(11L, 12L, 13L), PlaybackSource.Playlist(4L, "Road trip"))
            before.save(roadTrip)
            assertThat(PlaybackStateStore(AppStart(phone)).getLastPlaybackState()).isEqualTo(roadTrip)

            LibrarySwaps.note(first)
            before.save(roadTrip.copy(trackId = 13L, queueIndex = 2)) // the music goes on until the app starts again
            assertThat(before.getLastPlaybackState()).isNull() // Resume would look the row up in the library that is there now

            val after = PlaybackStateStore(AppStart(phone))
            assertThat(after.getLastPlaybackState()).isNull()
            after.savePosition(3L, 0L, 0)
            assertThat(after.getLastPlaybackState()!!.queueTrackIds).isEmpty() // nor does the old queue come back with a new song
            val wedding = playing(3L, 9_000L, 0, listOf(3L), PlaybackSource.Playlist(4L, "Wedding"))
            after.save(wedding)
            assertThat(PlaybackStateStore(AppStart(phone)).getLastPlaybackState()).isEqualTo(wedding)
        } finally {
            PlaybackStateStore(first).clear() // one file per process, so what is in it would outlive this test
        }
    }

    @Test fun `what was playing before the update is still there after it, also on a phone that had restored`() = runBlocking<Unit> {
        phone.getSharedPreferences("library_swaps", Context.MODE_PRIVATE).edit().putLong("count", 1L).commit()
        val file = PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "playback_state.preferences_pb") }
        file.edit {
            it[longPreferencesKey("last_track_id")] = 12L
            it[longPreferencesKey("last_position_ms")] = 61_000L
            it[stringPreferencesKey("last_queue_ids")] = "11,12"
        }

        val updated = AppStart(phone)
        val last = PlaybackStateStore(file, updated).getLastPlaybackState()!!
        assertThat(last.trackId).isEqualTo(12L)
        assertThat(last.positionMs).isEqualTo(61_000L)

        LibrarySwaps.note(updated)
        assertThat(PlaybackStateStore(file, AppStart(phone)).getLastPlaybackState()).isNull()
    }
}
