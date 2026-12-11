/**
 * Shapes the server accepts. Everything a device stores is ciphertext the server can't read, so the checks are about
 * form and size only: ids are short base64url, public keys are uncompressed P-256 points, and every encrypted value is
 * rebuilt from its known fields (unknown ones are dropped) before it is stored.
 */
import { fromBase64url } from "./http.js";

const B64URL = /^[A-Za-z0-9_-]+$/;

/** Device, space and send ids: 8–64 base64url characters (spaces and pairs: 128 random bits, 22 characters, or more). */
export const isDeviceId = (v) => typeof v === "string" && /^[A-Za-z0-9_-]{8,64}$/.test(v);
export const isSendId = isDeviceId;
/**
 * A playlist cover's id (sync-v1 §12.1), exactly: `c_` + 16 random bytes as canonical base64url (22 characters, the last one's
 * four unused low bits zero, so one of `A Q g w`). Every cover route takes only this form.
 */
export const isCoverId = (v) => typeof v === "string" && /^c_[A-Za-z0-9_-]{21}[AQgw]$/.test(v);
export const isSpaceId = (v) => typeof v === "string" && /^[A-Za-z0-9_-]{22,64}$/.test(v);
/**
 * A space id a phone may create (sync-v1: `s_` + 16 random bytes in strict base64url). Stricter than isSpaceId, which only
 * routes: the server can't see the randomness, but it can insist on the full 128 bits.
 */
export function isNewSpaceId(v) {
    if (typeof v !== "string" || !/^s_[A-Za-z0-9_-]{22}$/.test(v)) return false;
    const b = fromBase64url(v.slice(2));
    return !!b && b.length === 16 && /[AQgw]$/.test(v); // 22 characters carry 132 bits: the last 4 must be zero
}
export const isPairId = (v) => typeof v === "string" && /^[A-Za-z0-9_-]{22}$/.test(v);
/** The device token's server-side form (sync-v1): base64url(SHA-256(the token's 32 bytes)), 43 characters. */
export const isTokenHash = (v) => typeof v === "string" && /^[A-Za-z0-9_-]{43}$/.test(v);
/**
 * `phone` (one a space), `web` (a browser, only through the player) and `desktop` (Stash on a computer, which calls directly and
 * pairs by itself). A browser and a desktop share the four places beside the phone, and both are what a phone remotes.
 */
export const DEVICE_TYPES = ["phone", "web", "desktop"];
/** A device a phone remotes and that says what it plays: a browser or a desktop. */
export const isPlayerType = (t) => t === "web" || t === "desktop";

/** A P-256 public key, uncompressed (65 bytes, 0x04 first), base64url. */
export function isPub(v) {
    if (typeof v !== "string" || v.length !== 87 || !B64URL.test(v)) return false;
    const b = fromBase64url(v);
    return !!b && b.length === 65 && b[0] === 4;
}

/** 12-byte AES-GCM nonce, base64url. */
const isNonce = (v) => typeof v === "string" && v.length === 16 && B64URL.test(v);

/**
 * An encrypted value as sync-v1 writes it: `{ e, n, c, p? }` (epoch, 12-byte nonce, ciphertext+tag, and on a key envelope
 * the sender's ephemeral public key), base64url. Pairing messages use epoch 0. `pub: true` requires `p` (key envelopes).
 * Returns the rebuilt value or null.
 */
export function cleanBox(v, maxC, { minEpoch = 0, pub = false } = {}) {
    if (!v || typeof v !== "object" || Array.isArray(v)) return null;
    const { e, n, c, p } = v;
    if (!isNonce(n) || typeof c !== "string" || c.length < 22 || c.length > maxC || !B64URL.test(c)) return null;
    if (!Number.isSafeInteger(e) || e < minEpoch || e > 2 ** 31) return null;
    if (p === undefined) return pub ? null : { e, n, c };
    return isPub(p) ? { e, n, c, p } : null;
}

/** An envelope of space data (log batches, slots, snapshot parts, sends): epoch 1 or more, no `p`. */
export function cleanEnv(v, maxC) {
    const b = cleanBox(v, maxC, { minEpoch: 1 });
    return b && { e: b.e, n: b.n, c: b.c };
}

