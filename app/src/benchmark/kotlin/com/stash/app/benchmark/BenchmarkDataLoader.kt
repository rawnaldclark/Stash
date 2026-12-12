package com.stash.app.benchmark

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.util.Log
import com.stash.core.data.db.StashDatabase
import java.io.File

/**
 * Benchmark builds only (`-Pstash.benchmark=true`, package com.stash.app.benchmark): puts a library pushed over adb in
 * place of this app's own data, so startup and scrolling are measured, and the Baseline Profile recorded, with a real
 * library rather than an empty first-run one. The benchmark app isn't debuggable, so `run-as` can't write its data.
 *
 * The pushed folder mirrors the app's data folder (`databases/stash.db` and its `-wal`, `shared_prefs/…`,
 * `files/datastore/…`). A ContentProvider runs before [android.app.Application.onCreate], so nothing has opened those
 * files yet. Disabled in the manifest; for one start:
 *
 * ```
 * adb push <folder>/. /sdcard/Android/data/com.stash.app.benchmark/files/benchmark-data/
 * adb shell pm enable com.stash.app.benchmark/com.stash.app.benchmark.BenchmarkDataLoader
 * adb shell am start -W -S com.stash.app.benchmark/com.stash.app.MainActivity
 * adb shell pm disable com.stash.app.benchmark/com.stash.app.benchmark.BenchmarkDataLoader
 * ```
 *
 * The pushed folder is deleted once copied, so a start with the loader left on copies nothing twice.
 */
class BenchmarkDataLoader : ContentProvider() {

    override fun onCreate(): Boolean {
        val context = context ?: return true
        val pushed = File(context.getExternalFilesDir(null), PUSHED_FOLDER)
        if (!pushed.isDirectory) return true
        val dataDir = context.dataDir
        // The pushed database replaces this app's whole database: an old -wal or -shm must not outlive it.
        if (File(pushed, "databases/$DATABASE").isFile) {
            for (suffix in listOf("", "-wal", "-shm", "-journal")) File(dataDir, "databases/$DATABASE$suffix").delete()
        }
        var copied = 0
        pushed.walkTopDown().filter { it.isFile }.forEach { from ->
            val to = File(dataDir, from.relativeTo(pushed).path)
            to.parentFile?.mkdirs()
            from.copyTo(to, overwrite = true)
            copied++
        }
        pushed.deleteRecursively()
        Log.i(TAG, "copied $copied pushed file(s) into the app's data")
        return true
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    private companion object {
        const val TAG = "BenchmarkData"
        const val PUSHED_FOLDER = "benchmark-data"
        const val DATABASE = StashDatabase.DATABASE_NAME
    }
}
