package com.stash.core.data.prefs

import android.content.Context
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class DiscordStatusPreferenceTest {
    private lateinit var preference: DiscordStatusPreference
    private lateinit var file: File

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        // A DataStore file, so the settings backup (datastore/) carries the options.
        file = context.preferencesDataStoreFile("discord_status_preference")
        if (file.exists()) file.delete()
        preference = DiscordStatusPreference(context)
    }

    @After fun tearDown() {
        if (file.exists()) file.delete()
    }

    @Test fun `the status reads as it always did until something is chosen, then keeps the choice`() = runTest {
        assertEquals(
            DiscordStatusOptions(DiscordStatusVerb.LISTENING, DiscordStatusLine.TITLE, title = ""),
            preference.options.first(),
        )

        preference.setVerb(DiscordStatusVerb.PLAYING)
        preference.setLine(DiscordStatusLine.ARTIST)
        preference.setTitle("  my\nrecords  ")
        assertEquals(
            DiscordStatusOptions(DiscordStatusVerb.PLAYING, DiscordStatusLine.ARTIST, title = "my records"),
            preference.options.first(),
        )

        preference.setTitle("   ")
        assertEquals("", preference.options.first().title)
    }

    @Test fun `a title is cut to what Discord takes, never through an emoji`() {
        assertEquals("a".repeat(128), DiscordStatusPreference.cleanTitle("a".repeat(300)))
        assertEquals("a".repeat(127), DiscordStatusPreference.cleanTitle("a".repeat(127) + "🎧"))
        assertEquals("a".repeat(126) + "🎧", DiscordStatusPreference.cleanTitle("a".repeat(126) + "🎧"))
    }
}
