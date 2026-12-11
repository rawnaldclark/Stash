/**
 * stash-sync: links Stash for Android with Stash on the web (spec docs/superpowers/specs/2026-10-10-link-sync-handoff-design.md §6).
 * Pairing slots (PairSlot) and sync spaces (SyncSpace) are Durable Objects; this Worker only routes, checks shapes,
 * sizes, rate limits and who may call what, and hashes device tokens before they reach an object, except a live socket's: its
 * token comes in the socket's first frame, which goes straight to the space's object (src/live.js hashes it there).
 *
 * Callers: the phone directly, the browser only through the player Worker (play.stashfm.app's /api/sync/*), which adds
 * `X-Stash-Player-Key` (the PLAYER_KEY secret), `X-Stash-Client-IP` and `X-Stash-Session`. Routes marked "player" refuse
 * anything else, so a browser's pairing slot can only be opened from a signed-in player session (no open relay). Stash on a
 * computer (type `desktop`) calls directly: it opens its slot at /v1/desktop/pair, held to a quota per IP address instead.
 * Every id is in the path, never in a query (the stashfm.app zone's cache ignores query strings); every answer is no-store.
 *
 * Accounts (plan 2026-11-28 A1, README "Accounts"): /v1/account… and POST /v1/spaces/{sid}/join. An account is a Durable
 * Object per Stash name (Account), reached only by a name src/validate.js accepted. Password proofs, recovery proofs and join
 * tickets are hashed here, like device tokens, and go no further. A route "by a member device" is checked by the space
 * itself, with the device's token: the space says which account it belongs to, and no name in a body is believed.
 */
import { answer, base64url, fail, hmacSha256, json, limitKey, parseDeviceAuth, PLAYER_HEADER, randomId, randomKey, rpc, sameSecret, sameText, tokenHashOf } from "./http.js";
import {
    cleanBox, cleanDevice, cleanKdf, cleanNewDevice, cleanRecordChoice, cleanVault, isAccountName, isCoverId, isDeviceId, isKey32, isNewSpaceId, isPairId, isPub,
    isSendId, isSpaceId, LIMITS, pathInt, RESERVED_NAMES,
} from "./validate.js";
import { spaceIpKind } from "./quota.js";
import { VIA_PLAYER } from "./live.js";

export { SyncSpace } from "./sync-space.js";
export { PairSlot } from "./pair-slot.js";
export { Quota } from "./quota.js";
export { Account } from "./account-object.js";

/** Only functions and classes may be exported from the main module (workerd refuses other values), so constants live in http.js. */

export default {
    /** Any throw (an object reset, a storage error) becomes a retryable 503, not a bare 500. */
    async fetch(request, env, ctx) {
        const u = new URL(request.url);
        if (u.pathname.startsWith("/__wipe/") && request.method === "POST"
            && env.WIPE_KEY && await sameSecret(request.headers.get("x-wipe-key") ?? "", env.WIPE_KEY.trim())) {
            const name = u.pathname.slice(8);
            if (!isAccountName(name)) return new Response("bad name", { status: 400 });
            const body = await request.json().catch(() => ({}));
            const r = await rpc(env.ACCOUNTS.get(env.ACCOUNTS.idFromName(name)), "wipe", { force: body.force === true });
            return new Response(JSON.stringify(r), { status: 200 });
        }
        let res;
        try {
            res = await handle(request, env, ctx);
        } catch (e) {
            console.error(e); // visible in `wrangler tail`; never logs bodies or tokens
            res = fail(503, "unavailable", "Can't reach Stash right now. Try again in a minute.", { "Retry-After": "2" });
        }
        if (res.status === 101) return res; // a live socket's upgrade goes back exactly as the object made it
        res.headers.set("X-Stash-Server-Time", String(Date.now()));
        return res;
    },
};

/**
 * The routes under /v1/spaces/{sid}/…: path pattern → method → operation. `:x` segments are checked by PARAMS.
 * `devices/me/label` is listed before `devices/:did` (literal segments win).
 */
