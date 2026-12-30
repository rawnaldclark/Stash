// LoudnessStoreTest.kt
package com.stash.core.media.equalizer

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class LoudnessStoreTest {
  private lateinit var store: LoudnessStore
  private lateinit var file: File

  @Before fun setUp() {
    val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
    file = ctx.preferencesDataStoreFile("loudness_state_test")
    val ds = PreferenceDataStoreFactory.create { file }
    store = LoudnessStore(ds)
  }

  @After fun tearDown() { file.delete() }

  @Test fun `read on missing key returns default with enabled true and target -14`() = runBlocking {
    val s = store.read()
    assertThat(s.enabled).isTrue()
    assertThat(s.targetLufs).isEqualTo(-14f)
    assertThat(s).isEqualTo(LoudnessState())
  }

  @Test fun `write then read round-trip`() = runBlocking {
    val original = LoudnessState(enabled = false, targetLufs = -11f)
    store.write(original)
    val restored = store.read()
    assertThat(restored).isEqualTo(original)
  }

  /** Nobody's streams change until they turn it on. */
  @Test fun `streamed songs are left as they are in a new app and in an updated one`() = runBlocking {
    assertThat(store.read().streams).isFalse()
    // As 0.9.129 wrote it.
    store.writeRaw("""{"enabled":true,"targetLufs":-14.0,"currentTrackGainDb":-3.5,"currentTargetGainDb":-3.5}""")
    assertThat(store.read().streams).isFalse()
    assertThat(store.read().enabled).isTrue()
  }

  @Test fun `corrupted JSON falls back to default`() = runBlocking {
    store.writeRaw("{bad}")
    val s = store.read()
    assertThat(s).isEqualTo(LoudnessState())
  }

  @Test fun `the volume boost is kept - off for a record from before it, within its range whatever was written`() = runBlocking {
    store.write(LoudnessState(boostDb = 6f))
    assertThat(store.read().boostDb).isEqualTo(6f)
    store.writeRaw("""{"enabled":false,"targetLufs":-14.0,"currentTrackGainDb":2.0,"currentTargetGainDb":2.0}""")
    assertThat(store.read()).isEqualTo(LoudnessState(enabled = false, currentTrackGainDb = 2f, currentTargetGainDb = 2f))
    store.writeRaw("""{"boostDb":60.0}""")
    assertThat(store.read().boostDb).isEqualTo(LoudnessState.BOOST_MAX_DB)
  }
}
