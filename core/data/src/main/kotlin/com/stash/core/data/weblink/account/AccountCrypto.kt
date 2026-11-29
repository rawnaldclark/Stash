package com.stash.core.data.weblink.account

import com.stash.core.data.weblink.Base64Url
import com.stash.core.data.weblink.SyncCrypto
import com.stash.core.data.weblink.SyncCryptoException
import com.stash.core.data.weblink.SyncEnvelope
import com.stash.core.data.weblink.SyncKeys
import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPair
import java.security.PrivateKey
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.text.Normalizer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.bouncycastle.crypto.ec.CustomNamedCurves
import org.bouncycastle.math.ec.FixedPointCombMultiplier

/** The Argon2id parameters and salt an account carries (`start` answers them; public by nature). [m] is in KiB. */
@Serializable
data class AccountKdf(val alg: String = AccountCrypto.ALG, val m: Int, val t: Int, val p: Int, val salt: String)

/** The account's private key (PKCS#8) sealed on a device: 12-byte nonce, ciphertext with its tag, base64url. */
@Serializable
data class AccountVault(val n: String, val c: String)

/** What a password gives: the proof the server compares ([authKey]) and the key that never leaves the device ([wrapKey]). */
class PasswordKeys(val authKey: ByteArray, val wrapKey: ByteArray)

/** What a recovery code gives, with the account's salt: its proof and the key of the recovery vault. */
class RecoveryKeys(val recAuth: ByteArray, val recWrap: ByteArray)

/**
 * The account's P-256 key pair: the private scalar [d] (32 bytes, a secret: sealed at rest, never logged) and the public
 * point [pub] (65 bytes, uncompressed), which is always computed from [d] here, never taken from the server.
 */
class AccountKey internal constructor(val d: ByteArray, val pub: ByteArray) {
    /** The JCA key for ECDH. */
    val private: PrivateKey by lazy { SyncCrypto.privateKey(d) }

    /** The private key as PKCS#8, in the layout WebCrypto exports (with the public key inside): what a vault holds. */
    fun pkcs8(): ByteArray = AccountCrypto.pkcs8Of(d, pub)
}

/** A space key read from the account's key envelope: K of [epoch] and the devices it went to. */
class AccountSpaceKey(val k: ByteArray, val epoch: Int, val members: List<String>)

/**
 * What a device does with an account's secrets (MP3APK `infra/sync-worker/README.md` "Accounts"; the working reference is
 * that Worker's `scripts/account-crypto.mjs`, the vectors `test/fixtures/account-vectors.json`, copied byte for byte to
 * `src/test/resources/sync/account-vectors.json`). The server stores and compares what these functions send; it runs none of it.
 *
 * ```
 * root     = Argon2id(password, salt (16 bytes), m KiB, t, p, 32 bytes)
 * authKey  = HKDF-SHA256(root, salt = "", info = "stash-account v1 auth", 32)      sent at sign-in
 * wrapKey  = HKDF-SHA256(root, salt = "", info = "stash-account v1 wrap", 32)      never leaves the device
 * recRoot  = the recovery code's 15 bytes (24 base32 characters)
 * recAuth  = HKDF-SHA256(recRoot, salt = the account's salt, info = "stash-account v1 recovery auth", 32)
 * recWrap  = HKDF-SHA256(recRoot, salt = the account's salt, info = "stash-account v1 recovery wrap", 32)
 * vault    = { n, c }: AES-256-GCM(wrapKey | recWrap, the private key's PKCS#8, AAD = "stash-account/1|<name>|vault|pw" or "…|rc")
 * ```
 *
 * The password's bytes are the UTF-8 of its Unicode NFC form. The account's key envelope is the `stash-key` envelope a device
 * gets (sync-v1 §3.5), sealed to the account's public key at place `key:acct`; its proof is the reference's `accountProof`
 * (below), since a device that just signed in holds no earlier space key to check a rotation proof with.
 *
 * Pure JVM: the JCA for AES-GCM, HKDF, ECDH and PKCS#8, Bouncy Castle's lightweight API for the public point, and
 * [Argon2id] behind its interface.
 */
