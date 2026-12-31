package com.stash.core.data.prefs

import androidx.datastore.preferences.core.mutablePreferencesOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v0.9.130's ONE-TIME initial state for Cover animations (rama «Transiciones de carátulas 2»),
 * verified straight on the single edit that applies it — no DataStore file needed:
 *
 *  - the first pass of 0.9.130 — an update from 0.9.129 or a clean install alike — lands the
 *    master switch OFF and marks the migration flag, in one and the same write;
 *  - once the flag is set, NO pass — of this version or any later one — ever writes the switch
 *    again: whichever way the listener left it, on or off, the choice is preserved across
 *    every session and every future update, with no reset in sight.
 */
class CaratulasMasterMigrationTest {

    @Test fun `a clean install of 0_9_130 starts with the animations off, flag marked`() {
        val prefs = mutablePreferencesOf()
        assertTrue(prefs.applyCaratulasMasterDefaultMigration())
        assertEquals(false, prefs[caratulasMasterKey])
        assertEquals(true, prefs[caratulasMasterMigrationFlagKey])
    }

    @Test fun `an update from 0_9_129 with the animations on still lands off, once`() {
        // What a 0.9.129 install carried: the switch on, no migration flag anywhere.
        val prefs = mutablePreferencesOf(caratulasMasterKey to true)
        assertTrue(prefs.applyCaratulasMasterDefaultMigration())
        assertEquals(false, prefs[caratulasMasterKey])
        assertEquals(true, prefs[caratulasMasterMigrationFlagKey])
    }

    @Test fun `a set flag is never written again - an ON choice survives every later update`() {
        val prefs = mutablePreferencesOf(
            caratulasMasterMigrationFlagKey to true,
            caratulasMasterKey to true, // the listener turned them back on in 0.9.130
        )
        assertFalse(prefs.applyCaratulasMasterDefaultMigration())
        assertEquals(true, prefs[caratulasMasterKey]) // untouched
    }

    @Test fun `a set flag keeps an OFF choice off, with no reset in sight`() {
        // Off after the migration, stored explicitly; a later version's pass writes nothing.
        val prefs = mutablePreferencesOf(
            caratulasMasterMigrationFlagKey to true,
            caratulasMasterKey to false,
        )
        assertFalse(prefs.applyCaratulasMasterDefaultMigration())
        assertEquals(false, prefs[caratulasMasterKey])
    }

    @Test fun `a set flag with no stored value leaves the off default standing`() {
        val prefs = mutablePreferencesOf(caratulasMasterMigrationFlagKey to true)
        assertFalse(prefs.applyCaratulasMasterDefaultMigration())
        assertNull(prefs[caratulasMasterKey]) // never written: the off default answers
    }

    @Test fun `the flag is the rule's own versioned name`() {
        assertEquals("cover_animations_migrated_v0_9_130", caratulasMasterMigrationFlagKey.name)
    }
}