/**
 * A sealed playlist cover (sync-v1 "Playlist covers"): `{ e: 0, n, c }`. Epoch 0 always: it is sealed under its own random key,
 * which travels only inside the mirror's encrypted documents, so a key change leaves it readable and the server never re-seals it.
 */
export function cleanCover(v) {
    const b = cleanBox(v, LIMITS.coverChars);
    return b && b.e === 0 && b.p === undefined ? { e: 0, n: b.n, c: b.c } : null;
}

/** A device as introduced at pairing: `{ id, tokenHash, pub, labelCt }`. */
export function cleanDevice(v, type) {
    if (!v || typeof v !== "object") return null;
    const labelCt = cleanBox(v.labelCt, LIMITS.labelChars);
    if (!isDeviceId(v.id) || !isTokenHash(v.tokenHash) || !isPub(v.pub) || !labelCt) return null;
    return { id: v.id, type, tokenHash: v.tokenHash, pub: v.pub, labelCt };
}

// ---------------------------------------------------------------- accounts (plan 2026-11-28 A1)

/**
 * The account's place among a space's key envelopes: every rotation of an account's space seals the new key to the account
 * under this id. Shorter than any device id (8 characters at least), so it can never be one.
 */
export const ACCOUNT_KEY_ID = "acct";

/** A Stash name: 3 to 24 of `a-z 0-9 _`, already lower-cased by the client. The server folds nothing: another spelling is refused. */
export const isAccountName = (v) => typeof v === "string" && /^[a-z0-9_]{3,24}$/.test(v);

/** Names nobody can take (they would read as Stash itself, or as a value a client printed by mistake). */
export const RESERVED_NAMES = new Set(["stash", "admin", "support", "official", "staff", "help", "moderator", "mod", "root", "system",
    "security", "null", "undefined", "me", "you"]);

/**
 * 32 bytes in base64url (43 characters): a password proof (`authKey`), a recovery proof (`recAuth`) or a join ticket. Like a
 * device token, it is hashed at the Worker and goes no further.
 */
export function isKey32(v) {
    if (typeof v !== "string" || !/^[A-Za-z0-9_-]{43}$/.test(v)) return false;
    return fromBase64url(v)?.length === 32;
}

/**
 * The bounds of the Argon2id parameters an account may carry. They travel with the account (so they can be raised later), and
 * every device that signs in runs them: too little memory makes a stolen hash cheap to guess, too much locks a phone out.
 */
export const KDF_BOUNDS = {
    /** Memory in KiB: 32 MiB (the fallback for the slowest phone) to 256 MiB. */
    m: [32 * 1024, 256 * 1024],
    /** Passes. */
    t: [2, 10],
    /** Lanes. */
    p: [1, 4],
    /** The salt's length in bytes. */
    saltBytes: 16,
};

const within = (v, [lo, hi]) => Number.isSafeInteger(v) && v >= lo && v <= hi;

/** A 16-byte salt in strict base64url (22 characters whose last 4 bits are zero, so it has one spelling). */
export function isSalt(v) {
    if (typeof v !== "string" || !/^[A-Za-z0-9_-]{21}[AQgw]$/.test(v)) return false;
    return fromBase64url(v)?.length === KDF_BOUNDS.saltBytes;
}

/** `{ alg: "argon2id", m, t, p, salt }` rebuilt from its known fields, or null. */
export function cleanKdf(v) {
    if (!v || typeof v !== "object" || Array.isArray(v)) return null;
    const { alg, m, t, p, salt } = v;
    if (alg !== "argon2id" || !within(m, KDF_BOUNDS.m) || !within(t, KDF_BOUNDS.t) || !within(p, KDF_BOUNDS.p) || !isSalt(salt)) return null;
    return { alg, m, t, p, salt };
}

/**
 * A vault: the account's private key sealed on the device, `{ n, c }` (12-byte nonce, ciphertext with its tag), base64url.
 * The key that sealed it never leaves the device, so the server can only check its form and size.
 */
