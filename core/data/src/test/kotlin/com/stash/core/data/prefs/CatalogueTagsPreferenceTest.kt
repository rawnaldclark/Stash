package com.stash.core.data.prefs

import android.content.Context
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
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
class CatalogueTagsPreferenceTest {
    private lateinit var context: Context
    private lateinit var preference: CatalogueTagsPreference
    private lateinit var file: File

    @Before fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        file = context.preferencesDataStoreFile("catalogue_tags_preference")
        if (file.exists()) file.delete()
        preference = CatalogueTagsPreference(context)
    }

    @After fun tearDown() {
        if (file.exists()) file.delete()
    }

    @Test fun `on until the user turns it off, then stays off, and back on`() = runTest {
        assertTrue("on by default", preference.current())
        assertTrue(preference.enabled.first())

        preference.setEnabled(false)
        assertFalse(preference.current())
        assertFalse(preference.enabled.first())

        preference.setEnabled(true)
        assertTrue(preference.current())
    }
}
