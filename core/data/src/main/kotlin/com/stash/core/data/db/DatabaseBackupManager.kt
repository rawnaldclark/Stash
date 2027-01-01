package com.stash.core.data.db

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import com.stash.core.common.TrackCanonical
import com.stash.core.common.onThisDevice
import com.stash.core.data.db.dao.CanonicalWordsRow
import com.stash.core.data.db.entity.PlaylistTrackCrossRef
import com.stash.core.data.db.entity.TrackEntity
import com.stash.core.data.library.CanonicalRecompute
import com.stash.core.data.library.SameSongRule
import com.stash.core.data.supporter.SupporterRepository
import com.stash.core.data.weblink.mirror.FileMirrorStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.FileInputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import androidx.core.net.toUri
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * The 16-byte header every SQLite database file begins with: the ASCII string
 * "SQLite format 3" followed by a NUL terminator. Built rather than written as a
 * literal so the source file stays free of raw NUL bytes.
 */
private val SQLITE_MAGIC: ByteArray = "SQLite format 3".toByteArray(Charsets.US_ASCII) + 0

/**
 * What the user reads when a file fails [DatabaseBackupManager.verifyDatabaseIntegrity]. SQLite's own
 * words go in [DatabaseIntegrityException.detail] and the log, never in this message.
 */
private const val CORRUPT_BACKUP_MESSAGE = "The backup database is corrupt and was not restored."

/**
 * This phone's Community key (CommunityKeyStore). Never backed up or restored, and matched by prefix so DataStore's
 * leftover `.tmp` copy of it stays out too: a new phone is a new Community identity.
 */
private const val COMMUNITY_KEY_FILE = "community_preference.preferences_pb"

/**
 * The DataStore files a backup never carries and a restore never writes, matched by prefix like
 * the Community key: that key, and the Ko-fi supporter token ([SupporterRepository]), which a
 * backup file must not hand to whoever holds it (a new phone claims again by email), and the
 * download queue's Pause ([com.stash.core.data.sync.DownloadQueueState]), which restored onto a
 * new phone left it paused with no reason it could see. The install id and the day's lossless
 * count do ride along.
 *
 * And the add-ons' files (add-ons plan phase 4 §2.10): `user_addons`, the user's own add-ons
 * with their links and tokens (sealed with this phone's Keystore, so useless elsewhere anyway, and
 * a login all the same), `addon_manifests`, the registry's kept manifests, and `addon_index`, the
 * official list's cache (phase 4 §1). A new phone adds its add-ons again, as with any sign-in.
 *
 * And those that know songs and playlists by this library's row numbers, which are others in any other library:
 * `owed_tag_lookups`, the songs still owed a catalogue lookup; `song_edits`, what the songs the listener edited were called
 * before; `like_mirror`, the likes on their way to Spotify, YouTube Music and Last.fm; `playback_state`, the song and the queue
 * that were playing last; `art_backfill_schedule`, the newest song whose cover was looked for; and `song_volumes`, the volumes
 * given to single songs. Put back, the likes would like and un-like other songs in the listener's own accounts, the paused bar
 * and Resume would show and play other songs, "Put the original back" would rename other songs, new songs could wait hours for
 * their covers, and other songs would play louder or quieter. That all but the first are bound
 * to their library ([LibraryBoundStore]) doesn't help here: a restore of the settings alone keeps the library, so none is counted.
 *
 * `auto_backup`, the automatic backups' folder and the files they saved: Android lets only the install that was given the
 * folder write to it, so on another phone they would be on and save nothing.
 *
 * And every other file that holds a sign-in: `qbdlx_creds` (the Qobuz token, its app secret and
 * the account's email, which sat in a backup in plain text), `auth_tokens` (the Spotify,
 * YouTube, SoundCloud and Discord sign-ins, sealed with this phone's Keystore), `lastfm_session`
 * (the Last.fm session key), `listenbrainz` (the ListenBrainz user token) and `tidal_install_pass` (this
 * install's own pass for Stash's Tidal add-on, which counts the pass per install: a copy on another phone would
 * be one pass in two places). Each is signed in or registered again on the new phone. Anything new that holds a login belongs here AND in
 * `app/src/main/res/xml/data_extraction_rules.xml`, which a test keeps in step.
 */
private val NEVER_BACKED_UP = listOf(
    COMMUNITY_KEY_FILE,
    SupporterRepository.DATASTORE_FILE,
    com.stash.core.data.sync.DownloadQueueState.DATASTORE_FILE,
    "user_addons.preferences_pb",
    "addon_manifests.preferences_pb",
    "addon_index.preferences_pb",
    "qbdlx_creds.preferences_pb",
    "auth_tokens.preferences_pb",
    "lastfm_session.preferences_pb",
    "listenbrainz.preferences_pb",
    "tidal_install_pass.preferences_pb",
    "owed_tag_lookups.preferences_pb",
    "song_edits.preferences_pb",
    "like_mirror.preferences_pb",
    "playback_state.preferences_pb",
    "art_backfill_schedule.preferences_pb",
    "song_volumes.preferences_pb",
    "auto_backup.preferences_pb",
    "bluetooth_codec_preferences.preferences_pb", // Headset addresses and names stay on this phone.
)

/** The same list, for the test that keeps `data_extraction_rules.xml` in step with it. */
internal val NEVER_BACKED_UP_FILES: List<String> get() = NEVER_BACKED_UP

/**
 * Mornye extensions (`:core:mornye`) keep everything under `no_backup/` (their packages, what they sealed, the
 * Keystore-sealed key). `no_backup/` is never in Android's backup or a device transfer and this backup does not read it,
 * but the paths are listed in `data_extraction_rules.xml` anyway, and a test keeps that file in step with this list. The
 * names are `MornyePaths.DIR` and `MornyePaths.KEY_FILE` (a test there checks them).
 */
internal val NEVER_BACKED_UP_NO_BACKUP_PATHS: List<String> = listOf("mornye", "mornye.key")

private fun neverBackedUp(fileName: String): Boolean = NEVER_BACKED_UP.any { fileName.startsWith(it) }

/**
 * The lossless sources' settings (`:data:download` `LosslessSourcePreferences`), matched by prefix
 * so DataStore's leftover `.tmp` copy is treated the same. It rides along, but never with
 * [LOGIN_KEYS].
 */
private const val LOSSLESS_PREFS_FILE = "lossless_source_preferences.preferences_pb"

private const val BACKUP_TAG = "DatabaseBackup"

/**
 * The user's own Tidal server and its access token, as the Custom Tidal server field kept them
 * before they moved into the sealed add-on store (add-ons plan phase 4 §2.10). A backup never
 * carries them, and a restore never writes them, even from an archive made before the move: the
 * app's start would otherwise move a restored token back in, which is a login restored from a
 * backup.
 */
private val LOGIN_KEYS = setOf("bitchord_endpoint", "bitchord_access_token")

private fun holdsLogins(fileName: String): Boolean = fileName.startsWith(LOSSLESS_PREFS_FILE)

/** [bytes] without [LOGIN_KEYS]; null when they can't be read as a preferences file (the caller then leaves it out). */
private fun withoutLogins(bytes: ByteArray): ByteArray? = try {
    PreferencesFileScrubber.scrub(bytes, LOGIN_KEYS)
} catch (e: IllegalArgumentException) {
    null
}

/**
 * A DataStore file a restore never writes although a backup carries it: the signed lossless
 * config's cache (`:data:download` `LosslessConfigFetcher`, `lossless_relay_config`). The app
 * trusts what that cache names: its Tidal relay and its `first_party` add-ons are sent the install
 * signature and, when the user has one, the supporter token. A crafted "settings backup" could
 * put any server there, and with a far-future `updated_at` keep the real config out for good
 * (review-881 M9). The phone keeps its own copy, and fetches a fresh one at its next start anyway.
 *
 * The file also holds the install id, which so far rode along: after a restore this phone now
 * keeps the id it has. Matched by prefix, like the others, for DataStore's leftover `.tmp` copy.
 */
private const val SIGNED_CONFIG_CACHE_FILE = "lossless_relay_config.preferences_pb"

private fun neverRestored(fileName: String): Boolean = neverBackedUp(fileName) || fileName.startsWith(SIGNED_CONFIG_CACHE_FILE)

/**
 * What the user chose to restore from a backup ZIP (issue #235). The classic
 * full overwrite is [EVERYTHING_REPLACE]; the three new scopes exist so users
 * can take just their library or just their settings from a backup, and so a
 * library restore can MERGE instead of replace.
 *
 * @property consumesLibraryDatabase  True when the import stages and reads
 *   the backup's `stash.db` (either to swap it in or to copy rows out of it).
 * @property swapsDatabaseFile        True when the live database FILE is
 *   replaced — implies [consumesLibraryDatabase]. Merge never swaps; it
 *   writes through the still-open live Room instance instead.
 * @property restoresSettingsFiles    True when DataStore files are restored.
 */