object AccountCrypto {
    const val ALG = "argon2id"
    const val INFO_AUTH = "stash-account v1 auth"
    const val INFO_WRAP = "stash-account v1 wrap"
    const val INFO_RECOVERY_AUTH = "stash-account v1 recovery auth"
    const val INFO_RECOVERY_WRAP = "stash-account v1 recovery wrap"
    const val INFO_ENVELOPE = "stash-account v1 envelope"

    /** The account's place among a space's key envelopes (`envelopes.acct`, place `key:acct`). */
    const val ACCOUNT_ID = "acct"

    /** Which vault: under the password's key, or under the recovery code's. */
    const val VAULT_PASSWORD = "pw"
    const val VAULT_RECOVERY = "rc"

    /** What the server accepts (README "What a device derives"): a device runs whatever `start` answers inside these. */
    const val M_MIN_KIB = 32 * 1024
    const val M_MAX_KIB = 256 * 1024
    const val T_MIN = 2
    const val T_MAX = 10
    const val P_MIN = 1
    const val P_MAX = 4
    const val SALT_BYTES = 16
    const val ROOT_BYTES = 32

    /**
     * The parameters of an account made on this phone: 64 MiB, 3 passes, 1 lane (the spec's default). The plan's fallback
     * for a phone where that takes much over 3 seconds is 32 MiB and 4 passes: the owner's timing run on the Pixel 5
     * (`Argon2idTimingTest`) decides, and this is the one line to change.
     */
    const val NEW_M_KIB = 65536
    const val NEW_T = 3
    const val NEW_P = 1

    /** A recovery code: 15 random bytes, shown as 24 base32 characters in 6 groups of 4. */
    const val RECOVERY_BYTES = 15
    const val RECOVERY_CHARS = 24
    private const val BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    private fun utf8(s: String) = s.toByteArray(Charsets.UTF_8)
    private fun bad(what: String): Nothing = throw SyncCryptoException(what)

    // -------------------------------------------------------------------------------------------- the password

    /** The password as bytes: UTF-8 of its NFC form, so one password typed on two keyboards is one password. */
    fun passwordBytes(password: String): ByteArray = utf8(Normalizer.normalize(password, Normalizer.Form.NFC))

    /** Fresh parameters for a new account or a new password with no recovery code to keep the salt for. */
    fun newKdf(): AccountKdf = AccountKdf(ALG, NEW_M_KIB, NEW_T, NEW_P, Base64Url.encode(SyncCrypto.randomBytes(SALT_BYTES)))

    /** The 16 bytes of [kdf]'s salt; refuses parameters outside what the server allows (a hostile answer can't ask for 4 GiB). */
    fun checkedSalt(kdf: AccountKdf): ByteArray {
        if (kdf.alg != ALG) bad("unknown kdf")
        if (kdf.m !in M_MIN_KIB..M_MAX_KIB || kdf.t !in T_MIN..T_MAX || kdf.p !in P_MIN..P_MAX) bad("kdf out of range")
        val salt = try {
            Base64Url.decode(kdf.salt)
        } catch (e: IllegalArgumentException) {
            bad("bad salt")
        }
        if (salt.size != SALT_BYTES) bad("bad salt")
        return salt
    }

    /**
     * `authKey` and `wrapKey` from a password and the account's parameters. Runs Argon2id (seconds, and `kdf.m` KiB of
     * memory): call it off the main thread. The root never leaves this function.
     */
    fun derivePassword(password: String, kdf: AccountKdf, argon2: Argon2id): PasswordKeys {
        val salt = checkedSalt(kdf)
        val root = argon2.hash(passwordBytes(password), salt, kdf.m, kdf.t, kdf.p, ROOT_BYTES)
        try {
            return PasswordKeys(
                authKey = SyncCrypto.hkdf(root, ByteArray(0), utf8(INFO_AUTH)),
                wrapKey = SyncCrypto.hkdf(root, ByteArray(0), utf8(INFO_WRAP)),
            )
        } finally {
            root.fill(0)
        }
    }

    /** What the server keeps of a proof: base64url(SHA-256(proof)). Here for the vectors; the phone never needs it. */
    fun proofHash(proof: ByteArray): String = Base64Url.encode(SyncCrypto.sha256(proof))

