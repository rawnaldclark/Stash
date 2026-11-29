package com.stash.core.data.weblink.account

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.stash.core.data.weblink.Base64Url
import com.stash.core.data.weblink.SyncCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The account's key and vault on the device's own providers (the unit tests run on the JVM's SunEC): reading the fixture's
 * PKCS#8 through Conscrypt, the public point, a vault with the fixture's key and nonce, and the key envelope's round trip.
 * Values are from `account-vectors.json` ("the default parameters"). Run with `:core:data:connectedDebugAndroidTest`.
 */
@RunWith(AndroidJUnit4::class)
class AccountCryptoAndroidTest {
    private fun b(s: String) = Base64Url.decode(s)

    @Test fun fixtureKeyOnThePlatformProviders() {
        val key = AccountCrypto.accountKeyFromPkcs8(b(PKCS8))
        assertEquals(PUB, Base64Url.encode(key.pub))
        assertEquals(PKCS8, Base64Url.encode(key.pkcs8()))
        val fresh = AccountCrypto.newAccountKey()
        assertArrayEquals(fresh.pub, AccountCrypto.accountKeyFromPkcs8(fresh.pkcs8()).pub)
    }

    @Test fun fixtureVaultOnThePlatformProviders() {
        val sealed = AccountCrypto.sealVaultWithNonce(b(WRAP_KEY), b(PKCS8), "listener_one", AccountCrypto.VAULT_PASSWORD, b(VAULT_N))
        assertEquals(VAULT_C, sealed.c)
        assertArrayEquals(b(PKCS8), AccountCrypto.openVault(b(WRAP_KEY), AccountVault(VAULT_N, VAULT_C), "listener_one", AccountCrypto.VAULT_PASSWORD))
    }

    @Test fun keyEnvelopeRoundTripOnThePlatformProviders() {
        val account = AccountCrypto.accountKeyFromPkcs8(b(PKCS8))
        val k = SyncCrypto.randomBytes(32)
        val env = AccountCrypto.sealSpaceKey(k, "s_AAECAwQFBgcICQoLDA0ODw", 2, listOf("d_P7x2Lk9QwZr4Tn8M"), account)
        assertArrayEquals(k, AccountCrypto.openSpaceKey(env, "s_AAECAwQFBgcICQoLDA0ODw", account).k)
    }

    private companion object {
        const val PKCS8 = "MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQgAQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyChRANCAARRXD1uueOWuQTT_sp_VP3NDMHpl783XcpRWtCmw7QDX0U2vjpQ8xj7-aVHWQKiIVAr7w1X4IxTsswKVvF9n5NU"
        const val PUB = "BFFcPW6545a5BNP-yn9U_c0MwemXvzddylFa0KbDtANfRTa-OlDzGPv5pUdZAqIhUCvvDVfgjFOyzApW8X2fk1Q"
        const val WRAP_KEY = "IjyCr9vzu_eFpWY3UeOYAxLON7NJxXU9MKfrIsis608"
        const val VAULT_N = "QEFCQ0RFRkdISUpL"
        const val VAULT_C = "MBEKuJemfe-QtyH2wnhHqiUDFUv4e98f66EeqtW_8bLiFo74NwQRnP2SVelXVwMropMWUISIjfWDFjhIgEkWa0IWn11DZu6bSnv6FgSebxp3IJvh7EDD-8G8MkWemJt83JivIX2Py0pmMSmgOpBSqm7WT-OfFj7o5bcxEjV0XvXqBOLuOqJcM2HW5RrW67EMMYANwP9ziqoXAQ"
    }
}
