package com.stash.data.download.prefs

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.model.QualityTier
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** YouTube quality as it's saved. A restored backup brings the old file back, so its names count too. */
@RunWith(RobolectricTestRunner::class)
class QualityPreferencesManagerTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val saved = stringPreferencesKey("quality_tier")
    private val prefs = QualityPreferencesManager(context)

    // One DataStore for the whole test process: empty it before each test.
    @Before fun clean() {
        runBlocking { context.qualityDataStore.edit { it.clear() } }
    }

    @Test fun `nothing saved is Max`() = runTest {
        assertThat(prefs.qualityTier.first()).isEqualTo(QualityTier.MAX)
    }

    @Test fun `a saved step that went is Max, the others stay what they were`() = runTest {
        mapOf(
            "MAX" to QualityTier.MAX,
            "BEST" to QualityTier.MAX,
            "HIGH" to QualityTier.MAX,
            "NORMAL" to QualityTier.NORMAL,
            "LOW" to QualityTier.LOW,
        ).forEach { (name, step) ->
            context.qualityDataStore.edit { it[saved] = name }
            assertThat(prefs.qualityTier.first()).isEqualTo(step)
        }
    }

    @Test fun `a picked step is kept`() = runTest {
        prefs.setQualityTier(QualityTier.LOW)
        assertThat(prefs.qualityTier.first()).isEqualTo(QualityTier.LOW)
        assertThat(context.qualityDataStore.data.first()[saved]).isEqualTo("LOW")
    }
}
