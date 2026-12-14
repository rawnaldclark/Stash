package com.stash.core.data.db

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.platform.app.InstrumentationRegistry
import com.stash.core.data.db.AllSongsMigrationFixtures.assertLibraryUnchanged
import com.stash.core.data.db.AllSongsMigrationFixtures.columns
import com.stash.core.data.db.AllSongsMigrationFixtures.seedLibrary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * v83 -> v84 adds the nullable `lyrics.credit_provider` (Spicy Lyrics' terms §6: the credit names the provider that
 * answered, never an assumed one). Stored lyrics keep everything and name no provider. A database that already has
 * the column (a build of the pull request) is not given it twice. Every run validates the result against the
 * exported 84.json.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class MigrationV83V84Test {

    private val dbName = "migration-v83v84-test"

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        StashDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory(),
    )

    private fun seedLyrics(db: SupportSQLiteDatabase) {
        seedLibrary(db)
        db.execSQL(
            "INSERT INTO lyrics (track_id, plain_text, synced_lrc, instrumental, language, source, source_lyrics_id, " +
                "fetched_at, sync_offset_ms, credit_uploader_name) " +
                "VALUES (1, 'words', '[00:01.00]words', 0, NULL, 'spicy-lyrics', 'sl-1', 5000, -250, 'alice')",
        )
    }

    private fun assertLyricsKept(db: SupportSQLiteDatabase, provider: String?) {
        db.query(
            "SELECT plain_text, synced_lrc, instrumental, source, source_lyrics_id, fetched_at, sync_offset_ms, " +
                "credit_uploader_name, credit_provider FROM lyrics WHERE track_id = 1",
        ).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("words", c.getString(0))
            assertEquals("[00:01.00]words", c.getString(1))
            assertEquals(0, c.getInt(2))
            assertEquals("spicy-lyrics", c.getString(3))
            assertEquals("sl-1", c.getString(4))
            assertEquals(5000L, c.getLong(5))
            assertEquals(-250L, c.getLong(6))
            assertEquals("alice", c.getString(7))
            if (provider == null) assertNull(c.getString(8)) else assertEquals(provider, c.getString(8))
        }
    }

    @Test fun `83 to 84 keeps stored lyrics, with no provider named`() {
        helper.createDatabase(dbName, 83).use { seedLyrics(it) }

        val db = helper.runMigrationsAndValidate(dbName, 84, true, StashDatabase.MIGRATION_83_84)

        assertEquals(1, columns(db, "lyrics").count { it == "credit_provider" })
        assertLyricsKept(db, provider = null)
        assertLibraryUnchanged(db)
    }

    @Test fun `an 83 that already has the column reaches 84 and keeps what it holds`() {
        helper.createDatabase(dbName, 83).use { db ->
            seedLyrics(db)
            db.execSQL("ALTER TABLE `lyrics` ADD COLUMN `credit_provider` TEXT")
            db.execSQL("UPDATE lyrics SET credit_provider = 'Apple Music' WHERE track_id = 1")
        }

        val db = helper.runMigrationsAndValidate(dbName, 84, true, StashDatabase.MIGRATION_83_84)

        assertEquals("no column added twice", 1, columns(db, "lyrics").count { it == "credit_provider" })
        assertLyricsKept(db, provider = "Apple Music")
    }

    @Test fun `82 reaches 84 through the chain`() {
        helper.createDatabase(dbName, 82).use { seedLyrics(it) }

        val db = helper.runMigrationsAndValidate(dbName, 84, true, StashDatabase.MIGRATION_82_83, StashDatabase.MIGRATION_83_84)

        assertLyricsKept(db, provider = null)
        assertLibraryUnchanged(db)
    }
}
