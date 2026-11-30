package com.stash.core.data.weblink.account

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.data.weblink.Base64Url
import com.stash.core.data.weblink.SyncCrypto
import com.stash.core.data.weblink.SyncCryptoException
import com.stash.core.data.weblink.SyncEnvelope
import com.stash.core.data.weblink.SyncVectors
import com.stash.core.data.weblink.get
import com.stash.core.data.weblink.i
import com.stash.core.data.weblink.list
import com.stash.core.data.weblink.s
import java.io.File
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * The account vectors (`account-vectors.json`, a byte-for-byte copy of MP3APK `infra/sync-worker/test/fixtures/`, made by that
 * Worker's `scripts/account-peer.mjs --vectors` with Node's own Argon2id and WebCrypto): every value of every case, derived
 * here with [AccountCrypto] and Bouncy Castle's Argon2id. Plus RFC 9106's Argon2id vector, the account's key envelope as the
 * reference script seals it (`account-envelope-vectors.json`), and how long 64 MiB takes on this machine.
 */
class AccountCryptoTest {
    private val v = SyncVectors.load("account-vectors.json")
    private val argon2 = BouncyCastleArgon2id()
    private fun b(e: JsonElement) = Base64Url.decode(e.s)
    private fun b64(x: ByteArray) = Base64Url.encode(x)
    private fun hex(x: ByteArray) = x.joinToString("") { "%02x".format(it) }
    private fun unhex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun kdf(e: JsonElement) = AccountKdf(e["alg"].s, e["m"].i, e["t"].i, e["p"].i, e["salt"].s)

    @Test fun `the fixture is the server's file, byte for byte`() {
        assertThat(SyncVectors.sha256(SyncVectors.bytes("account-vectors.json"))).isEqualTo(ACCOUNT_VECTORS_SHA256)
        assertThat(v["v"].i).isEqualTo(1)
        assertThat(v["cases"].list).hasSize(3)
    }

    @Test fun `RFC 9106 - the Argon2id test vector`() {
        // RFC 9106 §5.3: 32 KiB, 3 passes, 4 lanes, with a secret and associated data (which an account never uses).
        val params = Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withMemoryAsKB(32).withIterations(3).withParallelism(4)
            .withSalt(ByteArray(16) { 2 }).withSecret(ByteArray(8) { 3 }).withAdditional(ByteArray(12) { 4 })
            .build()
        val out = ByteArray(32)
        Argon2BytesGenerator().apply { init(params) }.generateBytes(ByteArray(32) { 1 }, out)
        assertThat(hex(out)).isEqualTo("0d640df58d78766c08c037a34a8b53c9d01ef0452d75b65eb52520e96b01e659")
    }

    @Test fun `every case - the password's bytes, the root, authKey, wrapKey and the hash the server stores`() {
        for (c in v["cases"].list) {
            val name = c["case"].s
            assertWithMessage(name).that(hex(AccountCrypto.passwordBytes(c["password"].s))).isEqualTo(c["passwordUtf8Hex"].s)
            val k = kdf(c["kdf"])
            val root = argon2.hash(AccountCrypto.passwordBytes(c["password"].s), b(c["kdf"]["salt"]), k.m, k.t, k.p, 32)
            assertWithMessage(name).that(b64(root)).isEqualTo(c["root"].s)
            val keys = AccountCrypto.derivePassword(c["password"].s, k, argon2)
            assertWithMessage(name).that(b64(keys.authKey)).isEqualTo(c["authKey"].s)
            assertWithMessage(name).that(b64(keys.wrapKey)).isEqualTo(c["wrapKey"].s)
            assertWithMessage(name).that(AccountCrypto.proofHash(keys.authKey)).isEqualTo(c["authHash"].s)
        }
    }

    @Test fun `a password typed decomposed is the same password`() {
        val c = v["cases"].list[2]
        val composed = java.text.Normalizer.normalize(c["password"].s, java.text.Normalizer.Form.NFC)
        val decomposed = java.text.Normalizer.normalize(c["password"].s, java.text.Normalizer.Form.NFD)
        assertThat(composed).isNotEqualTo(decomposed)
        assertThat(hex(AccountCrypto.passwordBytes(decomposed))).isEqualTo(c["passwordUtf8Hex"].s)
        assertThat(hex(AccountCrypto.passwordBytes(composed))).isEqualTo(c["passwordUtf8Hex"].s)
    }

