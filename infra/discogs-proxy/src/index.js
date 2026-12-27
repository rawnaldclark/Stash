/**
 * Stash's Discogs server. Since December 1, 2026 Discogs answers only calls with a key, and a key's secret inside the
 * app could be read by anyone. So the secret stays here: the app asks for one lookup to be signed (OAuth 1.0a,
 * HMAC-SHA1), and then asks Discogs itself with that signature.
 *
 *   GET /discogs/sign/masters/{id}/versions?format=Vinyl|CD   which releases an album has
 *   GET /discogs/sign/releases/{id}                           one release: its pictures' addresses, formats and page
 *
 * answer `{ "url": the address at Discogs, "authorization": the header to send with it }`. Those two lookups and nothing
 * else: a signature is good for its one address, and Discogs refuses it once it is five minutes old.
 *
 * It doesn't ask Discogs itself, because Discogs counts calls by the address they come from, and Cloudflare's Workers
 * share theirs with each other: of the first four calls made from here, two got a 429 (2026-12-27).
 */

const DISCOGS = "https://api.discogs.com";

const FORMATS = new Set(["Vinyl", "CD"]);

export default {
    async fetch(request, env) {
        const url = new URL(request.url);
        if (request.method !== "GET") return json({ error: "method_not_allowed" }, 405);
        const path = lookup(url);
        if (!path) return json({ error: "not_found" }, 404);
        if (env.SIGN_RL) {
            const { success } = await env.SIGN_RL.limit({ key: limitKey(request.headers.get("CF-Connecting-IP") || "?") });
            if (!success) return json({ error: "slow_down" }, 429, { "Retry-After": "60" });
        }
        const { DISCOGS_KEY: key, DISCOGS_SECRET: secret } = env;
        if (!key || !secret) return json({ error: "not_configured" }, 401);
        return json({ url: DISCOGS + path, authorization: await authorization(DISCOGS + path, key, secret) }, 200);
    },
};

/**
 * The Discogs path a request asks to have signed, or null when it isn't one of the two. Rebuilt from its parts, so
 * nothing a caller adds is ever signed.
 */
export function lookup(url) {
    const release = /^\/discogs\/sign\/releases\/([1-9]\d{0,9})$/.exec(url.pathname);
    if (release) return `/releases/${release[1]}`;
    const master = /^\/discogs\/sign\/masters\/([1-9]\d{0,9})\/versions$/.exec(url.pathname);
    const format = url.searchParams.get("format");
    if (master && FORMATS.has(format)) return `/masters/${master[1]}/versions?format=${format}&per_page=100`;
    return null;
}

/**
 * The Authorization header for a GET of [url], signed with the consumer secret alone: no Discogs account is behind it.
 * HMAC-SHA1, never PLAINTEXT, which Discogs suggests and which is the secret itself.
 */
export async function authorization(url, key, secret, nowMs = Date.now(), nonce = crypto.randomUUID().replaceAll("-", "")) {
    const oauth = {
        oauth_consumer_key: key,
        oauth_nonce: nonce,
        oauth_signature_method: "HMAC-SHA1",
        oauth_timestamp: String(Math.floor(nowMs / 1000)),
        oauth_version: "1.0",
    };
    oauth.oauth_signature = await signature(url, oauth, `${encode(secret)}&`);
    return "OAuth " + Object.entries(oauth).map(([name, value]) => `${name}="${encode(value)}"`).join(", ");
}

/** RFC 5849, 3.4: over the method, the address and every parameter, so none of them can be changed afterwards. */
export async function signature(url, oauth, signingKey) {
    const { origin, pathname, searchParams } = new URL(url);
    const params = [...searchParams, ...Object.entries(oauth)].map(([name, value]) => `${encode(name)}=${encode(value)}`).sort();
    const base = ["GET", encode(origin + pathname), encode(params.join("&"))].join("&");
    const bytes = new TextEncoder();
    const hmac = await crypto.subtle.importKey("raw", bytes.encode(signingKey), { name: "HMAC", hash: "SHA-1" }, false, ["sign"]);
    return btoa(String.fromCharCode(...new Uint8Array(await crypto.subtle.sign("HMAC", hmac, bytes.encode(base)))));
}

/** RFC 5849, 3.6: encodeURIComponent, and the five characters it leaves alone. */
const encode = (text) => encodeURIComponent(text).replace(/[!'()*]/g, (c) => "%" + c.charCodeAt(0).toString(16).toUpperCase());

/** An IPv4 address as is, an IPv6 one by its /48, as infra/lastfm-proxy does: one line can hold thousands of the rest. */
export function limitKey(addr) {
    if (!addr.includes(":") || addr.includes(".")) return addr;
    const [head, tail] = addr.toLowerCase().split("::");
    const left = head ? head.split(":") : [];
    const right = tail ? tail.split(":") : [];
    const groups = tail === undefined ? left : [...left, ...Array(Math.max(0, 8 - left.length - right.length)).fill("0"), ...right];
    return `${groups.slice(0, 3).map((g) => (parseInt(g || "0", 16) || 0).toString(16)).join(":")}::/48`;
}

function json(body, status, headers = {}) {
    return new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json", "Cache-Control": "no-store", ...headers } });
}
