package com.stash.core.data.db

import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import kotlinx.coroutines.CancellationException
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.concurrent.thread

/**
 * What Room opens the library through, and what keeps it closed once a restore has closed it. A replace-restore puts the
 * backup's library in this one's place while the app still runs ([DatabaseBackupManager.importDatabase]), and Room does not stay
 * closed by itself: the next `withTransaction` block or `@Transaction` method opens the file again by its name. That is the
 * restored library by then, and it would be written to by the old one's row numbers, which are other songs and playlists there.
 *
 * Room asks its open helper for the database before everything it does. Once the gate is shut there is none to be had, but a
 * [CancellationException], which Room passes on as it is: the caller ends quietly, as a plain suspend call to a closed Room does.
 * Any other exception would crash whoever didn't expect one. The gate never opens again, the app starts anew after a restore.
 *
 * While it is open it changes nothing: behind it is the helper Room uses when it is given none.
 */
@Singleton
class LibraryGate internal constructor(
    private val transactionsMs: Long,
    private val readsMs: Long,
    private val closingMs: Long,
) : SupportSQLiteOpenHelper.Factory {

    /**
     * Half a minute for the longest transaction there is, a sync's playlist of many thousand songs on a slow phone; three seconds
     * for a read of a whole library of 66,000 songs, which would end in an error nobody catches if Room closed under it.
     */
    @Inject constructor() : this(transactionsMs = 30_000L, readsMs = 3_000L, closingMs = 10_000L)

    /** In here and not static: a test makes its own. */
    private var shut = false

    /** Nothing gets the library from now on. When this returns nobody is still opening it either. */
    private fun shut() = synchronized(this) { shut = true }

    /**
     * Closes [library] for good in this process and leaves all of it in its one [file], which can be replaced then.
     *
     * The gate shuts where Room runs its transactions, one after the other. So one that is under way still finishes, in the
     * library it belongs to, and every later one is refused. Cut off in the middle it would never end, and Room's own closing
     * can wait for that without end. Reads under way get a moment too, since Room's closing ends them with an error that is no
     * cancellation.
     *
     * @throws IllegalStateException when somebody has the library open even so. It is in its place then with all that is its own,
     *   and the gate is shut all the same: this process has to end.
     */
    fun close(library: RoomDatabase, file: File) {
        val turn = CountDownLatch(1)
        library.transactionExecutor.execute { shut(); turn.countDown() }
        if (!turn.await(transactionsMs, TimeUnit.MILLISECONDS)) shut()
        Thread.sleep(readsMs)

        // On a thread of its own, because nothing can interrupt Room when it waits in there.
        var failure: Throwable? = null
        val closing = thread(isDaemon = true, name = "library-close") {
            try {
                library.close()
            } catch (e: Throwable) {
                failure = e
            }
        }
        closing.join(closingMs)
        check(!closing.isAlive) { "Room didn't get the library closed" }
        failure?.let { throw IllegalStateException("Room couldn't close the library", it) }

        // A read that took longer lets go of the library only now, and what was written last goes into its file with that.
        val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(closingMs)
        while (!isWhole(file)) {
            check(System.nanoTime() < until) { "the library is still open somewhere" }
            Thread.sleep(50)
        }
    }

    /**
     * Whether all of the library is in [file] itself. SQLite takes the files beside it in when the last one closes it. Where they
     * are still there the library is opened once more, by its file: that takes them in as well, unless somebody still has it open.
     */
    private fun isWhole(file: File): Boolean {
        val wal = File(file.path + "-wal")
        if (wal.length() == 0L && File(file.path + "-journal").length() == 0L) return true
        return try {
            // Without Android's own error handler, which deletes a library it finds damaged.
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE, DatabaseErrorHandler { }).use { db ->
                db.beginTransaction() // refused while somebody else is in the middle of one
                db.endTransaction()
                db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
            }
            wal.length() == 0L
        } catch (e: SQLiteException) {
            false
        }
    }

    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper =
        Gated(FrameworkSQLiteOpenHelperFactory().create(configuration))

    private inner class Gated(private val helper: SupportSQLiteOpenHelper) : SupportSQLiteOpenHelper by helper {
        override val writableDatabase: SupportSQLiteDatabase get() = unlessShut { helper.writableDatabase }
        override val readableDatabase: SupportSQLiteDatabase get() = unlessShut { helper.readableDatabase }
    }

    /** Under the lock: a check on its own could pass just before the gate shuts, and open the file just after it. */
    private inline fun unlessShut(ask: () -> SupportSQLiteDatabase): SupportSQLiteDatabase = synchronized(this) {
        if (shut) throw CancellationException("The library was closed for a restore")
        ask()
    }
}
