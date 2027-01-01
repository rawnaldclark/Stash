package com.stash.core.data.mix.v2

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

/** When a mix looks for more songs: only once the ones nobody heard run low, and not every day in a genre with nothing more to give. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class MixStockTest {

    private val prefs = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences(MixSearches.PREFS_NAME, Context.MODE_PRIVATE)
    private var now = 1_800_000_000_000L
    private val searches = MixSearches(prefs) { now }

    @Before fun clear() { prefs.edit().clear().commit() }

    private fun later(hours: Long) { now += TimeUnit.HOURS.toMillis(hours) }

    @Test fun `a mix of fifteen looks for three days of songs, and again with less than two left`() {
        val stock = MixStock(15)
        assertEquals(45, stock.want)
        assertTrue(stock.enough(30))
        assertFalse(stock.enough(29))
    }

    @Test fun `a long mix looks for as many as one search gives, and what that finds is enough`() {
        val stock = MixStock(50)
        assertEquals(MixPool.WANT, stock.want)
        assertTrue(stock.enough(stock.want))
        assertFalse(stock.enough(49))
    }

    @Test fun `a mix with no place for finds never looks for any`() {
        assertTrue(MixStock(0).enough(0))
    }

    @Test fun `after a good search the nights rest a day, and the listener never waits`() {
        assertFalse(searches.rests(1, "house", byHand = false))
        searches.searched(1, "house", poor = false)
        later(24)
        assertTrue(searches.rests(1, "house", byHand = false))
        assertFalse(searches.rests(1, "house", byHand = true))
        assertFalse(searches.rests(2, "house", byHand = false))
        later(24)
        assertFalse(searches.rests(1, "house", byHand = false))
    }

    @Test fun `a genre with little to give is left alone for most of a week`() {
        searches.searched(1, "dream pop+shoegaze", poor = true)
        later(5 * 24)
        assertTrue(searches.rests(1, "dream pop+shoegaze", byHand = false))
        later(24)
        assertFalse(searches.rests(1, "dream pop+shoegaze", byHand = false))
    }

    @Test fun `asked by hand it is tried again after an hour`() {
        searches.searched(1, "zydeco", poor = true)
        assertTrue(searches.rests(1, "zydeco", byHand = true))
        later(1)
        assertFalse(searches.rests(1, "zydeco", byHand = true))
    }

    @Test fun `other picks, or a clock set back, hold nothing up`() {
        searches.searched(1, "house|1990-1999", poor = true)
        assertFalse(searches.rests(1, "techno", byHand = false))
        assertTrue(searches.rests(1, "house|1990-1999", byHand = false))
        later(-48)
        assertFalse(searches.rests(1, "house|1990-1999", byHand = false))
    }
}
