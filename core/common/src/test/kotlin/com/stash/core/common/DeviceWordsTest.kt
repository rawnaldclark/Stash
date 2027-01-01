package com.stash.core.common

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceWordsTest {
    private val message = "Signed out of this phone. Free up some space on your phone."

    @After fun aPhoneAgain() { DeviceWords.onTv = { false } }

    @Test fun `a phone keeps its words`() = assertEquals(message, message.onThisDevice())

    @Test fun `a TV is called a TV`() {
        DeviceWords.onTv = { true }
        assertEquals("Signed out of this TV. Free up some space on your TV.", message.onThisDevice())
        assertEquals("This TV isn't linked.", "This phone isn't linked.".onThisDevice())
        assertEquals("TV speaker", "Phone speaker".onThisDevice())
        assertEquals("Its 12 plays leave this TV's listening history.", "Its 12 plays leave this phone's listening history.".onThisDevice())
    }

    @Test fun `someone else's phone stays one, and headphones do`() {
        DeviceWords.onTv = { true }
        for (words in listOf("Waiting for Jo's phone.", "Wired headphones", "Your account has 3 phones.")) assertEquals(words, words.onThisDevice())
    }
}
