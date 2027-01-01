package com.stash.feature.settings

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

/**
 * The question for the restored folder in an activity as the system treats it: in the background, turned, taken down behind the
 * open picker, swiped away. What the view model makes of it is SettingsViewModelTest's.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RestoredFolderQuestionTest {

    @get:Rule val rule = createEmptyComposeRule()

    private val folder = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AMusic")
    private val picked = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AStash")

    private val question = MutableStateFlow<Uri?>(null)
    private val vm = mockk<SettingsViewModel>(relaxed = true) {
        every { restoredFolderToAskFor } returns question
        every { onRestoredFolderAsked() } answers { question.value = null }
    }

    /** The Library & Storage page, on top or left for another one. */
    private var onPage by mutableStateOf(true)

    private fun open(state: Bundle? = null): ActivityController<ComponentActivity> =
        Robolectric.buildActivity(ComponentActivity::class.java).create(state).also { it.draw() }.start().resume().visible().also { rule.waitForIdle() }

    private fun ActivityController<ComponentActivity>.draw() = get().setContent { if (onPage) RestoredFolderQuestion(vm) }

    private fun ask() {
        question.value = folder
        rule.waitForIdle()
    }

    /** The picker as it was opened, or null. */
    private fun ActivityController<ComponentActivity>.picker() = shadowOf(get()).nextStartedActivityForResult

    @Test fun `it opens the picker at the restored folder, once, and hands the answer on`() {
        val screen = open()
        verify { vm.onScreenOpened() }
        assertThat(screen.picker()).isNull()

        ask()

        val picker = screen.picker()
        assertThat(picker.intent.action).isEqualTo(Intent.ACTION_OPEN_DOCUMENT_TREE)
        assertThat(picker.intent.getParcelableExtra(DocumentsContract.EXTRA_INITIAL_URI, Uri::class.java)).isEqualTo(folder)
        assertThat(screen.picker()).isNull()
        verify(exactly = 1) { vm.onRestoredFolderAsked() }

        shadowOf(screen.get()).receiveResult(picker.intent, Activity.RESULT_OK, Intent().setData(picked))
        verify(exactly = 1) { vm.onRestoreFolderRegrantResult(any()) }
        verify { vm.onRestoreFolderRegrantResult(picked) }
        assertThat(screen.get().contentResolver.persistedUriPermissions.map { it.uri }).containsExactly(picked)
    }

    @Test fun `a picker that is closed is an answer too`() {
        val screen = open()
        ask()

        shadowOf(screen.get()).receiveResult(screen.picker().intent, Activity.RESULT_CANCELED, null)

        verify(exactly = 1) { vm.onRestoreFolderRegrantResult(null) }
    }

    @Test fun `a phone without a picker answers at once`() {
        shadowOf(ApplicationProvider.getApplicationContext<Application>()).checkActivities(true)
        open()

        ask()

        verify(exactly = 1) { vm.onRestoreFolderRegrantResult(null) }
    }

    @Test fun `in the background it waits for the listener to come back`() {
        val screen = open()
        screen.pause().stop()

        ask()
        assertThat(screen.picker()).isNull()

        screen.restart().start().resume()
        rule.waitForIdle()
        assertThat(screen.picker()).isNotNull()
        verify(exactly = 0) { vm.onScreenClosed(any()) }
    }

    @Test fun `turned while the restore runs, the new screen asks`() {
        val screen = open()

        screen.recreate()
        verify(exactly = 1) { vm.onScreenClosed(comesBack = true) }
        screen.draw()
        rule.waitForIdle()
        ask()

        assertThat(screen.picker()).isNotNull()
        verify(exactly = 0) { vm.onScreenClosed(comesBack = false) }
    }

    @Test fun `taken down behind the open picker, the screen made anew gets the answer`() {
        val screen = open()
        ask()
        val picker = screen.picker()

        val state = Bundle()
        screen.pause().stop().saveInstanceState(state).destroy()
        verify(exactly = 1) { vm.onScreenClosed(comesBack = true) }
        val again = open(state)
        again.get().activityResultRegistry.dispatchResult(picker.requestCode, Activity.RESULT_OK, Intent().setData(picked))

        verify(exactly = 1) { vm.onRestoreFolderRegrantResult(picked) }
        verify(exactly = 0) { vm.onScreenClosed(comesBack = false) }
    }

    @Test fun `swiped away, nobody comes back`() {
        val screen = open()

        screen.get().finish()
        screen.pause().stop().destroy()

        verify(exactly = 1) { vm.onScreenClosed(comesBack = false) }
        verify(exactly = 0) { vm.onScreenClosed(comesBack = true) }
    }

    @Test fun `left for another page, nobody comes back by themselves`() {
        open()

        onPage = false
        rule.waitForIdle()
        verify(exactly = 1) { vm.onScreenClosed(comesBack = false) }

        onPage = true
        rule.waitForIdle()
        verify(exactly = 2) { vm.onScreenOpened() }
    }
}
