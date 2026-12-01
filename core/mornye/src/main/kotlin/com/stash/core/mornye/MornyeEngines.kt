package com.stash.core.mornye

import android.content.Context
import java.io.File

/** Makes the app's [MornyeEngine]: the store under `no_backup/`, songs in the cache folder, the key sealed by the Keystore. */
object MornyeEngines {
    /**
     * The engine for this app (the app keeps one: see `MornyeModule`). [appVersion] is what extensions that ask are told
     * Stash's version is; [enabled] is whether this build has Mornye on. Nothing runs until the first call on it.
     */
    fun create(context: Context, appVersion: String, enabled: Boolean = true): MornyeEngine {
        val noBackup = context.noBackupFilesDir
        val key = MornyeMasterKey(MornyePaths.keyFile(noBackup), AndroidKeystoreKeyWrapper())
        // The FFmpeg the app already ships (youtubedl-android's, unpacked beside the native libraries): it opens
        // encrypted files and joins pieces for extensions that need it. It needs the libraries youtubedl-android unpacks
        // under no_backup (python, ffmpeg, aria2c) on its library path, the way the app's own FFmpegBridge starts it.
        val ffmpeg = File(context.applicationInfo.nativeLibraryDir, "libffmpeg.so")
        val packages = File(noBackup, "youtubedl-android/packages")
        return MornyeEngine(
            backend = JniMornyeBackend,
            root = MornyePaths.root(noBackup),
            // The cache directory: Android may clear it, and the songs in it are only kept to be played again.
            readyDir = File(context.cacheDir, MornyePaths.READY_DIR),
            masterKey = key::hex,
            appVersion = appVersion,
            enabled = enabled,
            ffmpegPath = { ffmpeg.takeIf { it.isFile }?.path },
            ffmpegEnv = {
                mapOf(
                    "LD_LIBRARY_PATH" to listOf("python", "ffmpeg", "aria2c")
                        .joinToString(":") { File(packages, "$it/usr/lib").path },
                )
            },
        )
    }
}
