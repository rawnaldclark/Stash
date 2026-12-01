package com.stash.feature.settings.account

import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test

/**
 * The screen lock's pass for a new password and "sign out everywhere": in memory only, good for about two minutes and one
 * action; and which flows need it at the action.
 */
class ScreenLockPassTest {
    private var clock = 1_000_000L

    @Before fun setUp() {
        ScreenLockPass.now = { clock }
        ScreenLockPass.spend()
    }

    @After fun tearDown() {
        ScreenLockPass.spend()
    }

    @Test fun `no pass until the lock is passed`() {
        assertThat(ScreenLockPass.fresh).isFalse()
        ScreenLockPass.grant()
        assertThat(ScreenLockPass.fresh).isTrue()
    }

    @Test fun `a pass is good for two minutes, then gone`() {
        ScreenLockPass.grant()
        clock += ScreenLockPass.VALID_MS
        assertThat(ScreenLockPass.fresh).isTrue()
        clock += 1
        assertThat(ScreenLockPass.fresh).isFalse()
    }

    @Test fun `a pass is for one action`() {
        ScreenLockPass.grant()
        ScreenLockPass.spend()
        assertThat(ScreenLockPass.fresh).isFalse()
    }

    @Test fun `a clock read that went backwards is no pass`() {
        ScreenLockPass.grant()
        clock -= 1
        assertThat(ScreenLockPass.fresh).isFalse()
    }

    @Test fun `a new password from the page or its notice, and sign out everywhere, ask at the action - the rest never`() {
        assertThat(needsScreenLock(AccountStart.PASSWORD)).isTrue()
        assertThat(needsScreenLock(AccountStart.EVERYWHERE)).isTrue()
        // The new password right after a recovery-code sign-in starts from the sign-in: that listener just proved the code.
        for (start in listOf(AccountStart.SIGN_IN, AccountStart.WELCOME, AccountStart.CREATE, AccountStart.SETUP, AccountStart.NEW_CODE, AccountStart.LIKES)) {
            assertThat(needsScreenLock(start)).isFalse()
        }
    }
}
