/**
 * The supporter token: an offline-signed Ed25519 entitlement the Stash app sends to the relays as
 * `X-Stash-Entitlement` (docs/superpowers/specs/2026-10-17-lossless-daily-counter-design.md, "Supporters").
 *
 * Format (the relays and the app depend on it byte for byte):
 *
 *   payload = JSON.stringify({ tier: "supporter", iat: <epoch seconds>, tid: "<32 hex>", v: 1 })   (this key order)
 *   token   = b64url(UTF-8 payload) + "." + b64url(Ed25519 signature over the ASCII bytes of that first segment)
 *
 * b64url is base64url with no padding. The token holds no personal data: `tid` is 16 random bytes, the handle a
 * revocation uses (the relays check `revoked_tokens` in the stash-quota D1 database; see ../README.md).
 *
 * The private key is the secret ENTITLEMENT_PRIVATE_KEY: standard base64 of the PKCS#8 DER Ed25519 key. The public
 * key (raw 32 bytes) lives in the relays and the app; the production one is in ../README.md.
 */

const enc = new TextEncoder();

/** base64url without padding, of bytes. */
export function b64url(bytes) {
    const arr = bytes instanceof Uint8Array ? bytes : new Uint8Array(bytes);
    let bin = "";
    for (const b of arr) bin += String.fromCharCode(b);
    return btoa(bin).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

/** n random bytes as lowercase hex. */
export function randomHex(n) {
    return Array.from(crypto.getRandomValues(new Uint8Array(n)), (b) => b.toString(16).padStart(2, "0")).join("");
}

/**
 * The imported signing key, cached per isolate for the secret it came from (importKey on every claim is cheap,
 * but there's no reason to repeat it). A different secret (a rotation) imports afresh.
 */
let cached = { secret: null, key: null };

async function signingKey(b64Pkcs8) {
    if (cached.secret === b64Pkcs8 && cached.key) return cached.key;
    const der = Uint8Array.from(atob(b64Pkcs8.trim()), (c) => c.charCodeAt(0));
    const key = await crypto.subtle.importKey("pkcs8", der, { name: "Ed25519" }, false, ["sign"]);
    cached = { secret: b64Pkcs8, key };
    return key;
}

/** The payload object, in the exact key order the format needs. */
export function supporterPayload(nowMs = Date.now(), tid = randomHex(16)) {
    return { tier: "supporter", iat: Math.floor(nowMs / 1000), tid, v: 1 };
}

/**
 * Mints a supporter token. Throws if the key can't be imported (a malformed secret): the caller answers 503 and
 * logs nothing of the secret.
 */
export async function mintSupporterToken(b64Pkcs8, nowMs = Date.now(), tid = randomHex(16)) {
    return signed(b64Pkcs8, supporterPayload(nowMs, tid));
}

async function signed(b64Pkcs8, payload) {
    const head = b64url(enc.encode(JSON.stringify(payload)));
    const sig = await crypto.subtle.sign({ name: "Ed25519" }, await signingKey(b64Pkcs8), enc.encode(head));
    return `${head}.${b64url(sig)}`;
}

/** Far longer than any real token (~170 chars): refused before any work. */
const MAX_TOKEN_CHARS = 512;

/**
 * The tid of a supporter token this Worker minted, or null. Ed25519 signatures are deterministic, so the token is
 * checked by signing its first segment again and comparing, in constant time: no public key is needed here.
 */
export async function ownTokenTid(token, b64Pkcs8) {
    if (typeof token !== "string" || token.length > MAX_TOKEN_CHARS) return null;
    const parts = token.split(".");
    if (parts.length !== 2 || !/^[A-Za-z0-9_-]+$/.test(parts[0]) || !/^[A-Za-z0-9_-]+$/.test(parts[1])) return null;
    const expect = b64url(await crypto.subtle.sign({ name: "Ed25519" }, await signingKey(b64Pkcs8), enc.encode(parts[0])));
    let diff = expect.length ^ parts[1].length;
    for (let i = 0; i < expect.length; i++) diff |= expect.charCodeAt(i) ^ (parts[1].charCodeAt(i) || 0);
    if (diff !== 0) return null;
    try {
        const payload = JSON.parse(atob(parts[0].replace(/-/g, "+").replace(/_/g, "/")));
        return payload?.tier === "supporter" && payload.v === 1 && /^[0-9a-f]{32}$/.test(payload.tid) ? payload.tid : null;
    } catch {
        return null;
    }
}

/**
 * The Opus pass: what the playlists Worker (infra/ai-playlists) takes in `X-Stash-Pass` to make a supporter's
 * playlists with the larger model. Signed like the supporter token, with
 *
 *   payload = JSON.stringify({ tier: "opus", exp: <epoch seconds>, sub: "<32 hex>", tid: "<32 hex>", v: 1 })
 *
 * exp is when the donation behind it stops covering; sub is the same for every token of one donor (so their month's
 * allowance is one, however many phones they claimed on) and says nothing of who they are; tid is the supporter
 * token it was given for, so withdrawing that token withdraws the pass.
 */
export async function mintOpusPass(b64Pkcs8, { exp, sub, tid }) {
    return signed(b64Pkcs8, { tier: "opus", exp, sub, tid, v: 1 });
}