const SPACE_ROUTES = [
    ["", { GET: "get", DELETE: "deleteSpace" }],
    ["devices", { POST: "join" }],
    ["devices/me/label", { PUT: "label" }],
    ["devices/:target", { DELETE: "removeDevice" }],
    ["key/:epoch", { GET: "key" }],
    ["rotate", { POST: "rotate" }],
    ["log", { POST: "logAppend" }],
    ["log/after/:seq", { GET: "logAfter" }],
    ["snapshot/:upto/:part/:count", { PUT: "snapshotPut" }],
    ["snapshot/:part", { GET: "snapshotGet" }],
    ["slots/config", { GET: "configGet", PUT: "configPut" }],
    ["slots/now", { GET: "nowGet", PUT: "nowPut" }],
    ["slots/queue", { PUT: "queuePut" }],
    ["slots/queue/:did", { GET: "queueGet" }],
    ["inbox", { GET: "inboxList" }],
    ["inbox/:sendId", { DELETE: "inboxDelete" }],
    ["inbox/:sendId/:part", { GET: "inboxGet" }],
    ["inbox/:to/:sendId/:part/:count", { PUT: "inboxPut" }],
    ["covers", { GET: "coverList" }],
    ["covers/:cid", { GET: "coverGet", PUT: "coverPut", DELETE: "coverDelete" }],
].map(([p, methods]) => [p ? p.split("/") : [], methods]);

const PARAMS = {
    /** Only removal takes `me`; a queue is always named by its device's id. */
    target: (s) => (s === "me" || isDeviceId(s) ? s : null),
    did: (s) => (isDeviceId(s) ? s : null),
    to: (s) => (isDeviceId(s) ? s : null),
    sendId: (s) => (isSendId(s) ? s : null),
    cid: (s) => (isCoverId(s) ? s : null),
    epoch:(s) => pathInt(s, 2 ** 31),
    seq: (s) => pathInt(s),
    upto: (s) => pathInt(s),
    part: (s) => pathInt(s, LIMITS.parts - 1),
    count: (s) => pathInt(s, LIMITS.parts),
};

/**
 * The routes the daily caps never refuse (src/space.js EXEMPT) get their own limits instead, keyed on the hash of the token
 * presented: a caller can only fill the bucket of a token it holds, so forging another device's id (public to members, to a
 * removed device, to anyone who saw the QR) fills a bucket nobody uses. Calls with a bad token are then refused as revoked.
 */
const SAFETY = new Set(["removeDevice", "deleteSpace", "rotate"]);
const OPENS = new Set(["get", "key"]);

const WITH_BODY = new Set(["join", "label", "rotate", "logAppend", "snapshotPut", "configPut", "nowPut", "queuePut", "inboxPut", "coverPut"]);

/**
 * Playlist covers (sync-v1 "Playlist covers"): an upload is read only up to its own cap, and answers say `private` as well as
 * `no-store`, so no shared cache (the zone's, a proxy's) ever keeps a cover, even sealed. Clients keep covers themselves, by id.
 */
const COVER_OPS = new Set(["coverList", "coverGet", "coverPut", "coverDelete"]);
const PRIVATE = { "Cache-Control": "private, no-store" };

/** `{ op, params }`, `{ allow }` (the path exists, the method doesn't), or null. */
export function spaceRoute(segments, method) {
    for (const [pattern, methods] of SPACE_ROUTES) {
        if (pattern.length !== segments.length) continue;
        const params = {};
        let match = true;
        for (let i = 0; i < pattern.length && match; i++) {
            const p = pattern[i];
            if (p.startsWith(":")) {
                const v = PARAMS[p.slice(1)](segments[i]);
                if (v === null) match = false;
                else params[p.slice(1)] = v;
            } else if (p !== segments[i]) match = false;
        }
        if (!match) continue;
        return methods[method] ? { op: methods[method], params } : { allow: Object.keys(methods).join(", ") };
    }
    return null;
}

const notFound = () => fail(404, "not_found", "No such route");
const methodNotAllowed = (allow) => fail(405, "bad_request", "Method not allowed", { Allow: allow });

/** Reads a JSON body of at most LIMITS.body bytes, stopping as soon as it is too big. `{ value }` or `{ response }`. */
export async function readJson(request, max = LIMITS.body) {
    if (!(request.headers.get("content-type") ?? "").toLowerCase().startsWith("application/json")) return { response: fail(415, "bad_request", "Send JSON") };
    if (Number(request.headers.get("content-length")) > max) return { response: fail(413, "too_large", "Too large") };
    if (!request.body) return { response: fail(400, "bad_request", "No body") };
    const reader = request.body.getReader();
    const chunks = [];
    let size = 0;
    for (;;) {
        const { done, value } = await reader.read();
        if (done) break;
        size += value.byteLength;
        if (size > max) {
            await reader.cancel().catch(() => {});
            return { response: fail(413, "too_large", "Too large") };
        }
        chunks.push(value);
    }
    const buf = new Uint8Array(size);
    let at = 0;
    for (const c of chunks) { buf.set(c, at); at += c.byteLength; }
    try {
        return { value: JSON.parse(new TextDecoder().decode(buf)) };
    } catch {
        return { response: fail(400, "bad_request", "Not JSON") };
    }
}

