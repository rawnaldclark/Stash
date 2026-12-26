package com.stash.core.data.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.datastore.preferences.core.edit
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.data.db.entity.PlaylistEntity
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.di.DatabaseModule
import com.stash.core.data.social.Destination
import com.stash.core.data.social.LikeOutbox
import com.stash.core.data.social.likeMirrorDataStore
import com.stash.core.data.weblink.mirror.FileMirrorStore
import com.stash.core.data.weblink.mirror.MappedPl
import com.stash.core.data.weblink.mirror.MirrorRecord
import com.stash.core.model.MusicSource
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * A replace-restore in the app as it runs: the library opened as the app opens it, in its real file, and what else is kept about
 * it. What goes on in that app must not reach the restored library, and a restore that doesn't go through must leave everything as
 * it was, for this app or for the next to start.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class RestoreSwapTest {

    @get:Rule val tmp = TemporaryFolder()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val libraryFile = context.getDatabasePath(StashDatabase.DATABASE_NAME)
    private val settings = File(context.filesDir, "datastore")
    private val theme = File(settings, "theme_preferences.preferences_pb")
    private val libraries = mutableListOf<StashDatabase>()

    /** The app from one start to the next. */
    private inner class App(gate: LibraryGate = LibraryGate()) {
        val library = DatabaseModule.provideDatabase(context, gate).also { libraries += it }
        val account = FileMirrorStore(context)
        val restores = DatabaseBackupManager(context, library, gate, account)
        val likes = LikeOutbox(context)

        suspend fun songs() = library.trackDao().getAllForIntegrityScan().map { it.title }
        suspend fun waitingLikes() = likes.current().map { it.trackId }
    }

    @Before fun setUp() {
        // The app's library is in write-ahead logging, which Robolectric has only with SQLite itself
        assumeFalse(System.getProperty("os.name").orEmpty().startsWith("Windows"))
        settings.mkdirs()
    }

    @After fun tearDown() {
        scope.cancel()
        libraries.forEach { it.close() }
        runBlocking { context.likeMirrorDataStore.edit { it.clear() } } // one per process, so it would outlive the test
    }

    private fun song(title: String) = TrackEntity(title = title, artist = "A", canonicalTitle = title.lowercase(), canonicalArtist = "a")

    private fun list(name: String) = PlaylistEntity(name = name, source = MusicSource.SPOTIFY, sourceId = "id-$name")

    /** Another phone's backup, with a song of its own under row 1 and these [settings] files. */
    private suspend fun backup(settings: List<String> = emptyList(), fill: suspend (StashDatabase) -> Unit = {}): Uri {
        val file = File(tmp.root, "other-${System.nanoTime()}.db")
        val other = Room.databaseBuilder(context, StashDatabase::class.java, file.path)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .build()
        other.trackDao().insert(song("Baby Shark"))
        fill(other)
        val version = other.openHelper.readableDatabase.version
        other.close()
        val zip = File(tmp.root, "backup-${System.nanoTime()}.zip")
        ZipOutputStream(zip.outputStream()).use { out ->
            fun entry(name: String, bytes: ByteArray) {
                out.putNextEntry(ZipEntry(name))
                out.write(bytes)
                out.closeEntry()
            }
            entry("manifest.json", """{"dbSchemaVersion":$version,"exportTimestamp":1}""".toByteArray())
            entry("stash.db", file.readBytes())
            settings.forEach { entry("datastore/$it", "theirs".toByteArray()) }
        }
        return Uri.fromFile(zip)
    }

    /** A settings file no restore can put in place: something else is there, with something in it. */
    private fun blockedSetting(): String = "zz.preferences_pb".also { assertThat(File(settings, "$it/x").mkdirs()).isTrue() }

    /** Nothing can be written there any more, as on a full phone: the file and its spare are folders with something in them. */
    private fun blockPreferences(name: String) {
        for (file in listOf("$name.xml", "$name.xml.bak")) {
            val at = File(context.applicationInfo.dataDir, "shared_prefs/$file")
            at.delete()
            assertThat(File(at, "x").mkdirs()).isTrue()
        }
    }

    private fun countOnDisk() =
        Regex("name=\"count\" value=\"(\\d+)\"").find(File(context.applicationInfo.dataDir, "shared_prefs/library_swaps.xml").readText())!!.groupValues[1].toLong()

    /** A transaction the app is in the middle of until [go], which a restore waits for. */
    private inner class UnderWay(app: App) {
        private val reached = CountDownLatch(1)
        val go = CountDownLatch(1)
        val done = scope.async { app.library.withTransaction { reached.countDown(); go.await(20, TimeUnit.SECONDS) } }

        init {
            assertThat(reached.await(10, TimeUnit.SECONDS)).isTrue()
        }
    }

    /** [what] happens while the app unpacks [from]: it has looked at its own library by then, and hasn't changed anything yet. */
    private fun whileUnpacking(from: Uri, what: () -> Unit) {
        var opened = 0 // the first time only to see what it is
        shadowOf(context.contentResolver).registerInputStreamSupplier(from) {
            if (++opened == 2) what()
            File(from.path!!).inputStream()
        }
    }

    private suspend fun until(what: () -> Boolean) = withTimeout(20_000) { while (!what()) delay(20) }

    // ------------------------------------------------------------------------------------------------ one that goes through

    @Test fun `the app writes nothing into the restored library`() = runBlocking<Unit> {
        val app = App()
        app.library.playlistDao().insert(list("old"))
        val leftBehind = File(libraryFile.path + ".rollback").apply { writeText("an earlier version's, stopped in the middle of a restore") }
        app.restores.importDatabase(backup { it.playlistDao().insert(list("restored")) }, BackupImportScope.LIBRARY_REPLACE).getOrThrow()
        assertThat(leftBehind.exists()).isFalse()

        // It runs on until it starts again: for a second and a half, or for as long as the folder picker is open
        val writes = mapOf<String, suspend () -> Unit>(
            "a transaction block" to { app.library.withTransaction { app.library.playlistDao().updateArtUrlIfChanged(1, "block") } },
            "a transaction method" to { app.library.playlistDao().swapArtUrl(1, "method") },
            "a plain call" to { app.library.playlistDao().updateArtUrlIfChanged(1, "plain") },
            "a new song" to { app.library.withTransaction { app.library.trackDao().insert(song("Teardrop")) } },
        )
        for ((what, write) in writes) {
            assertWithMessage(what).that(runCatching { write() }.exceptionOrNull()).isInstanceOf(CancellationException::class.java)
        }

        val next = App()
        assertThat(next.library.playlistDao().getAllActive().first().map { it.name to it.artUrl }).containsExactly("restored" to null)
        assertThat(next.songs()).containsExactly("Baby Shark")
    }

    @Test fun `an account sync that begins only then keeps nothing`() = runBlocking<Unit> {
        val old = App().fill()
        val app = App()
        app.restores.importDatabase(backup(), BackupImportScope.LIBRARY_REPLACE).getOrThrow()

        // The first time this app does anything with the account's record: by then the count is the restored library's
        app.account.save(old)

        assertThat(App().account.load()).isNull()
        assertThat(App().account.savedMap("s1")).isEmpty()
    }

    @Test fun `a restore whose caller is gone is done to its end`() = runBlocking<Unit> {
        val flags = context.getSharedPreferences(MixPinCleanup.PREFS_NAME, Context.MODE_PRIVATE)
        flags.edit().putBoolean(MixPinCleanup.DONE_KEY, true).putBoolean(OwnDownloadsBackfill.DONE_KEY, true).commit()
        val app = App()
        val from = backup(settings = listOf(theme.name))
        lateinit var underWay: UnderWay
        whileUnpacking(from) { underWay = UnderWay(app) }
        val caller = scope.async { app.restores.importDatabase(from, BackupImportScope.EVERYTHING_REPLACE) }
        until { LibrarySwaps.count(context) == 1L }

        caller.cancel()
        underWay.go.countDown()
        withTimeout(20_000) { caller.join() }

        assertThat(App().songs()).containsExactly("Baby Shark")
        assertThat(theme.readText()).isEqualTo("theirs")
        assertWithMessage("what the restored library needs at the next start").that(
            flags.getBoolean(MixPinCleanup.DONE_KEY, false) || flags.getBoolean(OwnDownloadsBackfill.DONE_KEY, false),
        ).isFalse()
    }

    @Test fun `a restore whose caller is gone before it begins changes nothing`() = runBlocking<Unit> {
        val app = App()
        app.fill()
        val from = backup()
        val caller = scope.async(start = CoroutineStart.LAZY) { app.restores.importDatabase(from, BackupImportScope.LIBRARY_REPLACE) }
        whileUnpacking(from) { caller.cancel() }

        withTimeout(20_000) { caller.join() }

        assertThat(caller.isCancelled).isTrue()
        assertThat(LibrarySwaps.count(context)).isEqualTo(0L)
        assertThat(app.songs()).containsExactly("Teardrop")
        app.restores.importDatabase(from, BackupImportScope.LIBRARY_REPLACE).getOrThrow() // nor is it in the way of the next
    }

    @Test fun `what goes wrong after the swap doesn't undo it`() = runBlocking<Unit> {
        val app = App()
        mockkObject(OwnDownloadsBackfill)
        val done = try {
            every { OwnDownloadsBackfill.rearm(any()) } throws OutOfMemoryError()
            app.restores.importDatabase(backup(), BackupImportScope.LIBRARY_REPLACE)
        } finally {
            unmockkObject(OwnDownloadsBackfill)
        }

        assertWithMessage("the app has to start again").that(done.getOrThrow().requiresRestart).isTrue()
        assertThat(App().songs()).containsExactly("Baby Shark")
    }

    @Test fun `one restore at a time, until the app starts again`() = runBlocking<Unit> {
        val app = App()
        val from = backup()
        val nothing = File(tmp.root, "nothing.zip").apply { writeText("no backup") }
        assertThat(app.restores.importDatabase(Uri.fromFile(nothing), BackupImportScope.LIBRARY_REPLACE).isFailure).isTrue()
        app.restores.importDatabase(from, BackupImportScope.LIBRARY_MERGE).getOrThrow() // neither is in the way of the next

        lateinit var underWay: UnderWay
        whileUnpacking(from) { underWay = UnderWay(app) }
        val first = scope.async { app.restores.importDatabase(from, BackupImportScope.LIBRARY_REPLACE) }
        until { LibrarySwaps.count(context) == 1L }
        val refused = "A backup is being restored already."
        assertThat(app.restores.importDatabase(from, BackupImportScope.LIBRARY_REPLACE).exceptionOrNull()).hasMessageThat().isEqualTo(refused)
        assertThat(app.restores.importDatabase(from, BackupImportScope.LIBRARY_MERGE).exceptionOrNull()).hasMessageThat().isEqualTo(refused)
        underWay.go.countDown()
        withTimeout(20_000) { first.await() }.getOrThrow()

        assertThat(app.restores.importDatabase(from, BackupImportScope.LIBRARY_REPLACE).exceptionOrNull()).hasMessageThat().isEqualTo(refused)
        assertThat(LibrarySwaps.count(context)).isEqualTo(1L)
    }

    // ------------------------------------------------------------------------------------------------ one that doesn't

    /** What the app knows about its library by row number, before a restore. */
    private suspend fun App.fill(): MirrorRecord {
        library.trackDao().insert(song("Teardrop"))
        likes.put(1L, liked = true, destinations = setOf(Destination.SPOTIFY), now = 1L)
        theme.writeText("mine")
        return MirrorRecord(spaceId = "s1", map = mapOf("m_1" to MappedPl(7L))).also { account.save(it) }
    }

    @Test fun `a restore that fails is taken back whole`() = runBlocking<Unit> {
        val app = App()
        val record = app.fill()
        val from = backup(settings = listOf(theme.name, blockedSetting()))

        val ended = app.restores.importDatabase(from, BackupImportScope.EVERYTHING_REPLACE).exceptionOrNull()

        // The library is closed for this app, which has to start again
        assertThat(ended).isInstanceOf(RestoreUndoneException::class.java)
        assertThat(ended).hasMessageThat().contains("Your library is as it was")
        assertThat(runCatching { app.songs() }.exceptionOrNull()).isInstanceOf(CancellationException::class.java)
        val next = App()
        assertThat(next.songs()).containsExactly("Teardrop")
        assertThat(theme.readText()).isEqualTo("mine")
        assertThat(countOnDisk()).isEqualTo(0L)
        assertThat(next.waitingLikes()).containsExactly(1L)
        assertThat(next.account.load()).isEqualTo(record)
        assertThat(next.account.savedMap("s1")).isEqualTo(record.map)
        assertThat(libraryFile.parentFile!!.list()!!.filter { "import" in it }).isEmpty()
        // And the next restore counts as it should
        next.restores.importDatabase(backup(), BackupImportScope.LIBRARY_REPLACE).getOrThrow()
        assertThat(countOnDisk()).isEqualTo(1L)
        assertThat(App().waitingLikes()).isEmpty()
        assertThat(App().account.load()).isNull()
    }

    @Test fun `a library that doesn't get closed stays`() = runBlocking<Unit> {
        val app = App(LibraryGate(transactionsMs = 1_000, readsMs = 0, closingMs = 1_000))
        app.fill()
        val from = backup()
        SQLiteDatabase.openDatabase(libraryFile.path, null, SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING).use { other ->
            other.beginTransactionNonExclusive()
            other.execSQL("DELETE FROM tracks")

            val ended = app.restores.importDatabase(from, BackupImportScope.LIBRARY_REPLACE).exceptionOrNull()

            assertThat(ended).isInstanceOf(RestoreUndoneException::class.java)
            other.endTransaction()
        }
        assertThat(countOnDisk()).isEqualTo(0L)
        val next = App()
        assertThat(next.songs()).containsExactly("Teardrop")
        assertThat(next.waitingLikes()).containsExactly(1L)
    }

    @Test fun `a restore that can't be counted is refused`() = runBlocking<Unit> {
        val app = App()
        val record = app.fill()
        blockPreferences("library_swaps")

        val ended = app.restores.importDatabase(backup(settings = listOf(theme.name)), BackupImportScope.EVERYTHING_REPLACE).exceptionOrNull()

        assertThat(ended).isInstanceOf(IllegalStateException::class.java)
        assertThat(ended).hasMessageThat().contains("nothing was changed")
        // The app goes on as usual
        app.library.withTransaction { app.library.trackDao().insert(song("Angel")) }
        for (one in listOf(app, App())) {
            assertThat(one.songs()).containsExactly("Teardrop", "Angel")
            assertThat(one.waitingLikes()).containsExactly(1L)
            assertThat(one.account.load()).isEqualTo(record)
        }
        assertThat(theme.readText()).isEqualTo("mine")
        assertThat(libraryFile.parentFile!!.list()!!.filter { "import" in it }).isEmpty()
        assertWithMessage("another try isn't in the way of this one").that(
            app.restores.importDatabase(backup(), BackupImportScope.LIBRARY_REPLACE).exceptionOrNull(),
        ).hasMessageThat().contains("nothing was changed")
    }

    @Test fun `no restore while the account's record can't say its library`() = runBlocking<Unit> {
        val app = App()
        app.fill()
        // As a version left it that didn't write that down
        context.getSharedPreferences(FileMirrorStore.MAP_PREFS, Context.MODE_PRIVATE).edit().remove("library").commit()
        blockPreferences(FileMirrorStore.MAP_PREFS)

        val ended = app.restores.importDatabase(backup(), BackupImportScope.LIBRARY_REPLACE).exceptionOrNull()

        assertThat(ended).hasMessageThat().contains("nothing was changed")
        assertThat(LibrarySwaps.count(context)).isEqualTo(0L)
        assertThat(app.songs()).containsExactly("Teardrop")
    }

    @Test fun `settings that can't all be restored go back`() = runBlocking<Unit> {
        val app = App()
        app.fill()
        val fresh = File(settings, "a_new_one.preferences_pb")
        val from = backup(settings = listOf(theme.name, fresh.name, blockedSetting()))

        val ended = app.restores.importDatabase(from, BackupImportScope.SETTINGS_REPLACE).exceptionOrNull()

        assertThat(ended).isNotNull()
        assertThat(ended).isNotInstanceOf(RestoreUndoneException::class.java) // nothing was closed, so nothing restarts
        assertThat(theme.readText()).isEqualTo("mine")
        assertThat(fresh.exists()).isFalse()
        assertThat(settings.list()!!.filter { "import" in it }).isEmpty()
        assertThat(app.songs()).containsExactly("Teardrop")
        assertThat(LibrarySwaps.count(context)).isEqualTo(0L)
        assertThat(app.restores.importDatabase(backup(), BackupImportScope.LIBRARY_MERGE).isSuccess).isTrue()
    }

    @Test fun `a backup that breaks off leaves no half copy`() = runBlocking<Unit> {
        val app = App()
        val whole = File(backup().path!!)
        val half = File(tmp.root, "half.zip").apply { writeBytes(whole.readBytes().copyOf((whole.length() / 2).toInt())) }

        assertThat(app.restores.importDatabase(Uri.fromFile(half), BackupImportScope.LIBRARY_REPLACE).isFailure).isTrue()

        assertThat(libraryFile.parentFile!!.list()!!.filter { "import" in it }).isEmpty()
    }
}
