package com.stash.core.data.db

import androidx.room.testing.MigrationTestHelper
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
 * v82 -> v83, Home's mixed "Your listening" rail (2026-12-10): four nullable columns on `listening_events` saying
 * what a listen was played from. Every listen kept as it was, its new columns empty (the rail shows it as its
 * song). Every run validates the result against the exported 83.json.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class MigrationV82V83Test {

    private val dbName = "migration-v82v83-test"

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        StashDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory(),
    )

    private val playedFrom = listOf("played_from_kind", "played_from_id", "played_from_name", "played_from_artist")

    @Test fun `82 to 83 keeps every listen, with nothing said about where it was played from`() {
        helper.createDatabase(dbName, 82).use { db ->
            seedLibrary(db)
            db.execSQL(
                "INSERT INTO listening_events (id, track_id, started_at, scrobbled, yt_scrobbled, completed_at, origin_device, " +
                    "local_day, local_minute, listened_ms) VALUES (5, 1, 1000, 1, 0, 31000, NULL, 20000, 600, 28000)",
            )
        }

        val db = helper.runMigrationsAndValidate(dbName, 83, true, StashDatabase.MIGRATION_82_83)

        assertTrue(columns(db, "listening_events").containsAll(playedFrom))
        db.query(
            "SELECT track_id, started_at, scrobbled, completed_at, local_day, local_minute, listened_ms, " +
                "played_from_kind, played_from_id, played_from_name, played_from_artist FROM listening_events WHERE id = 5",
        ).use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(1L, c.getLong(0))
            assertEquals(1000L, c.getLong(1))
            assertEquals(1, c.getInt(2))
            assertEquals(31000L, c.getLong(3))
            assertEquals(20000L, c.getLong(4))
            assertEquals(600, c.getInt(5))
            assertEquals(28000L, c.getLong(6))
            for (i in 7..10) assertNull(c.getString(i))
        }
        assertLibraryUnchanged(db)
    }

    @Test fun `a listen's played-from can be written and read back`() {
        helper.createDatabase(dbName, 82).use { seedLibrary(it) }
        val db = helper.runMigrationsAndValidate(dbName, 83, true, StashDatabase.MIGRATION_82_83)

        db.execSQL(
            "INSERT INTO listening_events (track_id, started_at, scrobbled, completed_at, played_from_kind, played_from_id, " +
                "played_from_name, played_from_artist) VALUES (1, 2000, 0, 32000, 'album', 'YOUTUBE:MPREb_x', 'Dummy', 'Portishead')",
        )

        db.query("SELECT played_from_kind, played_from_id, played_from_name, played_from_artist FROM listening_events").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals("album", c.getString(0))
            assertEquals("YOUTUBE:MPREb_x", c.getString(1))
            assertEquals("Dummy", c.getString(2))
            assertEquals("Portishead", c.getString(3))
        }
    }

    @Test fun `81 reaches 83 through the chain`() {
        helper.createDatabase(dbName, 81).use { seedLibrary(it) }
        val db = helper.runMigrationsAndValidate(dbName, 83, true, StashDatabase.MIGRATION_81_82, StashDatabase.MIGRATION_82_83)
        assertLibraryUnchanged(db)
    }
}
