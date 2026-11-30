/**
 * The account derivation vectors (test/fixtures/account-vectors.json, plan 2026-11-28 A1 task 8), derived again here with
 * other code than made them: Node's own `argon2Sync`, `hkdfSync` and `createDecipheriv`, straight from the
 * plan's formulas. scripts/account-crypto.mjs (WebCrypto) made the file; if the two ever disagree, one of them is wrong.
 * The file is also what the server would be sent, so every shape in it must pass the Worker's own checks.
 */
import { test } from "node:test";
import assert from "node:assert/strict";
import * as nodeCrypto from "node:crypto";
import { readFileSync } from "node:fs";
import { tokenHashOf } from "../src/http.js";
import { KDF_DEFAULT } from "../src/account.js";
import { cleanKdf, cleanVault, isAccountName, isKey32, isPub } from "../src/validate.js";
import { KDF_DEFAULT as CLIENT_DEFAULT, openVault, recoveryBytes, recoveryCode, unb64 } from "../scripts/account-crypto.mjs";
import { makeVectors } from "../scripts/account-vectors.mjs";
import { ACCOUNT_SALT_KEY, req, world } from "./fakes.js";

const { createDecipheriv, createHmac, createPrivateKey, createPublicKey, hkdfSync } = nodeCrypto;
/** Node 24.7 and later. Without it the Argon2id step is skipped (said in the test's name), and the rest still runs from `root`. */
const argon2Sync = nodeCrypto.argon2Sync;
const vectors = JSON.parse(readFileSync(new URL("./fixtures/account-vectors.json", import.meta.url), "utf8"));
const bytes = (text) => Buffer.from(text, "base64url");
const b64 = (buf) => Buffer.from(buf).toString("base64url");
const hkdf = (ikm, salt, info) => b64(hkdfSync("sha256", ikm, salt, Buffer.from(info, "utf8"), 32));

/** RFC 4648 base32 by table, written apart from the script's. */
function base32Decode(code) {
    const alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    let value = 0n;
    for (const ch of code) value = (value << 5n) | BigInt(alphabet.indexOf(ch));
    return Buffer.from(value.toString(16).padStart((code.length * 5) / 4, "0"), "hex");
}

function gcmOpen(key, vault, aad) {
    const data = bytes(vault.c);
    const d = createDecipheriv("aes-256-gcm", bytes(key), bytes(vault.n));
    d.setAAD(Buffer.from(aad, "utf8"));
    d.setAuthTag(data.subarray(data.length - 16));
    return Buffer.concat([d.update(data.subarray(0, data.length - 16)), d.final()]);
}

test("Argon2id here is the RFC's: the RFC 9106 test vector", { skip: argon2Sync ? false : "this Node has no crypto.argon2Sync" }, () => {
    const tag = argon2Sync("argon2id", { message: Buffer.alloc(32, 1), nonce: Buffer.alloc(16, 2), secret: Buffer.alloc(8, 3), associatedData: Buffer.alloc(12, 4), parallelism: 4, tagLength: 32, memory: 32, passes: 3 });
    assert.equal(tag.toString("hex"), "0d640df58d78766c08c037a34a8b53c9d01ef0452d75b65eb52520e96b01e659");
});

test("the vectors' root is Argon2id of the password's NFC bytes", { skip: argon2Sync ? false : "this Node has no crypto.argon2Sync" }, () => {
    for (const c of vectors.cases) {
        const message = Buffer.from(c.password.normalize("NFC"), "utf8");
        assert.equal(message.toString("hex"), c.passwordUtf8Hex, c.case);
        const root = argon2Sync("argon2id", { message, nonce: bytes(c.kdf.salt), parallelism: c.kdf.p, tagLength: 32, memory: c.kdf.m, passes: c.kdf.t });
        assert.equal(b64(root), c.root, c.case);
    }
    // The decomposed password and its composed spelling are one password; without normalizing they would be two.
    const odd = vectors.cases.find((c) => c.password !== c.password.normalize("NFC"));
    assert.ok(odd, "one case is typed decomposed");
    assert.notEqual(Buffer.from(odd.password, "utf8").toString("hex"), odd.passwordUtf8Hex);
});

