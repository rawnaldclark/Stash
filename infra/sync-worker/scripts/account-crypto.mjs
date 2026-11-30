/**
 * What a client does with an account's secrets (plan 2026-11-28 A1 "What the client derives"), for scripts/account-peer.mjs
 * and for the cross-client vectors. The Worker runs none of this: it stores and compares what these functions send.
 *
 *   root     = Argon2id(password, salt (16 bytes), m KiB, t, p, 32 bytes)
 *   authKey  = HKDF-SHA256(root, salt = "", info = "stash-account v1 auth", 32)      sent to the server at sign-in
 *   wrapKey  = HKDF-SHA256(root, salt = "", info = "stash-account v1 wrap", 32)      never leaves the device
 *   recRoot  = the recovery code's 15 bytes (24 base32 characters)
 *   recAuth  = HKDF-SHA256(recRoot, salt = the account's salt, info = "stash-account v1 recovery auth", 32)
 *   recWrap  = HKDF-SHA256(recRoot, salt = the account's salt, info = "stash-account v1 recovery wrap", 32)
 *   vault    = { n, c }: AES-256-GCM(wrapKey | recWrap, the account's P-256 private key (PKCS#8),
 *              AAD = "stash-account/1|<name>|vault|pw" or "…|vault|rc")
 *
 * The space's own crypto (the data key, envelopes, key envelopes) is sync-v1's (stash-player docs/sync-v1.md §3), written
 * here just far enough for the script to seal and open what a phone and a browser would.
 *
 * Two points the plan leaves open, decided here so the vectors have one answer (both are for phase A2 to confirm):
 * - The password's bytes are its UTF-8 after Unicode NFC, so the same password typed on two keyboards is one password.
 * - A `stash-key` sealed to the account carries a proof a device that just signed in can check (see accountProof).
 *
 * Argon2id is Node's own (`crypto.argon2Sync`, Node 24.7 and later): no dependency.
 */
import { argon2Sync, webcrypto } from "node:crypto";
import { gunzipSync, gzipSync } from "node:zlib";

const subtle = webcrypto.subtle;
const utf8 = (s) => new TextEncoder().encode(s);

export const b64 = (bytes) => Buffer.from(bytes).toString("base64url");
export const unb64 = (text) => new Uint8Array(Buffer.from(text, "base64url"));
export const random = (n) => webcrypto.getRandomValues(new Uint8Array(n));

export const INFO = {
    auth: "stash-account v1 auth",
    wrap: "stash-account v1 wrap",
    recoveryAuth: "stash-account v1 recovery auth",
    recoveryWrap: "stash-account v1 recovery wrap",
};
/** The default parameters (64 MiB, 3 passes, 1 lane); the salt is each account's own 16 random bytes. */
export const KDF_DEFAULT = { alg: "argon2id", m: 65536, t: 3, p: 1 };
export const vaultAad = (name, which) => `stash-account/1|${name}|vault|${which}`;

// ---------------------------------------------------------------- primitives

/** HKDF-SHA256 (RFC 5869). An empty salt is 32 zero bytes, as the RFC says. */
export async function hkdf(ikm, salt, info, bytes = 32) {
    const key = await subtle.importKey("raw", ikm, "HKDF", false, ["deriveBits"]);
    return new Uint8Array(await subtle.deriveBits({ name: "HKDF", hash: "SHA-256", salt, info: utf8(info) }, key, bytes * 8));
}