/** A ratelimits binding keyed by `key`: null when allowed, else the 429. A missing binding (local tests) allows. */
async function limited(binding, key) {
    if (!binding) return null;
    const { success } = await binding.limit({ key });
    return success ? null : fail(429, "rate_limited", "Too many requests, try again in a minute", { "Retry-After": "60" });
}

/** The caller's device from `Authorization: Stash-Device <id>:<token>`: its id and the token's SHA-256 (the token goes no further). */
async function deviceCaller(request) {
    const auth = parseDeviceAuth(request.headers.get("authorization"));
    const tokenHash = auth && (await tokenHashOf(auth.token));
    return tokenHash ? { deviceId: auth.deviceId, tokenHash } : null;
}
const noAuth = () => fail(401, "unauthorized", "Sign the request with this device's token");

/** A Quota object's take (src/quota.js): null when allowed, else the 429. */
async function overQuota(env, name, kind, message = "Too many new links, try again later") {
    const q = await rpc(env.QUOTAS.get(env.QUOTAS.idFromName(name)), "take", { kind });
    return q.ok ? null : fail(429, "rate_limited", message, { "Retry-After": String(Math.max(1, q.retryAfter)) });
}

export async function handle(request, env, ctx) {
    const url = new URL(request.url);
    const path = url.pathname;
    const method = request.method;
    if (url.search) return fail(400, "bad_request", "Ids go in the path, never in a query");

    // Player requests: the forwarding header must be right when present (a wrong key is never treated as a phone).
    const keyHeader = request.headers.get(PLAYER_HEADER);
    // Both sides trimmed: headers arrive whitespace-trimmed, and a secret put from a file may end in a newline.
    const player = keyHeader !== null && (await sameSecret(keyHeader.trim(), env.PLAYER_KEY?.trim()));
    if (keyHeader !== null && !player) return fail(403, "forbidden", "Not the player");
    const fwdIp = request.headers.get("X-Stash-Client-IP");
    const ip = limitKey(player && fwdIp && fwdIp.length <= 64 && /^[0-9A-Fa-f:.]+$/.test(fwdIp) ? fwdIp : request.headers.get("CF-Connecting-IP") || "?");
    const playerOnly = () => (env.PLAYER_KEY?.trim() ? fail(403, "forbidden", "Only through Stash on the web") : fail(503, "unavailable", "Pairing is not set up"));

    // ------------------------------------------------------------ pairing
    // Stash on a computer shows its own code: no player and no sign-in, so its codes are counted per IP address (6 per 10
    // minutes, as a player session's) and so are the spaces made from them.
    if (path === "/v1/desktop/pair") {
        if (method !== "POST") return methodNotAllowed("POST");
        const over = await limited(env.API_RL, ip);
        if (over) return over;
        const r = await readJson(request);
        if ("response" in r) return r.response;
        if (!cleanDevice(r.value?.device, "desktop")) return fail(400, "bad_request", "Not a device");
        const session = `ip:${ip}`;
        const quota = await overQuota(env, session, "code");
        if (quota) return quota;
        const pairId = randomId();
        return answer(await rpc(env.PAIRS.get(env.PAIRS.idFromName(pairId)), "open", { pairId, device: r.value?.device, session, type: "desktop" }));
    }
    if (path === "/v1/pair") {
        if (method !== "POST") return methodNotAllowed("POST");
        if (!player) return playerOnly();
        const header = request.headers.get("X-Stash-Session");
        const session = header && /^[A-Za-z0-9_-]{8,64}$/.test(header) ? `s:${header}` : `ip:${ip}`;
        const over = await limited(env.API_RL, ip);
        if (over) return over;
        const r = await readJson(request);
        if ("response" in r) return r.response;
        if (!cleanDevice(r.value?.device, "web")) return fail(400, "bad_request", "Not a device");
        // 6 codes per session per 10 minutes (spec §6.4), counted where a binding can't: a Quota object per session.
        const quota = await overQuota(env, session, "code");
        if (quota) return quota;
        const pairId = randomId();
        return answer(await rpc(env.PAIRS.get(env.PAIRS.idFromName(pairId)), "open", { pairId, device: r.value?.device, session }));
    }
    let m = /^\/v1\/pair\/([^/]+)(?:\/(label|answer|reply))?$/.exec(path);
    if (m) {
        const [, pairId, sub = ""] = m;
        if (!isPairId(pairId)) return notFound();
        const allowed = { "": ["GET"], label: ["GET"], answer: ["POST"], reply: ["GET", "POST"] }[sub];
        if (!allowed.includes(method)) return methodNotAllowed(allowed.join(", "));
        const slot = env.PAIRS.get(env.PAIRS.idFromName(pairId));
        // The browser's two calls come through the player (a desktop's, which the slot tells apart, come directly); the phone's
        // three are public and share PAIR_RL (10/min per IP).
        const fromBrowser = sub === "" || (sub === "reply" && method === "POST");
        const over = await limited(fromBrowser ? env.API_RL : env.PAIR_RL, ip);
        if (over) return over;
        if (sub === "label") return answer(await rpc(slot, "label"));
        if (sub === "answer") {
            const r = await readJson(request);
            return "response" in r ? r.response : answer(await rpc(slot, "answer", { body: r.value }));
        }
        const caller = await deviceCaller(request);
        if (!caller) return noAuth();
        if (sub === "") return answer(await rpc(slot, "poll", { caller, player }));
        if (method === "GET") return answer(await rpc(slot, "readReply", { caller }));
        const r = await readJson(request);
        return "response" in r ? r.response : answer(await rpc(slot, "reply", { caller, body: r.value, player }));
    }

    // ------------------------------------------------------------ accounts
    if (path === "/v1/account" || path.startsWith("/v1/account/")) {
        // Several of these routes change two objects one after the other. The work is handed to the runtime as well as
        // awaited, so a client that hangs up in between can't leave the first change without the second.
        const done = account(request, env, { path, method, ip, player });
        ctx?.waitUntil?.(done.catch(() => {}));
        return done;
    }

    // ------------------------------------------------------------ spaces
    if (path === "/v1/spaces") {
        if (method !== "POST") return methodNotAllowed("POST");
        const over = await limited(env.API_RL, ip);
        if (over) return over;
        const caller = await deviceCaller(request);
        if (!caller) return noAuth();
        const r = await readJson(request);
        if ("response" in r) return r.response;
        const { pairId, spaceId, labels: rawLabels } = r.value ?? {};
        if (!isPairId(pairId) || !isNewSpaceId(spaceId)) return fail(400, "bad_request", "Need pairId and spaceId (s_ + 16 random bytes)");
        // Both devices' labels, re-sealed by the phone under the new space's data key (epoch 1), replace the pairing-time ones.
        const labels = {};
        if (!rawLabels || typeof rawLabels !== "object" || Array.isArray(rawLabels) || Object.keys(rawLabels).length !== 2) return fail(400, "bad_request", "Need both devices' labels");
        for (const [id, b] of Object.entries(rawLabels)) {
            const box = isDeviceId(id) && cleanBox(b, LIMITS.labelChars, { minEpoch: 1 });
            if (!box || box.e !== 1) return fail(400, "bad_request", "Not a label under the new key");
            labels[id] = box;
        }
        // The phone that answered the slot creates the space under the id it minted (sync-v1: it seals that id into its answer);
        // the claim hands over both devices and holds the code while the space is made. The code is burned only if that
        // succeeds: a refusal (quota, a taken id) or an error releases it, so the same code can be tried again.
        const slot = env.PAIRS.get(env.PAIRS.idFromName(pairId));
        const claim = await rpc(slot, "claim", { caller, mode: "create" });
        if (claim.status !== 200) return answer(claim);
        const { phone, browser, session } = claim.body;
        if (!Object.hasOwn(labels, phone.id) || !Object.hasOwn(labels, browser.id)) {
            await rpc(slot, "release");
            return fail(400, "bad_request", "The labels must be the two devices of this code");
        }
        let made;
        try {
            // At most 10 new spaces a day from one player session's codes, and 20 from one phone IPv6 /64 (100 from one IPv4
            // address, which a carrier NAT or campus shares).
            const quota = (session ? await overQuota(env, session, "space") : null) ?? (await overQuota(env, `ip:${ip}`, spaceIpKind(ip)));
            if (quota) {
                await rpc(slot, "release");
                return quota;
            }
            made = await rpc(env.SPACES.get(env.SPACES.idFromName(spaceId)), "create", { spaceId, phone, browser, labels });
        } catch (e) {
            await rpc(slot, "release").catch(() => {});
            throw e;
        }
        if (made.status !== 201) await rpc(slot, "release");
        return answer(made);
    }
    m = /^\/v1\/spaces\/([^/]+)((?:\/[^/]+)*)$/.exec(path);
    if (m) {
        const [, spaceId, rest] = m;
        if (!isSpaceId(spaceId)) return notFound();
        const segments = rest ? rest.slice(1).split("/") : [];
        if (segments.length === 1 && segments[0] === "ws") {
            // Live control (spec §6.7, src/live.js): the socket says hello with its device and token as its first frame (a
            // browser's WebSocket can't send Authorization), checked by the space's object like any member call.
            if (method !== "GET") return methodNotAllowed("GET");
            if ((request.headers.get("upgrade") ?? "").toLowerCase() !== "websocket") return fail(426, "bad_request", "Open a WebSocket", { Upgrade: "websocket" });
            const over = await limited(env.API_RL, ip);
            if (over) return over;
            const up = new Request("https://do.internal/ws", request);
            up.headers.set(VIA_PLAYER, player ? "1" : "0"); // overwritten, never taken from the caller
            return env.SPACES.get(env.SPACES.idFromName(spaceId)).fetch(up);
        }
        if (segments.length === 1 && segments[0] === "join") {
            // A device that signed in to the space's account adds itself (README "Accounts"). It is no member yet: its
            // sign-in's ticket lets it in, once, with the token it hashed at sign-in. Counted like a sign-in.
            if (method !== "POST") return methodNotAllowed("POST");
            if (!env.ACCOUNTS) return noAccounts();
            const over = (await limited(env.API_RL, ip)) ?? (await limited(env.ACCOUNT_RL, ip));
            if (over) return over;
            const caller = await deviceCaller(request);
            if (!caller) return noAuth();
            const r = await readJson(request, LIMITS.accountBody);
            if ("response" in r) return r.response;
            return answer(await rpc(env.SPACES.get(env.SPACES.idFromName(spaceId)), "joinByTicket", { caller, body: r.value, player }));
        }
        const route = spaceRoute(segments, method);
        if (!route) return notFound();
        if (route.allow) return methodNotAllowed(route.allow);
        const over = await limited(env.API_RL, ip);
        if (over) return over;
        const caller = await deviceCaller(request);
        if (!caller) return noAuth();
        if (SAFETY.has(route.op) || OPENS.has(route.op)) {
            const own = await limited(SAFETY.has(route.op) ? env.SAFE_RL : env.OPEN_RL, `t:${caller.tokenHash}`);
            if (own) return own;
        }
        let body;
        const cover = COVER_OPS.has(route.op);
        if (WITH_BODY.has(route.op)) {
            const r = await readJson(request, route.op === "coverPut" ? LIMITS.coverBody : LIMITS.body);
            if ("response" in r) return r.response;
            body = r.value;
        }
        const ifMatch = route.op === "configPut" ? request.headers.get("if-match") : undefined;
        const r = await rpc(env.SPACES.get(env.SPACES.idFromName(spaceId)), "call", { op: route.op, caller, params: route.params, body, ifMatch, player });
        return cover ? answer(r, PRIVATE) : answer(r);
    }
    return notFound();
}

