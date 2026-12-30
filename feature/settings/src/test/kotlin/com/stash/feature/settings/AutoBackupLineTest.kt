package com.stash.feature.settings

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.backup.AutoBackupEvery
import com.stash.core.data.backup.AutoBackupProblem
import com.stash.core.data.backup.AutoBackupState
import org.junit.Test

/** What the Automatic backups row says under its name. */
class AutoBackupLineTest {

    private val on = AutoBackupState(every = AutoBackupEvery.DAY, folderName = "Backups")

    @Test fun `off says what they are, whatever happened before`() {
        val words = AutoBackupLine.Words(R.string.settings_auto_backup_off_subtitle)
        assertThat(autoBackupLine(AutoBackupState())).isEqualTo(words)
        assertThat(autoBackupLine(AutoBackupState(lastSavedAt = 5, problem = AutoBackupProblem.FOLDER))).isEqualTo(words)
    }

    @Test fun `on, it says when the last one was saved`() {
        assertThat(autoBackupLine(on)).isEqualTo(AutoBackupLine.Words(R.string.settings_auto_backup_first_subtitle))
        assertThat(autoBackupLine(on.copy(lastSavedAt = 5))).isEqualTo(AutoBackupLine.Saved(5))
    }

    @Test fun `in the first minute it was just now`() {
        val saved = on.copy(lastSavedAt = 1_000_000)
        assertThat(autoBackupLine(saved, now = 1_000_000)).isEqualTo(AutoBackupLine.Words(R.string.settings_auto_backup_just_saved_subtitle))
        assertThat(autoBackupLine(saved, now = 1_059_999)).isEqualTo(AutoBackupLine.Words(R.string.settings_auto_backup_just_saved_subtitle))
        assertThat(autoBackupLine(saved, now = 1_060_000)).isEqualTo(AutoBackupLine.Saved(1_000_000))
    }

    @Test fun `a problem comes before an older backup`() {
        assertThat(autoBackupLine(on.copy(lastSavedAt = 5, problem = AutoBackupProblem.FOLDER)))
            .isEqualTo(AutoBackupLine.Words(R.string.settings_auto_backup_folder_gone_subtitle))
        assertThat(autoBackupLine(on.copy(lastSavedAt = 5, problem = AutoBackupProblem.NOT_SAVED)))
            .isEqualTo(AutoBackupLine.Words(R.string.settings_auto_backup_not_saved_subtitle))
    }
}
