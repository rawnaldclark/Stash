package com.stash.core.mornye

import java.io.File

/**
 * Where Mornye keeps things: all under `no_backup/` (Android's `noBackupFilesDir`), which is never in a cloud backup or
 * a device transfer, so extensions and their sign-ins never move to another phone. The same names are listed in
 * `app/src/main/res/xml/data_extraction_rules.xml` and in `DatabaseBackupManager` (a test there keeps them in step).
 */
object MornyePaths {
    /** The engine's folder: the index, the packages, what they keep sealed, downloads in progress. */
    const val DIR = "mornye"

    /** The Keystore-sealed master key. */
    const val KEY_FILE = "mornye.key"

    /** The engine's folder inside [noBackupDir] (`context.noBackupFilesDir`). */
    fun root(noBackupDir: File): File = File(noBackupDir, DIR)

    /** The master key file inside [noBackupDir]. */
    fun keyFile(noBackupDir: File): File = File(noBackupDir, KEY_FILE)
}
