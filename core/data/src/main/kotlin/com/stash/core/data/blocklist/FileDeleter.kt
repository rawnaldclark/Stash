package com.stash.core.data.blocklist

import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.files.LocalFileOps
import com.stash.core.model.MusicSource
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Indirection over deleting a file, so [BlocklistGuard] is unit-testable without touching the real filesystem. The path is a
 * plain one, or a document in the folder the listener picked for downloads (`content://`): `File.delete` does nothing with
 * that one, and a blocked song's file used to stay in the folder. Best-effort: a missing file or a delete failure is
 * silently swallowed because the row deletes still proceed and an orphaned file is harmless.
 */
@Singleton
class FileDeleter @Inject constructor(
    private val localFileOps: LocalFileOps,
) {
    fun delete(path: String?) {
        localFileOps.delete(path)
    }
}

/**
 * The file that goes when this song is blocked, or null for none: its download. An imported song is the listener's own
 * audio, so in a folder they picked, where they can see it, it stays; the copy in the app's own storage goes, since nothing
 * could reach it there anymore.
 */
internal fun TrackEntity.fileToDeleteWithBlock(): String? =
    filePath?.takeIf { it.isNotBlank() && !(source == MusicSource.LOCAL && it.startsWith("content://")) }