// ---------------------------------------------------------------- accounts (plan 2026-11-28 A1)

/** path → the methods it takes. Everything else under /v1/account is 404. */
const ACCOUNT_ROUTES = {
    "/v1/account": ["POST", "GET", "DELETE"],
    "/v1/account/start": ["POST"],
    "/v1/account/login": ["POST"],
    "/v1/account/password": ["PUT"],
    "/v1/account/recovery": ["PUT"],
    "/v1/account/reset": ["POST"],
    "/v1/account/record": ["PUT"],
};

/** The header in which a member device names its space on an account route (the path has no id to carry it). */
const SPACE_HEADER = "X-Stash-Space";

const noAccounts = () => fail(503, "unavailable", "Accounts are not set up");
const badAccount = (what) => fail(400, "bad_request", what);
const viaPlayer = () => fail(403, "forbidden", "Only through Stash on the web");
const nameTaken = () => fail(409, "taken", "That name is taken");

/**
 * The salt answered for a name that has no account: 16 bytes of HMAC(ACCOUNT_SALT_KEY, name). Stable per name, so asking
 * twice gives the same salt, as a real account's does, and nobody without the secret can tell the two apart.
 */
const fakeSaltOf = async (key, name) => base64url((await hmacSha256(key, `stash-account v1 salt|${name}`)).subarray(0, 16));

