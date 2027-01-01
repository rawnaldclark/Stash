package com.stash.core.data.db

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.platform.app.InstrumentationRegistry
import com.stash.core.data.db.AllSongsMigrationFixtures.assertLibraryUnchanged
import com.stash.core.data.db.AllSongsMigrationFixtures.columns
import com.stash.core.data.db.AllSongsMigrationFixtures.seedLibrary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * v84 -> v85 adds the nullable `tracks.shrunk_to` (Shrink my library). Every song keeps all it had and counts as never
 * shrunk. A database that already has the column is not given it twice. Every run validates against the exported 85.json.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class MigrationV84V85Test {

    private val dbName = "migration-v84v85-test"

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        StashDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory(),
    )

    @Test fun `84 to 85 keeps the library, with nothing shrunk`() {
        helper.createDatabase(dbName, 84).use { seedLibrary(it) }

        val db = helper.runMigrationsAndValidate(dbName, 85, true, StashDatabase.MIGRATION_84_85)

        assertEquals(1, columns(db, "tracks").count { it == "shrunk_to" })
        db.query("SELECT COUNT(*), COUNT(shrunk_to) FROM tracks").use { c ->
            assertTrue(c.moveToFirst())
            assertTrue(c.getInt(0) > 0)
            assertEquals(0, c.getInt(1))
        }
        assertLibraryUnchanged(db)
    }

    @Test fun `an 84 that already has the column reaches 85 and keeps what it holds`() {
        helper.createDatabase(dbName, 84).use { db ->
            seedLibrary(db)
            db.execSQL("ALTER TABLE `tracks` ADD COLUMN `shrunk_to` TEXT")
            db.execSQL("UPDATE tracks SET shrunk_to = 'CD' WHERE id = 1")
        }

        val db = helper.runMigrationsAndValidate(dbName, 85, true, StashDatabase.MIGRATION_84_85)

        assertEquals("no column added twice", 1, columns(db, "tracks").count { it == "shrunk_to" })
        db.query("SELECT shrunk_to FROM tracks WHERE id = 1").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("CD", c.getString(0))
        }
    }

    @Test fun `83 reaches 85 through the chain`() {
        helper.createDatabase(dbName, 83).use { seedLibrary(it) }

        val db = helper.runMigrationsAndValidate(dbName, 85, true, StashDatabase.MIGRATION_83_84, StashDatabase.MIGRATION_84_85)

        assertLibraryUnchanged(db)
    }
}