    @Test fun `every case - the recovery code, as made and as typed, and its two keys`() {
        for (c in v["cases"].list) {
            val name = c["case"].s
            val r = c["recovery"]
            assertWithMessage(name).that(AccountCrypto.recoveryCode(b(r["bytes"]))).isEqualTo(r["code"].s)
            assertWithMessage(name).that(b64(AccountCrypto.recoveryBytes(r["code"].s))).isEqualTo(r["bytes"].s)
            assertWithMessage(name).that(b64(AccountCrypto.recoveryBytes(r["typed"].s))).isEqualTo(r["bytes"].s)
            assertWithMessage(name).that(AccountCrypto.recoveryText(r["code"].s).lowercase() + " ").isEqualTo(r["typed"].s)
            val keys = AccountCrypto.deriveRecovery(r["typed"].s, c["kdf"]["salt"].s)
            assertWithMessage(name).that(b64(keys.recAuth)).isEqualTo(r["recAuth"].s)
            assertWithMessage(name).that(b64(keys.recWrap)).isEqualTo(r["recWrap"].s)
            assertWithMessage(name).that(AccountCrypto.proofHash(keys.recAuth)).isEqualTo(r["recHash"].s)
        }
    }

    @Test fun `a recovery code - 24 characters in 6 groups, and what is refused`() {
        val code = AccountCrypto.newRecoveryCode()
        assertThat(code).matches("^[A-Z2-7]{24}$")
        assertThat(AccountCrypto.recoveryGroups(code)).hasSize(6)
        assertThat(AccountCrypto.recoveryGroups(code).map { it.length }.toSet()).containsExactly(4)
        assertThat(AccountCrypto.recoveryCode(AccountCrypto.recoveryBytes(AccountCrypto.recoveryText(code)))).isEqualTo(code)
        assertThat(AccountCrypto.newRecoveryCode()).isNotEqualTo(code)
        for (bad in listOf("", "K7QF-3M9X", "K7QF3M9XTZ2H8WJD4RNC6VP1", "K7QF3M9XTZ2H8WJD4RNC6VPAA", "K7QF_3M9X_TZ2H_8WJD_4RNC_6VPA")) {
            assertThat(AccountCrypto.cleanRecoveryCode(bad)).isNull()
            assertThrows(bad, SyncCryptoException::class.java) { AccountCrypto.recoveryBytes(bad) }
        }
        assertThrows(IllegalArgumentException::class.java) { AccountCrypto.recoveryCode(ByteArray(16)) }
    }

    @Test fun `the account key - the public point and the PKCS#8 from the private scalar`() {
        val a = v["accountKey"]
        val key = AccountCrypto.accountKeyFromScalar(unhex(a["privateScalarHex"].s))
        assertThat(b64(key.pub)).isEqualTo(a["pub"].s)
        assertThat(b64(key.pkcs8())).isEqualTo(a["pkcs8"].s)
        val back = AccountCrypto.accountKeyFromPkcs8(b(a["pkcs8"]))
        assertThat(hex(back.d)).isEqualTo(a["privateScalarHex"].s)
        assertThat(b64(back.pub)).isEqualTo(a["pub"].s)
    }

