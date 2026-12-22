package com.stash.core.data.prefs

import android.content.Context
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class OtherAppSoundPreferenceTest {

    private lateinit var prefs: OtherAppSoundPreferencesManager
    private lateinit var file: File

    @Before
    fun setUp() {
        val context: Context = ApplicationProvider.getApplicationContext()
        file = context.preferencesDataStoreFile("other_app_sound_preferences")
        if (file.exists()) file.delete()
        prefs = OtherAppSoundPreferencesManager(context)
    }

    @After
    fun tearDown() {
        if (file.exists()) file.delete()
    }

    @Test
    fun `lowering is the choice until another is made`() = runTest {
        assertThat(prefs.choice.first()).isEqualTo(OtherAppSound.LOWER)
    }

    @Test
    fun `each choice is kept`() = runTest {
        for (choice in listOf(OtherAppSound.PAUSE, OtherAppSound.KEEP, OtherAppSound.LOWER)) {
            prefs.setChoice(choice)
            assertThat(prefs.choice.first()).isEqualTo(choice)
        }
    }
}
