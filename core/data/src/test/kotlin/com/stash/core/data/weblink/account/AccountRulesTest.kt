package com.stash.core.data.weblink.account

import com.google.common.truth.Truth.assertThat
import com.stash.core.data.weblink.account.AccountRules.PasswordProblem
import org.junit.Test

/** The rules a Stash name and a password are held to on the device (design 2026-11-28 §4.1, §4.2). */
class AccountRulesTest {
    @Test fun `a name as typed - lower case, only a-z 0-9 _, at most 24`() {
        assertThat(AccountRules.cleanName("Listener One!")).isEqualTo("listenerone")
        assertThat(AccountRules.cleanName("night_Owl-77")).isEqualTo("night_owl77")
        assertThat(AccountRules.cleanName("é語a")).isEqualTo("a")
        assertThat(AccountRules.cleanName("a".repeat(40))).hasLength(24)
    }

    @Test fun `a name - 3 to 24 of a-z 0-9 _`() {
        for (ok in listOf("abc", "listener_one", "h0rer_3", "___", "a".repeat(24))) assertThat(AccountRules.isName(ok)).isTrue()
        for (bad in listOf("", "ab", "a".repeat(25), "Listener", "night owl", "night-owl", "émile")) assertThat(AccountRules.isName(bad)).isFalse()
    }

    @Test fun `a password - ten characters or more, counted as they are hashed`() {
        assertThat(AccountRules.checkPassword("", "listener_one")).isEqualTo(PasswordProblem.TooShort(10))
        assertThat(AccountRules.checkPassword("seven77", "listener_one")).isEqualTo(PasswordProblem.TooShort(3))
        assertThat(AccountRules.checkPassword("nine chars", "listener_one")).isNull()
        // One character each, however they are typed: an emoji (two UTF-16 units) and a decomposed accent.
        assertThat(AccountRules.passwordLength("🎵")).isEqualTo(1)
        assertThat(AccountRules.passwordLength("é")).isEqualTo(1)
        assertThat(AccountRules.checkPassword("🎵".repeat(9), "x")).isEqualTo(PasswordProblem.TooShort(1))
    }

    @Test fun `a password - not the Stash name, in any case`() {
        assertThat(AccountRules.checkPassword("listener_one", "listener_one")).isEqualTo(PasswordProblem.IsTheName)
        assertThat(AccountRules.checkPassword("Listener_One", "listener_one")).isEqualTo(PasswordProblem.IsTheName)
        assertThat(AccountRules.checkPassword("listener_one and more", "listener_one")).isNull()
    }

    @Test fun `a password - not one of the commonest, and no composition rules`() {
        for (common in listOf("1234567890", "qwertyuiop", "Password123", "ILOVEYOU123", "aaaaaaaaaa", "0000000000000")) {
            assertThat(AccountRules.checkPassword(common, "listener_one")).isEqualTo(PasswordProblem.TooCommon)
        }
        // All lower case, no digit, no symbol: fine. So is a sentence.
        assertThat(AccountRules.checkPassword("correct horse battery staple", "listener_one")).isNull()
        assertThat(AccountRules.checkPassword("my cat sleeps at noon", "listener_one")).isNull()
        assertThat(AccountRules.checkPassword("zvkqpfmwhx", "listener_one")).isNull()
    }

    @Test fun `the list - short, lower case, and only what the length rule lets through`() {
        val list = CommonPasswords.set
        assertThat(list.size).isAtLeast(200)
        assertThat(list.size).isAtMost(500)
        for (p in list) {
            assertThat(p.length).isAtLeast(AccountRules.PASSWORD_MIN)
            assertThat(p).isEqualTo(p.lowercase())
            assertThat(p).isEqualTo(p.trim())
        }
    }
}
