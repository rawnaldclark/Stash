package com.stash.core.data.madeforyou

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.sync.SyncNotificationManager
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** What the rest of the app hears of Stash Bot at work, and what keeps the phone from putting it to sleep. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class BotRunTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val told = mockk<SyncNotificationManager>(relaxed = true)
    private val run = BotRun(context, told)

    private fun worker() = TestListenableWorkerBuilder<BotRunWorker>(context).setWorkerFactory(
        object : WorkerFactory() {
            override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters) = BotRunWorker(appContext, workerParameters, run, told)
        },
    ).build()

    @Test fun `it says what is being made, and nothing once that ended`() {
        run.moved(BotNow("Late", got = 3)) // nothing was started
        assertThat(run.now.value).isNull()
        run.started(BotNow("Rain", of = 30))
        run.moved(BotNow("Rain", got = 2, of = 30))
        assertThat(run.now.value).isEqualTo(BotNow("Rain", got = 2, of = 30))
        run.ended()
        assertThat(run.now.value).isNull()
    }

    @Test fun `the phone is kept awake until it is done, and not at all in a new process`() = runBlocking<Unit> {
        assertThat(worker().doWork()).isEqualTo(ListenableWorker.Result.success())
        run.started(BotNow("Rain"))
        val awake = async { worker().doWork() }
        repeat(5) { yield() }
        assertThat(awake.isCompleted).isFalse()
        run.ended()
        assertThat(awake.await()).isEqualTo(ListenableWorker.Result.success())
    }

    @Test fun `what it tells is plain, and a playlist's notice opens it`() {
        run.tellReady("Low Lamps", songs = 25, change = false, playlistId = 7)
        verify { told.showStashBot("“Low Lamps” is ready", "25 songs, made by Stash Bot", 7L) }
        run.tellReady("Low Lamps", songs = 1, change = true, playlistId = 7)
        verify { told.showStashBot("“Low Lamps” is ready", "1 song, changed as you asked", 7L) }

        val real = SyncNotificationManager(context)
        val shade = shadowOf(context.getSystemService(NotificationManager::class.java))
        real.showStashBot("“Low Lamps” is ready", "25 songs, made by Stash Bot", 7L)
        assertThat(shade.allNotifications.map { shadowOf(it).contentTitle.toString() }).containsExactly("“Low Lamps” is ready")
        real.cancelStashBot()
        assertThat(shade.allNotifications).isEmpty()
    }
}