    @Test fun `a new account key - on the curve, its PKCS#8 reads back, the JCA agrees on the public half`() {
        val key = AccountCrypto.newAccountKey()
        assertThat(key.pub).hasLength(65)
        SyncCrypto.publicKey(key.pub) // throws unless it is a P-256 point
        val back = AccountCrypto.accountKeyFromPkcs8(key.pkcs8())
        assertThat(back.d).isEqualTo(key.d)
        assertThat(back.pub).isEqualTo(key.pub)
        // ECDH with a fresh key from both sides gives one secret: `pub` really is d·G.
        val other = SyncCrypto.newKeyPair()
        val otherPub = SyncCrypto.rawPublicKey(other.public as java.security.interfaces.ECPublicKey)
        assertThat(SyncCrypto.ecdh(key.private, otherPub)).isEqualTo(SyncCrypto.ecdh(other.private, key.pub))
        // A PKCS#8 without the optional public key (what the JDK writes) is read too.
        val jdk = SyncCrypto.newKeyPair()
        val fromJdk = AccountCrypto.accountKeyFromPkcs8(jdk.private.encoded)
        assertThat(fromJdk.pub).isEqualTo(SyncCrypto.rawPublicKey(jdk.public as java.security.interfaces.ECPublicKey))
        assertThrows(SyncCryptoException::class.java) { AccountCrypto.accountKeyFromPkcs8(ByteArray(40)) }
        assertThrows(SyncCryptoException::class.java) { AccountCrypto.accountKeyFromScalar(ByteArray(32)) }
    }

    @Test fun `every case - both vaults, sealed with the fixture's nonce and opened`() {
        val pkcs8 = b(v["accountKey"]["pkcs8"])
        for (c in v["cases"].list) {
            val name = c["name"].s
            for ((which, field) in listOf(AccountCrypto.VAULT_PASSWORD to "vaultPw", AccountCrypto.VAULT_RECOVERY to "vaultRc")) {
                val f = c[field]
                assertWithMessage("$name $which aad").that(AccountCrypto.vaultAad(name, which)).isEqualTo(f["aad"].s)
                val key = b(f["key"])
                val vault = AccountVault(f["vault"]["n"].s, f["vault"]["c"].s)
                assertWithMessage("$name $which seal").that(AccountCrypto.sealVaultWithNonce(key, pkcs8, name, which, b(f["vault"]["n"]))).isEqualTo(vault)
                assertWithMessage("$name $which open").that(AccountCrypto.openVault(key, vault, name, which)).isEqualTo(pkcs8)
                // Another name, the other kind of vault or another key opens nothing.
                assertThrows(SyncCryptoException::class.java) { AccountCrypto.openVault(key, vault, name + "x", which) }
                val other = if (which == AccountCrypto.VAULT_PASSWORD) AccountCrypto.VAULT_RECOVERY else AccountCrypto.VAULT_PASSWORD
                assertThrows(SyncCryptoException::class.java) { AccountCrypto.openVault(key, vault, name, other) }
                assertThrows(SyncCryptoException::class.java) { AccountCrypto.openVault(ByteArray(32), vault, name, which) }
            }
            // The keys the vaults name are the ones the password and the code give.
            assertThat(c["vaultPw"]["key"].s).isEqualTo(c["wrapKey"].s)
            assertThat(c["vaultRc"]["key"].s).isEqualTo(c["recovery"]["recWrap"].s)
        }
        // A fresh seal uses a fresh nonce and opens.
        val key = SyncCrypto.randomBytes(32)
        val a = AccountCrypto.sealVault(key, pkcs8, "listener_one", AccountCrypto.VAULT_PASSWORD)
        val again = AccountCrypto.sealVault(key, pkcs8, "listener_one", AccountCrypto.VAULT_PASSWORD)
        assertThat(a.n).isNotEqualTo(again.n)
        assertThat(AccountCrypto.openVault(key, a, "listener_one", AccountCrypto.VAULT_PASSWORD)).isEqualTo(pkcs8)
    }

