package com.stash.core.media.tidal

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Looper
import android.provider.Settings
import android.service.notification.NotificationListenerService
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.prefs.StreamingPreference
import com.stash.core.data.prefs.TidalAppPreference
import com.stash.core.media.diagnostics.PlaybackDiagnosticsLog
import com.stash.core.media.streaming.ConnectivityMonitor
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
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
@Config(sdk = [26, 33]) // the two this module's tests run on: the test process has no memory for a third Android
class TidalAppTest {
    private val context = RuntimeEnvironment.getApplication()
    private val service = ComponentName(context, TidalAccessService::class.java)
    private val streaming = mockk<StreamingPreference> {
        coEvery { current() } returns true
        every { streamOnCellular } returns flowOf(false)
    }
    private val connectivity = mockk<ConnectivityMonitor> {
        every { isConnected() } returns true
        every { isCellular() } returns false
    }

    private fun tidalApp() = TidalApp(
        context = context,
        preference = mockk<TidalAppPreference> { every { enabled } returns flowOf(true) },
        streaming = streaming,
        connectivity = connectivity,
        diagnostics = PlaybackDiagnosticsLog(),
    )

    /** The user's answer on Android's notification access screen. Android 8.0 keeps it nowhere but in this setting. */
    private fun allow(yes: Boolean) {
        Settings.Secure.putString(context.contentResolver, "enabled_notification_listeners", if (yes) service.flattenToString() else "")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            shadowOf(context.getSystemService(NotificationManager::class.java)).setNotificationListenerAccessGranted(service, yes)
        }
    }

    /** Whether Android's notification access screens find Stash: they ask for the services that are switched on. */
    private fun listed(): Boolean = context.packageManager
        .queryIntentServices(Intent(NotificationListenerService.SERVICE_INTERFACE).setPackage(context.packageName), 0)
        .any { it.serviceInfo.name == service.className }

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

    @Test fun `the access service is off until the user goes to allow it`() {
        // As the APK says it, for whoever reads the file before it is installed (Google Play Protect).
        assertThat(context.packageManager.getServiceInfo(service, PackageManager.MATCH_DISABLED_COMPONENTS).enabled).isFalse()
        val app = tidalApp()
        assertThat(listed()).isFalse()

        app.accessScreen()

        assertThat(listed()).isTrue() // still off, Android's own page for Stash would close at once
    }

    @Test fun `access given while the service was on by default works on, without asking again`() {
        allow(true)

        val app = tidalApp()

        assertThat(app.setup.value.access).isTrue()
        assertThat(listed()).isTrue()
    }

    @Test fun `a build without the access service offers nothing, whatever an older one was allowed`() {
        assertThat(TidalApp.offered(context)).isTrue()
        allow(true)
        shadowOf(context.packageManager).removeService(service) // as app/src/release/AndroidManifest.xml does

        val app = tidalApp()

        assertThat(TidalApp.offered(context)).isFalse()
        assertThat(app.setup.value.access).isFalse()
    }

    @Test fun `Offline keeps every song from Tidal, however good the connection`() = runTest {
        val app = tidalApp()
        assertThat(app.mayStream()).isTrue()

        coEvery { streaming.current() } returns false

        assertThat(app.mayStream()).isFalse()
    }
}
