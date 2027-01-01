package com.stash.app.cast

import android.content.Context
import android.widget.Toast
import com.stash.app.R
import com.stash.app.cast.dlna.DlnaControl
import com.stash.app.cast.dlna.DlnaDiscovery
import com.stash.app.cast.dlna.DlnaRemote
import com.stash.app.cast.dlna.DlnaRenderer
import com.stash.core.media.cast.CastConnection
import com.stash.core.media.cast.CastDevice
import com.stash.core.media.cast.CastDevices
import com.stash.core.media.cast.CastRemote
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Both kinds of speaker take the same LAN URL. Keep the queue, session and server in the playback service. */
@Singleton
class SpeakerDevices internal constructor(
    private val google: CastDevices,
    private val discover: () -> Flow<List<DlnaRenderer>>,
    private val open: suspend (DlnaRenderer) -> DlnaControl,
    private val failed: (String) -> Unit,
    private val scope: CoroutineScope,
) : CastDevices {
    @Inject constructor(google: GoogleCastDevices, @ApplicationContext context: Context) : this(
        google,
        DlnaDiscovery()::scan,
        { device -> withContext(Dispatchers.IO) { DlnaControl(device).also { it.checkConnection() } } },
        { name -> Toast.makeText(context, context.getString(R.string.cast_connect_failed, name), Toast.LENGTH_LONG).show() },
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    )

    private val renderers = MutableStateFlow<List<DlnaRenderer>>(emptyList())
    private var scan: Job? = null
    private var connecting: Job? = null
    private val selection = MutableStateFlow<CastConnection?>(null)
    private val speaker = MutableStateFlow<DlnaRemote?>(null)

    override val devices = combine(google.devices, renderers) { cast, dlna ->
        cast + dlna.map { CastDevice("dlna:${it.id}", "${it.name} · DLNA") }
    }.stateIn(scope, SharingStarted.Eagerly, google.devices.value)

    // DLNA works even on phones without Google Play Services.
    override val connection = combine(google.connection, selection) { cast, dlna ->
        dlna ?: cast.takeUnless { it == CastConnection.Unavailable } ?: CastConnection.Disconnected
    }.stateIn(scope, SharingStarted.Eagerly, CastConnection.Disconnected)

    override val remote = combine(google.remote, speaker) { cast, dlna -> dlna ?: cast }
        .stateIn(scope, SharingStarted.Eagerly, null)

    init {
        // The SDK can resume a previous session after a renderer was explicitly picked.
        scope.launch { google.remote.collect { if (it != null && selection.value != null) google.disconnect() } }
    }

    override fun startScan() {
        if (scan != null) return
        google.startScan()
        scan = scope.launch { discover().collect { renderers.value = it } }
    }

    override fun stopScan() {
        scan?.cancel()
        scan = null
        renderers.value = emptyList()
        google.stopScan()
    }

    override fun connect(deviceId: String) {
        if (!deviceId.startsWith("dlna:")) {
            if (selection.value != null) disconnect()
            return google.connect(deviceId)
        }
        val device = renderers.value.firstOrNull { it.id == deviceId.removePrefix("dlna:") } ?: return
        disconnect()
        val name = "${device.name} · DLNA"
        selection.value = CastConnection.Connecting(name)
        connecting = scope.launch {
            val control = try {
                open(device)
            } catch (_: IOException) {
                selection.value = null
                failed(name)
                return@launch
            }
            selection.value = CastConnection.Connected(name)
            speaker.value = DlnaRemote(scope, control) { disconnect() }
        }
    }

    override fun disconnect() {
        if (selection.value == null) {
            if (google.connection.value is CastConnection.Connected || google.connection.value is CastConnection.Connecting) {
                google.disconnect()
            }
            return
        }
        connecting?.cancel()
        connecting = null
        speaker.value?.release()
        speaker.value = null
        selection.value = null
    }
}