/**
 * The network a guess came from, as the account's object keeps it while it counts: a keyed hash of the name and the address
 * (an IPv4 address, or an IPv6 /48), so the object holds no IP address and the hash means nothing under another name.
 * `ip` is a limitKey: an IPv6 one is its /64 (four groups). Guesses are counted by the /48 (three): one site is usually
 * handed a /56 or a /48, and by /64 it would be thousands of networks with five tries each.
 */
const guessNet = (ip) => (ip.includes(":") && !ip.includes(".") ? ip.split(":").slice(0, 3).join(":") : ip);
const netOf = async (key, name, ip) => base64url((await hmacSha256(key, `stash-account v1 net|${name}|${guessNet(ip)}`)).subarray(0, 12));

/**
 * The proofs, vaults and key a sign-up or a "sign out everywhere" carries: `{ kdf, authHash, vaultPw, pub, recHash, vaultRc }`,
 * the proofs hashed. The recovery proof and its vault come together or not at all (the code can be skipped). Null when a
 * value has the wrong shape.
 */
async function cleanSecrets(body) {
    const kdf = cleanKdf(body.kdf);
    const vaultPw = cleanVault(body.vaultPw);
    if (!kdf || !vaultPw || !isKey32(body.authKey) || !isPub(body.pub)) return null;
    let recHash = null;
    let vaultRc = null;
    if (body.recAuth != null || body.vaultRc != null) {
        vaultRc = cleanVault(body.vaultRc);
        // The two proofs come from different secrets: equal ones are a client's mistake, and would make the code the password.
        if (!vaultRc || !isKey32(body.recAuth) || body.recAuth === body.authKey) return null;
        recHash = await tokenHashOf(body.recAuth);
    }
    return { kdf, authHash: await tokenHashOf(body.authKey), vaultPw, pub: body.pub, recHash, vaultRc };
}

