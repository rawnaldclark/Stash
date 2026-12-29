package com.stash.core.data.prefs

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlinx.coroutines.runBlocking

/** Stash Bot is off until someone turns it on. A new store on a new file per test, so "never touched" really is. */
class StashBotPreferenceTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun `never touched reads off, and a yes and a later no are both kept`() = runBlocking {
        val file = folder.newFile("stash_bot_preference.preferences_pb").also { it.delete() }
        val preference = StashBotPreferencesManager(PreferenceDataStoreFactory.create { file })
        assertFalse(preference.current())

        preference.setEnabled(true)
        assertTrue(preference.current())

        preference.setEnabled(false)
        assertFalse(preference.current())
    }

    @Test fun `the test double starts off too`() = runBlocking {
        assertFalse(StashBotPreference.Fixed().current())
    }
}
