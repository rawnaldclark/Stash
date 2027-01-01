package com.stash.core.media.bluetooth

import android.Manifest
import android.app.Application
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow

/** Finding the headphones against Android's own classes: the permission, one or two devices, and letting go. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class ReflectionBluetoothCodecAccessTest {

    private lateinit var app: Application
    private lateinit var adapter: BluetoothAdapter
    private lateinit var a2dp: BluetoothA2dp
    private lateinit var access: ReflectionBluetoothCodecAccess

    private val first = "AA:BB:CC:DD:EE:FF"
    private val second = "11:22:33:44:55:66"

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        adapter = app.getSystemService(BluetoothManager::class.java).adapter
        a2dp = Shadow.newInstanceOf(BluetoothA2dp::class.java)
        shadowOf(adapter).setProfileProxy(BluetoothProfile.A2DP, a2dp)
        access = ReflectionBluetoothCodecAccess(app)
    }

    private fun allow() = shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT)

    private fun connect(address: String): BluetoothDevice =
        adapter.getRemoteDevice(address).also { shadowOf(a2dp).addDevice(it, BluetoothProfile.STATE_CONNECTED) }

    @Test
    fun `without the permission nothing is asked of Bluetooth`() {
        connect(first)

        assertThat(access.activeDevice()).isNull()
        assertThat(access.codecStatus(first)).isNull()
        assertThat(access.state).isEqualTo(CodecAccessState.NO_PERMISSION)

        allow()
        assertThat(access.activeDevice()?.address).isEqualTo(first)
        assertThat(access.state).isEqualTo(CodecAccessState.READY)
    }

    @Test
    fun `nothing connected is no device, not a refusal`() {
        allow()

        assertThat(access.activeDevice()).isNull()
        assertThat(access.state).isEqualTo(CodecAccessState.NO_DEVICE)
    }

    @Test
    fun `of two devices the active one is meant, and none when Android names none`() {
        allow()
        connect(first)
        val other = connect(second)
        assertThat(access.activeDevice()).isNull()
        assertThat(access.state).isEqualTo(CodecAccessState.NO_DEVICE)

        // Hidden in the SDK, like getActiveDevice, which the code under test reaches the same way.
        BluetoothA2dp::class.java.getMethod("setActiveDevice", BluetoothDevice::class.java).invoke(a2dp, other)
        assertThat(access.activeDevice()?.address).isEqualTo(second)
    }

    @Test
    fun `letting go closes the proxy, and the next call asks for one again`() {
        allow()
        connect(first)
        assertThat(access.activeDevice()).isNotNull()

        access.release()
        assertThat(shadowOf(adapter).hasActiveProfileProxy(BluetoothProfile.A2DP)).isFalse()
        assertThat(access.state).isEqualTo(CodecAccessState.NO_DEVICE)

        shadowOf(adapter).setProfileProxy(BluetoothProfile.A2DP, a2dp)
        assertThat(access.activeDevice()?.address).isEqualTo(first)
    }
}
