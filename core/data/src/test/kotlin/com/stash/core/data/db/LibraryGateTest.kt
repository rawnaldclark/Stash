package com.stash.core.data.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.PlaylistTrackCrossRef
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.model.MusicSource
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What becomes of the app's own work on the library when a restore closes it, on a real Room database in a real file: what Room
 * does with an open helper that refuses is Room's own affair, and changes with its version.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class LibraryGateTest {

    @get:Rule val tmp = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val file by lazy { File(tmp.root, "library.db") }

    @After fun tearDown() = scope.cancel()

    /** Write-ahead logging, as Room chooses it on a phone. Robolectric has that only with SQLite itself, so not on Windows. */
    private fun likeAPhone() = assumeFalse(System.getProperty("os.name").orEmpty().startsWith("Windows"))

    private fun open(
        file: File,
        gate: LibraryGate?,
        mode: RoomDatabase.JournalMode = RoomDatabase.JournalMode.TRUNCATE,
        more: RoomDatabase.Builder<StashDatabase>.() -> Unit = {},
    ): StashDatabase = Room.databaseBuilder(context, StashDatabase::class.java, file.path)
        .setJournalMode(mode)
        .apply { if (gate != null) openHelperFactory(gate) }
        .apply(more)
        .build()

    /** The file as the next start finds it, opened with nothing in between. */
    private suspend fun <T> atNextStart(file: File, look: suspend (StashDatabase) -> T): T {
        val library = open(file, gate = null)
        return try { look(library) } finally { library.close() }
    }

    private fun song(title: String) = TrackEntity(title = title, artist = "A", canonicalTitle = title.lowercase(), canonicalArtist = "a")

    private fun list(name: String) = PlaylistEntity(name = name, source = MusicSource.SPOTIFY, sourceId = "id-$name")

    private suspend fun StashDatabase.songs() = trackDao().getAllForIntegrityScan().map { it.title }

    private suspend fun StashDatabase.addSongs(count: Int) = withTransaction {
        repeat(count) { trackDao().insert(song("song $it " + "x".repeat(300))) }
    }

    /** What [ask] ended with: null when it worked. */
    private suspend fun ending(ask: suspend () -> Unit): Throwable? = try { ask(); null } catch (e: Throwable) { e }

    private fun assertQuiet(what: String, ending: Throwable?) =
        assertWithMessage("$what ended with $ending").that(ending).isInstanceOf(CancellationException::class.java)

    // ------------------------------------------------------------------------------------------------ while it is open

    /** The library is opened through one and a restore shuts one. Two of them would compile as well, and stop nothing. */
    @Test fun `the app has only one gate`() {
        assertThat(LibraryGate::class.java.isAnnotationPresent(Singleton::class.java)).isTrue()
    }

    @Test fun `while it is open Room works as without it`() = runBlocking<Unit> {
        likeAPhone()
        suspend fun life(name: String, gate: LibraryGate?): List<String> {
            val seen = mutableListOf<String>()
            val events = object : RoomDatabase.Callback() {
                override fun onCreate(db: SupportSQLiteDatabase) { seen += "created" }
                override fun onOpen(db: SupportSQLiteDatabase) { seen += "opened" }
            }
            suspend fun look(library: StashDatabase) {
                val db = library.openHelper.writableDatabase
                seen += db.query("PRAGMA journal_mode").use { it.moveToFirst(); it.getString(0) }
                seen += "wal ${db.isWriteAheadLoggingEnabled} in ${library.openHelper.databaseName}"
                seen += "songs ${library.songs()}"
            }
            val at = File(tmp.root, "$name/library.db").apply { parentFile!!.mkdirs() }
            val fresh = open(at, gate, RoomDatabase.JournalMode.AUTOMATIC) { addCallback(events) }
            val now = fresh.openHelper.writableDatabase.version
            fresh.trackDao().insert(song("one"))
            look(fresh)
            fresh.close()

            SQLiteDatabase.openDatabase(at.path, null, SQLiteDatabase.OPEN_READWRITE).use { it.version = now - 1 }
            val older = open(at, gate, RoomDatabase.JournalMode.AUTOMATIC) {
                addCallback(events)
                addMigrations(object : Migration(now - 1, now) {
                    override fun migrate(db: SupportSQLiteDatabase) { seen += "migrated" }
                })
            }
            look(older)
            seen += "version is current: ${older.openHelper.writableDatabase.version == now}"
            older.close()
            return seen.map { it.replace(at.path, "library.db") }
        }

        val gated = life("gated", LibraryGate())
        assertThat(gated).containsExactly(
            "created", "opened", "wal", "wal true in library.db", "songs [one]",
            "migrated", "opened", "wal", "wal true in library.db", "songs [one]", "version is current: true",
        ).inOrder()
        assertThat(gated).isEqualTo(life("plain", gate = null))
    }

    // ------------------------------------------------------------------------------------------------ once a restore closed it

    @Test fun `nothing the app still does reaches the library put in its place`() = runBlocking<Unit> {
        val gate = LibraryGate()
        val old = open(file, gate)
        old.playlistDao().insert(list("old"))
        val seen = Collections.synchronizedList(mutableListOf<List<String>>())
        val watching = scope.async { ending { old.playlistDao().getAllActive().collect { seen += it.map { list -> list.name } } } }
        withTimeout(10_000) { while (seen.isEmpty()) delay(20) }

        gate.close(old, file)
        val backup = File(tmp.root, "backup.db")
        open(backup, gate = null).run { playlistDao().insert(list("restored")); close() }
        Files.move(backup.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)

        assertQuiet("a transaction block", ending { old.withTransaction { old.playlistDao().updateArtUrlIfChanged(1, "block") } })
        assertQuiet("a transaction method", ending { old.playlistDao().swapArtUrl(1, "method") })
        assertQuiet("a plain call", ending { old.playlistDao().updateArtUrlIfChanged(1, "plain") })
        assertQuiet("a flow", ending { old.playlistDao().getAllActive().first() })
        delay(300)
        assertThat(seen).containsExactly(listOf("old"))
        if (watching.isCompleted) assertQuiet("the flow from before", watching.await())

        atNextStart(file) { restored ->
            assertThat(restored.playlistDao().getAllActive().first().map { it.name to it.artUrl }).containsExactly("restored" to null)
        }
    }

    /** Stops in the middle of the transaction it is handed to, until it is let go. */
    private class HeldList(private val ids: List<Long>, val reached: CountDownLatch, val go: CountDownLatch) : AbstractList<Long>() {
        override val size get() = ids.size
        override fun get(index: Int) = ids[index]
        override fun iterator(): Iterator<Long> {
            reached.countDown()
            go.await(20, TimeUnit.SECONDS)
            return ids.iterator()
        }
    }

    @Test fun `what is under way finishes in the old library, and no more begins`() = runBlocking<Unit> {
        for (method in listOf(false, true)) {
            val at = File(tmp.root, "under-way-$method.db")
            val gate = LibraryGate()
            val old = open(at, gate)
            val one = old.trackDao().insert(song("one"))
            val watching = scope.launch { ending { old.playlistDao().getAllActive().collect {} } } // so Room has something to keep up with
            val reached = CountDownLatch(1)
            val go = CountDownLatch(1)
            val underWay = scope.async {
                ending {
                    if (method) {
                        old.playlistDao().ensurePlaylistAndAddAbsent(list("whole"), HeldList(listOf(one), reached, go))
                    } else {
                        old.withTransaction {
                            val id = old.playlistDao().insert(list("whole"))
                            reached.countDown()
                            go.await(20, TimeUnit.SECONDS)
                            old.playlistDao().insertCrossRef(PlaylistTrackCrossRef(playlistId = id, trackId = one, position = 0))
                        }
                    }
                }
            }
            assertThat(reached.await(10, TimeUnit.SECONDS)).isTrue()
            old.invalidationTracker.refreshAsync()

            val closing = scope.async { ending { gate.close(old, at) } }
            delay(300)
            assertWithMessage("it waits for what is under way").that(closing.isCompleted).isFalse()
            val late = scope.async { ending { old.withTransaction { old.trackDao().insert(song("late")) } } }
            delay(100)
            go.countDown()

            assertWithMessage("under way, method=$method").that(withTimeout(20_000) { underWay.await() }).isNull()
            assertWithMessage("the closing, method=$method").that(withTimeout(20_000) { closing.await() }).isNull()
            assertQuiet("what came later", withTimeout(20_000) { late.await() })
            watching.cancel()
            atNextStart(at) { library ->
                assertThat(library.songs()).containsExactly("one")
                val id = library.playlistDao().findBySourceId("id-whole")!!.id
                assertThat(library.playlistDao().getCrossRefsForPlaylist(id).map { it.trackId }).containsExactly(one)
            }
        }
    }

    @Test fun `reads under way end quietly`() = runBlocking<Unit> {
        likeAPhone()
        val gate = LibraryGate(transactionsMs = 10_000, readsMs = 3_000, closingMs = 10_000)
        val old = open(file, gate, RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
        old.addSongs(3_000) // more than one window of a cursor, so a read goes back to the library in the middle
        val reads = List(4) { scope.async { ending { while (true) old.trackDao().getAllForIntegrityScan() } } }
        delay(200)
        old.trackDao().insert(song("last"))

        gate.close(old, file)

        withTimeout(20_000) { reads.awaitAll() }.forEach { assertQuiet("a read", it) }
        assertThat(File(file.path + "-wal").length()).isEqualTo(0L)
        atNextStart(file) { assertThat(it.songs()).hasSize(3_001) }
    }

    // ------------------------------------------------------------------------------------------------ when it doesn't get closed

    @Test fun `a library somebody still has open is not given out, and stays whole`() = runBlocking<Unit> {
        likeAPhone()
        val gate = LibraryGate(transactionsMs = 1_000, readsMs = 0, closingMs = 1_000)
        val old = open(file, gate, RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
        old.trackDao().insert(song("one"))
        SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING).use { other ->
            other.beginTransactionNonExclusive()
            other.execSQL("DELETE FROM tracks")

            val ended = withTimeout(30_000) { scope.async { ending { gate.close(old, file) } }.await() }

            assertThat(ended).isInstanceOf(IllegalStateException::class.java)
            assertThat(ended).isNotInstanceOf(CancellationException::class.java)
            other.endTransaction()
        }
        atNextStart(file) { assertThat(it.songs()).containsExactly("one") }
    }

    /** Seen with a transaction cut off in the middle and a refresh of Room's behind it: it goes round and round in there. */
    @Test fun `a Room that never gets done closing isn't waited for without end`() = runBlocking<Unit> {
        val go = CountDownLatch(1)
        val stuck = mockk<StashDatabase> {
            every { transactionExecutor } returns Executor { it.run() }
            every { close() } answers { go.await() }
        }
        val gate = LibraryGate(transactionsMs = 300, readsMs = 0, closingMs = 300)
        try {
            val ended = withTimeout(20_000) { scope.async { ending { gate.close(stuck, file) } }.await() }
            assertThat(ended).isInstanceOf(IllegalStateException::class.java)
            assertThat(ended).isNotInstanceOf(CancellationException::class.java)
        } finally {
            go.countDown()
        }
    }

    @Test fun `what is left beside a closed library goes into its file`() = runBlocking<Unit> {
        likeAPhone()
        // A phone whose SQLite keeps the write-ahead log when the last one closes the library
        val source = open(File(tmp.root, "source.db"), gate = null, RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
        source.trackDao().insert(song("one"))
        for (part in listOf("", "-wal")) File(tmp.root, "source.db$part").copyTo(File(file.path + part))
        source.close()
        assertThat(File(file.path + "-wal").length()).isGreaterThan(0L)
        val gate = LibraryGate(transactionsMs = 1_000, readsMs = 0, closingMs = 5_000)

        gate.close(open(File(tmp.root, "another.db"), gate), file)

        assertThat(File(file.path + "-wal").length()).isEqualTo(0L)
        val alone = file.copyTo(File(tmp.root, "alone.db"))
        atNextStart(alone) { assertThat(it.songs()).containsExactly("one") }
    }

    /** Android's own handler deletes a library it finds damaged, and here Stash only looks at the one the listener still has. */
    @Test fun `a damaged library with something left beside it is still there afterwards`() = runBlocking<Unit> {
        file.writeBytes(ByteArray(8_192) { 7 })
        File(file.path + "-wal").writeBytes(ByteArray(4_096) { 7 })
        val gate = LibraryGate(transactionsMs = 1_000, readsMs = 0, closingMs = 300)

        ending { gate.close(open(File(tmp.root, "another.db"), gate), file) } // whether it says so or not

        assertThat(file.length()).isEqualTo(8_192L)
    }
}
