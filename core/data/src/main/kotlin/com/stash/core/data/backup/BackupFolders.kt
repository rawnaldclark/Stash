package com.stash.core.data.backup

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** A folder the listener picked for backups. */
interface BackupFolder {
    val name: String?

    /** A new, empty file in it; null when it can't be made. */
    fun create(fileName: String): Uri?

    /** False when it wasn't there to delete, or couldn't be. */
    fun delete(file: Uri): Boolean
}

/** Finds a picked folder again through Android's own file access. Tests hand in folders of their own. */
@Singleton
open class BackupFolders @Inject constructor(@ApplicationContext private val context: Context) {

    /** The folder at [tree], or null while Stash can't write there: deleted, on a card that is out, or no longer allowed. */
    open fun at(tree: Uri): BackupFolder? {
        val folder = runCatching { DocumentFile.fromTreeUri(context, tree) }.getOrNull() ?: return null
        val usable = runCatching { folder.isDirectory && folder.canWrite() }.getOrDefault(false)
        return if (usable) PickedFolder(context, folder) else null
    }

    private class PickedFolder(private val context: Context, private val folder: DocumentFile) : BackupFolder {
        override val name: String? get() = runCatching { folder.name }.getOrNull()

        override fun create(fileName: String): Uri? = runCatching { folder.createFile(MIME, fileName)?.uri }.getOrNull()

        override fun delete(file: Uri): Boolean =
            runCatching { DocumentFile.fromSingleUri(context, file)?.delete() == true }.getOrDefault(false)
    }

    private companion object {
        const val MIME = "application/zip"
    }
}
