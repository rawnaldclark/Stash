package com.stash.data.cloud.upload

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.DocumentsContract
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** When a downloaded song's file was written, as the phone's storage tells it: what a restored library's backup goes by. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class AndroidLocalAudioFilesTest {
    @get:Rule val tmp = TemporaryFolder()

    private val files = AndroidLocalAudioFiles(ApplicationProvider.getApplicationContext<Context>())

    /** A folder the listener picked, with the documents "timed", "untimed" and "locked" in it. */
    class PickedFolder : ContentProvider() {
        override fun onCreate() = true

        override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sort: String?): Cursor {
            if (uri.lastPathSegment == "locked") throw SecurityException("the grant is gone")
            return MatrixCursor(projection).apply {
                when (uri.lastPathSegment) {
                    "timed" -> addRow(projection!!.map { if (it == DocumentsContract.Document.COLUMN_LAST_MODIFIED) 1_700_000_123_000L else null })
                    "untimed" -> addRow(arrayOfNulls<Any>(projection!!.size))
                }
            }
        }

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
    }

    @Test fun `a file in the app's own folder`() = runTest {
        val song = tmp.newFile("song.opus").apply { assertThat(setLastModified(1_700_000_000_000)).isTrue() }

        assertThat(files.writtenAt(song.path)).isEqualTo(1_700_000_000_000)
        assertThat(files.writtenAt(File(tmp.root, "gone.opus").path)).isNull()
    }

    @Test fun `a document in a folder the listener picked`() = runTest {
        Robolectric.buildContentProvider(PickedFolder::class.java).create("picked.folder")

        assertThat(files.writtenAt("content://picked.folder/document/timed")).isEqualTo(1_700_000_123_000)
        // It can't be told: the provider has no time for it, it is gone, or the folder may not be read any more.
        for (name in listOf("untimed", "gone", "locked")) assertThat(files.writtenAt("content://picked.folder/document/$name")).isNull()
    }
}
