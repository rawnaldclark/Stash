package com.stash.app.cast

import com.stash.app.cast.dlna.DlnaControl
import com.stash.app.cast.dlna.DlnaRenderer
import com.stash.app.cast.dlna.DlnaService
import com.stash.core.media.cast.CastConnection
import com.stash.core.media.cast.CastDevice
import com.stash.core.media.cast.CastDevices
import com.stash.core.media.cast.CastRemote
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SpeakerDevicesTest {
    private val google = object : CastDevices {
        override val connection = MutableStateFlow<CastConnection>(CastConnection.Unavailable)
        override val remote = MutableStateFlow<CastRemote?>(null)
        override val devices = MutableStateFlow<List<CastDevice>>(emptyList())
        var picked: String? = null
        override fun connect(deviceId: String) { picked = deviceId }
        override fun disconnect() { picked = null }
        override fun startScan() = Unit
        override fun stopScan() = Unit
    }
    private val renderer = DlnaRenderer(
        "uuid:1", "Room", DlnaService("urn:schemas-upnp-org:service:AVTransport:1", "http://192.168.1.9/control".toHttpUrl()), null,
    )

    @Test fun `without Play Services a renderer remains connected after the sheet closes`() = runTest {
        val outputs = SpeakerDevices(google, { MutableStateFlow(listOf(renderer)) }, { DlnaControl(it) }, { error(it) }, backgroundScope)
        outputs.startScan()
        runCurrent()
        assertEquals(CastConnection.Disconnected, outputs.connection.value)
        val choice = outputs.devices.value.single()
        assertEquals("Room · DLNA", choice.name)
        outputs.connect(choice.id)
        runCurrent()
        outputs.stopScan()
        runCurrent()
        assertEquals(emptyList<CastDevice>(), outputs.devices.value)
        assertEquals(CastConnection.Connected(choice.name), outputs.connection.value)
        assertNotNull(outputs.remote.value)
        outputs.disconnect()
        runCurrent()
        assertNull(outputs.remote.value)
        assertEquals(CastConnection.Disconnected, outputs.connection.value)
    }

    @Test fun `same name offers both protocols and a cancelled connection cannot steal playback`() = runTest {
        google.connection.value = CastConnection.Disconnected
        google.devices.value = listOf(CastDevice("route", "Room"))
        val outputs = SpeakerDevices(
            google, { MutableStateFlow(listOf(renderer)) }, { delay(500); DlnaControl(it) }, { error(it) }, backgroundScope,
        )
        outputs.startScan()
        runCurrent()
        assertEquals(listOf("Room", "Room · DLNA"), outputs.devices.value.map { it.name })
        outputs.connect(outputs.devices.value.last().id)
        runCurrent()
        assertEquals(CastConnection.Connecting("Room · DLNA"), outputs.connection.value)
        outputs.disconnect()
        outputs.connect("route")
        advanceTimeBy(1_000)
        assertEquals("route", google.picked)
        assertNull(outputs.remote.value)
    }
}
