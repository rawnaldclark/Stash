// EqStoreTest.kt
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
class EqStoreTest {
  private lateinit var store: EqStore
  private lateinit var file: File

  @Before fun setUp() {
    val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
    file = ctx.preferencesDataStoreFile("eq_state_test")
    val ds = PreferenceDataStoreFactory.create { file }
    store = EqStore(ds)
  }

  @After fun tearDown() { file.delete() }

  private val v1Raw =
    """{"schemaVersion":1,"enabled":true,"presetId":"bass","gainsDb":[5.0,3.0,0.0,0.0,0.0],"preampDb":-3.0,"bassBoostDb":0.0,"customPresets":[]}"""

  @Test fun `read on missing key returns the default, off`() = runBlocking {
    val s = store.read()
    assertThat(s.on).isFalse()
    assertThat(s).isEqualTo(EqState())
    assertThat(store.hasV2()).isFalse()
  }

  @Test fun `write then read round-trip`() = runBlocking {
    val original = EqState(on = true, bands = EqLooks.builtIn("vocal")!!.bands, bass = 1.5, treble = -0.5, look = "vocal",
      looks = listOf(Look("u_1", "Car", List(10) { 2.0 })))
    store.write(original)
    assertThat(store.read()).isEqualTo(original)
    assertThat(store.hasV2()).isTrue()
  }

  @Test fun `corrupted JSON falls back to default`() = runBlocking {
    store.writeRaw("{ this is not valid json }")
    assertThat(store.read()).isEqualTo(EqState())
  }

  @Test fun `v1 alone reads as its migration - and writing v2 leaves the v1 key where it is`() = runBlocking {
    store.writeRawV1(v1Raw)
    val read = store.read()
    assertThat(read.on).isTrue()
    assertThat(read.bands).containsExactly(2.0, 5.0, 2.5, 3.0, 1.0, 0.0, 0.0, 0.0, 0.0, 0.0).inOrder()
    store.write(read.copy(on = false))
    assertThat(store.read().on).isFalse()
    // An older build installed over this one still finds its own settings.
    assertThat(store.readV1()!!.enabled).isTrue()
    assertThat(store.readV1()!!.gainsDb.toList()).containsExactly(5f, 3f, 0f, 0f, 0f).inOrder()
  }

  @Test fun `the DAC answers are kept by DAC`() = runBlocking<Unit> {
    assertThat(store.readDacAnswers()).isEmpty()
    store.writeDacAnswers(mapOf("usb:FiiO KA3" to true, "usb:Apple USB-C" to false))
    assertThat(store.readDacAnswers()).containsExactly("usb:FiiO KA3", true, "usb:Apple USB-C", false)
  }
}
