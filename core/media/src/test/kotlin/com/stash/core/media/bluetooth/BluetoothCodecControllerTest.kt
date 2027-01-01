package com.stash.core.media.bluetooth

import android.app.Activity
import android.content.Context
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.prefs.BluetoothCodecPreference
import com.stash.core.model.bluetooth.BluetoothCodecProfile
import com.stash.core.model.bluetooth.BluetoothCodecTypes
import com.stash.core.model.bluetooth.BluetoothSampleRates
import com.stash.core.model.bluetooth.BluetoothBitsPerSample
import com.stash.core.model.bluetooth.BluetoothChannelModes
import com.stash.core.model.bluetooth.LdacQuality
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test

/**
 * Exercises service startup, reconnects and read-only settings refreshes against a fake Bluetooth stack.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BluetoothCodecControllerTest {

    private val address = "AA:BB:CC:DD:EE:FF"
    private val headphones = ConnectedCodecDevice(address, "WH-1000XM5")

    private val ldac990 = BluetoothCodecProfile(
        codecType = BluetoothCodecTypes.LDAC,
        sampleRate = BluetoothSampleRates.SR_96000,
        bitsPerSample = BluetoothBitsPerSample.B24,
        channelMode = BluetoothChannelModes.STEREO,
        codecSpecific1 = LdacQuality.Kbps_990,
    )
    private val ldac330 = ldac990.copy(codecSpecific1 = LdacQuality.Kbps_330)
    private val sbc = BluetoothCodecProfile(BluetoothCodecTypes.SBC, BluetoothSampleRates.SR_44100, BluetoothBitsPerSample.B16)
    private val aac = BluetoothCodecProfile(BluetoothCodecTypes.AAC, BluetoothSampleRates.SR_44100, BluetoothBitsPerSample.B16)

    /** What LDAC and SBC headphones report: the current config has single flags, the capabilities bitmasks. */
    private fun statusOf(current: BluetoothCodecProfile, codecs: List<Int> = listOf(BluetoothCodecTypes.LDAC, BluetoothCodecTypes.SBC)) =
        CodecStatusInfo(
            current = current,
            selectable = codecs.map {
                BluetoothCodecProfile(it, sampleRate = 0x3F, bitsPerSample = 0x7, channelMode = 0x3)
            },
        )

    private val preference = FakeBluetoothCodecPreference()
    private val access = FakeBluetoothCodecAccess()
    private val association = FakeCompanionDeviceAssociation()
    private val context: Context = mockk(relaxed = true)

    /** The controllers' scope: on the test scheduler, but foreground (backgroundScope's work is only run when the test body is idle). */
    private val scopes = mutableListOf<CoroutineScope>()

    @After
    fun tearDown() {
        scopes.forEach { it.cancel() }
    }

    private fun TestScope.controller(sdk: Int = 33, settleMs: Long = 0L, statusPollMs: Long = 250L): BluetoothCodecController {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + Job())
        scopes += scope
        return BluetoothCodecController(
            context = context,
            preference = preference,
            access = access,
            association = association,
            scope = scope,
            accessDispatcher = Dispatchers.Unconfined,
            settleMs = settleMs,
            statusPollMs = statusPollMs,
            sdk = sdk,
            clock = { testScheduler.currentTime },
        )
    }

    /** A started controller with nothing connected; its first look at the stack is done and forgotten. */
    private fun TestScope.started(): BluetoothCodecController {
        val controller = controller()
        controller.start()
        advanceUntilIdle()
        access.calls.clear()
        return controller
    }

    /** Headphones connected, the feature on, [saved] kept for them and the stack reporting [current]. */
    private fun headphonesOn(current: BluetoothCodecProfile, saved: BluetoothCodecProfile) {
        preference.enabledFlow.value = true
        preference.devicesFlow.value = mapOf(address to saved)
        access.device = headphones
        access.status = statusOf(current)
    }

    private fun setCalls() = access.calls.count { it == "set" }
    private fun statusCalls() = access.calls.count { it == "codecStatus" }
    @Test
    fun `Android 14 with an association writes once and verifies the result`() = runTest {
        headphonesOn(current = sbc, saved = ldac990)
        association.associated += address
        access.afterSet = statusOf(ldac990)
        val controller = controller(sdk = 34)
        controller.start(restore = true)
        advanceUntilIdle()
        assertThat(setCalls()).isEqualTo(1)
        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.APPLIED)
    }


    @Test
    fun `disabled reconnect does not touch Bluetooth`() = runTest {
        val controller = started()
        controller.onBluetoothAudioDeviceConnected()
        advanceUntilIdle()
        assertThat(access.calls).isEmpty()
    }

    @Test
    fun `Android 14 and 15 require authorization before a one-way write`() = runTest {
        for (sdk in 34..35) {
            headphonesOn(current = sbc, saved = ldac990)
            val controller = controller(sdk = sdk)
            controller.start(restore = true)
            advanceUntilIdle()
            assertThat(setCalls()).isEqualTo(0)
            controller.refreshDevices()
            advanceUntilIdle()
            assertThat(controller.state.value.access).isEqualTo(CodecAccessState.NEEDS_ASSOCIATION)
            controller.stop()
        }
    }
    @Test
    fun `reconnect with the headphones already on the saved settings - already set, nothing sent`() = runTest {
        val controller = started()
        headphonesOn(current = ldac990, saved = ldac990)

        controller.onBluetoothAudioDeviceConnected()
        advanceUntilIdle()

        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.ALREADY_SET)
        assertThat(setCalls()).isEqualTo(0)
        assertThat(controller.state.value.device).isEqualTo(headphones)
        assertThat(controller.state.value.status?.current).isEqualTo(ldac990)
        assertThat(controller.state.value.saved).isEqualTo(ldac990)
        assertThat(controller.state.value.access).isEqualTo(CodecAccessState.READY)
    }

    @Test
    fun `reconnect waits for the settle delay before reading the stack`() = runTest {
        val controller = controller(settleMs = 1_500L)
        controller.start()
        advanceUntilIdle()
        headphonesOn(current = ldac330, saved = ldac990)
        access.calls.clear()

        controller.onBluetoothAudioDeviceConnected()
        advanceTimeBy(1_499)
        runCurrent()
        assertThat(access.calls).isEmpty()

        advanceTimeBy(1)
        runCurrent()
        assertThat(access.calls).isNotEmpty()
    }

    // ---- 3. a restore ----

    @Test
    fun `reconnect with other settings - the saved settings are sent and polled until the stack reports them`() = runTest {
        val controller = started()
        headphonesOn(current = ldac330, saved = ldac990)
        access.afterSet = statusOf(ldac990)
        access.pollsBeforeApplied = 2

        controller.onBluetoothAudioDeviceConnected()
        runCurrent()

        // Sent at once; the apply is asynchronous, so the outcome waits for the stack to report it.
        assertThat(setCalls()).isEqualTo(1)
        assertThat(access.sent).isEqualTo(ldac990)
        assertThat(controller.state.value.lastResult).isNull()
        assertThat(controller.state.value.busy).isTrue()

        advanceTimeBy(100)
        runCurrent()
        assertThat(controller.state.value.lastResult).isNull()

        advanceTimeBy(100)
        runCurrent()
        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.APPLIED)
        assertThat(controller.state.value.busy).isFalse()
        assertThat(controller.state.value.status?.current).isEqualTo(ldac990)
    }

    @Test
    fun `reconnect restores adaptive LDAC from fixed quality`() = runTest {
        val controller = started()
        val adaptive = ldac990.copy(codecSpecific1 = LdacQuality.ADAPTIVE)
        headphonesOn(current = ldac990, saved = adaptive)
        access.afterSet = statusOf(adaptive)

        controller.onBluetoothAudioDeviceConnected()
        advanceUntilIdle()

        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.APPLIED)
        assertThat(setCalls()).isEqualTo(1)
    }

    @Test
    fun `the stack never reports the sent settings - failed, and not tried again until a reconnect`() = runTest {
        val controller = started()
        headphonesOn(current = ldac330, saved = ldac990)

        controller.onBluetoothAudioDeviceConnected()
        advanceUntilIdle()

        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.FAILED)
        assertThat(setCalls()).isEqualTo(1)
        assertThat(statusCalls()).isAtLeast(10)

        access.afterSet = statusOf(ldac990)
        controller.onBluetoothAudioDeviceConnected()
        advanceUntilIdle()
        assertThat(setCalls()).isEqualTo(2)
        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.APPLIED)
    }

    @Test
    fun `a reconnect during a restore restarts it`() = runTest {
        val controller = started()
        headphonesOn(current = ldac330, saved = ldac990)
        access.afterSet = statusOf(ldac990)
        access.pollsBeforeApplied = 3

        controller.onBluetoothAudioDeviceConnected()
        runCurrent()
        assertThat(setCalls()).isEqualTo(1)

        controller.onBluetoothAudioDeviceConnected()
        runCurrent()
        assertThat(setCalls()).isEqualTo(2)

        advanceUntilIdle()
        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.APPLIED)
    }

    @Test
    fun `a phone that takes seconds to switch codecs still counts as applied`() = runTest {
        val controller = started()
        headphonesOn(current = ldac330, saved = ldac990)
        access.afterSet = statusOf(ldac990)
        access.pollsBeforeApplied = 30 // three seconds, asked every 100 ms

        controller.onBluetoothAudioDeviceConnected(address)
        advanceUntilIdle()

        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.APPLIED)
    }

    @Test
    fun `a change confirmed after the restore gave up is not shown as failed`() = runTest {
        val controller = started()
        headphonesOn(current = ldac330, saved = ldac990)
        controller.onBluetoothAudioDeviceConnected(address)
        advanceUntilIdle()
        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.FAILED)

        access.status = statusOf(ldac990)
        controller.refreshDevices()
        advanceUntilIdle()

        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.ALREADY_SET)
    }

    @Test
    fun `applied is no longer shown once the listener picks another codec`() = runTest {
        val controller = started()
        headphonesOn(current = ldac330, saved = ldac990)
        access.afterSet = statusOf(ldac990)
        controller.onBluetoothAudioDeviceConnected(address)
        advanceUntilIdle()
        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.APPLIED)

        access.status = statusOf(sbc)
        controller.refreshDevices()
        advanceUntilIdle()

        assertThat(controller.state.value.lastResult).isNull()
        assertThat(setCalls()).isEqualTo(1)
    }

    @Test
    fun `another device connecting leaves the codec of the headphones in use alone`() = runTest {
        val controller = started()
        headphonesOn(current = sbc, saved = ldac990) // the listener chose SBC while connected

        controller.onBluetoothAudioDeviceConnected("11:22:33:44:55:66")
        advanceUntilIdle()

        assertThat(setCalls()).isEqualTo(0)
        assertThat(controller.state.value.device).isEqualTo(headphones)
        assertThat(controller.state.value.status?.current).isEqualTo(sbc)
    }

    @Test
    fun `another device coming and going doesn't end the restore of the headphones that just connected`() = runTest {
        val controller = controller(settleMs = 1_500L)
        controller.start()
        advanceUntilIdle()
        headphonesOn(current = sbc, saved = ldac990)
        access.afterSet = statusOf(ldac990)

        controller.onBluetoothAudioDeviceConnected(address)
        advanceTimeBy(500)
        controller.onBluetoothAudioDeviceConnected("11:22:33:44:55:66")
        advanceTimeBy(500)
        controller.onBluetoothAudioDeviceDisconnected("11:22:33:44:55:66")
        advanceUntilIdle()

        assertThat(setCalls()).isEqualTo(1)
        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.APPLIED)
    }

    // ---- headphones that can't take a codec change without disconnecting ----

    /** One connection: the change is sent, and the headphones leave [afterMs] later. */
    private fun TestScope.connectAndDrop(controller: BluetoothCodecController, afterMs: Long) {
        controller.onBluetoothAudioDeviceConnected(address)
        advanceTimeBy(afterMs)
        runCurrent()
        controller.onBluetoothAudioDeviceDisconnected(address)
        advanceTimeBy(1_000)
        runCurrent()
    }

    @Test
    fun `headphones that drop right after a codec change twice are left alone until saved again`() = runTest {
        val controller = started()
        headphonesOn(current = sbc, saved = ldac990)

        repeat(2) { connectAndDrop(controller, afterMs = 1_000) }
        assertThat(setCalls()).isEqualTo(2)

        // The third connection holds: nothing is sent, and the screen says the codec wasn't restored.
        controller.onBluetoothAudioDeviceConnected(address)
        advanceUntilIdle()
        assertThat(setCalls()).isEqualTo(2)
        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.FAILED)
        assertThat(controller.state.value.busy).isFalse()

        // An ordinary disconnect later doesn't start it over.
        advanceTimeBy(600_000)
        controller.onBluetoothAudioDeviceDisconnected(address)
        controller.onBluetoothAudioDeviceConnected(address)
        advanceUntilIdle()
        assertThat(setCalls()).isEqualTo(2)

        controller.saveCurrent(address)
        preference.devicesFlow.value = mapOf(address to ldac990)
        controller.onBluetoothAudioDeviceConnected(address)
        advanceUntilIdle()
        assertThat(setCalls()).isEqualTo(3)
    }

    @Test
    fun `headphones taken off a while after a codec change are restored every time`() = runTest {
        val controller = started()
        headphonesOn(current = sbc, saved = ldac990)

        repeat(4) { connectAndDrop(controller, afterMs = 60_000) }

        assertThat(setCalls()).isEqualTo(4)
    }

    // ---- 4. refusals ----

    @Test
    fun `set refused for lack of an association can retry on reconnect`() = runTest {
        val controller = started()
        headphonesOn(current = ldac330, saved = ldac990)
        access.refusal = CodecAccessException(CodecAccessState.NEEDS_ASSOCIATION, "no CDM association", null)

        controller.onBluetoothAudioDeviceConnected()
        advanceUntilIdle()

        assertThat(controller.state.value.access).isEqualTo(CodecAccessState.NEEDS_ASSOCIATION)
        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.FAILED_NO_ASSOCIATION)
        assertThat(setCalls()).isEqualTo(1)
        access.refusal = null
        access.state = CodecAccessState.READY
        access.afterSet = statusOf(ldac990)

        controller.onBluetoothAudioDeviceConnected()
        advanceUntilIdle()
        assertThat(setCalls()).isEqualTo(2)
        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.APPLIED)
        assertThat(controller.state.value.access).isEqualTo(CodecAccessState.READY)
    }

    @Test
    fun `set refused for a phone that does not allow it - failed, with the state saying so`() = runTest {
        val controller = started()
        headphonesOn(current = ldac330, saved = ldac990)
        access.refusal = CodecAccessException(CodecAccessState.UNSUPPORTED, "blocked", null)

        controller.onBluetoothAudioDeviceConnected()
        advanceUntilIdle()

        assertThat(controller.state.value.access).isEqualTo(CodecAccessState.UNSUPPORTED)
        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.FAILED)
    }

    // ---- 5. not applicable ----

    @Test
    fun `saved codec no longer offered by the headphones - not applicable, nothing sent`() = runTest {
        val controller = started()
        headphonesOn(current = sbc, saved = aac)
        access.status = statusOf(sbc, codecs = listOf(BluetoothCodecTypes.SBC))

        controller.onBluetoothAudioDeviceConnected()
        advanceUntilIdle()

        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.NOT_APPLICABLE)
        assertThat(setCalls()).isEqualTo(0)
    }

    // ---- 6. the status arrives late ----

    @Test
    fun `no status right after connecting - the stack keeps being asked within five seconds`() = runTest {
        val controller = started()
        headphonesOn(current = ldac990, saved = ldac990)
        access.nullReads = 4

        controller.onBluetoothAudioDeviceConnected()
        advanceTimeBy(500)
        runCurrent()
        assertThat(statusCalls()).isEqualTo(3)
        assertThat(controller.state.value.lastResult).isNull()

        advanceTimeBy(500)
        runCurrent()
        assertThat(statusCalls()).isAtLeast(5)
        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.ALREADY_SET)
    }

    @Test
    fun `no status for five seconds - the restore gives up`() = runTest {
        val controller = started()
        headphonesOn(current = ldac990, saved = ldac990)
        access.nullReads = 1_000

        controller.onBluetoothAudioDeviceConnected()
        advanceTimeBy(5_500)
        runCurrent()

        assertThat(controller.state.value.lastResult).isNull()
        // Asked every 250 ms until the five seconds are up, then no more.
        assertThat(statusCalls()).isAtLeast(19)
        assertThat(statusCalls()).isAtMost(21)
        assertThat(setCalls()).isEqualTo(0)
    }

    @Test
    fun `use current settings keeps what the stack reports`() = runTest {
        val controller = started()
        headphonesOn(current = ldac330, saved = ldac990)

        controller.saveCurrent(address)
        advanceUntilIdle()

        assertThat(preference.devicesFlow.value).containsExactly(address, ldac330.copy(deviceName = headphones.name))
        assertThat(controller.state.value.saved).isEqualTo(ldac330.copy(deviceName = headphones.name))
    }

    @Test
    fun `forget drops the settings and what failed`() = runTest {
        val controller = started()
        headphonesOn(current = ldac330, saved = ldac990)
        controller.onBluetoothAudioDeviceConnected()
        advanceUntilIdle()
        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.FAILED)

        association.associated += address
        controller.forget(address)
        advanceUntilIdle()

        assertThat(preference.devicesFlow.value).isEmpty()
        assertThat(controller.state.value.saved).isNull()
        assertThat(association.associated).isEmpty()
        assertThat(controller.state.value.lastResult).isNull()
    }

    @Test
    fun `service restores once and refreshing after a listener change does not undo it`() = runTest {
        val controller = controller()
        access.device = headphones
        access.status = statusOf(ldac330)
        access.afterSet = statusOf(ldac990)
        preference.devicesFlow.value = mapOf(address to ldac990)

        preference.enabledFlow.value = true
        controller.start(restore = true)
        advanceUntilIdle()

        assertThat(setCalls()).isEqualTo(1)
        assertThat(controller.state.value.enabled).isTrue()
        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.APPLIED)
        access.status = statusOf(sbc)
        controller.refreshDevices()
        advanceUntilIdle()
        assertThat(setCalls()).isEqualTo(1)
        assertThat(controller.state.value.status?.current).isEqualTo(sbc)
    }

    @Test
    fun `requesting the association - true once it exists, and the settings are applied again`() = runTest {
        val controller = started()
        headphonesOn(current = ldac330, saved = ldac990)
        access.refusal = CodecAccessException(CodecAccessState.NEEDS_ASSOCIATION, "no CDM association", null)
        controller.onBluetoothAudioDeviceConnected()
        advanceUntilIdle()
        assertThat(controller.state.value.access).isEqualTo(CodecAccessState.NEEDS_ASSOCIATION)

        access.refusal = null
        access.state = CodecAccessState.READY
        access.afterSet = statusOf(ldac990)
        var result: Boolean? = null
        val asking = launch { result = controller.requestAssociation(mockk<Activity>(relaxed = true)) }
        runCurrent()
        assertThat(association.requests).isEqualTo(listOf(address))
        assertThat(controller.state.value.busy).isTrue()

        association.associated += address
        association.answer(true)
        advanceUntilIdle()
        asking.join()

        assertThat(result).isTrue()
        assertThat(controller.state.value.busy).isFalse()
        assertThat(setCalls()).isEqualTo(2)
        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.APPLIED)
    }

    @Test
    fun `authorization refreshes current and available codecs even without a saved profile`() = runTest {
        val controller = started()
        preference.enabledFlow.value = true
        access.device = headphones
        access.readRefusal = CodecAccessException(CodecAccessState.NEEDS_ASSOCIATION, "CDM association", null)
        controller.refreshDevices()
        advanceUntilIdle()
        assertThat(controller.state.value.access).isEqualTo(CodecAccessState.NEEDS_ASSOCIATION)

        val request = launch { controller.requestAssociation(mockk<Activity>(relaxed = true)) }
        runCurrent()
        access.readRefusal = null
        access.status = statusOf(ldac990)
        access.nullReads = 2
        association.associated += address
        association.answer(true)
        advanceUntilIdle()
        request.join()

        assertThat(controller.state.value.access).isEqualTo(CodecAccessState.READY)
        assertThat(controller.state.value.status?.current).isEqualTo(ldac990)
        assertThat(controller.state.value.status?.selectable).isNotEmpty()
        assertThat(setCalls()).isEqualTo(0)
    }

    @Test
    fun `requesting the association when the user declines - false, nothing applied`() = runTest {
        val controller = started()
        headphonesOn(current = ldac330, saved = ldac990)

        var result: Boolean? = null
        val asking = launch { result = controller.requestAssociation(mockk<Activity>(relaxed = true)) }
        runCurrent()
        association.answer(false)
        asking.join()
        runCurrent()

        assertThat(result).isFalse()
        assertThat(controller.state.value.busy).isFalse()
        assertThat(setCalls()).isEqualTo(0)
    }

    // ---- start() / stop() shared by the service and the settings screen ----

    @Test
    fun `start and start and stop - still started, so a reconnect still restores`() = runTest {
        val controller = controller()
        controller.start()
        controller.start()
        controller.stop()
        headphonesOn(current = ldac330, saved = ldac990)
        access.afterSet = statusOf(ldac990)

        controller.onBluetoothAudioDeviceConnected()
        advanceUntilIdle()

        assertThat(access.calls).doesNotContain("release")
        assertThat(setCalls()).isEqualTo(1)
        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.APPLIED)

        controller.stop()
        advanceUntilIdle()
        assertThat(access.calls).contains("release")
        assertThat(controller.state.value.device).isNull()
    }

    /** The service started with the headphones connected, and their saved codec put back. */
    private fun TestScope.restoredByTheService(): BluetoothCodecController {
        val controller = controller()
        headphonesOn(current = sbc, saved = ldac990)
        access.afterSet = statusOf(ldac990)
        controller.start(restore = true)
        advanceUntilIdle()
        assertThat(setCalls()).isEqualTo(1)
        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.APPLIED)
        return controller
    }

    @Test
    fun `a codec picked by hand stays when the service stops in a long pause and starts again`() = runTest {
        val controller = restoredByTheService()
        access.status = statusOf(sbc)
        controller.refreshDevices()
        advanceUntilIdle()

        controller.stop()
        advanceTimeBy(600_000)
        controller.start(restore = true)
        advanceUntilIdle()

        assertThat(setCalls()).isEqualTo(1)
        assertThat(controller.state.value.device).isEqualTo(headphones)
        assertThat(controller.state.value.status?.current).isEqualTo(sbc)
    }

    @Test
    fun `headphones that reconnect while the service is stopped are restored when it starts`() = runTest {
        val controller = restoredByTheService()
        controller.stop()
        advanceTimeBy(600_000)
        access.calls.clear()

        controller.onBluetoothAudioDeviceDisconnected(address)
        controller.onBluetoothAudioDeviceConnected(address)
        advanceUntilIdle()
        assertThat(access.calls).isEmpty()

        access.status = statusOf(sbc)
        controller.start(restore = true)
        advanceUntilIdle()
        assertThat(setCalls()).isEqualTo(1)
        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.APPLIED)
    }

    @Test
    fun `turning the switch on is for the next connection, also when the service starts after it`() = runTest {
        val controller = started()
        headphonesOn(current = sbc, saved = ldac990)
        advanceUntilIdle()

        controller.start(restore = true)
        advanceUntilIdle()
        assertThat(setCalls()).isEqualTo(0)

        access.afterSet = statusOf(ldac990)
        controller.onBluetoothAudioDeviceConnected(address)
        advanceUntilIdle()
        assertThat(setCalls()).isEqualTo(1)
    }

    @Test
    fun `the receiver stays between services and goes with the switch`() = runTest {
        val controller = restoredByTheService()
        controller.stop()
        advanceUntilIdle()
        verify(exactly = 0) { context.unregisterReceiver(any()) }

        preference.enabledFlow.value = false
        advanceUntilIdle()
        verify(exactly = 1) { context.unregisterReceiver(any()) }
    }

    @Test
    fun `the last stop releases, and a stop without a start is ignored`() = runTest {
        val controller = controller()
        controller.stop()
        assertThat(access.calls).doesNotContain("release")

        controller.start()
        advanceUntilIdle()
        controller.stop()
        controller.stop()
        assertThat(access.calls.count { it == "release" }).isEqualTo(1)

        // Nobody is running it: a reconnect changes nothing.
        headphonesOn(current = ldac330, saved = ldac990)
        access.calls.clear()
        controller.onBluetoothAudioDeviceConnected()
        advanceUntilIdle()
        assertThat(access.calls).isEmpty()
    }

    @Test
    fun `start reads the stack for the screen`() = runTest {
        val controller = controller()
        headphonesOn(current = ldac990, saved = ldac990)

        controller.start()
        advanceUntilIdle()

        assertThat(controller.state.value.device).isEqualTo(headphones)
        assertThat(controller.state.value.status?.current).isEqualTo(ldac990)
        assertThat(controller.state.value.enabled).isTrue()
        assertThat(controller.state.value.access).isEqualTo(CodecAccessState.READY)
        assertThat(setCalls()).isEqualTo(0)
    }


    private class FakeBluetoothCodecPreference : BluetoothCodecPreference {
        val enabledFlow = MutableStateFlow(false)
        val devicesFlow = MutableStateFlow<Map<String, BluetoothCodecProfile>>(emptyMap())
        override val enabled: Flow<Boolean> = enabledFlow
        override val devices: Flow<Map<String, BluetoothCodecProfile>> = devicesFlow
        override suspend fun setEnabled(enabled: Boolean) { enabledFlow.value = enabled }
        override suspend fun save(address: String, profile: BluetoothCodecProfile) {
            devicesFlow.value = devicesFlow.value + (address.uppercase() to profile)
        }
        override suspend fun forget(address: String) { devicesFlow.value = devicesFlow.value - address.uppercase() }
    }

    /** The stack as the controller sees it, with a log of what it was asked. */
    private class FakeBluetoothCodecAccess : BluetoothCodecAccess {
        override var state = CodecAccessState.NO_DEVICE
        var device: ConnectedCodecDevice? = null
        var status: CodecStatusInfo? = null

        /** How many status reads answer "nothing yet" before [status]. */
        var nullReads = 0

        /** What [setCodecPreference] throws. */
        var refusal: CodecAccessException? = null
        var readRefusal: CodecAccessException? = null

        /** What the stack reports once a send has taken effect, and the reads that still answer [status] first. */
        var afterSet: CodecStatusInfo? = null
        var pollsBeforeApplied = 0
        private var pendingPolls = 0
        private var pendingStatus: CodecStatusInfo? = null

        var sent: BluetoothCodecProfile? = null
        val calls = mutableListOf<String>()

        override fun activeDevice(): ConnectedCodecDevice? {
            calls += "activeDevice"
            state = if (device != null) CodecAccessState.READY else CodecAccessState.NO_DEVICE
            return device
        }

        override fun codecStatus(address: String): CodecStatusInfo? {
            calls += "codecStatus"
            readRefusal?.let { state = it.state; throw it }
            state = CodecAccessState.READY
            if (nullReads > 0) {
                nullReads--
                return null
            }
            if (pendingPolls > 0) {
                pendingPolls--
                return status
            }
            pendingStatus?.let {
                status = it
                pendingStatus = null
            }
            return status
        }

        override fun setCodecPreference(address: String, profile: BluetoothCodecProfile) {
            calls += "set"
            refusal?.let { state = it.state; throw it }
            pendingStatus = afterSet
            pendingPolls = pollsBeforeApplied
            sent = profile
            state = CodecAccessState.READY
        }

        override fun release() {
            calls += "release"
            state = CodecAccessState.NO_DEVICE
        }
    }

    private class FakeCompanionDeviceAssociation : CompanionDeviceAssociation {
        val associated = mutableSetOf<String>()
        val requests = mutableListOf<String>()
        private var answer: ((Boolean) -> Unit)? = null

        override fun hasAssociation(address: String): Boolean = address in associated
        override fun forget(address: String) { associated.remove(address) }

        override fun requestAssociation(activity: Activity, address: String, displayName: String, onResult: (Boolean) -> Unit) {
            requests += address
            answer = onResult
        }

        fun answer(ok: Boolean) {
            answer!!(ok)
        }
    }
}
