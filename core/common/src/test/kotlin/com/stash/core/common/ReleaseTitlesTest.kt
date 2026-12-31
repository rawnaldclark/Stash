package com.stash.core.common

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** "View Album" asks this of the album a search put first: is it the one named, or only the act's best known one? */
class ReleaseTitlesTest {

    @Test fun `an edition or a remaster is the same release`() {
        assertTrue(sameRelease("After Hours (Deluxe)", "After Hours"))
        assertTrue(sameRelease("Viva La Vida (Prospekt's March Edition)", "Viva la Vida"))
        assertTrue(sameRelease("Loveless (Remastered 2021)", "Loveless"))
    }

    @Test fun `another version has the name, and is not the release`() {
        assertTrue(sameReleaseName("Blinding Lights (Instrumental)", "Blinding Lights"))
        assertFalse(sameRelease("Blinding Lights (Instrumental)", "Blinding Lights"))
    }

    /** Pixel 5, Dec 30: a search for Miley Cyrus' "Flowers" puts "Plastic Hearts" first. */
    @Test fun `another album is another name`() {
        assertFalse(sameReleaseName("Plastic Hearts", "Flowers"))
        assertFalse(sameReleaseName("Perfect Duet", "Perfect"))
    }

    /** Ed Sheeran's albums are signs, which have no letters to compare. */
    @Test fun `titles made of signs are told apart`() {
        assertTrue(sameRelease("÷ (Deluxe)", "÷"))
        assertFalse(sameReleaseName("=", "÷"))
        assertFalse(sameReleaseName("÷", "No.6 Collaborations Project"))
    }
}