    // -------------------------------------------------------------------------------------------- the recovery code

    /** 15 bytes as 24 base32 characters (RFC 4648, A–Z 2–7, no padding: 120 bits fill 24 characters exactly). */
    fun recoveryCode(bytes: ByteArray): String {
        require(bytes.size == RECOVERY_BYTES) { "a recovery code is 15 bytes" }
        val sb = StringBuilder(RECOVERY_CHARS)
        var buffer = 0
        var bits = 0
        for (b in bytes) {
            buffer = (buffer shl 8) or (b.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                sb.append(BASE32[(buffer shr (bits - 5)) and 31])
                bits -= 5
            }
            buffer = buffer and ((1 shl bits) - 1)
        }
        return sb.toString()
    }

    /** A new recovery code, made on this device. */
    fun newRecoveryCode(): String = recoveryCode(SyncCrypto.randomBytes(RECOVERY_BYTES))

    /** A code as typed, cleaned: upper case, spaces and dashes dropped. Null when what is left isn't 24 base32 characters. */
    fun cleanRecoveryCode(typed: String): String? {
        val clean = typed.uppercase().filterNot { it.isWhitespace() || it == '-' }
        return clean.takeIf { it.length == RECOVERY_CHARS && it.all { c -> c in BASE32 } }
    }

    /** The 15 bytes of a recovery code as typed: case, spaces and dashes don't matter; anything else is refused. */
    fun recoveryBytes(typed: String): ByteArray {
        val clean = cleanRecoveryCode(typed) ?: bad("not a recovery code")
        val out = ByteArray(RECOVERY_BYTES)
        var buffer = 0
        var bits = 0
        var i = 0
        for (c in clean) {
            buffer = (buffer shl 5) or BASE32.indexOf(c)
            bits += 5
            if (bits >= 8) {
                out[i++] = ((buffer shr (bits - 8)) and 0xff).toByte()
                bits -= 8
                buffer = buffer and ((1 shl bits) - 1)
            }
        }
        return out
    }

    /** A code in the 6 groups of 4 it is shown in. */
    fun recoveryGroups(code: String): List<String> = code.chunked(4)

    /** A code as it is copied and saved: `XXXX-XXXX-XXXX-XXXX-XXXX-XXXX`. */
    fun recoveryText(code: String): String = recoveryGroups(code).joinToString("-")

    /** `recAuth` and `recWrap` from a recovery code as typed and the account's salt (base64url, as in `kdf.salt`). */
    fun deriveRecovery(typed: String, salt: String): RecoveryKeys {
        val root = recoveryBytes(typed)
        val saltBytes = try {
            Base64Url.decode(salt)
        } catch (e: IllegalArgumentException) {
            bad("bad salt")
        }
        if (saltBytes.size != SALT_BYTES) bad("bad salt")
        return RecoveryKeys(
            recAuth = SyncCrypto.hkdf(root, saltBytes, utf8(INFO_RECOVERY_AUTH)),
            recWrap = SyncCrypto.hkdf(root, saltBytes, utf8(INFO_RECOVERY_WRAP)),
        )
    }

    // -------------------------------------------------------------------------------------------- the vaults

    /** `stash-account/1|<name>|vault|pw` or `…|rc`: a vault opens only for its own account and its own kind. */
    fun vaultAad(name: String, which: String) = "stash-account/1|$name|vault|$which"

    /** Seals the account's private key (PKCS#8) under [key] ([PasswordKeys.wrapKey] or [RecoveryKeys.recWrap]). */
    fun sealVault(key: ByteArray, pkcs8: ByteArray, name: String, which: String): AccountVault =
        sealVaultWithNonce(key, pkcs8, name, which, SyncCrypto.randomBytes(SyncCrypto.NONCE_BYTES))

    /** [sealVault] with a given nonce: for the vectors only (a nonce must never repeat under one key). */
    internal fun sealVaultWithNonce(key: ByteArray, pkcs8: ByteArray, name: String, which: String, nonce: ByteArray): AccountVault =
        AccountVault(Base64Url.encode(nonce), Base64Url.encode(SyncCrypto.aesSeal(key, nonce, vaultAad(name, which), pkcs8)))