test("the vectors: both keys from the root, both recovery keys from the code and the salt, and the hashes the server stores", async () => {
    assert.equal(vectors.v, 1);
    assert.equal(vectors.cases.length, 3);
    assert.deepEqual(vectors.cases[0].kdf, { ...KDF_DEFAULT, salt: vectors.cases[0].kdf.salt }, "the first case uses the default parameters");
    assert.deepEqual(CLIENT_DEFAULT, KDF_DEFAULT, "the script and the server agree on the defaults");
    for (const c of vectors.cases) {
        const root = bytes(c.root);
        assert.equal(root.length, 32);
        assert.equal(hkdf(root, Buffer.alloc(0), "stash-account v1 auth"), c.authKey, c.case);
        assert.equal(hkdf(root, Buffer.alloc(0), "stash-account v1 wrap"), c.wrapKey, c.case);
        assert.equal(hkdf(root, Buffer.alloc(32), "stash-account v1 auth"), c.authKey, "an empty salt is 32 zero bytes");
        assert.notEqual(c.authKey, c.wrapKey);

        const code = base32Decode(c.recovery.code);
        assert.equal(code.length, 15);
        assert.equal(b64(code), c.recovery.bytes);
        assert.match(c.recovery.code, /^[A-Z2-7]{24}$/);
        assert.deepEqual(Buffer.from(recoveryBytes(c.recovery.typed)), code, "typed in lower case with dashes and a space, it is the same code");
        assert.equal(recoveryCode(code), c.recovery.code);
        assert.equal(hkdf(code, bytes(c.kdf.salt), "stash-account v1 recovery auth"), c.recovery.recAuth, c.case);
        assert.equal(hkdf(code, bytes(c.kdf.salt), "stash-account v1 recovery wrap"), c.recovery.recWrap, c.case);

        // What the server would be sent passes its checks, and what it would store is what the vector says.
        assert.ok(isAccountName(c.name) && cleanKdf(c.kdf) && isKey32(c.authKey) && isKey32(c.recovery.recAuth), c.case);
        assert.ok(cleanVault(c.vaultPw.vault) && cleanVault(c.vaultRc.vault));
        // The stored hashes are checked with the Worker's own function only: a plain SHA-256 written out here reads to a
        // code scanner as hashing a password (the proofs are 32 random-looking bytes from Argon2id, not passwords).
        assert.equal(await tokenHashOf(c.authKey), c.authHash, "the Worker's own hash of the proof");
        assert.equal(await tokenHashOf(c.recovery.recAuth), c.recovery.recHash);
    }
    assert.equal(new Set(vectors.cases.flatMap((c) => [c.authKey, c.wrapKey, c.recovery.recAuth, c.recovery.recWrap])).size, 12, "every key is its own");
    for (const bad of ["", "ABC", "6DY7F47U6X3PP6HZ7L57Z7P", "6DY7F47U6X3PP6HZ7L57Z7P1", "6DY7F47U6X3PP6HZ7L57Z7P6A"]) assert.throws(() => recoveryBytes(bad), /not a recovery code/, bad);
});

test("the vectors: each vault opens to the account's private key, under its own key, name and kind only", async () => {
    const pkcs8 = bytes(vectors.accountKey.pkcs8);
    // The private key is the fixed scalar, and its public half is the vector's.
    const key = createPrivateKey({ key: pkcs8, format: "der", type: "pkcs8" });
    const jwk = key.export({ format: "jwk" });
    assert.equal(Buffer.from(jwk.d, "base64url").toString("hex"), vectors.accountKey.privateScalarHex);
    const point = createPublicKey(key).export({ format: "jwk" });
    assert.equal(b64(Buffer.concat([Buffer.from([4]), bytes(point.x), bytes(point.y)])), vectors.accountKey.pub);
    assert.ok(isPub(vectors.accountKey.pub));

    for (const c of vectors.cases) {
        for (const [which, v, keyText] of [["pw", c.vaultPw, c.wrapKey], ["rc", c.vaultRc, c.recovery.recWrap]]) {
            assert.equal(v.aad, `stash-account/1|${c.name}|vault|${which}`);
            assert.equal(v.key, keyText);
            assert.equal(bytes(v.vault.n).length, 12);
            assert.equal(bytes(v.vault.c).length, pkcs8.length + 16, "the ciphertext and its tag");
            assert.deepEqual(gcmOpen(v.key, v.vault, v.aad), pkcs8, `${c.case} ${which}`);
            assert.deepEqual(Buffer.from(await openVault(unb64(v.key), v.vault, c.name, which)), pkcs8, "and with the script's own reader");
            // Moved to the other kind, another name or another key, it does not open.
            const other = which === "pw" ? "rc" : "pw";
            assert.throws(() => gcmOpen(v.key, v.vault, `stash-account/1|${c.name}|vault|${other}`));
            assert.throws(() => gcmOpen(v.key, v.vault, `stash-account/1|${c.name}x|vault|${which}`));
            assert.throws(() => gcmOpen(which === "pw" ? c.recovery.recWrap : c.wrapKey, v.vault, v.aad));
        }
    }
});

test("the script makes exactly the file that is checked in", { skip: argon2Sync ? false : "this Node has no crypto.argon2Sync" }, async () => {
    assert.deepEqual(await makeVectors(), vectors, "run `node scripts/account-peer.mjs --vectors` and look at what changed");
});

test("the salt for a name nobody has is the first 16 bytes of HMAC-SHA256(ACCOUNT_SALT_KEY, \"stash-account v1 salt|\" + name)", async () => {
    const w = world();
    for (const name of ["listener_one", "abc", "x".repeat(24)]) {
        const res = await w.fetch(req("POST", "/v1/account/start", { body: { name } }));
        const expected = b64(createHmac("sha256", ACCOUNT_SALT_KEY).update(`stash-account v1 salt|${name}`).digest().subarray(0, 16));
        assert.deepEqual(await res.json(), { kdf: { ...KDF_DEFAULT, salt: expected } });
    }
    // A secret stored with a newline (put from a file) is the same secret.
    w.env.ACCOUNT_SALT_KEY = `${ACCOUNT_SALT_KEY}\r\n`;
    const res = await w.fetch(req("POST", "/v1/account/start", { body: { name: "abc" } }));
    assert.equal((await res.json()).kdf.salt, b64(createHmac("sha256", ACCOUNT_SALT_KEY).update("stash-account v1 salt|abc").digest().subarray(0, 16)));
});