export function cleanVault(v) {
    if (!v || typeof v !== "object" || Array.isArray(v)) return null;
    const { n, c } = v;
    if (!isNonce(n) || typeof c !== "string" || c.length < 22 || c.length > LIMITS.vaultChars || !B64URL.test(c)) return null;
    return { n, c };
}

/**
 * The listening choice as a device sends it: `{ on, wording }`, where `wording` names the version of the text that was shown
 * (a short label such as `2026-11-28`). The server adds the time.
 */
export function cleanRecordChoice(v) {
    if (!v || typeof v !== "object" || Array.isArray(v)) return null;
    if (typeof v.on !== "boolean" || typeof v.wording !== "string" || !/^[A-Za-z0-9._-]{1,32}$/.test(v.wording)) return null;
    return { on: v.on, wording: v.wording };
}

/**
 * A device that signs in to an account, `{ id, type, pub, tokenHash }`: it names its own type (a pairing knows it from who
 * opened the code) and has no label yet (it can only seal one once it holds the space's key, so the label comes with the join).
 */
export function cleanNewDevice(v) {
    if (!v || typeof v !== "object" || Array.isArray(v)) return null;
    if (!isDeviceId(v.id) || !DEVICE_TYPES.includes(v.type) || !isTokenHash(v.tokenHash) || !isPub(v.pub)) return null;
    return { id: v.id, type: v.type, tokenHash: v.tokenHash, pub: v.pub };
}

/** Whole numbers in a path segment. */
export function pathInt(s, max = Number.MAX_SAFE_INTEGER) {
    if (!/^(0|[1-9][0-9]{0,15})$/.test(s)) return null;
    const n = Number(s);
    return n <= max ? n : null;
}

const MiB = 1024 * 1024;

/** Spec §6.4. Ciphertext lengths are in base64url characters (4 per 3 bytes). */
export const LIMITS = {
    /** Any request body. */
    body: MiB,
    /** One stored blob (log batch, slot, snapshot part, send part); a body holds one, plus its JSON wrapping. */
    blobChars: MiB - 1024,
    /** stash-now is ≤ 2 KB of plaintext; gzip and base64url leave plenty of room in 16 KiB. */
    nowChars: 16 * 1024,
    /** The mirror config: three directions and a list of playlist ids. */
    configChars: 64 * 1024,
    labelChars: 1024,
    /** One pairing message (phone → browser or back): a label, ids, a public key and maybe a space key. */
    pairChars: 4096,
    /** One key envelope (ECIES of a 32-byte key and its epoch). */
    keyChars: 1024,
    parts: 16,
    phones: 1,
    browsers: 4,
    /** A space that belongs to an account (plan 2026-11-28 A1): 3 phones, and 7 browsers and computers together. */
    accountPhones: 3,
    accountBrowsers: 7,
    /** One vault (the account's PKCS#8 private key, sealed): about 210 characters today, with room for another key type. */
    vaultChars: 1024,
    /** Any account request's body: a few hashes, two vaults, a key envelope and a label. */
    accountBody: 16 * 1024,
    /** Whole space, excluding a snapshot being uploaded (which is at most parts × blob). */
    spaceBytes: 32 * MiB,
    /** The server refuses new batches past this many; clients compact at 500. */
    logBatches: 2000,
    logPage: 200,
    /** A log page also stops once it holds this much. */
    logPageBytes: 4 * MiB,
    writesPerDay: 3000,
    readsPerDay: 20000,
    /** Pending sends addressed to one device. */
    sendsPerDevice: 8,
    /**
     * Playlist covers (sync-v1 "Playlist covers"): one upload's body, one sealed cover's ciphertext in base64url characters, and
     * per space at most this many covers and bytes of sealed covers. Counted apart from `spaceBytes`, so covers can never stop
     * likes, plays or playlists from mirroring (and those never stop a cover).
     */
    coverBody: 512 * 1024,
    coverChars: 512 * 1024 - 1024,
    covers: 300,
    coverBytes: 24 * MiB,
};