    @Test fun `parameters outside the server's limits are refused before anything is derived`() {
        val salt = b64(ByteArray(16))
        var ran = false
        val spy = Argon2id { _, _, _, _, _, n -> ran = true; ByteArray(n) }
        for (bad in listOf(
            AccountKdf("scrypt", 65536, 3, 1, salt),
            AccountKdf(m = 16384, t = 3, p = 1, salt = salt),
            AccountKdf(m = 262145, t = 3, p = 1, salt = salt),
            AccountKdf(m = 65536, t = 1, p = 1, salt = salt),
            AccountKdf(m = 65536, t = 11, p = 1, salt = salt),
            AccountKdf(m = 65536, t = 3, p = 0, salt = salt),
            AccountKdf(m = 65536, t = 3, p = 5, salt = salt),
            AccountKdf(m = 65536, t = 3, p = 1, salt = b64(ByteArray(15))),
            AccountKdf(m = 65536, t = 3, p = 1, salt = "not base64!"),
        )) {
            assertThrows(bad.toString(), SyncCryptoException::class.java) { AccountCrypto.derivePassword("correct horse battery staple", bad, spy) }
        }
        assertThat(ran).isFalse()
        // The edges of the range are accepted (with a stand-in, so the test doesn't hash 256 MiB).
        AccountCrypto.derivePassword("x", AccountKdf(m = 32768, t = 2, p = 1, salt = salt), spy)
        AccountCrypto.derivePassword("x", AccountKdf(m = 262144, t = 10, p = 4, salt = salt), spy)
        assertThat(ran).isTrue()
        val fresh = AccountCrypto.newKdf()
        assertThat(fresh.m to fresh.t to fresh.p).isEqualTo(65536 to 3 to 1)
        assertThat(Base64Url.decode(fresh.salt)).hasLength(16)
        assertThat(AccountCrypto.newKdf().salt).isNotEqualTo(fresh.salt)
    }

    @Test fun `Argon2id with several lanes and the server's smallest and largest passes`() {
        // Not in the vectors (theirs are one lane): the same bytes from two runs, and another answer for other parameters.
        val pw = AccountCrypto.passwordBytes("several lanes")
        val salt = ByteArray(16) { it.toByte() }
        val a = argon2.hash(pw, salt, 32768, 2, 4, 32)
        assertThat(argon2.hash(pw, salt, 32768, 2, 4, 32)).isEqualTo(a)
        assertThat(argon2.hash(pw, salt, 32768, 2, 1, 32)).isNotEqualTo(a)
    }

    // -------------------------------------------------------------------------------------------- the account's key envelope

    private val env = SyncVectors.load("account-envelope-vectors.json")
    private fun envelope(e: JsonElement) = SyncEnvelope(e["e"].i, e["n"].s, e["c"].s, e["p"].s)

    @Test fun `the account's key envelope - what the reference script seals, this opens`() {
        val account = AccountCrypto.accountKeyFromPkcs8(b(env["accountKey"]["pkcs8"]))
        assertThat(env["cases"].list).isNotEmpty()
        for (c in env["cases"].list) {
            val members = c["members"].list.map { it.s }
            assertThat(b64(AccountCrypto.accountProof(account, c["spaceId"].s, c["epoch"].i, b(c["k"]), members))).isEqualTo(c["proof"].s)
            val opened = AccountCrypto.openSpaceKey(envelope(c["env"]), c["spaceId"].s, account)
            assertThat(b64(opened.k)).isEqualTo(c["k"].s)
            assertThat(opened.epoch).isEqualTo(c["epoch"].i)
            assertThat(opened.members).isEqualTo(members)
            // Another account key, another space or another epoch opens nothing.
            assertThrows(SyncCryptoException::class.java) { AccountCrypto.openSpaceKey(envelope(c["env"]), c["spaceId"].s, AccountCrypto.newAccountKey()) }
            assertThrows(SyncCryptoException::class.java) { AccountCrypto.openSpaceKey(envelope(c["env"]), "s_AAAAAAAAAAAAAAAAAAAAAA", account) }
            assertThrows(SyncCryptoException::class.java) { AccountCrypto.openSpaceKey(envelope(c["env"]).copy(e = c["epoch"].i + 1), c["spaceId"].s, account) }
        }
    }

