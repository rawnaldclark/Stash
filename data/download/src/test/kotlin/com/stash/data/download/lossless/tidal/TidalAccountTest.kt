package com.stash.data.download.lossless.tidal

import com.google.common.truth.Truth.assertThat
import java.util.Base64
import org.junit.Test

/** The pure parts of the listener's own Tidal account: what a paste is cleaned to, the expiry read from it, and when it stops being used. */
class TidalAccountTest {

    private fun b64(s: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray())
    private fun jwt(payload: String) = "${b64("""{"alg":"none"}""")}.${b64(payload)}.c2ln"

    @Test
    fun `a pasted JWT is trimmed and a leading Bearer is dropped`() {
        val t = jwt("""{"uid":1,"exp":2000000000}""")
        assertThat(TidalAccountConnector.cleanToken("  $t \n")).isEqualTo(t)
        assertThat(TidalAccountConnector.cleanToken("Bearer $t")).isEqualTo(t)
    }

    @Test
    fun `anything that is not a JWT is refused`() {
        for (bad in listOf("", "   ", "abc", "a.b", "has space.in.it", "ünï.cöde.tøken", "x".repeat(9000))) {
            assertThat(TidalAccountConnector.cleanToken(bad)).isNull()
        }
    }

    @Test
    fun `the expiry is the exp claim, null when there is none or it is not a number`() {
        assertThat(TidalAccountConnector.expiryOf(jwt("""{"uid":1,"exp":2000000000}"""))).isEqualTo(2_000_000_000L)
        assertThat(TidalAccountConnector.expiryOf(jwt("""{"uid":1}"""))).isNull()
        assertThat(TidalAccountConnector.expiryOf(jwt("""{"exp":"soon"}"""))).isNull()
        assertThat(TidalAccountConnector.expiryOf(jwt("""{"exp":-5}"""))).isNull()
        assertThat(TidalAccountConnector.expiryOf("not.a.jwt")).isNull()
    }

    @Test
    fun `an account stops being used a minute before its token expires`() {
        val a = TidalAccount("t", 1, "US", expiresAtSec = 1_000)
        assertThat(a.expired(nowSec = 900)).isFalse()
        assertThat(a.expired(nowSec = 941)).isTrue()
        assertThat(TidalAccount("t", 1, null, expiresAtSec = null).expired(nowSec = Long.MAX_VALUE / 2)).isFalse()
    }

    @Test
    fun `neither the account nor a relay carrying it prints its token`() {
        val a = TidalAccount("secret-token", 1, "US", 5)
        assertThat(a.toString()).doesNotContain("secret-token")
        assertThat(com.stash.data.download.lossless.relay.TidalRelay("https://r.example", "relay-token", account = a).toString())
            .doesNotContain("token")
    }
}
