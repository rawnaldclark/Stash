/**
 * Stash's Discogs server. Since December 1, 2026 Discogs answers only calls with a key, and a key's secret inside the
 * app could be read by anyone. So the secret stays here: the app asks for one lookup to be signed (OAuth 1.0a,
 * HMAC-SHA1), and then asks Discogs itself with that signature.
 *
 *   GET /discogs/sign/masters/{id}/versions?format=Vinyl|CD   which releases an album has
 *   GET /discogs/sign/releases/{id}                           one release: its pictures' addresses, formats and page
 *   GET /discogs/sign/search?artist=&title=                   an album by its artist and title, when nothing links to it
 *
 * answer `{ "url": the address at Discogs, "authorization": the header to send with it }`. Those three lookups and nothing
 * else: a signature is good for its one address. It doesn't run out (README, "What a signature is good for").
 *
 * Discogs takes a signature only with an account behind it, so one account has approved Stash (approve.mjs) and every
 * lookup is signed with its token. The token's secret stays here too.
 *
 * It doesn't ask Discogs itself, because Discogs counts calls by the address they come from, and Cloudflare's Workers
 * share theirs with each other: of the first four calls made from here, two got a 429 (2026-12-27).
 */

import { authorization, encode } from "./oauth.js";

const DISCOGS = "https://api.discogs.com";

const FORMATS = new Set(["Vinyl", "CD"]);

/** The longest artist or title searched for, in characters. */
const MAX_WORDS = 200;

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
        const { DISCOGS_KEY: key, DISCOGS_SECRET: secret, DISCOGS_TOKEN: token, DISCOGS_TOKEN_SECRET: tokenSecret } = env;
        if (!key || !secret || !token || !tokenSecret) return json({ error: "not_configured" }, 401);
        const signed = DISCOGS + path;
        return json({ url: signed, authorization: await authorization({ url: signed, key, secret, token, tokenSecret }) }, 200);
    },
};

/**
 * The Discogs path a request asks to have signed, or null when it isn't one of the three. Rebuilt from its parts, so
 * nothing a caller adds is ever signed.
 */
export function lookup(url) {
    const release = /^\/discogs\/sign\/releases\/([1-9]\d{0,9})$/.exec(url.pathname);
    if (release) return `/releases/${release[1]}`;
    const master = /^\/discogs\/sign\/masters\/([1-9]\d{0,9})\/versions$/.exec(url.pathname);
    const format = url.searchParams.get("format");
    if (master && FORMATS.has(format)) return `/masters/${master[1]}/versions?format=${format}&per_page=100`;
    if (url.pathname === "/discogs/sign/search") {
        const artist = words(url.searchParams.get("artist"));
        const title = words(url.searchParams.get("title"));
        if (artist && title) return `/database/search?artist=${encode(artist)}&release_title=${encode(title)}&per_page=50`;
    }
    return null;
}

/** A name or a title as it is searched for; null when it is missing, blank or longer than any is. */
function words(text) {
    const plain = (text || "").replace(/\s+/g, " ").trim();
    return plain && plain.length <= MAX_WORDS ? plain : null;
}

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