    @Test fun `the account's key envelope - sealed here, opened here, and a forged one is refused`() {
        val account = AccountCrypto.newAccountKey()
        val spaceId = "s_AAECAwQFBgcICQoLDA0ODw"
        val k = SyncCrypto.randomBytes(32)
        val members = listOf("d_b8Rk2Lm9QwZr4TnX", "d_P7x2Lk9QwZr4Tn8M")
        val sealed = AccountCrypto.sealSpaceKey(k, spaceId, 3, members, account)
        assertThat(sealed.e).isEqualTo(3)
        assertThat(Base64Url.decode(sealed.p!!)).hasLength(65)
        val opened = AccountCrypto.openSpaceKey(sealed, spaceId, account)
        assertThat(opened.k).isEqualTo(k)
        assertThat(opened.epoch).isEqualTo(3)
        assertThat(opened.members).isEqualTo(members.sorted())

        // Whoever knows only the account's PUBLIC key (the server) can seal an envelope the account opens, but not prove it.
        val forger = AccountCrypto.accountKeyFromScalar(ByteArray(32) { 7 })
        val eph = SyncCrypto.newKeyPair()
        val ephPub = SyncCrypto.rawPublicKey(eph.public as java.security.interfaces.ECPublicKey)
        val key = SyncCrypto.hkdf(
            SyncCrypto.ecdh(eph.private, account.pub), spaceId.toByteArray(),
            com.stash.core.data.weblink.SyncKeys.keyInfo(spaceId, 3, "acct", ephPub, account.pub).toByteArray(),
        )
        val evil = SyncCrypto.randomBytes(32)
        val doc = buildJsonObject {
            put("kind", "stash-key"); put("v", 1); put("epoch", 3); put("k", b64(evil))
            put("members", buildJsonArray { members.sorted().forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
            put("proof", b64(AccountCrypto.accountProof(forger, spaceId, 3, evil, members.sorted())))
        }
        val forged = SyncCrypto.seal(key, spaceId, 3, SyncCrypto.Place.key("acct"), doc.toString()).copy(p = b64(ephPub))
        val e = assertThrows(SyncCryptoException::class.java) { AccountCrypto.openSpaceKey(forged, spaceId, account) }
        assertThat(e).hasMessageThat().isEqualTo("bad proof")
    }

    @Test fun `writes an envelope for the reference script to open (the other direction, checked by hand)`() {
        // `node` opens this file with scripts/account-crypto.mjs `openKey` + `accountProof`: see the A2 report. The build
        // folder only: nothing here is a fixture.
        val a = v["accountKey"]
        val account = AccountCrypto.accountKeyFromScalar(unhex(a["privateScalarHex"].s))
        val spaceId = "s_AAECAwQFBgcICQoLDA0ODw"
        val k = ByteArray(32) { (0x30 + it).toByte() }
        val members = listOf("d_b8Rk2Lm9QwZr4TnX", "d_P7x2Lk9QwZr4Tn8M")
        val sealed = AccountCrypto.sealSpaceKey(k, spaceId, 4, members, account)
        val out = buildJsonObject {
            put("pkcs8", a["pkcs8"].s); put("spaceId", spaceId); put("epoch", 4); put("k", b64(k))
            put("env", buildJsonObject { put("e", sealed.e); put("n", sealed.n); put("c", sealed.c); put("p", sealed.p) })
        }
        File("build").mkdirs()
        File("build/account-envelope-from-phone.json").writeText(out.toString())
    }

    @Test fun `timing - Argon2id at 64 MiB, 3 passes, and at the fallback, on this machine`() {
        val pw = AccountCrypto.passwordBytes("correct horse battery staple")
        val salt = ByteArray(16) { it.toByte() }
        argon2.hash(pw, salt, 32768, 2, 1, 32) // warm the JIT
        for ((m, t) in listOf(65536 to 3, 32768 to 4)) {
            val times = (1..3).map {
                val start = System.nanoTime()
                argon2.hash(pw, salt, m, t, 1, 32)
                (System.nanoTime() - start) / 1_000_000
            }
            println("ARGON2ID_JVM_TIMING m=${m / 1024}MiB t=$t p=1: ${times.joinToString(" ms, ")} ms (median ${times.sorted()[1]} ms)")
            // A bound far above any real machine: this guards a hang, not a speed.
            assertThat(times.min()).isLessThan(60_000)
        }
    }

    private companion object {
        /** SHA-256 of `account-vectors.json`: the same bytes as MP3APK `infra/sync-worker/test/fixtures/account-vectors.json`. */
        const val ACCOUNT_VECTORS_SHA256 = "51406d66b3abec2c45421aa76f54c8833f9d02cd10a3059aae1b84be1e4054b3"
    }
}
