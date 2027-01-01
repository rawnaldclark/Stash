/**
 * OAuth 1.0a (RFC 5849) for Discogs, always HMAC-SHA1. Discogs suggests PLAINTEXT, which sends the secrets themselves:
 * never here, since the app gets to see what this makes. Used by the Worker and by approve.mjs.
 */

/**
 * The Authorization header for [method] [url], signed with Stash's consumer key and secret and, once an account has
 * approved Stash, its access token and token secret. [extra]: more oauth_ parameters (the approval's own steps).
 */
export async function authorization(
    { method = "GET", url, key, secret, token, tokenSecret = "", extra = {} },
    nowMs = Date.now(),
    nonce = crypto.randomUUID().replaceAll("-", ""),
) {
    const oauth = {
        oauth_consumer_key: key,
        ...(token && { oauth_token: token }),
        oauth_nonce: nonce,
        oauth_signature_method: "HMAC-SHA1",
        oauth_timestamp: String(Math.floor(nowMs / 1000)),
        oauth_version: "1.0",
        ...extra,
    };
    oauth.oauth_signature = await signature(method, url, oauth, `${encode(secret)}&${encode(tokenSecret)}`);
    return "OAuth " + Object.entries(oauth).map(([name, value]) => `${name}="${encode(value)}"`).join(", ");
}

/** 3.4: over the method, the address and every parameter, so none of them can be changed afterwards. */
export async function signature(method, url, oauth, signingKey) {
    const { origin, pathname, searchParams } = new URL(url);
    const params = [...searchParams, ...Object.entries(oauth)].map(([name, value]) => `${encode(name)}=${encode(value)}`).sort();
    const base = [method, encode(origin + pathname), encode(params.join("&"))].join("&");
    const bytes = new TextEncoder();
    const hmac = await crypto.subtle.importKey("raw", bytes.encode(signingKey), { name: "HMAC", hash: "SHA-1" }, false, ["sign"]);
    return btoa(String.fromCharCode(...new Uint8Array(await crypto.subtle.sign("HMAC", hmac, bytes.encode(base)))));
}

/** 3.6: encodeURIComponent, and the five characters it leaves alone. */
export const encode = (text) => encodeURIComponent(text).replace(/[!'()*]/g, (c) => "%" + c.charCodeAt(0).toString(16).toUpperCase());
