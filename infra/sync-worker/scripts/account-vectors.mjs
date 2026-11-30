/**
 * The cross-client vectors for an account's derivation (plan 2026-11-28 A1, task 8): fixed passwords, salts, parameters, a
 * fixed recovery code, a fixed account key and fixed nonces, and what each must give. `node scripts/account-peer.mjs
 * --vectors` writes them to test/fixtures/account-vectors.json; test/account-vectors.test.js derives every value again with
 * other code. Phase A2 pins the same file in the phone, the web player and the desktop.
 *
 * Nothing here is secret: the key and the passwords exist only in this file.
 */
import { createECDH, createPrivateKey } from "node:crypto";
import { b64, derivePassword, deriveRecovery, INFO, KDF_DEFAULT, passwordBytes, recoveryCode, sealVault, sha256, vaultAad } from "./account-crypto.mjs";

const bytes = (from, n) => Uint8Array.from({ length: n }, (_, i) => (from + i) & 0xff);
const hex = (b) => Buffer.from(b).toString("hex");

/** A P-256 key pair from a fixed private scalar: `{ pkcs8, pub }`, the PKCS#8 as Node writes it (with the public key inside). */
function fixedKeyPair(scalar) {
    const ecdh = createECDH("prime256v1");
    ecdh.setPrivateKey(Buffer.from(scalar));
    const point = ecdh.getPublicKey();
    const jwk = { kty: "EC", crv: "P-256", d: b64(scalar), x: b64(point.subarray(1, 33)), y: b64(point.subarray(33, 65)) };
    return { pkcs8: new Uint8Array(createPrivateKey({ key: jwk, format: "jwk" }).export({ type: "pkcs8", format: "der" })), pub: b64(point) };
}

const CASES = [
    { case: "the default parameters", name: "listener_one", password: "correct horse battery staple", kdf: { ...KDF_DEFAULT, salt: b64(bytes(0x00, 16)) }, code: bytes(0xf0, 15) },
    { case: "the fallback for a slow phone: 32 MiB, 4 passes", name: "listener_two", password: "a longer passphrase, with a comma", kdf: { alg: "argon2id", m: 32768, t: 4, p: 1, salt: b64(bytes(0x10, 16)) }, code: bytes(0x21, 15) },
    // "é" typed as e + a combining acute accent, and a character outside the basic plane: the bytes hashed are the NFC form's.
    { case: "a password outside ASCII, typed decomposed: hashed as NFC", name: "h0rer_3", password: "café \u{1F3B5} 2026", kdf: { ...KDF_DEFAULT, salt: b64(bytes(0xa0, 16)) }, code: bytes(0x00, 15) },
];

/** Every vector, computed with scripts/account-crypto.mjs. Deterministic: the same call always gives the same object. */
export async function makeVectors() {
    const account = fixedKeyPair(bytes(0x01, 32));
    const out = {
        comment: "Stash account derivation vectors (MP3APK docs/superpowers/plans/2026-11-28-accounts-a1-server.md). Made by `node scripts/account-peer.mjs --vectors`; never edit by hand. Bytes are base64url without padding unless a name ends in Hex. Nothing here is secret.",
        v: 1,
        rules: {
            password: "UTF-8 of the password's Unicode NFC form",
            root: "Argon2id(password, salt, m KiB, t passes, p lanes, 32 bytes), version 0x13, no secret, no associated data",
            authKey: `HKDF-SHA256(root, salt = empty, info = "${INFO.auth}", 32)`,
            wrapKey: `HKDF-SHA256(root, salt = empty, info = "${INFO.wrap}", 32)`,
            authHash: "base64url(SHA-256(authKey)): what the server stores",
            recoveryCode: "15 bytes as 24 characters of RFC 4648 base32 (A-Z 2-7); read without regard to case, spaces and dashes",
            recAuth: `HKDF-SHA256(the code's 15 bytes, salt = the account's salt, info = "${INFO.recoveryAuth}", 32)`,
            recWrap: `HKDF-SHA256(the code's 15 bytes, salt = the account's salt, info = "${INFO.recoveryWrap}", 32)`,
            vault: "AES-256-GCM(wrapKey or recWrap, the private key's PKCS#8, 12-byte nonce, AAD = UTF-8 of `aad`); c = ciphertext then the 16-byte tag",
        },
        accountKey: { privateScalarHex: hex(bytes(0x01, 32)), pkcs8: b64(account.pkcs8), pub: account.pub },
        cases: [],
    };
    for (const [i, c] of CASES.entries()) {
        const pw = await derivePassword(c.password, c.kdf);
        const code = recoveryCode(c.code);
        const typed = `${code.toLowerCase().match(/.{4}/g).join("-")} `;
        const rec = await deriveRecovery(typed, c.kdf.salt);
        const nonces = { pw: bytes(0x40 + 0x20 * i, 12), rc: bytes(0x50 + 0x20 * i, 12) };
        out.cases.push({
            case: c.case,
            name: c.name,
            password: c.password,
            passwordUtf8Hex: hex(passwordBytes(c.password)),
            kdf: c.kdf,
            root: b64(pw.root),
            authKey: b64(pw.authKey),
            wrapKey: b64(pw.wrapKey),
            authHash: b64(await sha256(pw.authKey)),
            recovery: {
                code,
                typed,
                bytes: b64(rec.recRoot),
                recAuth: b64(rec.recAuth),
                recWrap: b64(rec.recWrap),
                recHash: b64(await sha256(rec.recAuth)),
            },
            vaultPw: { aad: vaultAad(c.name, "pw"), key: b64(pw.wrapKey), vault: await sealVault(pw.wrapKey, account.pkcs8, c.name, "pw", nonces.pw) },
            vaultRc: { aad: vaultAad(c.name, "rc"), key: b64(rec.recWrap), vault: await sealVault(rec.recWrap, account.pkcs8, c.name, "rc", nonces.rc) },
        });
    }
    return out;
}