enum class BackupImportScope(
    val consumesLibraryDatabase: Boolean,
    val swapsDatabaseFile: Boolean,
    val restoresSettingsFiles: Boolean,
) {
    /**
     * Adds the backup's missing songs/playlists/memberships INTO the current
     * library. Nothing is deleted, nothing is overwritten, settings files are
     * untouched, and — because the live Room instance stays open — NO restart
     * is required.
     */
    LIBRARY_MERGE(
        consumesLibraryDatabase = true,
        swapsDatabaseFile = false,
        restoresSettingsFiles = false,
    ),

    /** Swaps in the backup's database but keeps the current settings. */
    LIBRARY_REPLACE(
        consumesLibraryDatabase = true,
        swapsDatabaseFile = true,
        restoresSettingsFiles = false,
    ),

    /** Restores settings/preferences but keeps the current library. */
    SETTINGS_REPLACE(
        consumesLibraryDatabase = false,
        swapsDatabaseFile = false,
        restoresSettingsFiles = true,
    ),

    /** The historical behavior: replace both the database and the settings. */
    EVERYTHING_REPLACE(
        consumesLibraryDatabase = true,
        swapsDatabaseFile = true,
        restoresSettingsFiles = true,
    ),
}

/**
 * What an export should carry.
 *
 * The archive used to be all-or-nothing: the whole database plus every
 * settings file, which on a real library is 12.7 MB and mostly machinery the
 * user has no interest in moving — sync undo history, remote snapshots,
 * response caches, listening events. These scopes let the export say what it
 * is for.
 *
 * @property includesDatabase  True when `stash.db` is written at all.
 * @property includesSettings  True when the `datastore/` files are written.
 *   Those hold the encrypted tokens, which cannot survive a reinstall anyway
 *   (their keyset is sealed by an Android Keystore key that uninstalling
 *   destroys), so a settings-bearing archive restores preferences, not logins.
 *   The Community identity key and the Ko-fi supporter token are left out, and
 *   skipped when an older archive has them, so a restore never changes a phone's
 *   Community identity and a backup file never carries a supporter's unlock.
 * @property likesOnly         True when the database is pruned to the liked
 *   tracks and the playlists that hold them before it is written.
 */
enum class BackupExportScope(
    val includesDatabase: Boolean,
    val includesSettings: Boolean,
    val likesOnly: Boolean = false,
) {
    /** Everything: library and settings. What export always did. */
    EVERYTHING(includesDatabase = true, includesSettings = true),

    /** The library, without preferences. */
    LIBRARY_ONLY(includesDatabase = true, includesSettings = false),

    /**
     * Only what the user marked: tracks with a Stash like, plus every track
     * in a Liked Songs playlist, plus those playlists. Nothing else — no
     * mixes, no history, no queue, no caches.
     */
    LIKES_ONLY(includesDatabase = true, includesSettings = false, likesOnly = true),

    /** Preferences only; the current library is left out entirely. */
    SETTINGS_ONLY(includesDatabase = false, includesSettings = true),
}

/**
 * Outcome of a successful [DatabaseBackupManager.importDatabase].
 *
 * @property restoredTreeUri  External storage tree URI found in restored
 *   preferences, when the scope restored settings files and one was present.
 *   Null otherwise (including for library-only scopes — settings were never
 *   touched, so there is nothing to re-grant).
 * @property requiresRestart  True when files behind live singletons (Room /
 *   DataStore) were swapped and the process must be killed to reload them.
 *   False for [BackupImportScope.LIBRARY_MERGE], which writes through the
 *   still-open live database.
 * @property addedTracks      New track rows inserted (merge scope only).
 * @property addedPlaylists   New playlist rows inserted (merge scope only).
 * @property mergedMemberships Playlist memberships appended/reactivated
 *   (merge scope only).
 */
data class BackupImportResult(
    val restoredTreeUri: Uri?,
    val requiresRestart: Boolean,
    val addedTracks: Int = 0,
    val addedPlaylists: Int = 0,
    val mergedMemberships: Int = 0,
    /** Songs already in the library that the backup's likes were applied to. */
    val likedTracks: Int = 0,
)

/**
 * A restore that didn't go through after the library had been closed for it. The library is in its place as it was, but this
 * process can't open it any more ([LibraryGate]): whoever asked for the restore starts the app anew, as after one that worked.
 * The message is for the listener.
 */
class RestoreUndoneException(cause: Throwable? = null) : Exception(
    "The restore didn't go through. Your library is as it was. Stash restarts now, and you can try again after that.", cause,
)

/** Internal tally of what one merge pass inserted. */
private data class MergeCounts(
    val addedTracks: Int,
    val addedPlaylists: Int,
    val mergedMemberships: Int,
    /** Songs the library already had, which the backup marked as liked. */
    val likedTracks: Int = 0,
)

/**
 * Handles exporting and importing the internal Room database, DataStore settings,
 * and encrypted tokens. Bundles everything into a single ZIP archive.
 *
 * Exporting uses a checkpoint-then-zip approach to ensure WAL-mode
 * consistency. Importing replaces the database and/or preferences files on disk
 * (per [BackupImportScope]) and normally requires an app restart to take
 * effect — except the library-MERGE scope, which copies rows into the live
 * database transactionally and needs no restart.
 */
