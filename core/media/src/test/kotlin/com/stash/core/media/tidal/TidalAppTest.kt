package com.stash.core.media.tidal

import android.app.NotificationManager
import android.content.ComponentName
import android.os.Build
import android.os.Looper
import android.provider.Settings
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.prefs.StreamingPreference
import com.stash.core.data.prefs.TidalAppPreference
import com.stash.core.media.diagnostics.PlaybackDiagnosticsLog
import com.stash.core.media.streaming.ConnectivityMonitor
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * What Stash asks the phone about its Tidal app. That is asked at every start, whether or not the user wants Tidal, so each
 * test runs on the oldest Android Stash installs on too.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26, 34])
class TidalAppTest {
    private val context = RuntimeEnvironment.getApplication()
    private val service = ComponentName(context, TidalAccessService::class.java)

    private fun tidalApp() = TidalApp(
        context = context,
        preference = mockk<TidalAppPreference> { every { enabled } returns flowOf(true) },
        streaming = mockk<StreamingPreference>(),
        connectivity = mockk<ConnectivityMonitor>(),
        diagnostics = PlaybackDiagnosticsLog(),
    )

    /** The user's answer on Android's notification access screen. Android 8.0 keeps it nowhere but in this setting. */
    private fun allow(yes: Boolean) {
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", if (yes) service.flattenToString() else "")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationListenerAccessGranted(service, yes)
        }
    }

    /** The Settings page looks again when the user comes back to it. */
    private fun TidalApp.looksAgain() {
        refresh()
        shadowOf(Looper.getMainLooper()).idle() // what it sees is passed on by the main thread
    }

    @Before fun notAllowedYet() = allow(false)

    @Test fun `every Android Stash runs on can say whether it may control Tidal`() {
        val app = tidalApp()
        assertThat(app.setup.value.access).isFalse()

        allow(true)
        app.looksAgain()
        assertThat(app.setup.value.access).isTrue()

        allow(false) // taken away again, in Android's settings
        app.looksAgain()
        assertThat(app.setup.value.access).isFalse()
    }
}
