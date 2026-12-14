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
 * [BluetoothCodecController] against a fake [BluetoothCodecAccess]: restores on reconnect, checks before
 * playback, does not retry a failed restore until the next reconnect, respects the master switch, and
 * shares one instance between the service and the settings screen through start()/stop().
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

    private fun TestScope.controller(settleMs: Long = 0L, statusPollMs: Long = 250L): BluetoothCodecController {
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

    // ---- 1. the master switch ----

    @Test
    fun `feature off - reconnect updates the UI without applying and the playback gate does not ask the stack`() = runTest {
        val controller = started()
        headphonesOn(current = ldac330, saved = ldac990)
        preference.enabledFlow.value = false

        controller.onBluetoothAudioDeviceConnected()
        advanceUntilIdle()

        assertThat(controller.state.value.lastResult).isNull()
        assertThat(controller.state.value.status?.current).isEqualTo(ldac330)
        assertThat(setCalls()).isEqualTo(0)
        access.calls.clear()
        assertThat(controller.ensureBeforePlayback()).isFalse()
        assertThat(access.calls).isEmpty()
    }

    @Test
    fun `feature off - the gate returns false even with headphones on the wrong codec`() = runTest {
        val controller = started()
        headphonesOn(current = ldac330, saved = ldac990)
        controller.setEnabled(false)
        advanceUntilIdle()
        access.calls.clear()

        assertThat(controller.ensureBeforePlayback()).isFalse()
        assertThat(access.calls).isEmpty()
    }

    // ---- 2. already on the saved settings ----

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
    fun `ignored LDAC quality change is retried after a supported sample rate change`() = runTest {
        val controller = started()
        headphonesOn(current = ldac330, saved = ldac990)
        val capability = BluetoothCodecProfile(BluetoothCodecTypes.LDAC, sampleRate =
            BluetoothSampleRates.SR_44100 or BluetoothSampleRates.SR_96000)
        fun withCapability(current: BluetoothCodecProfile) = CodecStatusInfo(current, listOf(capability))
        access.status = withCapability(ldac330)
        val requests = mutableListOf<BluetoothCodecProfile>()
        access.onRequest = { profile ->
            requests += profile
            when (requests.size) {
                1 -> null // Android ignored the direct request.
                else -> withCapability(profile)
            }
        }

        controller.onBluetoothAudioDeviceConnected()
        advanceUntilIdle()

        assertThat(requests).containsExactly(ldac990, ldac330.copy(sampleRate = BluetoothSampleRates.SR_44100), ldac990).inOrder()
        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.APPLIED)
    }

    @Test
    fun `the stack never reports the sent settings - failed, and not tried again until a reconnect`() = runTest {
        val controller = started()
        headphonesOn(current = ldac330, saved = ldac990)

        controller.onBluetoothAudioDeviceConnected()
        advanceUntilIdle()

        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.FAILED)
        assertThat(setCalls()).isEqualTo(3)
        assertThat(statusCalls()).isAtLeast(10)

        assertThat(controller.ensureBeforePlayback()).isFalse()
        assertThat(setCalls()).isEqualTo(3)

        access.afterSet = statusOf(ldac990)
        controller.onBluetoothAudioDeviceConnected()
        advanceUntilIdle()
        assertThat(setCalls()).isEqualTo(4)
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

    // ---- 4. refusals ----

    @Test
    fun `set refused for lack of an association - the state says so and the gate leaves it alone until the next reconnect`() = runTest {
        val controller = started()
        headphonesOn(current = ldac330, saved = ldac990)
        access.refusal = CodecAccessException(CodecAccessState.NEEDS_ASSOCIATION, "no CDM association", null)

        controller.onBluetoothAudioDeviceConnected()
        advanceUntilIdle()

        assertThat(controller.state.value.access).isEqualTo(CodecAccessState.NEEDS_ASSOCIATION)
        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.FAILED_NO_ASSOCIATION)
        assertThat(setCalls()).isEqualTo(1)

        // The stack would take the call now, but this connection's failure is remembered.
        access.refusal = null
        access.state = CodecAccessState.READY
        access.afterSet = statusOf(ldac990)
        assertThat(controller.ensureBeforePlayback()).isFalse()
        assertThat(setCalls()).isEqualTo(1)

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

    // ---- 7. the gate ----

    @Test
    fun `gate with the headphones already on the saved settings - true after one status read`() = runTest {
        val controller = started()
        headphonesOn(current = ldac990, saved = ldac990)

        assertThat(controller.ensureBeforePlayback()).isTrue()
        runCurrent()

        assertThat(statusCalls()).isEqualTo(1)
        assertThat(setCalls()).isEqualTo(0)
        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.ALREADY_SET)
    }

    @Test
    fun `gate with other settings - sends them and waits for the stack`() = runTest {
        val controller = started()
        headphonesOn(current = ldac330, saved = ldac990)
        access.afterSet = statusOf(ldac990)
        access.pollsBeforeApplied = 2

        // Blocking, on the calling thread: the fake answers after two polls without real time passing.
        assertThat(controller.ensureBeforePlaybackSuspending()).isTrue()
        assertThat(setCalls()).isEqualTo(1)
        advanceUntilIdle()
        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.APPLIED)
    }

    @Test
    fun `gate with no headphones, nothing saved or no status - false`() = runTest {
        val controller = started()
        preference.enabledFlow.value = true
        assertThat(controller.ensureBeforePlayback()).isFalse()
        assertThat(statusCalls()).isEqualTo(0)

        headphonesOn(current = ldac990, saved = ldac990)
        preference.devicesFlow.value = emptyMap()
        assertThat(controller.ensureBeforePlayback()).isFalse()
        assertThat(statusCalls()).isEqualTo(0)

        preference.devicesFlow.value = mapOf(address to ldac990)
        access.nullReads = 1_000
        assertThat(controller.ensureBeforePlaybackSuspending()).isFalse()
        assertThat(setCalls()).isEqualTo(0)
    }

    // ---- the settings screen ----

    @Test
    fun `apply now sends the saved settings whatever happened before`() = runTest {
        val controller = started()
        headphonesOn(current = ldac330, saved = ldac990)
        controller.onBluetoothAudioDeviceConnected()
        advanceUntilIdle()
        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.FAILED)

        access.afterSet = statusOf(ldac990)
        assertThat(controller.applyNow(address)).isEqualTo(RestoreResult.APPLIED)
        runCurrent()
        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.APPLIED)
        assertThat(controller.ensureBeforePlaybackSuspending()).isTrue()
    }

    @Test
    fun `apply now with nothing saved - failed`() = runTest {
        val controller = started()
        assertThat(controller.applyNow(address)).isEqualTo(RestoreResult.FAILED)
        assertThat(access.calls).isEmpty()
    }

    @Test
    fun `use current settings keeps what the stack reports`() = runTest {
        val controller = started()
        headphonesOn(current = ldac330, saved = ldac990)

        controller.saveCurrent(address)
        advanceUntilIdle()

        assertThat(preference.devicesFlow.value).containsExactly(address, ldac330)
        assertThat(controller.state.value.saved).isEqualTo(ldac330)
    }

    @Test
    fun `forget drops the settings and what failed`() = runTest {
        val controller = started()
        headphonesOn(current = ldac330, saved = ldac990)
        controller.onBluetoothAudioDeviceConnected()
        advanceUntilIdle()
        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.FAILED)

        controller.forget(address)
        advanceUntilIdle()

        assertThat(preference.devicesFlow.value).isEmpty()
        assertThat(controller.state.value.saved).isNull()
        assertThat(controller.ensureBeforePlayback()).isFalse()
    }

    @Test
    fun `the switch turning on with headphones connected restores at once`() = runTest {
        val controller = started()
        access.device = headphones
        access.status = statusOf(ldac330)
        access.afterSet = statusOf(ldac990)
        preference.devicesFlow.value = mapOf(address to ldac990)

        controller.setEnabled(true)
        advanceUntilIdle()

        assertThat(setCalls()).isEqualTo(1)
        assertThat(controller.state.value.enabled).isTrue()
        assertThat(controller.state.value.lastResult).isEqualTo(RestoreResult.APPLIED)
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
        var onRequest: ((BluetoothCodecProfile) -> CodecStatusInfo?)? = null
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
            pendingStatus = onRequest?.invoke(profile) ?: afterSet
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

        override fun requestAssociation(activity: Activity, address: String, displayName: String, onResult: (Boolean) -> Unit) {
            requests += address
            answer = onResult
        }

        fun answer(ok: Boolean) {
            answer!!(ok)
        }
    }
}
