package com.stash.core.data.prefs

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class NowPlayingPreferenceTest {
    private lateinit var context: Context
    private lateinit var preference: NowPlayingPreference
    private lateinit var file: File

    @Before fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        file = context.preferencesDataStoreFile("now_playing_preference")
        if (file.exists()) file.delete()
        preference = NowPlayingPreference(context)
    }

    @After fun tearDown() {
        // The preferencesDataStore delegate is one instance per process, so deleting the file does
        // not reset what it holds in memory: put the pins back for whichever test runs next.
        kotlinx.coroutines.runBlocking { preference.resetPinnedActions() }
        if (file.exists()) file.delete()
    }

    @Test fun ambientAnimation_defaultsToTrue() = runTest {
        assertTrue(preference.ambientAnimationEnabled.first())
    }

    @Test fun `a fresh install opens Now Playing as the owner set it up`() = runTest {
        // Full art on, the whole cover, a slow pan over a solid blend, the title at the left.
        assertTrue(preference.fullArt.first())
        org.junit.Assert.assertEquals(1f, preference.fullArtZoom.first(), 0.0001f)
        org.junit.Assert.assertEquals(FullArtPan.SLOW, preference.fullArtPan.first())
        org.junit.Assert.assertEquals(FullArtBlend.SOLID, preference.fullArtBlend.first())
        org.junit.Assert.assertEquals(NpTitleAlign.START, preference.titleAlign.first())
        // Unchanged: the sleep timer beside the title, Discogs art and the cycle on.
        org.junit.Assert.assertEquals(TitleButton.SLEEP_TIMER, preference.titleButton.first())
        assertTrue(preference.discogsArt.first())
        assertTrue(preference.cycleAlbumArt.first())
    }

    @Test fun `covers change as they always did until an animation is picked, and again once it is off`() = runTest {
        org.junit.Assert.assertEquals(null, preference.coverTransition.first())
        preference.setCoverTransition(com.stash.core.model.CoverTransition.CUBE)
        org.junit.Assert.assertEquals(com.stash.core.model.CoverTransition.CUBE, preference.coverTransition.first())
        preference.setCoverTransition(null)
        org.junit.Assert.assertEquals(null, preference.coverTransition.first())
    }

    @Test fun `Discogs answering again after turning Stash away counts as turned on`() = runTest {
        preference.discogsRefused(at = 1_000L)
        org.junit.Assert.assertEquals(1_000L, preference.discogsRefusedAt.first())
        assertTrue(preference.discogsArt.first()) // the listener's own setting stays

        preference.discogsAnswered(at = 2_000L)
        org.junit.Assert.assertEquals(0L, preference.discogsRefusedAt.first())
        org.junit.Assert.assertEquals(2_000L, preference.discogsArtOnSince.first())
        assertTrue(preference.discogsArt.first())
    }

    @Test fun `coming from the version without a server, Discogs is asked at once and the albums looked up without it are asked again`() = runTest {
        val refused = longPreferencesKey("discogs_refused_at")
        val from = preferencesOf(refused to 5_000L, booleanPreferencesKey("cycle_album_art") to false)
        val migration = DiscogsWithoutServer(now = { 9_000L })
        assertTrue(migration.shouldMigrate(from))
        val to = migration.migrate(from)
        assertFalse(refused in to)
        org.junit.Assert.assertEquals(9_000L, to[longPreferencesKey("discogs_art_on_since")])
        org.junit.Assert.assertEquals("the rest stays", false, to[booleanPreferencesKey("cycle_album_art")])
        assertFalse("once", migration.shouldMigrate(to))
    }

    @Test fun `turning Discogs art on tries Discogs again at once, turning it off does not`() = runTest {
        preference.discogsRefused(at = 1_000L)
        preference.setDiscogsArt(false)
        org.junit.Assert.assertEquals(1_000L, preference.discogsRefusedAt.first())
        preference.setDiscogsArt(true)
        org.junit.Assert.assertEquals(0L, preference.discogsRefusedAt.first())
    }

    @Test fun ambientStyle_defaultsToSoftGlow() = runTest {
        org.junit.Assert.assertEquals(AmbientStyle.SOFT_GLOW, preference.ambientStyle.first())
    }

    @Test fun ambientStyle_persistsClassicAndBack() = runTest {
        preference.setAmbientStyle(AmbientStyle.CLASSIC)
        org.junit.Assert.assertEquals(AmbientStyle.CLASSIC, preference.ambientStyle.first())
        preference.setAmbientStyle(AmbientStyle.SOFT_GLOW)
        org.junit.Assert.assertEquals(AmbientStyle.SOFT_GLOW, preference.ambientStyle.first())
    }

    @Test fun pinnedActions_defaultToRadioAndQueue() = runTest {
        org.junit.Assert.assertEquals(NowPlayingAction.DefaultPins, preference.pinnedActions.first())
    }

    @Test fun pinnedActions_persistIncludingEmpty() = runTest {
        val pins = setOf(NowPlayingAction.RADIO, NowPlayingAction.LYRICS, NowPlayingAction.SHARE)
        preference.setPinnedActions(pins)
        org.junit.Assert.assertEquals(pins, preference.pinnedActions.first())
        // Unpinning everything is a real choice, not "unset": it must not fall back to the default.
        preference.setPinnedActions(emptySet())
        org.junit.Assert.assertEquals(emptySet<NowPlayingAction>(), preference.pinnedActions.first())
    }

    @Test fun pinnedActions_resetRestoresTheDefault() = runTest {
        preference.setPinnedActions(setOf(NowPlayingAction.SHARE))
        preference.resetPinnedActions()
        org.junit.Assert.assertEquals(NowPlayingAction.DefaultPins, preference.pinnedActions.first())
    }

    @Test fun togglePin_twoConcurrentTogglesBothLand() = runTest {
        // Two quick taps in the editor: each toggle is one DataStore transaction, so the second
        // reads the first's write instead of a stale set (which used to drop a pin).
        kotlinx.coroutines.coroutineScope {
            launch(kotlinx.coroutines.Dispatchers.IO) { preference.togglePin(NowPlayingAction.SHARE) }
            launch(kotlinx.coroutines.Dispatchers.IO) { preference.togglePin(NowPlayingAction.DOWNLOAD) }
        }
        org.junit.Assert.assertEquals(
            setOf(NowPlayingAction.RADIO, NowPlayingAction.QUEUE, NowPlayingAction.SHARE, NowPlayingAction.DOWNLOAD),
            preference.pinnedActions.first(),
        )
    }

    @Test fun togglePin_capHoldsUnderConcurrentPins() = runTest {
        // Every other action races for the three free places: exactly three win, the rest are refused.
        val results = kotlinx.coroutines.coroutineScope {
            NowPlayingAction.entries.filter { it !in NowPlayingAction.DefaultPins }.map { action ->
                async(kotlinx.coroutines.Dispatchers.IO) { preference.togglePin(action) }
            }.map { it.await() }
        }
        org.junit.Assert.assertEquals(NowPlayingAction.MAX_PINS - 2, results.count { it })
        org.junit.Assert.assertEquals(NowPlayingAction.MAX_PINS, preference.pinnedActions.first().size)
    }

    @Test fun togglePin_unpinsAndReportsTheRefusal() = runTest {
        assertTrue(preference.togglePin(NowPlayingAction.RADIO))
        org.junit.Assert.assertEquals(setOf(NowPlayingAction.QUEUE), preference.pinnedActions.first())
        preference.setPinnedActions(NowPlayingAction.entries.take(NowPlayingAction.MAX_PINS).toSet())
        assertFalse(preference.togglePin(NowPlayingAction.FLAG_WRONG_MATCH))
    }

    // The DataStore is one per process (see tearDown), so these start from whatever is stored.
    @Test fun `toggleFullArt turns full art over and back`() = runTest {
        val before = preference.fullArt.first()
        preference.toggleFullArt()
        org.junit.Assert.assertEquals(!before, preference.fullArt.first())
        preference.toggleFullArt()
        org.junit.Assert.assertEquals(before, preference.fullArt.first())
    }

    @Test fun `two quick Full art taps are two flips`() = runTest {
        // Each toggle reads and writes in one transaction: neither works from a value the other is
        // about to change, so the two land as off-then-on (they used to both write the same answer).
        val before = preference.fullArt.first()
        kotlinx.coroutines.coroutineScope {
            launch(kotlinx.coroutines.Dispatchers.IO) { preference.toggleFullArt() }
            launch(kotlinx.coroutines.Dispatchers.IO) { preference.toggleFullArt() }
        }
        org.junit.Assert.assertEquals(before, preference.fullArt.first())
    }

    @Test fun ambientAnimation_persistsFalseAndTrue() = runTest {
        preference.setAmbientAnimationEnabled(false)
        assertFalse(preference.ambientAnimationEnabled.first())
        preference.setAmbientAnimationEnabled(true)
        assertTrue(preference.ambientAnimationEnabled.first())
    }
}