    /** The PKCS#8 bytes of a vault. Throws [SyncCryptoException] when the key, the name or the kind of vault is another. */
    fun openVault(key: ByteArray, vault: AccountVault, name: String, which: String): ByteArray {
        val nonce = SyncCrypto.b64(vault.n)
        return SyncCrypto.aesOpen(key, nonce, vaultAad(name, which), SyncCrypto.b64(vault.c))
    }

    // -------------------------------------------------------------------------------------------- the account's key pair

    private val p256 by lazy { CustomNamedCurves.getByName("secp256r1") }

    /** DER of a P-256 PKCS#8 private key up to the 32-byte scalar, and between it and the 65-byte public point (RFC 5915). */
    private val PKCS8_HEAD = byteArrayOf(
        0x30, 0x81.toByte(), 0x87.toByte(), 0x02, 0x01, 0x00, 0x30, 0x13, 0x06, 0x07, 0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x02,
        0x01, 0x06, 0x08, 0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x03, 0x01, 0x07, 0x04, 0x6d, 0x30, 0x6b, 0x02,
        0x01, 0x01, 0x04, 0x20,
    )
    private val PKCS8_MID = byteArrayOf(0xa1.toByte(), 0x44, 0x03, 0x42, 0x00)

    /** A new account key pair. */
    fun newAccountKey(): AccountKey {
        val n = p256.n
        while (true) {
            val d = BigInteger(1, SyncCrypto.randomBytes(32))
            if (d.signum() > 0 && d < n) return accountKeyFromScalar(unsigned32(d))
        }
    }

    /** The key pair of a 32-byte private scalar; the public point is `d·G`, computed here. */
    fun accountKeyFromScalar(d: ByteArray): AccountKey {
        if (d.size != 32) bad("account key: 32 bytes")
        val s = BigInteger(1, d)
        if (s.signum() <= 0 || s >= p256.n) bad("account key: out of range")
        val q = FixedPointCombMultiplier().multiply(p256.g, s).normalize()
        return AccountKey(d.copyOf(), q.getEncoded(false))
    }

