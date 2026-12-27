/**
 * Stash's Discogs server. Since December 1, 2026 Discogs answers only calls with a key, and a key inside the app could
 * be read by anyone, so the app asks here and the key stays here.
 *
 *   GET /discogs/masters/{id}/versions?format=Vinyl|CD   which releases an album has
 *   GET /discogs/releases/{id}                           one release: its pictures' addresses, formats and page
 *
 * Those two lookups and nothing else, cut down to what the app reads: this must never become an open door to Discogs'
 * API. The pictures themselves load straight from i.discogs.com, which needs no key.
 */
import { Shelf } from "./shelf.js";

export { Shelf };

const FORMATS = new Set(["Vinyl", "CD"]);

export default {
    async fetch(request, env) {
        const url = new URL(request.url);
        if (request.method !== "GET") return json({ error: "method_not_allowed" }, 405);
        const path = lookup(url);
        if (!path) return json({ error: "not_found" }, 404);
        if (env.LOOKUP_RL) {
            const { success } = await env.LOOKUP_RL.limit({ key: limitKey(request.headers.get("CF-Connecting-IP") || "?") });
            if (!success) return json({ error: "slow_down" }, 429, { "Retry-After": "60" });
        }
        const shelf = env.SHELF.get(env.SHELF.idFromName("discogs"));
        return shelf.fetch(new Request(`https://shelf${path}`));
    },
};

/**
 * The Discogs path a request asks for, or null when it isn't one of the two. Rebuilt from its parts, so nothing a
 * caller adds reaches Discogs or makes a kept answer look like a new question.
 */
export function lookup(url) {
    const release = /^\/discogs\/releases\/([1-9]\d{0,9})$/.exec(url.pathname);
    if (release) return `/releases/${release[1]}`;
    const master = /^\/discogs\/masters\/([1-9]\d{0,9})\/versions$/.exec(url.pathname);
    const format = url.searchParams.get("format");
    if (master && FORMATS.has(format)) return `/masters/${master[1]}/versions?format=${format}&per_page=100`;
    return null;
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