async function hmac(keyBytes, text) {
    const key = await subtle.importKey("raw", keyBytes, { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
    return new Uint8Array(await subtle.sign("HMAC", key, utf8(text)));
}

export const sha256 = async (bytes) => new Uint8Array(await subtle.digest("SHA-256", bytes));

async function aesGcm(mode, keyBytes, nonce, aad, data) {
    const key = await subtle.importKey("raw", keyBytes, "AES-GCM", false, [mode]);
    return new Uint8Array(await subtle[mode]({ name: "AES-GCM", iv: nonce, additionalData: utf8(aad), tagLength: 128 }, key, data));
}

/** The password as bytes: UTF-8 of its NFC form. */
export const passwordBytes = (password) => utf8(password.normalize("NFC"));

// ---------------------------------------------------------------- the account's keys

/** Argon2id over the password: the 32-byte root. `kdf` is `{ alg: "argon2id", m, t, p, salt }` as the server answers it. */
export function argon2id(password, kdf) {
    if (kdf.alg !== "argon2id") throw new Error("unknown kdf");
    return new Uint8Array(argon2Sync("argon2id", { message: passwordBytes(password), nonce: unb64(kdf.salt), parallelism: kdf.p, tagLength: 32, memory: kdf.m, passes: kdf.t }));
}

/** `{ root, authKey, wrapKey }` from a password and the account's parameters. */
export async function derivePassword(password, kdf) {
    const root = argon2id(password, kdf);
    return { root, authKey: await hkdf(root, new Uint8Array(0), INFO.auth), wrapKey: await hkdf(root, new Uint8Array(0), INFO.wrap) };
}

const BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";

/** 15 bytes as 24 base32 characters (RFC 4648, no padding: 120 bits fill 24 characters exactly). */
export function recoveryCode(bytes) {
    if (bytes.length !== 15) throw new Error("a recovery code is 15 bytes");
    let bits = "";
    for (const b of bytes) bits += b.toString(2).padStart(8, "0");
    return bits.match(/.{5}/g).map((five) => BASE32[parseInt(five, 2)]).join("");
}

/** The 15 bytes of a recovery code as typed: case, spaces and dashes don't matter; anything else is refused. */
export function recoveryBytes(code) {
    const clean = code.toUpperCase().replace(/[\s-]/g, "");
    if (!/^[A-Z2-7]{24}$/.test(clean)) throw new Error("not a recovery code");
    const bits = [...clean].map((ch) => BASE32.indexOf(ch).toString(2).padStart(5, "0")).join("");
    return Uint8Array.from(bits.match(/.{8}/g), (byte) => parseInt(byte, 2));
}

/** `{ recRoot, recAuth, recWrap }` from a recovery code and the account's salt (base64url, as in `kdf.salt`). */
export async function deriveRecovery(code, salt) {
    const recRoot = recoveryBytes(code);
    return { recRoot, recAuth: await hkdf(recRoot, unb64(salt), INFO.recoveryAuth), recWrap: await hkdf(recRoot, unb64(salt), INFO.recoveryWrap) };
}

/** Seals the account's private key (PKCS#8 bytes) into a vault. `which`: "pw" under wrapKey, "rc" under recWrap. */
export async function sealVault(key, pkcs8, name, which, nonce = random(12)) {
    return { n: b64(nonce), c: b64(await aesGcm("encrypt", key, nonce, vaultAad(name, which), pkcs8)) };
}

/** Opens a vault: the PKCS#8 bytes. Throws when the key, the name or the kind of vault is another. */
export async function openVault(key, vault, name, which) {
    return aesGcm("decrypt", key, unb64(vault.n), vaultAad(name, which), unb64(vault.c));
}

/** A P-256 key pair: `{ privateKey (CryptoKey), pub (65 bytes, base64url), pkcs8 }`. */
export async function newKeyPair() {
    const pair = await subtle.generateKey({ name: "ECDH", namedCurve: "P-256" }, true, ["deriveBits"]);
    return { privateKey: pair.privateKey, pub: b64(new Uint8Array(await subtle.exportKey("raw", pair.publicKey))), pkcs8: new Uint8Array(await subtle.exportKey("pkcs8", pair.privateKey)) };
}

/** The key pair inside an opened vault: `{ privateKey, pub }`; the public half is computed from the private one, never taken from the server. */
export async function keyPairFromPkcs8(pkcs8) {
    const privateKey = await subtle.importKey("pkcs8", pkcs8, { name: "ECDH", namedCurve: "P-256" }, true, ["deriveBits"]);
    const jwk = await subtle.exportKey("jwk", privateKey);
    const pub = b64(Buffer.concat([Buffer.from([4]), Buffer.from(jwk.x, "base64url"), Buffer.from(jwk.y, "base64url")]));
    return { privateKey, pub };
}

async function ecdh(privateKey, pub) {
    const publicKey = await subtle.importKey("raw", unb64(pub), { name: "ECDH", namedCurve: "P-256" }, false, []);
    return new Uint8Array(await subtle.deriveBits({ name: "ECDH", public: publicKey }, privateKey, 256));
}

// ---------------------------------------------------------------- sync-v1: the space's data and its key envelopes

/** sync-v1 §3.1: the data key of a space key `k`. */
export const dataKey = (k, spaceId) => hkdf(k, utf8(spaceId), "stash-sync v1 data");

const syncAad = (spaceId, e, place) => `stash-sync/1|${spaceId}|${e}|${place}`;

/** sync-v1 §3.2: an envelope `{ e, n, c }` of `gzip(JSON)` at `place`. */
export async function seal(key, spaceId, e, place, doc) {
    const nonce = random(12);
    return { e, n: b64(nonce), c: b64(await aesGcm("encrypt", key, nonce, syncAad(spaceId, e, place), gzipSync(Buffer.from(JSON.stringify(doc))))) };
}

/** Opens an envelope found at `place`: the document. Throws when it was sealed for another place, epoch, space or key. */
export async function open(key, spaceId, place, env) {
    return JSON.parse(gunzipSync(await aesGcm("decrypt", key, unb64(env.n), syncAad(spaceId, env.e, place), unb64(env.c))).toString("utf8"));
}

const keyInfo = (spaceId, epoch, id, ephPub, pub) => `stash-sync key v1|${spaceId}|${epoch}|${id}|${ephPub}|${pub}`;

/**
 * sync-v1 §3.5: a `stash-key` sealed to the public key `pub` of `id` (a device id, or `acct` for the account), with a fresh
 * ephemeral key in `p`. The account's envelope is this same envelope: only the recipient differs.
 */
export async function sealKey({ spaceId, epoch, id, pub, doc }) {
    const eph = await newKeyPair();
    const key = await hkdf(await ecdh(eph.privateKey, pub), utf8(spaceId), keyInfo(spaceId, epoch, id, eph.pub, pub));
    return { ...(await seal(key, spaceId, epoch, `key:${id}`, doc)), p: eph.pub };
}

/** Opens a key envelope with the recipient's private key: the `stash-key` document. */
export async function openKey({ spaceId, id, privateKey, pub, env }) {
    const key = await hkdf(await ecdh(privateKey, env.p), utf8(spaceId), keyInfo(spaceId, env.e, id, env.p, pub));
    const doc = await open(key, spaceId, `key:${id}`, env);
    if (doc.kind !== "stash-key" || doc.v !== 1 || doc.epoch !== env.e || unb64(doc.k).length !== 32) throw new Error("not a stash-key for this epoch");
    return doc;
}

const proofText = (spaceId, epoch, id, k, members) => `${spaceId}|${epoch}|${id}|${k}|${members.join(",")}`;
const sorted = (ids) => [...new Set(ids)].sort();

/** sync-v1 §3.5: a device's proof of a rotation, under the key of the epoch before. */
export async function rotationProof({ spaceId, epoch, id, k, members, previousK }) {
    const key = await hkdf(previousK, utf8(spaceId), `stash-sync rotate v1|${epoch - 1}`);
    return b64(await hmac(key, proofText(spaceId, epoch, id, k, members)));
}

/**
 * The proof in the account's own `stash-key`. A device that signs in holds no earlier space key, so the rotation proof of
 * sync-v1 means nothing to it, and at epoch 1 there is no earlier key at all. What it does hold, once it opened the vault, is
 * the account's private key, which every member device holds too. So the sealer signs with that: a key only a holder of the
 * account's private key can compute (ECDH of the account key with itself). Without it, anyone who knows the account's public
 * key, the server first of all, could hand a new device a key of its own choosing.
 *
 * NOT in the plan: proposed here for phase A2 to adopt or replace. The server neither sees nor checks it.
 */
export async function accountProof({ spaceId, epoch, k, members, account }) {
    const key = await hkdf(await ecdh(account.privateKey, account.pub), utf8(spaceId), `stash-account v1 envelope|${epoch}`);
    return b64(await hmac(key, proofText(spaceId, epoch, "acct", k, members)));
}

/** The `stash-key` document for `id`: the key `k` of `epoch`, who gets it, and the proof. */
export const stashKey = (epoch, k, members, proof) => ({ kind: "stash-key", v: 1, epoch, k: b64(k), members: sorted(members), proof });

/** A device's `stash-label` (sync-v1 §5.6). */
export const label = (device, name) => ({ kind: "stash-label", v: 1, name, type: device.type, deviceId: device.id, pub: device.pub });
