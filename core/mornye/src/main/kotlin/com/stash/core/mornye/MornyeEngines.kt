package com.stash.core.mornye

import android.content.Context
import java.io.File

/** Makes the app's [MornyeEngine]: everything under `no_backup/`, the key sealed by the Keystore, FFmpeg from the app. */
object MornyeEngines {
    /**
     * The engine for this app. [appVersion] is what extensions that ask are told Stash's version is. Nothing runs
     * until the first call on it.
     */
    fun create(context: Context, appVersion: String): MornyeEngine {
        val noBackup = context.noBackupFilesDir
        val key = MornyeMasterKey(MornyePaths.keyFile(noBackup), AndroidKeystoreKeyWrapper())
        // The FFmpeg the app already ships (youtubedl-android's, unpacked beside the native libraries): it opens
        // encrypted files and joins pieces for extensions that need it.
        val ffmpeg = File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so")
        return MornyeEngine(
            backend = JniMornyeBackend,
            root = MornyePaths.root(noBackup),
            masterKey = key::hex,
            appVersion = appVersion,
            ffmpegPath = { ffmpeg.takeIf { it.isFile }?.path },
        )
    }
}
