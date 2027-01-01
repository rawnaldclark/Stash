package com.stash.data.cloud.upload

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.stash.core.data.db.entity.CloudAccountEntity
import com.stash.data.cloud.LibraryAtStart
import com.stash.data.cloud.unrestoredLibrary
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What survives an app restart: the choices, and each account's own "Drive full". */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class PrefsCloudUploadSettingsTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    /** A second instance reads what the first one wrote, as after an app restart. */
    private fun fresh(library: LibraryAtStart = unrestoredLibrary()) = PrefsCloudUploadSettings(context, library)

    private fun account(id: Long, remoteId: String = "account $id") =
        CloudAccountEntity(id = id, provider = "gdrive", remoteId = remoteId, displayName = remoteId, connectedAt = 0)

    @Test fun `drive full is per account and comes back after a restart`() = runTest {
        val settings = fresh()
        settings.setDriveFull(1, true)
        settings.setDriveFull(2, true)
        settings.setDriveFull(1, false)

        assertThat(settings.fullAccounts.value).containsExactly(2L)
        assertThat(fresh().fullAccounts.value).containsExactly(2L)
    }

    @Test fun `the old one-for-all flag is dropped, it can't say which account it meant`() {
        val prefs = context.getSharedPreferences("cloud_gdrive_uploads", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("drive_full", true).commit()

        assertThat(fresh().fullAccounts.value).isEmpty()
        assertThat(prefs.contains("drive_full")).isFalse()
    }

    @Test fun `the save account and backup account survive a restart`() = runTest {
        val settings = fresh()
        assertThat(settings.saveAccountId.value).isNull()
        settings.setSaveAccount(account(7))
        settings.setBackupAccount(account(7))

        assertThat(fresh().saveAccountId.value).isEqualTo(7L)
        assertThat(fresh().backupAccountId.value).isEqualTo(7L)

        settings.setSaveAccount(null)
        assertThat(fresh().saveAccountId.value).isNull()
    }

    @Test fun `a choice says which account it is, and an older version's doesn't`() = runTest {
        fresh().setBackupAccount(account(7, "me"))
        assertThat(fresh().kept()).isEqualTo(KeptChoices(backup = KeptAccount(7, "me"), save = null, library = 0))

        fresh().setBackupAccount(null)
        assertThat(fresh().kept().backup).isNull()

        val prefs = context.getSharedPreferences("cloud_gdrive_uploads", Context.MODE_PRIVATE)
        prefs.edit().clear().putLong("backup_account", 7).commit()
        assertThat(fresh().kept().backup).isEqualTo(KeptAccount(7, null))
        assertThat(fresh().backupAccountId.value).isEqualTo(7L)
    }

    @Test fun `after a restore everything reads as not chosen until it is settled`() = runTest {
        val settings = fresh()
        settings.setBackupAccount(account(7, "me"))
        settings.setSaveAccount(account(7, "me"))
        settings.setDriveFull(7, true)
        settings.put(7, "Stash", "folder")

        val restored = LibraryAtStart(swaps = { 1L }, firstCount = { 0L })
        val after = fresh(restored)

        assertThat(after.backupAccountId.value).isNull()
        assertThat(after.saveAccountId.value).isNull()
        assertThat(after.fullAccounts.value).isEmpty()
        assertThat(after.get(7, "Stash")).isNull()
        assertThat(after.restoredAt.value).isNull()
        assertThat(after.kept()).isEqualTo(KeptChoices(KeptAccount(7, "me"), KeptAccount(7, "me"), library = 0))

        after.settle(backup = account(3, "me"), save = null, restoredAt = 50)

        for (now in listOf(after, fresh(restored))) {
            assertThat(now.backupAccountId.value).isEqualTo(3L)
            assertThat(now.saveAccountId.value).isNull()
            assertThat(now.fullAccounts.value).isEmpty()
            assertThat(now.get(7, "Stash")).isNull()
            assertThat(now.restoredAt.value).isEqualTo(50L)
        }
    }

    @Test fun `forgetting one account's folders leaves the other's and its full flag`() = runTest {
        val settings = fresh()
        settings.put(1, "Stash", "folder-1")
        settings.put(2, "Stash", "folder-2")
        settings.setDriveFull(2, true)

        settings.clear(1)

        assertThat(settings.get(1, "Stash")).isNull()
        assertThat(settings.get(2, "Stash")).isEqualTo("folder-2")
        assertThat(fresh().fullAccounts.value).containsExactly(2L)
    }
}
