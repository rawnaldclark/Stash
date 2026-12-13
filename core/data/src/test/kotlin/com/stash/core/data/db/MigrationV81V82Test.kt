package com.stash.core.data.db

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.platform.app.InstrumentationRegistry
import com.stash.core.data.db.AllSongsMigrationFixtures.assertLibraryUnchanged
import com.stash.core.data.db.AllSongsMigrationFixtures.count
import com.stash.core.data.db.AllSongsMigrationFixtures.seedLibrary
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * v81 -> v82, recommendations v2 (design 2026-12-04): the `artist_family` cache, empty, and four columns on
 * `stash_mix_recipes`. An existing recipe must come out as the classic builder (`algo` 1) with nothing else
 * changed, so no one's mix changes under them. Every run validates the result against the exported 82.json.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class MigrationV81V82Test {

    private val dbName = "migration-v81v82-test"

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        StashDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory(),
    )

    @Test fun `81 to 82 keeps every recipe as the classic builder and adds an empty family cache`() {
        helper.createDatabase(dbName, 81).use { db ->
            seedLibrary(db)
            db.execSQL(
                "INSERT INTO stash_mix_recipes (id, name, include_tags_csv, exclude_tags_csv, affinity_bias, discovery_ratio, " +
                    "freshness_window_days, target_length, is_builtin, is_active, created_at, seed_strategy, mood_keys_csv, tag_sample_depth) " +
                    "VALUES (7, '80s Shoegaze', 'shoegaze', '', 0.0, 0.5, 0, 40, 0, 1, 1, 'TAG_POOL', '', 0)",
            )
        }

        val db = helper.runMigrationsAndValidate(dbName, 82, true, StashDatabase.MIGRATION_81_82)

        db.query("SELECT name, include_tags_csv, algo, blend, seed_tracks_json, senses_json FROM stash_mix_recipes WHERE id = 7").use { c ->
            c.moveToFirst()
            assertEquals("80s Shoegaze", c.getString(0))
            assertEquals("shoegaze", c.getString(1))
            assertEquals(1, c.getInt(2))
            assertEquals(0, c.getInt(3))
            assertEquals("", c.getString(4))
            assertEquals("", c.getString(5))
        }
        assertEquals(0, count(db, "SELECT COUNT(*) FROM artist_family"))
        assertLibraryUnchanged(db)
    }

    @Test fun `a family row can be written and read back`() {
        helper.createDatabase(dbName, 81).use { seedLibrary(it) }
        val db = helper.runMigrationsAndValidate(dbName, 82, true, StashDatabase.MIGRATION_81_82)

        db.execSQL("INSERT INTO artist_family (artist_key, members_json, found, fetched_at) VALUES ('deftones', '[\"teamsleep\"]', 1, 5)")

        db.query("SELECT members_json, found, fetched_at FROM artist_family WHERE artist_key = 'deftones'").use { c ->
            c.moveToFirst()
            assertEquals("[\"teamsleep\"]", c.getString(0))
            assertEquals(1, c.getInt(1))
            assertEquals(5L, c.getLong(2))
        }
    }

    @Test fun `80 reaches 82 through the chain`() {
        helper.createDatabase(dbName, 80).use { seedLibrary(it) }
        val db = helper.runMigrationsAndValidate(dbName, 82, true, StashDatabase.MIGRATION_80_81, StashDatabase.MIGRATION_81_82)
        assertLibraryUnchanged(db)
    }
}
