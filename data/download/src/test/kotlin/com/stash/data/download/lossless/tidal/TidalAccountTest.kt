package com.stash.data.download.lossless.tidal

import com.google.common.truth.Truth.assertThat
import java.util.Base64
import org.junit.Test

/** The pure parts of the listener's own Tidal account: what a paste is cleaned to, the expiry read from it, and what is sent. */
class TidalAccountTest {

    private fun b64(s: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray())
    private fun jwt(payload: String) = "${b64("""{"alg":"none"}""")}.${b64(payload)}.c2ln"

    @Test
    fun `a pasted JWT is trimmed and a leading Bearer is dropped`() {
        val t = jwt("""{"uid":1,"cid":13319}""")
        assertThat(TidalJwt.clean("  $t \n")).isEqualTo(t)
        assertThat(TidalJwt.clean("Bearer $t")).isEqualTo(t)
    }

    @Test
    fun `anything that is not a JWT is refused`() {
        for (bad in listOf("", "   ", "abc", "a.b", "has space.in.it", "ünï.cöde.tøken", "x".repeat(9000))) {
            assertThat(TidalJwt.clean(bad)).isNull()
        }
    }

    @Test
    fun `a refresh token has no expiry, an access token has one`() {
        assertThat(TidalJwt.expiryOf(jwt("""{"uid":1,"cid":13319,"type":"o2_refresh"}"""))).isNull()
        assertThat(TidalJwt.expiryOf(jwt("""{"uid":1,"exp":2000000000}"""))).isEqualTo(2_000_000_000L)
        assertThat(TidalJwt.expiryOf(jwt("""{"exp":"soon"}"""))).isNull()
        assertThat(TidalJwt.expiryOf(jwt("""{"exp":-5}"""))).isNull()
        assertThat(TidalJwt.expiryOf("not.a.jwt")).isNull()
    }

    @Test
    fun `an access token is replaced a minute before it expires`() {
        val a = TidalAccount("t", 1, "US", expiresAtSec = 1_000)
        assertThat(a.expired(nowSec = 900)).isFalse()
        assertThat(a.expired(nowSec = 941)).isTrue()
        assertThat(TidalAccount("t", 1, null, expiresAtSec = null).expired(nowSec = Long.MAX_VALUE / 2)).isFalse()
    }

    @Test
    fun `neither an account nor a grant prints a token`() {
        assertThat(TidalAccount("secret-token", 1, "US", 5).toString()).doesNotContain("secret-token")
        assertThat(TidalExchange.Granted("secret-access", 5, "secret-refresh", 1, "US", null).toString())
            .doesNotContain("secret")
    }

    @Test
    fun `the add-on gets the access token and the country, and no country when there is none`() {
        assertThat(TidalAccountHeaders.of(TidalAccount("t", 1, "DE", null)))
            .containsExactly("X-Tidal-User-Token", "t", "X-Tidal-User-Country", "DE")
        assertThat(TidalAccountHeaders.of(TidalAccount("t", 1, null, null))).containsExactly("X-Tidal-User-Token", "t")
    }
}