@Singleton
class DatabaseBackupManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val database: StashDatabase,
    /** The one [database] was opened through; a library a test opens by itself has none. */
    private val gate: LibraryGate = LibraryGate(),
    /** The app's own, so that it is about the library from before a restore also when nothing has used it by then. */
    private val account: FileMirrorStore = FileMirrorStore(context),
) {

    private val json = Json { ignoreUnknownKeys = true }

    /** A restore is under way. */
    private val restoring = AtomicBoolean(false)

    /** One has closed the library or changed the settings files, so the app is about to start anew and no other may begin. */
    @Volatile private var restarts = false

    @Serializable
    private data class BackupManifest(
        val dbSchemaVersion: Int,
        val exportTimestamp: Long,
        val appVersionName: String? = null,
        /** Absent in archives written before export scopes existed. */
        val scope: String = BackupExportScope.EVERYTHING.name,
    )

    /**
     * Writes a backup ZIP to [targetUri], carrying whatever [scope] says.
     *
     * The database is never zipped straight from the live file. A consistent
     * snapshot is staged first ([stageConsistentSnapshot]) and checked with
     * `integrity_check`, all before [targetUri] is opened — so a backup that
     * would be rejected at import is caught now, while the library it came
     * from still exists, and no half-written archive is left behind.
     *
     * [BackupExportScope.LIKES_ONLY] then deletes everything in that snapshot
     * that is not a liked track or a liked playlist, and vacuums it — so the
     * archive is small and holds nothing the user did not ask to move. The
     * copy is what gets pruned; the live database is never written to.
     */
    suspend fun exportDatabase(
        targetUri: Uri,
        scope: BackupExportScope = BackupExportScope.EVERYTHING,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val dbFile = context.getDatabasePath(StashDatabase.DATABASE_NAME)
        val snapshot = File(context.cacheDir, "export-${System.nanoTime()}.db")
        try {
            runCatching {
                // 1. Stage, verify (and for likes-only, prune) the database
                //    BEFORE the target is opened.
                val stagedDb = if (scope.includesDatabase && dbFile.exists()) {
                    stageConsistentSnapshot(dbFile, snapshot)
                    // Likes-only already empties the lyrics table; every other scope drops the Spicy rows (Terms §5).
                    if (scope.likesOnly) pruneToLikes(snapshot) else removeSpicyLyrics(snapshot)
                    snapshot
                } else null

                val datastoreDir = File(context.filesDir, "datastore")
                val appVersionName = runCatching {
                    context.packageManager.getPackageInfo(context.packageName, 0).versionName
                }.getOrNull()

                context.contentResolver.openOutputStream(targetUri)?.use { outputStream ->
                    ZipOutputStream(outputStream).use { zipOut ->
                        // 2. Add Manifest first so import can validate it early
                        val manifest = BackupManifest(
                            dbSchemaVersion = database.openHelper.readableDatabase.version,
                            exportTimestamp = System.currentTimeMillis(),
                            appVersionName = appVersionName,
                            scope = scope.name,
                        )
                        zipOut.putNextEntry(ZipEntry("manifest.json"))
                        zipOut.write(json.encodeToString(manifest).toByteArray())
                        zipOut.closeEntry()

                        // 3. Add the verified snapshot.
                        if (stagedDb != null) addToZip(zipOut, stagedDb, "stash.db")

                        // 4. Add all DataStore files (settings, tokens, etc.) but the Community key
                        //    and the supporter token
                        if (scope.includesSettings && datastoreDir.exists()) {
                            datastoreDir.listFiles()?.forEach { file ->
                                if (file.isFile && !neverBackedUp(file.name)) {
                                    if (holdsLogins(file.name)) {
                                        // Without the own-server login; left out whole when it can't be read.
                                        val clean = withoutLogins(file.readBytes())
                                        if (clean != null) {
                                            zipOut.putNextEntry(ZipEntry("datastore/${file.name}"))
                                            zipOut.write(clean)
                                            zipOut.closeEntry()
                                        } else {
                                            android.util.Log.w(BACKUP_TAG, "a lossless settings file was unreadable and left out of the backup")
                                        }
                                    } else {
                                        addToZip(zipOut, file, "datastore/${file.name}")
                                    }
                                }
                            }
                        }
                    }
                } ?: throw IllegalStateException("Could not open output stream for URI: $targetUri")
            }
        } finally {
            snapshot.delete()
            File(snapshot.path + "-wal").delete()
            File(snapshot.path + "-shm").delete()
            File(snapshot.path + "-journal").delete()
        }
    }

    /**
     * Copies the live database into [target] as one self-contained, verified
     * SQLite file holding a single committed state.
     *
     * Export used to `wal_checkpoint(FULL)` and then byte-copy `stash.db` with
     * nothing stopping a sync or download from committing meanwhile. SQLite
     * auto-checkpoints on commit once the WAL passes ~1000 pages, rewriting
     * pages of `stash.db` while it was being read, so the archive could hold a
     * torn mix of old and new pages that `integrity_check` only rejected at
     * import — possibly after the old phone was gone. And a commit landing
     * between the checkpoint and the copy lived only in the WAL, which was
     * never copied.
     *
     * Now the main file AND its WAL are copied inside a write transaction.
     * Every write in this process — and so every auto-checkpoint, which runs
     * on the committing connection — goes through Room's single writer
     * connection, so while the transaction holds it neither file can change,
     * and together they are exactly the last committed state. The transaction
     * writes nothing and is held only for the copy. (`VACUUM INTO` would do
     * this in one statement, but needs SQLite 3.27 / API 30; minSdk is 26.)
     *
     * The copied pair is then opened on its own: SQLite recovers the WAL, a
     * TRUNCATE checkpoint folds it into [target], and [verifyDatabaseIntegrity]
     * runs `integrity_check`. After that [target] alone is the whole database.
     */
    private fun stageConsistentSnapshot(dbFile: File, target: File) {
        val liveWal = File(dbFile.path + "-wal")
        val stagedWal = File(target.path + "-wal")
        File(target.path + "-shm").delete() // a stale index must never describe the copied WAL
        // Not needed for consistency; it keeps the WAL — and the locked copy — short.
        database.openHelper.writableDatabase.query(
            SimpleSQLiteQuery("PRAGMA wal_checkpoint(FULL)")
        ).use { it.moveToFirst() }
        database.runInTransaction(
            Runnable {
                dbFile.copyTo(target, overwrite = true)
                if (liveWal.exists()) liveWal.copyTo(stagedWal, overwrite = true) else stagedWal.delete()
            },
        )

        android.database.sqlite.SQLiteDatabase.openDatabase(
            target.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READWRITE,
        ).use { db ->
            db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
        }
        // Zipping [target] alone while frames were left in its WAL would
        // silently drop those commits — refuse rather than write a short backup.
        if (stagedWal.exists() && stagedWal.length() > 0L) {
            throw IllegalStateException("Could not prepare a consistent copy of your library for backup.")
        }
        // No search-index repair here: this copy is of the live database, which 76 -> 77 already
        // rebuilt on its first open, so a failure is something else and the user should hear of it.
        try {
            verifyDatabaseIntegrity(target)
        } catch (e: DatabaseIntegrityException) {
            throw DatabaseIntegrityException(
                "Your library failed its integrity check, so no backup was written.", e.detail, e,
            )
        }
    }

    /**
     * Spicy Lyrics' terms (§5): what its API returned is never handed out as a file, and a backup is one. Its rows
     * leave the staged copy (the live database is never written). The songs' fetch stamp goes with them, so a
     * restored song looks its lyrics up again instead of showing none.
     */
    internal fun removeSpicyLyrics(staged: File) {
        val db = android.database.sqlite.SQLiteDatabase.openDatabase(
            staged.absolutePath, null, android.database.sqlite.SQLiteDatabase.OPEN_READWRITE,
        )
        try {
            db.beginTransaction()
            try {
                db.execSQL("UPDATE tracks SET lyrics_fetched_at = NULL WHERE id IN (SELECT track_id FROM lyrics WHERE source = 'spicy-lyrics')")
                db.execSQL("DELETE FROM lyrics WHERE source = 'spicy-lyrics'")
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            db.execSQL("VACUUM")
        } finally {
            db.close()
        }
    }

    /**
     * Strips a staged copy down to the user's likes.
     *
     * "Liked" is both things the word means in this app: a track the user
     * marked with Stash's own like (`stash_liked_at`), and a track sitting in
     * a Liked Songs playlist mirrored from Spotify or YouTube. Everything
     * else goes — other playlists and their memberships, and every auxiliary
     * table, which is where the bulk lives: on a real 41 MB library that is
     * 65k sync-undo rows, 28k remote snapshots, 5k cached responses and 900
     * listening events, none of which anyone wants to carry to a new phone.
     *
     * Full-text-search shadow tables are left alone: they belong to the FTS
     * module and are maintained by the triggers on `tracks`.
     */
    internal fun pruneToLikes(staged: File) {
        val db = android.database.sqlite.SQLiteDatabase.openDatabase(
            staged.absolutePath,
            null,
            android.database.sqlite.SQLiteDatabase.OPEN_READWRITE,
        )
        try {
            val keepers = setOf("tracks", "playlists", "playlist_tracks")
            val clearable = mutableListOf<String>()
            db.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table'", null).use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(0)
                    val internal = name.startsWith("sqlite_") || name.startsWith("room_") ||
                        name.contains("_fts") || name == "android_metadata"
                    if (!internal && name !in keepers) clearable += name
                }
            }
            db.beginTransaction()
            try {
                clearable.forEach { db.execSQL("DELETE FROM `" + it + "`") }
                db.execSQL(
                    "DELETE FROM tracks WHERE id NOT IN (" +
                        "SELECT id FROM tracks WHERE stash_liked_at IS NOT NULL " +
                        "UNION " +
                        "SELECT pt.track_id FROM playlist_tracks pt " +
                        "JOIN playlists p ON p.id = pt.playlist_id " +
                        "WHERE p.type IN ('LIKED_SONGS', 'STASH_LIKED'))",
                )
                db.execSQL("DELETE FROM playlists WHERE type NOT IN ('LIKED_SONGS', 'STASH_LIKED')")
                db.execSQL(
                    "DELETE FROM playlist_tracks WHERE track_id NOT IN (SELECT id FROM tracks) " +
                        "OR playlist_id NOT IN (SELECT id FROM playlists)",
                )
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            db.execSQL("VACUUM")
        } finally {
            db.close()
        }
    }

    private fun addToZip(zipOut: ZipOutputStream, file: File, zipPath: String) {
        FileInputStream(file).use { input ->
            zipOut.putNextEntry(ZipEntry(zipPath))
            input.copyTo(zipOut)
            zipOut.closeEntry()
        }
    }

    /**
     * Opens [file] as a SQLite database and runs `PRAGMA integrity_check`,
     * throwing if it is not a valid, intact database. This is the gate that
     * keeps a truncated/corrupt backup from ever replacing the live library.
     * Internal for testing.
     *
     * Opened **READ-WRITE on purpose** — do not "tighten" this back to
     * `OPEN_READONLY`. A real backup contains `tracks_fts` (FTS4), and on an FTS
     * table `integrity_check` dispatches the FTS module's own check as
     * `INSERT INTO tracks_fts(tracks_fts) VALUES('integrity-check')`. That is
     * write-shaped even though it persists nothing, so a read-only handle throws
     * "attempt to write a readonly database" and EVERY import fails the gate,
     * valid backups included (#370, shipped broken in v0.9.83).
     *
     * This is safe: [file] is always the throwaway `.import-tmp` staged copy,
     * never the live database — it is moved into place or deleted immediately
     * after. A genuinely corrupt backup still fails the check and is rejected.
     *
     * Note no unit test can guard this: Robolectric does not enforce
     * `OPEN_READONLY` (verified 2026-07-26 — a READONLY handle accepts INSERT
     * there), so the read-only failure is only reproducible on a device.
     *
     * [repairSearchIndex] is for the import only: when every problem is about
     * `tracks_fts`, the search index is rebuilt on this staged copy and checked
     * again ([repairSearchIndexIfOnlyProblem], #838). Anything else fails as
     * before. Export leaves it off: its copy is of the live database.
     *
     * Throws [DatabaseIntegrityException]: a plain message for the user, and
     * SQLite's own words in `detail`, which are logged here.
     */
    internal fun verifyDatabaseIntegrity(file: File, repairSearchIndex: Boolean = false) {
        // Structural gate FIRST, before SQLite sees the file. Every SQLite
        // database begins with the 16-byte magic "SQLite format 3"; a
        // truncated download or a wrong file picked in the chooser does not.
        //
        // This is not belt-and-braces. Opening READ-WRITE (required above) means
        // we can no longer lean on the opener to reject a malformed file the way
        // a read-only open did — the platform is free to treat a writable handle
        // to a junk path as "create/repair", and Robolectric demonstrably does:
        // after the READWRITE change the existing corrupt-backup test stopped
        // throwing entirely. Checking the header ourselves makes rejection
        // deterministic and independent of any SQLite/host quirk, which is what
        // a gate protecting someone's only library should be.
        val header = ByteArray(SQLITE_MAGIC.size)
        val read = file.inputStream().use { it.read(header) }
        if (read != header.size || !header.contentEquals(SQLITE_MAGIC)) {
            val detail = "bad SQLite header (read $read bytes)"
            android.util.Log.e("BackupManager", "$detail on ${file.name}")
            throw DatabaseIntegrityException(CORRUPT_BACKUP_MESSAGE, detail)
        }

        val db = android.database.sqlite.SQLiteDatabase.openDatabase(
            file.path, null, android.database.sqlite.SQLiteDatabase.OPEN_READWRITE,
        )
        db.use {
            var problems = integrityProblems(it)
            if (repairSearchIndex) problems = repairSearchIndexIfOnlyProblem(it, problems, file.name)
            if (problems.isNotEmpty()) {
                val detail = problems.joinToString(" | ")
                android.util.Log.e("BackupManager", "integrity_check failed on ${file.name}: $detail")
                throw DatabaseIntegrityException(CORRUPT_BACKUP_MESSAGE, detail)
            }
        }
    }

    /** Move [src] onto [dest], falling back to copy+delete across filesystems. */
    private fun moveInto(src: File, dest: File) {
        if (!src.renameTo(dest)) {
            src.copyTo(dest, overwrite = true)
            src.delete()
        }
    }

    /**
     * Runs the production migration chain over the staged backup [stagedDb]
     * through a throwaway Room instance (as [mergeLibraryFrom] does), so a
     * replace-restore only ever swaps in a file already at the live schema.
     *
     * Without this, `integrity_check` was the only gate: a sound backup that
     * could not be migrated — schema 1-2, which no migration starts from, or
     * any migration failing on its data — was swapped in, the rollback copy
     * was deleted, and Room then threw on every launch, leaving the app
     * unusable until the user cleared its data. Now that failure happens here,
     * before anything live is touched. Opening also validates the result
     * against the entities, and TRUNCATE (not WAL) leaves the migrated file
     * self-contained, ready to be moved into place.
     */
    private fun rollStagedDatabaseForward(stagedDb: File) {
        val staged = Room.databaseBuilder(context, StashDatabase::class.java, stagedDb.absolutePath)
            .addMigrations(*StashDatabase.ALL_MIGRATIONS)
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .build()
        try {
            val db = staged.openHelper.writableDatabase
            // The restored library's first sync reads every playlist in full: a
            // playlist's remote version stamp (`snapshot_id`, see SpotifyMirrorStamp)
            // vouches for the library it was written in, and a restore is rare and
            // heavy enough that reading everything once beats reasoning about a
            // backup's age or origin. On the copy, before the swap, so no restore
            // path can bring one back.
            db.execSQL("UPDATE playlists SET snapshot_id = NULL WHERE snapshot_id IS NOT NULL")
        } catch (e: Exception) {
            throw IllegalStateException(
                "This backup could not be upgraded to this version of Stash, so it was not restored.", e,
            )
        } finally {
            staged.close()
            File(stagedDb.path + "-journal").delete()
        }
    }

    private fun cleanupStaging(stagedDb: File, stagedDatastore: List<Pair<File, File>>) {
        stagedDb.delete()
        File(stagedDb.path + "-journal").delete()
        stagedDatastore.forEach { (tmp, _) -> tmp.delete() }
    }

    /**
     * Imports a ZIP backup from [sourceUri], honoring the chosen [scope]:
     *
     *  - [BackupImportScope.EVERYTHING_REPLACE] — the historical behavior;
     *    replaces the current DB AND settings files. Restart required.
     *  - [BackupImportScope.LIBRARY_REPLACE] — swaps only the DB file, keeping
     *    the current settings. Restart required.
     *  - [BackupImportScope.SETTINGS_REPLACE] — swaps only the DataStore
     *    files, keeping the current library. Restart required.
     *  - [BackupImportScope.LIBRARY_MERGE] — adds the backup's missing tracks,
     *    playlists, and playlist memberships into the CURRENT library without
     *    deleting or overwriting anything (issue #235). Settings untouched.
     *    No restart: the merge writes through the still-open live Room
     *    instance inside one atomic transaction.
     *
     * Returns a [BackupImportResult]; for scopes that restore settings files
     * this includes the restored external-storage tree URI if one was found in
     * the preferences (so callers can re-grant SAF permission before restart).
     *
     * A failure leaves everything as it was. After a [RestoreUndoneException] the
     * app has to restart all the same: the library was closed by then, and a closed
     * one can't be opened again in this process. So a caller whose scope can end in
     * the middle (a screen's) must not run a scope that swaps files: once the swap
     * has begun it is done to its end, and nobody would be left to restart the app.
     *
     * One at a time: a second one is refused while the first runs, and until the
     * restart the first one asks for.
     */
    suspend fun importDatabase(
        sourceUri: Uri,
        scope: BackupImportScope = BackupImportScope.EVERYTHING_REPLACE,
    ): Result<BackupImportResult> {
        if (!restoring.compareAndSet(false, true)) {
            return Result.failure(IllegalStateException("A backup is being restored already."))
        }
        try {
            return importFrom(sourceUri, scope)
        } finally {
            if (!restarts) restoring.set(false)
        }
    }

    private suspend fun importFrom(
        sourceUri: Uri,
        scope: BackupImportScope,
    ): Result<BackupImportResult> = withContext(Dispatchers.IO) {
        val dbFile = context.getDatabasePath(StashDatabase.DATABASE_NAME)
        val stagedDb = File(dbFile.parentFile, StashDatabase.DATABASE_NAME + ".import-tmp")
        val stagedDatastore = mutableListOf<Pair<File, File>>() // tmp -> final
        runCatching {
            android.util.Log.i("BackupManager", "Starting $scope import from $sourceUri")

            val currentDbVersion = database.openHelper.readableDatabase.version
            val datastoreDir = File(context.filesDir, "datastore")

            // 1. Validate manifest before touching any files
            context.contentResolver.openInputStream(sourceUri)?.use { inputStream ->
                ZipInputStream(inputStream).use { zipIn ->
                    var manifestFound = false
                    var entry = zipIn.nextEntry
                    while (entry != null) {
                        if (entry.name == "manifest.json") {
                            val manifest = json.decodeFromString<BackupManifest>(zipIn.readBytes().decodeToString())
                            if (manifest.dbSchemaVersion > currentDbVersion) {
                                throw IllegalStateException(
                                    "Backup is from a newer version of Stash (Schema ${manifest.dbSchemaVersion}). " +
                                        "Please update the app before importing."
                                )
                            }
                            manifestFound = true
                            break
                        }
                        entry = zipIn.nextEntry
                    }
                    if (!manifestFound) {
                        throw IllegalStateException("The selected file is not a valid Stash backup.")
                    }
                }
            } ?: throw IllegalStateException("Could not open input stream for validation")

            // 2. Extract ONLY the entries this scope consumes to STAGING temp
            //    files first — never write over live files straight from the
            //    zip stream. The manifest sits early in the archive, so a
            //    truncated/corrupt backup validates fine (step 1) and only
            //    fails partway through the copy; writing directly would
            //    half-overwrite stash.db and then the old WAL is deleted
            //    below, destroying the user's only library with no rollback.
            stagedDb.delete()

            context.contentResolver.openInputStream(sourceUri)?.use { inputStream ->
                ZipInputStream(inputStream).use { zipIn ->
                    var entry = zipIn.nextEntry
                    while (entry != null) {
                        if (entry.isDirectory) {
                            entry = zipIn.nextEntry
                            continue
                        }

                        val target: File? = when {
                            entry.name == "stash.db" && scope.consumesLibraryDatabase -> stagedDb
                            entry.name.startsWith("datastore/") && scope.restoresSettingsFiles -> {
                                val relativeName = entry.name.substringAfter("datastore/")
                                if (relativeName.isBlank() || File(relativeName).isAbsolute) {
                                    throw SecurityException("Invalid datastore entry path: ${entry.name}")
                                }

                                val datastoreRoot = datastoreDir.toPath().normalize()
                                val resolved = datastoreRoot.resolve(relativeName).normalize()
                                if (!resolved.startsWith(datastoreRoot)) {
                                    throw SecurityException("Entry escapes target directory: ${entry.name}")
                                }

                                val finalFile = resolved.toFile()
                                if (neverRestored(finalFile.name)) {
                                    null // an archive from before these were left out, or the signed config's cache: this phone keeps its own
                                } else {
                                    val tmp = File(finalFile.path + ".import-tmp")
                                    stagedDatastore.add(tmp to finalFile)
                                    tmp
                                }
                            }
                            else -> null
                        }

                        if (target != null) {
                            target.parentFile?.mkdirs()
                            FileOutputStream(target).use { output ->
                                zipIn.copyTo(output)
                            }
                        }
                        zipIn.closeEntry()
                        entry = zipIn.nextEntry
                    }
                }
            } ?: throw IllegalStateException("Could not open input stream for URI: $sourceUri")

            // 2b. No login from an archive (add-ons phase 4 §2.10): the lossless settings are
            //     restored without the own-server keys, and not at all when they can't be read.
            stagedDatastore.removeAll { (tmp, final) ->
                if (!holdsLogins(final.name)) return@removeAll false
                val clean = withoutLogins(tmp.readBytes())
                if (clean != null) {
                    tmp.writeBytes(clean)
                    false
                } else {
                    android.util.Log.w(BACKUP_TAG, "a lossless settings file in the backup was unreadable and not restored")
                    tmp.delete()
                    true
                }
            }

            // 3. Verify the staged database opens and passes integrity_check
            //    BEFORE we touch anything live. Every scope that reads the
            //    backup DB — swap AND merge — goes through this gate; if it
            //    doesn't pass, bail and the live library is untouched.
            //    Scopes that don't consume the DB simply skip it (a
            //    settings-only import from a standard full backup is
            //    legitimate). A swap also migrates the staged copy to the live
            //    schema here, so a backup Room cannot open never replaces the
            //    library (merge migrates its own throwaway copy).
            if (scope.consumesLibraryDatabase) {
                try {
                    if (!stagedDb.exists()) {
                        throw IllegalStateException("The selected backup contains no database.")
                    }
                    // A backup made on schema 67-76 can carry a stale search index, which
                    // Android 15+ calls corrupt; this check runs before the migration chain
                    // whose 76 -> 77 would rebuild it, so it repairs the staged copy itself.
                    verifyDatabaseIntegrity(stagedDb, repairSearchIndex = true)
                    if (scope.swapsDatabaseFile) rollStagedDatabaseForward(stagedDb)
                } catch (e: Exception) {
                    cleanupStaging(stagedDb, stagedDatastore)
                    throw e
                }
            }

            // Mirror of the check above, SETTINGS_REPLACE only: a library-only
            // export carries no `datastore/` entries, and committing zero files
            // would report a successful settings restore that wrote nothing.
            // Deliberately NOT scope.restoresSettingsFiles — that would also
            // fail EVERYTHING_REPLACE on an archive whose database is fine but
            // whose export predated any preference write (the exporter emits
            // datastore entries only `if (datastoreDir.exists())`).
            if (scope == BackupImportScope.SETTINGS_REPLACE && stagedDatastore.isEmpty()) {
                cleanupStaging(stagedDb, stagedDatastore)
                throw IllegalStateException("The selected backup contains no settings.")
            }

            // 4. Commit.
            if (scope == BackupImportScope.LIBRARY_MERGE) {
                // Merge path: copy rows into the LIVE database. No file is
                // swapped, the singleton Room instance stays open, flows emit
                // the new data immediately, and NO restart is needed.
                try {
                    val counts = mergeLibraryFrom(stagedDb)
                    android.util.Log.i(
                        "BackupManager",
                        "Merge completed: +${counts.addedTracks} tracks, " +
                            "+${counts.addedPlaylists} playlists, " +
                            "${counts.mergedMemberships} memberships",
                    )
                    cleanupStaging(stagedDb, stagedDatastore)
                    // No restart follows a merge, so the re-key runs now.
                    rearmCanonicalRecompute(runNow = true)
                    rearmDuplicateCleanup(runNow = true)
                    rearmMixPinCleanup(runNow = true)
                    return@runCatching BackupImportResult(
                        restoredTreeUri = null,
                        requiresRestart = false,
                        addedTracks = counts.addedTracks,
                        addedPlaylists = counts.addedPlaylists,
                        mergedMemberships = counts.mergedMemberships,
                        likedTracks = counts.likedTracks,
                    )
                } catch (e: Exception) {
                    // The merge itself is one transaction — on any failure it
                    // rolled back internally, leaving the live library intact.
                    cleanupStaging(stagedDb, stagedDatastore)
                    throw e
                }
            }

            // File-swap path. Nothing has been changed yet, so it doesn't begin
            // for somebody who is gone. Once it has begun it is done to its end:
            // cut off in the middle it would leave this app on a closed library,
            // or the new library without what is armed for it.
            ensureActive()
            withContext(NonCancellable) {
                // Counted first, while the app can still go on as if nothing had been asked.
                val swaps = LibrarySwaps.count(context)
                if (scope.swapsDatabaseFile) noteLibrarySwap(swaps)
                try {
                    if (scope.swapsDatabaseFile) {
                        restarts = true // from here on, also when it fails
                        gate.close(database, dbFile)
                    }
                    swapIn(scope, dbFile, stagedDb, stagedDatastore)
                    restarts = true
                } catch (e: Throwable) {
                    android.util.Log.e("BackupManager", "Restore failed, everything is as before it", e)
                    if (!scope.swapsDatabaseFile) throw e
                    // The library never left its place, so what goes by the count holds good again.
                    LibrarySwaps.takeBack(context, swaps)
                    throw RestoreUndoneException(e)
                }

                // The restore has happened, and the app has to start anew whatever
                // goes wrong from here on: none of this may make it one that failed.
                // Nor does any of it ask the closed library for anything.
                val restoredTreeUri = runCatching {
                    // After the settings files: a restored canonical_recompute file must
                    // not hide that the swapped-in library needs the re-key.
                    if (scope.swapsDatabaseFile) {
                        rearmCanonicalRecompute(runNow = false)
                        rearmDuplicateCleanup(runNow = false)
                        rearmMixPinCleanup(runNow = false)
                        rearmLoneCancelBackfill()
                        rearmOwnDownloadsBackfill()
                        rearmMixRecipeRetune()
                    }

                    // 5. Read the restored Tree URI from DataStore, which only means
                    //    something when this scope actually restored settings files. We
                    //    use a fresh DataStore instance to bypass the singleton's cache
                    //    and read the actual protobuf-serialized state we just restored.
                    if (scope.restoresSettingsFiles) peekRestoredTreeUri(datastoreDir) else null
                }.onFailure {
                    android.util.Log.w("BackupManager", "Not all that follows a restore was done", it)
                }.getOrNull()

                android.util.Log.i("BackupManager", "Import completed successfully. Restored URI: $restoredTreeUri")
                BackupImportResult(
                    restoredTreeUri = restoredTreeUri,
                    requiresRestart = true,
                )
            }
        }.onFailure {
            // Also what was still being written: on a full phone the half of a copy would keep it full.
            cleanupStaging(stagedDb, stagedDatastore)
        }
    }

    /**
     * Puts the verified staged files in place of the live ones: the settings first, and the library last, by a single rename. Up
     * to that rename the library is the one from before and after it the backup's, with never a moment without one, not even for
     * a phone that dies here, and no copy to go back to that a full phone has no room for. When anything fails before it, the
     * settings go back too, so a restore that didn't go through has changed nothing.
     */
    private fun swapIn(scope: BackupImportScope, dbFile: File, stagedDb: File, stagedDatastore: List<Pair<File, File>>) {
        val aside = File(context.cacheDir, "settings-before-restore").apply { deleteRecursively() }
        val before = mutableListOf<Pair<File, File?>>() // a settings file -> its copy, null when there was none
        try {
            if (scope.restoresSettingsFiles) {
                stagedDatastore.forEach { (_, finalFile) ->
                    before += finalFile to if (finalFile.exists()) finalFile.copyTo(File(aside, "${before.size}")) else null
                }
                stagedDatastore.forEach { (tmp, finalFile) ->
                    finalFile.parentFile?.mkdirs()
                    moveInto(tmp, finalFile)
                }
            }
            if (scope.swapsDatabaseFile) {
                // All of it on the disk first: a phone that loses its power here comes back with one library or the other, whole.
                FileOutputStream(stagedDb, true).use { it.fd.sync() }
                // Nothing of the old library is left in these ([LibraryGate.close]), and the new one must not find them beside it.
                // The last is the copy earlier versions kept, and left behind when they were stopped in the middle.
                listOf("-wal", "-shm", "-journal", ".rollback").forEach { File(dbFile.path + it).delete() }
                Files.move(stagedDb.toPath(), dbFile.toPath(), StandardCopyOption.ATOMIC_MOVE)
            }
        } catch (e: Throwable) {
            before.forEach { (file, copy) -> runCatching { if (copy != null) moveInto(copy, file) else file.delete() } }
            throw e
        } finally {
            aside.deleteRecursively()
        }
    }

    /**
     * A restored or merged backup made before schema 55 brings back rows whose canonical words are
     * in the old strict form, which lookups by words can't find. Re-arming makes the next app start
     * run the one-time re-key ([com.stash.core.data.library.CanonicalRecompute]) again; on rows it
     * already re-keyed it changes nothing. [runNow] also enqueues it at once (a merge keeps the live
     * database open), after any run already under way; a swap leaves it to the restart, since the
     * old database is closed. A run that is past its last read when the re-arm lands can't mark it
     * done (each re-arm is a new generation). Best-effort: the import has already succeeded, and a
     * missed re-arm only leaves those rows as they were before this version.
     */
    private suspend fun rearmCanonicalRecompute(runNow: Boolean) {
        try {
            val state = com.stash.core.data.library.CanonicalRecomputeState.forContext(context)
            state.rearm()
            if (runNow) com.stash.core.data.sync.workers.CanonicalRecomputeWorker.enqueueAfterRearm(context)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("BackupManager", "Couldn't re-arm the canonical re-key", e)
        }
    }

    /**
     * A restored or merged backup made before schema 76 brings back the id-less stubs the one-time
     * duplicate cleanup tidied ([com.stash.core.data.library.duplicates.DuplicateCleanup]).
     * Re-arming makes it run again (at the next start, or now after a merge, which restarts
     * nothing); over rows it already tidied it changes nothing. Best-effort, like
     * [rearmCanonicalRecompute]: a missed re-arm only leaves the restored stubs as they were.
     */
    private suspend fun rearmDuplicateCleanup(runNow: Boolean) {
        try {
            com.stash.core.data.library.duplicates.DuplicateCleanupState.forContext(context).rearm()
            if (runNow) com.stash.core.data.sync.workers.DuplicateCleanupWorker.enqueueAfterRearm(context)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("BackupManager", "Couldn't re-arm the duplicate cleanup", e)
        }
    }

    /**
     * A restored or merged backup made before v0.9.119 brings back the mix pins the one-time
     * [MixPinCleanup] cleared: hearts nobody gave. Its done flag lives in SharedPreferences, which a
     * restore leaves alone, so it is re-armed here. A swap leaves the run to the restart (the old
     * database is closed; the DAO is only handed over, never queried); [runNow] runs it at once after
     * a merge, which restarts nothing. It only touches mix pins from before Favorite existed.
     * Best-effort, like [rearmCanonicalRecompute].
     */
    private suspend fun rearmMixPinCleanup(runNow: Boolean) {
        try {
            val cleanup = MixPinCleanup.forContext(context, database.playlistDao())
            cleanup.rearm()
            if (runNow) {
                cleanup.runOnce()?.let {
                    android.util.Log.i("BackupManager", "Mix pin cleanup: cleared ${it.cleared}, ${it.kept} left")
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("BackupManager", "Couldn't re-arm the mix pin cleanup", e)
        }
    }

    /**
     * The swapped-in library gives its row ids out again, to other songs, so what is kept outside the database by row id
     * (Send to computer's memory of the songs the computer has, which playlist here is which of the Stash account's, the likes
     * on their way to Spotify, YouTube Music and Last.fm) must not be trusted after it ([LibrarySwaps]). Counted before
     * anything is closed or moved: a phone that dies during the swap has let go already. And when it can't be counted (a full
     * disk) there is no restore: under the old count the next sync would send the restored playlists over the account's, and
     * waiting likes would go out for other songs. Nothing has been touched by then, and the app goes on with the count from
     * [before].
     */
    private fun noteLibrarySwap(before: Long) {
        try {
            // The account's record says which library it is about, also one an older version left and nothing has read since.
            check(account.saysLibrary()) { "The account's record can't say which library it is about." }
            LibrarySwaps.note(context)
        } catch (e: Exception) {
            LibrarySwaps.takeBack(context, before) // a count that isn't on the disk has moved on in memory all the same
            throw IllegalStateException(
                "Stash couldn't get ready for the restore, so nothing was changed. Free up some space on your phone and try again.".onThisDevice(), e,
            )
        }
    }

    /**
     * A swapped-in backup made before the kept-out mark brings back cancels that look alike, and the
     * one-time [LoneCancelBackfill] that marks the lone ones has its done flag in SharedPreferences,
     * which a restore leaves alone. Re-armed here, it runs at the restart. It still looks only at
     * cancels from before the mark existed and before its first run on this phone, so a Clear queue
     * a build with the mark made, here or on the phone the backup came from, is never marked. A
     * merge copies no download queue, so only a swap re-arms it. Best-effort, like
     * [rearmCanonicalRecompute].
     */
    private fun rearmLoneCancelBackfill() {
        try {
            LoneCancelBackfill.forContext(context, database.downloadQueueDao()).rearm()
        } catch (e: Exception) {
            android.util.Log.w("BackupManager", "Couldn't re-arm the lone-cancel backfill", e)
        }
    }

    /**
     * A swapped-in backup made before #761 brings back hand downloads that aren't in Your
     * Downloads, and the one-time [OwnDownloadsBackfill] that links them has its done flag in
     * SharedPreferences, which a restore leaves alone. Re-armed here, it runs at the restart; it
     * only adds links and leaves out a song with any link to Your Downloads. Best-effort.
     */
    private fun rearmOwnDownloadsBackfill() {
        try {
            OwnDownloadsBackfill.rearm(context)
        } catch (e: Exception) {
            android.util.Log.w("BackupManager", "Couldn't re-arm the Your Downloads backfill", e)
        }
    }

    /**
     * A replace-restore swaps in the backup's built-in mix recipes, and one made before the current
     * tuning brings back its old values (before v3, a Daily Discover with 5 download places). The
     * tuning flag lives in SharedPreferences, which a restore leaves alone, so it is re-armed here:
     * the restart retunes the built-ins and rebuilds the mixes
     * ([com.stash.core.data.mix.StashMixDefaults.rearmRetune]). A merge copies no recipes, so it has
     * nothing to re-arm. Best-effort, like [rearmCanonicalRecompute].
     */
    private fun rearmMixRecipeRetune() {
        try {
            com.stash.core.data.mix.StashMixDefaults.rearmRetune(
                context.getSharedPreferences(com.stash.core.data.mix.StashMixDefaults.TUNING_PREFS_NAME, Context.MODE_PRIVATE),
            )
        } catch (e: Exception) {
            android.util.Log.w("BackupManager", "Couldn't re-arm the built-in mix retune", e)
        }
    }

    /**
     * Peeks `external_tree_uri` out of a freshly-restored
     * `storage_preferences.preferences_pb`, bypassing the cached DataStore
     * singleton by reading a throwaway copy in cacheDir.
     */
    private suspend fun peekRestoredTreeUri(datastoreDir: File): Uri? = try {
        val restoredFile = File(datastoreDir, "storage_preferences.preferences_pb")
        if (restoredFile.exists()) {
            // Create a temporary copy to avoid "multiple datastores" error on the main file
            val tmpFile = File(context.cacheDir, "restored_prefs_peek.preferences_pb")
            restoredFile.copyTo(tmpFile, overwrite = true)

            val uri = PreferenceDataStoreFactory.create { tmpFile }
                .data.firstOrNull()?.get(stringPreferencesKey("external_tree_uri"))?.toUri()

            tmpFile.delete()
            uri
        } else null
    } catch (e: Exception) {
        android.util.Log.e("BackupManager", "Failed to peek restored URI", e)
        null
    }

    /**
     * The library-merge engine (issue #235): opens the staged backup with a
     * THROWAWAY Room instance sharing the production migration chain
     * ([StashDatabase.ALL_MIGRATIONS]), rolling an older-schema backup forward
     * to the live schema, then copies its rows into the live database inside
     * ONE transaction:
     *
     *  1. **Tracks** are matched by identity — Spotify URI first, then YouTube
     *     id, then canonical (title, artist), mirroring
     *     TrackDao.findByAnyIdentity's priority — and only MISSING rows are
     *     inserted. An existing song is never modified or duplicated. A words
     *     match must be the same song under SameSongRule (no id disagrees, the
     *     same version), the rule every other path that finds a song by its
     *     words follows, so a backup's "Song (Live)" never lands on "Song".
     *  2. **Playlists** are matched by `source_id` (unique index). Existing
     *     playlists keep ALL their current metadata; only genuinely new
     *     playlists are inserted. Imported-new playlists arrive with sync OFF
     *     so a restore can never silently opt the user into mass downloads.
     *  3. **Memberships** are UNIONED: each backup membership whose track and
     *     playlist resolve to the live library is appended (in backup order)
     *     unless that track is already an active member. Soft-deleted
     *     memberships are reactivated — the backup's content is being added,
     *     which is exactly the requested semantics. All imported memberships
     *     keep the backup's own `locally_added` answer when a sync actually
     *     mirrors the playlist (`last_synced != null` on EITHER the live or
     *     the backup row) — forcing it to 1
     *     cleanup that exists to drop what a remote no longer has. Where no
     *     sync has ever run, a 0 is a state no live write path can produce,
     *     so it is read as user-added instead; reactivation ORs with the
     *     live row so provenance is never downgraded —
     *     and cached `track_count`s of touched playlists are recomputed.
     *
     * **Known limit.** A backup predating the canonical-identity columns
     * gets them from the migration chain, which adds the columns but does
     * not run the app-side backfill, so they can arrive blank. Identity
     * then rests on the Spotify URI / YouTube id alone, and a track with
     * neither (a local-file import) can land as a duplicate of one the
     * library already holds.
     *
     * Any exception anywhere rolls the entire transaction back, leaving the
     * live library byte-for-byte untouched.
     */
    private suspend fun mergeLibraryFrom(stagedDb: File): MergeCounts {
        if (!stagedDb.exists()) {
            throw IllegalStateException("The selected backup contains no database.")
        }
        val backupDb = Room.databaseBuilder(
            context, StashDatabase::class.java, stagedDb.absolutePath,
        )
            .addMigrations(*StashDatabase.ALL_MIGRATIONS)
            // TRUNCATE, not the WAL default: this is a throwaway single-
            // connection copy read once and closed — WAL's sidecar files
            // (-wal/-shm) buy nothing next to a `.import-tmp` staging name,
            // and Robolectric's legacy SQLite chokes on WAL for file-backed
            // databases, which keeps the import path unit-testable.
            .setJournalMode(RoomDatabase.JournalMode.TRUNCATE)
            .build()
        try {
            // Touching the helper forces Room to run the full migration chain
            // on the staged file and validate the result — a backup that
            // cannot be rolled forward fails HERE, before anything is copied.
            backupDb.openHelper.writableDatabase

            val backupTracks = backupDb.trackDao().getAllForIntegrityScan()
            val backupPlaylists = backupDb.playlistDao().getAllForBackupMerge()
            val backupRefs = backupDb.playlistDao().getAllCrossRefsForBackupMerge()
            val backupShared = backupDb.sharedMixDao().getAll()

            var addedTracks = 0
            var likedTracks = 0
            var addedPlaylists = 0
            var mergedMemberships = 0

            database.withTransaction {
                val trackDao = database.trackDao()
                val playlistDao = database.playlistDao()
                val sharedMixDao = database.sharedMixDao()

                // ── 1. Tracks ────────────────────────────────────────────
                // Identity indexes over the live library, built once so N
                // backup tracks cost zero extra queries. Every row with a
                // canonical key is kept under it, oldest first: the words are
                // loose, so one key holds "Song" and "Song (Live)", and the
                // backup track takes the first that SameSongRule calls it.
                val liveBySpotifyUri = HashMap<String, Long>()
                val liveByYoutubeId = HashMap<String, Long>()
                val liveBySoundCloudId = HashMap<String, Long>()
                val liveByCanonical = HashMap<String, MutableList<TrackEntity>>()
                for (t in trackDao.getAllForIntegrityScan().sortedBy { it.id }) {
                    t.spotifyUri?.let { liveBySpotifyUri.putIfAbsent(it, t.id) }
                    t.youtubeId?.let { liveByYoutubeId.putIfAbsent(it, t.id) }
                    t.soundCloudId?.let { liveBySoundCloudId.putIfAbsent(it, t.id) }
                    if (hasCanonicalIdentity(t.canonicalTitle, t.canonicalArtist)) {
                        liveByCanonical.getOrPut(canonicalKey(t.canonicalTitle, t.canonicalArtist)) { mutableListOf() }.add(t)
                    }
                }
                // A Spotify or YouTube id a duplicate merge took away (schema 76) finds the row
                // it went into, so a backup made before the merge doesn't bring the duplicate
                // back. After the rows' own ids: a row holding the id in its column owns it.
                val aliasKinds = listOf(com.stash.core.data.db.entity.TrackAliasEntity.KIND_SPOTIFY_URI, com.stash.core.data.db.entity.TrackAliasEntity.KIND_YOUTUBE_ID)
                for (alias in database.duplicateDao().aliasesOfKinds(aliasKinds)) {
                    when (alias.kind) {
                        com.stash.core.data.db.entity.TrackAliasEntity.KIND_SPOTIFY_URI -> liveBySpotifyUri.putIfAbsent(alias.value, alias.trackId)
                        com.stash.core.data.db.entity.TrackAliasEntity.KIND_YOUTUBE_ID -> liveByYoutubeId.putIfAbsent(alias.value, alias.trackId)
                    }
                }

                /** Backup track id → live track id (inserted or matched). */
                val trackIdMap = HashMap<Long, Long>(backupTracks.size)
                for (track in backupTracks.sortedBy { it.id }) {
                    // A cloud song belongs to a cloud account on the phone that made the backup
                    // (its cloud_uri names that phone's account row, and merge brings no
                    // cloud_items): it would be a song nothing can play or remove. Left out;
                    // connecting the same account here scans it back. Its playlist memberships
                    // are skipped with it (they map through trackIdMap).
                    if (track.source == com.stash.core.model.MusicSource.CLOUD) continue
                    val words = lookupWords(track)
                    val existing = track.soundCloudId?.let { liveBySoundCloudId[it] }
                        ?: track.spotifyUri?.let { liveBySpotifyUri[it] }
                        ?: track.youtubeId?.let { liveByYoutubeId[it] }
                        ?: if (hasCanonicalIdentity(words.first, words.second)) {
                            // By words only when it is the same song: no id disagrees and the
                            // same version, so a backup's "Song (Live)" or another upload of
                            // the song never takes (and likes) the library's "Song".
                            liveByCanonical[canonicalKey(words.first, words.second)]
                                ?.firstOrNull {
                                    SameSongRule.mayReuseByWords(
                                        row = it,
                                        title = track.title,
                                        youtubeId = track.youtubeId,
                                        spotifyUri = track.spotifyUri,
                                        forDownload = false,
                                        soundCloudId = track.soundCloudId,
                                    )
                                }
                                ?.id
                        } else null
                    if (existing != null) {
                        trackIdMap[track.id] = existing
                        // A like is the one thing worth carrying onto a song
                        // the library already has: "restore my likes" onto a
                        // library that already synced those tracks would
                        // otherwise do visibly nothing. Additive only — the
                        // query skips rows that are already liked, so an
                        // import can never un-like anything.
                        track.stashLikedAt?.let { likedAt ->
                            if (trackDao.likeIfNotAlreadyLiked(existing, likedAt) > 0) likedTracks++
                        }
                        continue
                    }

                    // id = 0 → fresh autoincrement PK. Like timestamps, play
                    // stats and match metadata all travel as-is; the LOCAL
                    // FILE columns must not. A backup ZIP carries no audio,
                    // and merge deliberately skips the restart that would run
                    // the disk-truth sweep, so an inherited is_downloaded
                    // would leave rows pointing playback, storage totals and
                    // the library-move flow at files that aren't there.
                    // Landing as not-downloaded is the recoverable direction:
                    // if the audio IS present, adoption re-claims it on the
                    // next reconcile.
                    val inserted = track.copy(
                        id = 0,
                        isDownloaded = false,
                        filePath = null,
                        // The listener's own file is on the phone that made the backup. As DEVICE nothing could
                        // play the song here; as LOCAL its playlists keep it and it streams by its name.
                        source = if (track.source == com.stash.core.model.MusicSource.DEVICE) com.stash.core.model.MusicSource.LOCAL else track.source,
                        albumArtPath = null,
                        // getTracksNeedingEmbed and the Home banner count
                        // both gate on `metadata_embedded_at IS NULL`, so a
                        // stamp carried in from the backup would exclude the
                        // file adoption creates later from the tag pass for
                        // good — no stale-stamp sweep heals this one.
                        metadataEmbeddedAt = null,
                        fileSizeBytes = 0,
                        qualityKbps = 0,
                        sampleRateHz = null,
                        bitsPerSample = null,
                    )
                    val newId = trackDao.insert(inserted)
                    track.spotifyUri?.let { liveBySpotifyUri.putIfAbsent(it, newId) }
                    track.youtubeId?.let { liveByYoutubeId.putIfAbsent(it, newId) }
                    track.soundCloudId?.let { liveBySoundCloudId.putIfAbsent(it, newId) }
                    if (hasCanonicalIdentity(words.first, words.second)) {
                        liveByCanonical.getOrPut(canonicalKey(words.first, words.second)) { mutableListOf() }
                            .add(inserted.copy(id = newId))
                    }
                    trackIdMap[track.id] = newId
                    addedTracks++
                }

                // ── 2. Playlists ─────────────────────────────────────────
                val liveBySourceId = HashMap<String, Long>()
                // Live playlist ids a sync run has mirrored. DiffWorker is the
                // ONLY writer of last_synced (PlaylistDao.updateLastSynced has
                // one call site), so non-null means this playlist's membership
                // can legitimately be sync-owned. Null means no sync has ever
                // touched it on EITHER side, and there a locally_added = 0 row
                // is a state nothing else in the schema produces — every live
                // add path stamps 1. Absence resolves to "user-added", the safe
                // direction: a wrongly-kept membership is one the user can
                // delete by hand, a wrongly-dropped one is gone.
                val syncMirrored = HashSet<Long>()
                for (p in playlistDao.getAllForBackupMerge()) {
                    liveBySourceId.putIfAbsent(p.sourceId, p.id)
                    if (p.lastSynced != null) syncMirrored += p.id
                }

                /** Backup playlist id → live playlist id. */
                val playlistIdMap = HashMap<Long, Long>(backupPlaylists.size)
                for (playlist in backupPlaylists.sortedBy { it.id }) {
                    val existingId = liveBySourceId[playlist.sourceId]
                    if (existingId != null) {
                        // Exists here already — keep the live metadata
                        // (name, art, pinning, activation…) exactly as-is.
                        playlistIdMap[playlist.id] = existingId
                        continue
                    }

                    val newId = playlistDao.insert(
                        playlist.copy(
                            id = 0,
                            // Never inherit download consent from a backup —
                            // see PlaylistEntity.syncEnabled's KDoc. The page's
                            // Download switch (#474) is consent too: a merged
                            // playlist starts with it off, or the next sync
                            // would start downloading it unasked.
                            syncEnabled = false,
                            keepOffline = false,
                            dateAdded = if (playlist.dateAdded.toEpochMilli() > 0) {
                                playlist.dateAdded
                            } else Instant.now(),
                            // A remote version stamp (SpotifyMirrorStamp) vouches for the
                            // backup's library, not this one: the next sync reads it in full.
                            // A live playlist the merge adds rows (or songs' copies) to needs
                            // nothing: its stamp's fingerprint no longer matches.
                            snapshotId = null,
                        )
                    )
                    liveBySourceId.putIfAbsent(playlist.sourceId, newId)
                    playlistIdMap[playlist.id] = newId
                    addedPlaylists++
                }

                // ── 2b. Shared-mix links (spec §5: edit keys survive a backup) ──
                for (row in backupShared) {
                    val livePlaylistId = playlistIdMap[row.playlistId] ?: continue
                    if (sharedMixDao.forPlaylist(livePlaylistId) != null) continue // live row wins
                    if (sharedMixDao.byShareId(row.shareId) != null) continue      // already linked elsewhere
                    sharedMixDao.insert(row.copy(playlistId = livePlaylistId))
                }

                // The BACKUP's history counts too: a playlist can be synced
                // there and never yet here (sync enabled, not run), and it is
                // that sync which wrote the backup's locally_added = 0 rows.
                // One pass over the mapping so matched and newly-created
                // playlists answer the question the same way.
                for (playlist in backupPlaylists) {
                    if (playlist.lastSynced == null) continue
                    playlistIdMap[playlist.id]?.let { syncMirrored += it }
                }

                // ── 3. Memberships (union) ───────────────────────────────
                val targetIds = playlistIdMap.values.distinct()
                val nextPosition = HashMap<Long, Int>(targetIds.size * 2)
                val refByKey = HashMap<Pair<Long, Long>, PlaylistTrackCrossRef>()
                targetIds.chunkedForBind { ids ->
                    playlistDao.getCrossRefsForPlaylists(ids)
                }.forEach { ref ->
                    refByKey[ref.playlistId to ref.trackId] = ref
                    if (ref.removedAt == null) {
                        nextPosition.merge(ref.playlistId, ref.position + 1, ::maxOf)
                    }
                }

                val touchedPlaylists = sortedSetOf<Long>()
                for ((backupPlaylistId, refs) in backupRefs.groupBy { it.playlistId }) {
                    val livePlaylistId = playlistIdMap[backupPlaylistId] ?: continue
                    val syncOwnsMembership = livePlaylistId in syncMirrored
                    for (ref in refs.sortedBy { it.position }) {
                        // A membership the user REMOVED in the backup carries
                        // removedAt — restoring it would ADD a track the
                        // backup itself no longer holds. Merge copies what the
                        // backup still has; a soft-deleted row has nothing.
                        if (ref.removedAt != null) continue
                        val liveTrackId = trackIdMap[ref.trackId] ?: continue
                        val key = livePlaylistId to liveTrackId
                        val existing = refByKey[key]
                        if (existing != null && existing.removedAt == null) {
                            continue // already an active member — leave it alone
                        }

                        // Append (or reactivate) at the end of the live
                        // ordering, preserving the backup's addedAt stamp.
                        val position = nextPosition.getOrDefault(livePlaylistId, 0)
                            .also { nextPosition[livePlaylistId] = it + 1 }
                        playlistDao.insertCrossRef(
                            existing?.copy(
                                removedAt = null,
                                position = position,
                                addedAt = ref.addedAt,
                                // Reactivation overwrites a LIVE row: OR so the
                                // user's own provenance is never downgraded.
                                locallyAdded = existing.locallyAdded ||
                                    ref.locallyAdded || !syncOwnsMembership,
                            ) ?: PlaylistTrackCrossRef(
                                playlistId = livePlaylistId,
                                trackId = liveTrackId,
                                position = position,
                                addedAt = ref.addedAt,
                                locallyAdded = ref.locallyAdded || !syncOwnsMembership,
                            )
                        )
                        mergedMemberships++
                        touchedPlaylists.add(livePlaylistId)
                    }
                }

                // Recompute the cached count of every playlist we changed so
                // Library/Home badges don't drift from reality.
                for (playlistId in touchedPlaylists) {
                    playlistDao.updateTrackCount(
                        playlistId,
                        playlistDao.getOrderedTrackIdsForPlaylist(playlistId).size,
                    )
                }
            }

            return MergeCounts(addedTracks, addedPlaylists, mergedMemberships, likedTracks)
        } finally {
            backupDb.close()
        }
    }

    private fun hasCanonicalIdentity(title: String, artist: String): Boolean =
        !TrackCanonical.isBlankKey(title, artist)

    /**
     * The canonical words a backup track is looked up by: the one loose rule's, as the live library
     * stores them. A backup from before schema 55 holds the old strict words for songs saved from
     * Search, a stream or a like ([CanonicalRecompute.looseWordsFor] recognises exactly those), and
     * looking those up as stored would miss the live row of the same song and add it again. Other
     * rows are looked up by their words as stored. Only the lookup: the row is copied as it is, and
     * the re-key that follows the merge rewrites its words (keeping them where the loose key is
     * blocked).
     */
    private fun lookupWords(track: TrackEntity): Pair<String, String> =
        CanonicalRecompute.looseWordsFor(
            CanonicalWordsRow(track.id, track.title, track.artist, track.canonicalTitle, track.canonicalArtist),
        ) ?: (track.canonicalTitle to track.canonicalArtist)

    /** Stable composite key for canonical-identity matching. */
    private fun canonicalKey(title: String, artist: String): String = "$title\u0001$artist"
}