/** The account routes anyone can reach with no member device behind them: these count against ACCOUNT_RL by network. */
const OPEN_ACCOUNT_ROUTES = new Set(["POST /v1/account/start", "POST /v1/account/login", "POST /v1/account"]);

/**
 * Every route under /v1/account. Refused before anything else: a wrong path or method, a Worker with no ACCOUNT_SALT_KEY, a
 * caller over its limits: API_RL by network, then ACCOUNT_RL (20 a minute), by network for the routes anyone can call and by
 * the presented token for a member's (as SAFE_RL is), so a neighbour behind the same address who uses up the network's
 * twenty can't keep a listener from changing a password or signing out everywhere.
 */
async function account(request, env, { path, method, ip, player }) {
    const allowed = ACCOUNT_ROUTES[path];
    if (!allowed) return notFound();
    if (!allowed.includes(method)) return methodNotAllowed(allowed.join(", "));
    const saltKey = env.ACCOUNT_SALT_KEY?.trim();
    if (!saltKey || !env.ACCOUNTS) return noAccounts();
    const open = OPEN_ACCOUNT_ROUTES.has(`${method} ${path}`);
    const over = (await limited(env.API_RL, ip)) ?? (open ? await limited(env.ACCOUNT_RL, ip) : null);
    if (over) return over;
    let body = {};
    if (method !== "GET") {
        const r = await readJson(request, LIMITS.accountBody);
        if ("response" in r) return r.response;
        body = r.value;
        if (!body || typeof body !== "object" || Array.isArray(body)) return badAccount("Send an object");
    }
    /** The object of a name. Only ever a name isAccountName accepted: no other string becomes a Durable Object id. */
    const stub = (name) => {
        if (!isAccountName(name)) throw new Error("not an account name");
        return env.ACCOUNTS.get(env.ACCOUNTS.idFromName(name));
    };

    // ---- anyone: the parameters for a name, and a sign-in. Neither says whether the name exists.
    if (path === "/v1/account/start") {
        if (!isAccountName(body.name)) return badAccount("Not a Stash name");
        return answer(await rpc(stub(body.name), "start", { fakeSalt: await fakeSaltOf(saltKey, body.name) }));
    }
    if (path === "/v1/account/login") {
        const { name } = body;
        const device = cleanNewDevice(body.device);
        const byPassword = body.authKey !== undefined;
        const proof = byPassword ? body.authKey : body.recAuth;
        if (!isAccountName(name) || !device || byPassword === (body.recAuth !== undefined) || !isKey32(proof)) return badAccount("Need name, authKey or recAuth, and device");
        // A browser signs in through the player, as it makes every later call.
        if (device.type === "web" && !player) return viaPlayer();
        // Made and hashed for every try, right or wrong, so a refusal costs the same as a welcome up to the object's answer.
        const ticket = randomKey();
        const r = await rpc(stub(name), "login", {
            net: await netOf(saltKey, name, ip),
            kind: byPassword ? "pw" : "rc",
            proofHash: await tokenHashOf(proof),
            device,
            ticketHash: await tokenHashOf(ticket),
        });
        if (r.status !== 200) return answer(r);
        const { vault, spaceId, pub, keyEpoch, pwChangedAt, record, recovery } = r.body;
        // The space key sealed to the account, from the space. None while its envelopes are sealed to another account key
        // (a "sign out everywhere" that stopped half way): then there is no ticket either, since a device that can't open
        // the space has no use for a place in it. `older`: the envelopes of earlier epochs that still seal stored data.
        const key = (await rpc(env.SPACES.get(env.SPACES.idFromName(spaceId)), "accountKey", { name, keyEpoch })).body;
        return json({ vault, envelope: key.envelope, older: key.older, epoch: key.epoch, spaceId, pub, keyEpoch, pwChangedAt, ticket: key.envelope ? ticket : null, record, recovery });
    }

    // ---- a device: sign-up, around a new space or the one it is in.
    const caller = await deviceCaller(request);
    if (!caller) return noAuth();
    if (path === "/v1/account" && method === "POST") {
        const { name } = body;
        const secrets = await cleanSecrets(body);
        const record = body.record == null ? null : cleanRecordChoice(body.record);
        const envelope = cleanBox(body.envelope, LIMITS.keyChars, { pub: true, minEpoch: 1 });
        if (!isAccountName(name) || !secrets || (body.record != null && !record) || !envelope) return badAccount("Not a sign-up");
        const make = body.space?.create;
        let spaceId = body.space?.id;
        let device = null;
        if (make !== undefined) {
            // A new space with this one device. Its id is minted by the device (it is the salt of the data key and part of
            // every AAD, so it exists before the server hears of it); its label and the account's envelope are of epoch 1.
            const d = cleanNewDevice(make?.device);
            const labelCt = cleanBox(make?.device?.labelCt, LIMITS.labelChars, { minEpoch: 1 });
            spaceId = make?.id;
            if (body.space.id !== undefined || !isNewSpaceId(spaceId) || !d || labelCt?.e !== 1 || envelope.e !== 1) return badAccount("Not a new space");
            // The caller holds the token it registers.
            if (d.id !== caller.deviceId || !sameText(d.tokenHash, caller.tokenHash)) return fail(403, "forbidden", "Sign the request with the new device's own token");
            if (d.type === "web" && !player) return viaPlayer();
            device = { ...d, labelCt };
        } else if (!isSpaceId(spaceId)) return badAccount("Need space.create or space.id");
        // The reserved names are public, so this says nothing; a taken name answers the same.
        if (RESERVED_NAMES.has(name)) return nameTaken();
        // Counted before the name is tried: every try is one of the day's ten, taken or not.
        const quota = await overQuota(env, `ip:${ip}`, "account", "Too many new accounts from this network today, try again later");
        if (quota) return quota;
        // The space first, the account second. A space is only ever marked by a device that proved it holds its token, and
        // a mark with no account behind it clears itself (the space's daily check); a name is never left taken by nothing.
        const space = env.SPACES.get(env.SPACES.idFromName(spaceId));
        const made = device
            ? await rpc(space, "createForAccount", { spaceId, device, account: name, envelope })
            : await rpc(space, "call", { op: "accountAttach", caller, body: { name, envelope }, player });
        if (made.status !== (device ? 201 : 200)) return answer(made);
        const acc = await rpc(stub(name), "create", { fields: { name, ...secrets, record, spaceId } });
        if (acc.status !== 201) {
            // The name is someone else's: the space made a moment ago goes, an older one loses the mark. Not when the account
            // in the way is this very space's (the same sign-up sent again with another password): that space stays as it is.
            if (!acc.sameSpace) await rpc(space, device ? "dissolve" : "detach", { name });
            return answer({ status: acc.status, body: acc.body });
        }
        return json({ ...acc.body, epoch: made.body.epoch }, 201);
    }

    // ---- a member device of the account's space. The space checks the device (its token, a browser only through the player,
    // the idle rule) and names its account; the name is never the caller's to give.
    const own = await limited(env.ACCOUNT_RL, `t:${caller.tokenHash}`);
    if (own) return own;
    const spaceId = request.headers.get(SPACE_HEADER);
    if (!isSpaceId(spaceId)) return badAccount(`Name your space in ${SPACE_HEADER}`);
    const space = env.SPACES.get(env.SPACES.idFromName(spaceId));
    const spaceCall = (op, params) => rpc(space, "call", { op, caller, params, player });
    /** After the shape checks (they cost nothing): the caller's own limit for a safety action, then the space. */
    const gate = async (safety = false) => {
        const own = safety ? await limited(env.SAFE_RL, `t:${caller.tokenHash}`) : null;
        if (own) return { response: own };
        const g = await spaceCall("accountGate");
        return g.status === 200 ? { name: g.body.account, devices: g.body.devices, epoch: g.body.epoch } : { response: answer(g) };
    };

    if (path === "/v1/account" && method === "GET") {
        const g = await gate();
        if (g.response) return g.response;
        const view = await rpc(stub(g.name), "view", { spaceId });
        return view.status === 200 ? json({ ...view.body, spaceId, devices: g.devices }) : answer(view);
    }
    if (path === "/v1/account" && method === "DELETE") {
        // A member device and the password proof, both. The proof stops a mistake or a confused client; it is no wall against
        // whoever holds an unlocked member device, which may set a new password without the old one (design §4.4).
        if (!isKey32(body.authKey)) return badAccount("Need authKey");
        const g = await gate(true);
        if (g.response) return g.response;
        const gone = await rpc(stub(g.name), "remove", { spaceId, net: await netOf(saltKey, g.name, ip), authHash: await tokenHashOf(body.authKey) });
        if (gone.status !== 204) return answer(gone);
        return answer(await rpc(space, "dissolve", { name: g.name }));
    }
    if (path === "/v1/account/password") {
        const kdf = cleanKdf(body.kdf);
        const vaultPw = cleanVault(body.vaultPw);
        if (!kdf || !vaultPw || !isKey32(body.authKey)) return badAccount("Need kdf, authKey and vaultPw");
        const g = await gate();
        if (g.response) return g.response;
        const r = await rpc(stub(g.name), "password", { spaceId, kdf, authHash: await tokenHashOf(body.authKey), vaultPw });
        if (r.status !== 200) return answer(r);
        // The other devices read it in the space's status on their next call.
        await spaceCall("accountNote", { pwChangedAt: r.body.pwChangedAt });
        return answer(r);
    }
    if (path === "/v1/account/recovery") {
        const vaultRc = cleanVault(body.vaultRc);
        if (!vaultRc || !isKey32(body.recAuth)) return badAccount("Need recAuth and vaultRc");
        const g = await gate();
        if (g.response) return g.response;
        return answer(await rpc(stub(g.name), "recovery", { spaceId, recHash: await tokenHashOf(body.recAuth), vaultRc }));
    }
    if (path === "/v1/account/reset") {
        // Sign out everywhere: the device that asks is the one that stays, since it alone holds the new account key. It sends
        // the current space key sealed to that new key (`envelope`), so the account can be opened again at once.
        const secrets = await cleanSecrets(body);
        const envelope = cleanBox(body.envelope, LIMITS.keyChars, { pub: true, minEpoch: 1 });
        if (!secrets || !envelope || body.keep !== caller.deviceId) return badAccount("Need pub, kdf, authKey, vaultPw, envelope and keep (this device)");
        const g = await gate(true);
        if (g.response) return g.response;
        // Checked before anything changes: an envelope of another epoch would open nothing.
        if (envelope.e !== g.epoch) return answer({ status: 409, body: { error: { code: "epoch", message: "The key changed: fetch your key and try again" }, epoch: g.epoch } });
        const r = await rpc(stub(g.name), "reset", { spaceId, ...secrets });
        if (r.status !== 200) return answer(r);
        // The account has its new key; now the space drops every other device and the envelopes sealed to the old one. If this
        // call is lost the device asks again: until it lands, no sign-in is handed an envelope (the key epochs differ).
        return answer(await spaceCall("accountReset", { keyEpoch: r.body.keyEpoch, pwChangedAt: r.body.pwChangedAt, envelope }));
    }
    // PUT /v1/account/record
    const record = cleanRecordChoice(body);
    if (!record) return badAccount("Need on and wording");
    const g = await gate();
    if (g.response) return g.response;
    return answer(await rpc(stub(g.name), "record", { spaceId, record }));
}
