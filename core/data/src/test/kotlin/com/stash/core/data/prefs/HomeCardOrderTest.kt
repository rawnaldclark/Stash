package com.stash.core.data.prefs

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The order of Home's cards (Daily Discover and the mixes), through the real DataStore. */
@RunWith(RobolectricTestRunner::class)
class HomeCardOrderTest {
    private lateinit var context: Context

    // The DataStore instance outlives a test, so each test starts from an empty store.
    @Before fun setUp() = runTest {
        context = ApplicationProvider.getApplicationContext()
        context.homeSectionsDataStore.edit { it.clear() }
    }

    @Test fun `nothing is saved until the cards are reordered, then the order is kept`() = runTest {
        val pref = HomeSectionsPreference(context)
        val sections = pref.order.first()
        assertEquals(emptyList<String>(), pref.cardOrder.first())
        pref.setCardOrder(listOf("12", DISCOVER_CARD_KEY, "9"))
        assertEquals(listOf("12", DISCOVER_CARD_KEY, "9"), HomeSectionsPreference(context).cardOrder.first())
        // The sections' own order is another choice
        assertEquals(sections, pref.order.first())
    }

    @Test fun `a card that isn't on Home right now keeps its place`() = runTest {
        val pref = HomeSectionsPreference(context)
        pref.setCardOrder(listOf("12", DISCOVER_CARD_KEY, "9", "4"))
        // Daily Discover minimized, the others turned round
        pref.setCardOrder(listOf("4", "9", "12"))
        assertEquals(listOf("4", DISCOVER_CARD_KEY, "9", "12"), pref.cardOrder.first())
    }

    @Test fun `a card made since the last reorder is saved where it was put`() {
        assertEquals(listOf("30", "1", "2"), mergedCardOrder(saved = listOf("1", "2"), shown = listOf("30", "1", "2")))
        assertEquals(listOf("1", "hidden", "30", "2"), mergedCardOrder(saved = listOf("2", "hidden", "1"), shown = listOf("1", "30", "2")))
    }
}
