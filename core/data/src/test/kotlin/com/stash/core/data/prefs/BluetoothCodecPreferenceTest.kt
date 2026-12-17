package com.stash.core.data.prefs

import android.content.Context
import androidx.datastore.preferences.preferencesDataStoreFile
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.model.bluetooth.BluetoothCodecProfile
import com.stash.core.model.bluetooth.BluetoothCodecTypes
import com.stash.core.model.bluetooth.BluetoothSampleRates
import com.stash.core.model.bluetooth.LdacQuality
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

/**
 * The Bluetooth codec store against a real DataStore. Its DataStore is a process-wide singleton, so
 * every test clears it before and after (as [TuningPreferencesManagerTest] does with its own values).
 */
@RunWith(RobolectricTestRunner::class)
class BluetoothCodecPreferenceTest {

    private lateinit var context: Context
    private lateinit var prefs: BluetoothCodecPreferencesManager
    private lateinit var file: File

    private val ldac = BluetoothCodecProfile(
        codecType = BluetoothCodecTypes.LDAC,
        sampleRate = BluetoothSampleRates.SR_96000,
        bitsPerSample = 2,
        channelMode = 2,
        codecSpecific1 = LdacQuality.Kbps_990,
        codecSpecific4 = 4L,
    )

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        file = context.preferencesDataStoreFile("bluetooth_codec_preferences")
        if (file.exists()) file.delete()
        prefs = BluetoothCodecPreferencesManager(context)
    }

    @After
    fun tearDown() {
        if (file.exists()) file.delete()
    }

    /** Run [block] on an empty store and leave it empty. */
    private fun onEmptyStore(block: suspend (BluetoothCodecPreferencesManager) -> Unit) = runTest {
        prefs.devices.first().keys.forEach { prefs.forget(it) }
        prefs.setEnabled(false)
        block(prefs)
        prefs.devices.first().keys.forEach { prefs.forget(it) }
        prefs.setEnabled(false)
    }

    @Test
    fun defaultsToOffAndNoDevices() = onEmptyStore { store ->
        assertThat(store.enabled.first()).isFalse()
        assertThat(store.devices.first()).isEmpty()
    }

    @Test
    fun enabled_roundTrips() = onEmptyStore { store ->
        store.setEnabled(true)
        assertThat(store.enabled.first()).isTrue()

        store.setEnabled(false)
        assertThat(store.enabled.first()).isFalse()
    }

    @Test
    fun aProfile_isKeptUnderTheUppercaseAddress_andRoundTrips() = onEmptyStore { store ->
        store.save("aa:bb:cc:dd:ee:ff", ldac)

        assertThat(store.devices.first()).containsExactly("AA:BB:CC:DD:EE:FF", ldac)
    }

    @Test
    fun savingAgain_replacesTheProfileUnderOneKeyWhateverTheCase() = onEmptyStore { store ->
        store.save("AA:BB:CC:DD:EE:FF", ldac)
        val aac = BluetoothCodecProfile(codecType = BluetoothCodecTypes.AAC)

        store.save("aa:bb:cc:dd:ee:ff", aac)

        assertThat(store.devices.first()).containsExactly("AA:BB:CC:DD:EE:FF", aac)
    }

    @Test
    fun forget_dropsOnlyThatDevice_andMatchesAnyCase() = onEmptyStore { store ->
        store.save("AA:BB:CC:DD:EE:FF", ldac)
        val other = BluetoothCodecProfile(codecType = BluetoothCodecTypes.AAC)
        store.save("11:22:33:44:55:66", other)

        store.forget("aa:bb:cc:dd:ee:ff")

        assertThat(store.devices.first()).containsExactly("11:22:33:44:55:66", other)
    }

    @Test
    fun forget_ofAnUnknownDevice_changesNothing() = onEmptyStore { store ->
        store.save("AA:BB:CC:DD:EE:FF", ldac)

        store.forget("00:00:00:00:00:00")

        assertThat(store.devices.first()).containsExactly("AA:BB:CC:DD:EE:FF", ldac)
    }

    @Test
    fun theMapSurvivesTheJsonRoundTrip_withEveryField() {
        val devices = mapOf(
            "AA:BB:CC:DD:EE:FF" to ldac,
            "11:22:33:44:55:66" to BluetoothCodecProfile(9, codecSpecific1 = 1L, codecSpecific2 = 2L, codecSpecific3 = 3L),
        )

        val decoded = BluetoothCodecPreferencesManager.decodeDevices(BluetoothCodecPreferencesManager.encodeDevices(devices))

        assertThat(decoded).isEqualTo(devices)
    }

    @Test
    fun textThatIsNotTheMap_readsAsNoDevices() {
        assertThat(BluetoothCodecPreferencesManager.decodeDevices(null)).isEmpty()
        assertThat(BluetoothCodecPreferencesManager.decodeDevices("")).isEmpty()
        assertThat(BluetoothCodecPreferencesManager.decodeDevices("not json")).isEmpty()
        assertThat(BluetoothCodecPreferencesManager.decodeDevices("{\"AA:BB:CC:DD:EE:FF\":{\"codecType\":\"four\"}}")).isEmpty()
    }
}