    /**
     * The key pair inside an opened vault. The public half is computed from the private one, never taken from the server
     * (nor from the copy a PKCS#8 may carry).
     */
    fun accountKeyFromPkcs8(pkcs8: ByteArray): AccountKey {
        val key = try {
            KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(pkcs8)) as? ECPrivateKey
        } catch (e: GeneralSecurityException) {
            null
        } ?: bad("account key: not a P-256 key")
        if (key.params.order != p256.n) bad("account key: not a P-256 key")
        return accountKeyFromScalar(unsigned32(key.s))
    }

    /** PKCS#8 of a P-256 private key with its public key inside: byte for byte what WebCrypto and Node export. */
    internal fun pkcs8Of(d: ByteArray, pub: ByteArray): ByteArray {
        require(d.size == 32 && pub.size == 65)
        return PKCS8_HEAD + d + PKCS8_MID + pub
    }

    private fun unsigned32(n: BigInteger): ByteArray {
        val b = n.toByteArray()
        return when {
            b.size == 32 -> b
            b.size > 32 -> b.copyOfRange(b.size - 32, b.size)
            else -> ByteArray(32 - b.size) + b
        }
    }

    // -------------------------------------------------------------------------------------------- the account's key envelope

    /**
     * The proof inside the account's `stash-key` (the reference's `accountProof`): HMAC-SHA256 under
     * `HKDF(ECDH(account key, its own public key), salt = spaceId, info = "stash-account v1 envelope|<epoch>")` over
     * `<spaceId>|<epoch>|acct|<k>|<members>`. Only a holder of the account's private key can compute it, so the server,
     * which knows the public key, can't hand a device that signs in a key of its own choosing.
     */
    fun accountProof(account: AccountKey, spaceId: String, epoch: Int, k: ByteArray, members: List<String>): ByteArray {
        val key = SyncCrypto.hkdf(SyncCrypto.ecdh(account.private, account.pub), utf8(spaceId), utf8("$INFO_ENVELOPE|$epoch"))
        return SyncCrypto.hmac(key, utf8(SyncKeys.proofInput(spaceId, epoch, ACCOUNT_ID, k, members)))
    }

    /**
     * The space key [k] of [epoch] sealed to the account: the same key envelope a device gets (sync-v1 §3.5: an ephemeral
     * P-256 key in `p`, HKDF with the key-envelope info, AES-GCM at place `key:acct`), with [accountProof] as its proof.
     * [members] are the devices that hold [k] (the account is not among them).
     */
    fun sealSpaceKey(k: ByteArray, spaceId: String, epoch: Int, members: Collection<String>, account: AccountKey): SyncEnvelope =
        sealSpaceKeyWith(k, spaceId, epoch, members, account, SyncCrypto.newKeyPair(), SyncCrypto.randomBytes(SyncCrypto.NONCE_BYTES))

    /** [sealSpaceKey] with a given ephemeral key and nonce: for tests only. */
    internal fun sealSpaceKeyWith(
        k: ByteArray,
        spaceId: String,
        epoch: Int,
        members: Collection<String>,
        account: AccountKey,
        eph: KeyPair,
        nonce: ByteArray,
    ): SyncEnvelope {
        if (k.size != SyncCrypto.KEY_BYTES || epoch < 1) bad("bad space key")
        val sorted = members.toSortedSet().toList()
        val proof = accountProof(account, spaceId, epoch, k, sorted)
        val ephPub = SyncCrypto.rawPublicKey(eph.public as ECPublicKey)
        val key = SyncCrypto.hkdf(
            SyncCrypto.ecdh(eph.private, account.pub),
            utf8(spaceId),
            utf8(SyncKeys.keyInfo(spaceId, epoch, ACCOUNT_ID, ephPub, account.pub)),
        )
        val doc = buildJsonObject {
            put("kind", "stash-key")
            put("v", 1)
            put("epoch", epoch)
            put("k", Base64Url.encode(k))
            putJsonArray("members") { sorted.forEach { add(JsonPrimitive(it)) } }
            put("proof", Base64Url.encode(proof))
        }
        return SyncCrypto.sealWithNonce(key, spaceId, epoch, SyncCrypto.Place.key(ACCOUNT_ID), doc.toString(), nonce)
            .copy(p = Base64Url.encode(ephPub))
    }

    /**
     * Opens the account's key envelope with the account's private key: the space key of the envelope's own epoch. Refused
     * unless the document is a `stash-key` of that epoch with a 32-byte key and a proof that verifies ([accountProof]).
     */
    fun openSpaceKey(env: SyncEnvelope, spaceId: String, account: AccountKey): AccountSpaceKey {
        if (env.e < 1) bad("bad envelope")
        val ephPub = SyncCrypto.b64(env.p ?: bad("bad envelope"))
        val key = SyncCrypto.hkdf(
            SyncCrypto.ecdh(account.private, ephPub),
            utf8(spaceId),
            utf8(SyncKeys.keyInfo(spaceId, env.e, ACCOUNT_ID, ephPub, account.pub)),
        )
        val text = SyncCrypto.open(key, spaceId, SyncCrypto.Place.key(ACCOUNT_ID), env, MAX_KEY_DOC)
        val d = try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (e: IllegalArgumentException) {
            null
        } ?: bad("bad key document")
        fun str(name: String) = (d[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
        fun int(name: String) = (d[name] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
        if (str("kind") != "stash-key" || int("v") != 1L || int("epoch") != env.e.toLong()) bad("bad key document")
        val members = (d["members"] as? JsonArray)?.map { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content ?: bad("bad key document") }
            ?: bad("bad key document")
        val k = SyncCrypto.b64(str("k") ?: bad("bad key document"))
        if (k.size != SyncCrypto.KEY_BYTES) bad("bad key document")
        val want = accountProof(account, spaceId, env.e, k, members)
        if (!SyncCrypto.sameBytes(want, SyncCrypto.b64(str("proof") ?: bad("bad key document")))) bad("bad proof")
        return AccountSpaceKey(k, env.e, members)
    }

    /** A key document is a few hundred bytes; a reader refuses one that inflates past this. */
    private const val MAX_KEY_DOC = 64 * 1024
}
