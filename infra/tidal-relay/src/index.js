import { createHmac } from "node:crypto";
import { verifySigned, MAX_SKEW_S } from "./auth.js";
import { readStanding, spendLossless, losslessHeaders, capAnswer, quotaBody, pruneUsage } from "./quota.js";

const API = "https://api.tidal.com/v1";
// TIDAL_V2_MANIFESTS=1: lossless streams ask the openapi v2 trackManifests endpoint first. Since ~April 2026 v1
// playbackinfo caps this client ID at HIGH (AAC) for LOSSLESS, while v2 hands the same seat token CD FLAC as DASH.
const V2_API = "https://openapi.tidal.com/v2";
const AUTH = "https://auth.tidal.com/v1/oauth2";
const UA = "okhttp/5.3.2";
const SCOPE = "r_usr+w_usr+w_sub";
const HIRES_TTL = 30 * 86400; // a track's master quality rarely changes; recheck monthly
const RESPONSE_CACHE_TTL = 5 * 86400;
// not_available (Tidal 404 / 4005) is kept short: during a 429 storm Tidal answered these for
// tracks it does have, and a 5-day answer hid them from every install.
const NOT_AVAILABLE_TTL = 6 * 3600;
const STREAM_CACHE_SAFETY = 60;
// Web seats (tidal_accounts.client='pkce'): accounts linked through python-tidal's PKCE client. Tidal serves their DASH
// FLAC from a CloudFront host that answers any browser Origin, so they alone can serve ?web=mse. The client id is
// public (the same in every python-tidal install); its secret is the Worker secret TIDAL_PKCE_CLIENT_SECRET.
const PKCE_CLIENT_ID = "6BDSRdpK9hqEBTgU";
// ?web=mse: the CDN hosts a browser can fetch cross-origin (Access-Control-Allow-Origin: *). Override: TIDAL_MSE_CDN_HOSTS.
const MSE_CDN_HOSTS = "sp-ad-cf.audio.tidal.com";
const MSE_MAX_MPD_BYTES = 256 * 1024;
// A web_flac_unavailable verdict that cost Tidal a call (the seat got a non-CORS CDN host) is cached briefly: it
// protects the one web seat from a replay loop, and a fixed seat is picked up within minutes.
const WEB_FLAC_UNAVAILABLE_TTL = 600;

// ---- Bring-your-own-account lane ---------------------------------------------------------------------------------
// A listener's own Tidal access token (a JWT), sent per request in X-Tidal-User-Token. The relay builds a throwaway
// seat from it instead of taking one from the pool: nothing about it is stored (no D1 row, no cache entry, no log),
// it is never refreshed (no refresh token here: an expired or refused token is the app's cue to reconnect), and its
// requests skip the pool's protections (daily counter, network caps, soft-open): the account is the listener's own.
// Only X-Access-Token holders (the app) may use it. See userSeat / openUserLane below.
const USER_TOKEN_HEADER = "X-Tidal-User-Token";
const USER_COUNTRY_HEADER = "X-Tidal-User-Country";
const USER_SEAT_ID = "user";
const USER_LANE_PATH = /^\/(?:search$|account\/check$|(?:album|track)\/|stream\/)/;
const JWT_SHAPE = /^[A-Za-z0-9_-]{8,4096}\.[A-Za-z0-9_-]{4,4096}\.[A-Za-z0-9_-]{0,4096}$/;

export default {
  async scheduled(_event, env) {
    const cutoff = new Date((now() - 7 * 86400) * 1000).toISOString().slice(0, 10);
    await env.DB.batch([
      env.DB.prepare("DELETE FROM tidal_daily_quotas WHERE day < ?").bind(cutoff),
      env.DB.prepare("DELETE FROM tidal_dash_manifests WHERE expires_at <= ?").bind(now()),
      env.DB.prepare("DELETE FROM tidal_hires_cache WHERE checked_at <= ?").bind(now() - HIRES_TTL),
      env.DB.prepare("DELETE FROM tidal_response_cache WHERE expires_at <= ?").bind(now()),
      env.DB.prepare("DELETE FROM tidal_upstream_429_events WHERE occurred_at < ?").bind(now() - 30 * 86400),
      env.DB.prepare("DELETE FROM tidal_device_auth WHERE expires_at <= ?").bind(now()),
    ]);
    await pruneUsage(env, now()); // the shared daily lossless counter; never throws
  },
  async fetch(request, env) {
    const lane = await openUserLane(request, env);
    if (!lane) return handle(request, env);
    if (lane.denial) return lane.denial;
    const response = await handle(request, lane.env);
    // Tidal refused the listener's token somewhere along the way: say so (the app asks them to reconnect), not "busy".
    return lane.seat.refused ? json({ error: "user_token_rejected" }, 401) : response;
  },
};

async function handle(request, env) {
    const url = new URL(request.url);
    if (request.method !== "GET" && request.method !== "POST") return json({ error: "method_not_allowed" }, 405);
    try {
      if (url.pathname === "/health" && request.method === "GET") return json({ ok: true, provider: "tidal" });
      // REDIRECT_ORIGIN (the cutover shim): before the limiter and without touching D1.
      const moved = redirectFor(url, env);
      if (moved) return moved;
      if (env.REQUEST_RL) {
        const { success } = await env.REQUEST_RL.limit({ key: networkOf(request.headers.get("CF-Connecting-IP")) });
        if (!success) return json({ error: "rate_limited" }, 429, { "Retry-After": "60" });
      }
      if (url.pathname === "/admin/device/start" && request.method === "POST") return startDeviceAuth(request, env);
      if (url.pathname === "/admin/device/poll" && request.method === "POST") return pollDeviceAuth(request, env);
      if (url.pathname === "/admin/seats/pkce" && request.method === "POST") return addPkceSeat(request, env);
      if (url.pathname === "/admin/seats/import" && request.method === "POST") return importSeats(request, env);
      if (url.pathname === "/admin/seats" && request.method === "GET") return listSeats(request, env);
      if (url.pathname === "/search" && request.method === "GET") {
        if (!authorized(request, env.ACCESS_TOKEN)) return unauthorized();
        if (env.TIDAL_RELAY_PAUSED === "1") return paused();
        return await search(url, request, env);
      }
      if (url.pathname === "/quota" && request.method === "GET") {
        if (!authorized(request, env.ACCESS_TOKEN)) return unauthorized();
        return await quotaRoute(request, env);
      }
      if (url.pathname === "/account/check" && request.method === "GET") {
        if (!authorized(request, env.ACCESS_TOKEN)) return unauthorized();
        if (!env.USER_SEAT) return json({ error: "user_token_required" }, 400);
        return await accountCheck(env);
      }
      const path = decodeURIComponent(url.pathname);
      // A pasted Tidal link: /album/<n> and /track/<n> (td:<n> works too), behind /search's own admission.
      const catalogMatch = path.match(/^\/(album|track)\/(?:td:)?([1-9]\d{0,9})$/);
      if (catalogMatch && request.method === "GET") {
        if (!authorized(request, env.ACCESS_TOKEN)) return unauthorized();
        if (env.TIDAL_RELAY_PAUSED === "1") return paused();
        return await catalog(catalogMatch[1], catalogMatch[2], request, env);
      }
      const streamMatch = path.match(/^\/stream\/(?:td:)?(\d+)$/);
      if (streamMatch && request.method === "GET") {
        if (!authorized(request, env.ACCESS_TOKEN)) return unauthorized();
        // The web lanes (?web=1 edge, ?web=mse) run on the pool's own seats; the listener's account has no use for them.
        if (env.USER_SEAT && (mseMode(url) || url.searchParams.get("web") === "1")) return json({ error: "bad_request" }, 400);
        const webRequest = isWebRequest(url);
        const buildDenial = appBuildDenial(request, env, webRequest);
        if (buildDenial) return buildDenial;
        if (env.TIDAL_RELAY_PAUSED === "1") return paused();
        const caller = env.USER_SEAT ? {} : installOf(request, env, `td:${streamMatch[1]}`, !webRequest);
        if (caller.denial) return caller.denial;
        const quota = env.USER_SEAT ? {} : await admitStream(request, env);
        if (quota.denial) return quota.denial;
        // The daily counter, shared with the Qobuz relay. Tidal's AAC (?aac=1, ?aac=only) counts like FLAC, and past
        // the cap every mode gets the 429: no uncounted AAC after it.
        const aac = aacMode(url);
        // ?web=mse is a lossless-only lane: no AAC answer can be shaped as a FLAC MPD, so it never mixes with ?aac.
        if (mseMode(url) && aac) return json({ error: "bad_request", message: "web=mse takes no aac" }, 400);
        const standing = caller.subject ? await readStanding(request, env, caller.subject, now()) : null;
        if (standing?.over) { const cap = capAnswer(standing, now()); return json(cap.body, cap.status, cap.headers); }
        const { response, upstream } = await stream(streamMatch[1], request, env, quota, aac);
        // Like Qobuz's answered-mint quota: successful streams and definitive
        // track misses count once per caller request; upstream/account failures do not.
        if (!env.USER_SEAT && (response.status === 200 || response.status === 404)) await spendStream(request, env, quota, upstream);
        if (standing) await meterLossless(response, standing);
        return response;
      }
      const dashMatch = path.match(/^\/dash\/td\/(\d+(?:x\d+)?)(?:\.mpd|\/init\.mp4)$/);
      if (dashMatch && request.method === "GET") return dash(request, dashMatch[1], env, url.pathname.endsWith("/init.mp4"));
      return json({ error: "not_found" }, 404);
    } catch (e) {
      console.error(`request failed: ${e?.name || "Error"}`);
      return json({ error: "upstream_unavailable" }, 503, { "Retry-After": "30" });
    }
}

function paused() {
  return json({ error: "tidal_relay_paused" }, 503, { "Retry-After": "600" });
}

// ---- The cutover shim (REDIRECT_ORIGIN) and the seat copy (/admin/seats, /admin/seats/import) ----
//
// The same build runs on the old and the new account. Whichever side does not hold the seats sets REDIRECT_ORIGIN to the
// other's origin: its /search, /quota, /stream/*, /album/* and /track/* then answer 307 to the same path and query
// there, plus `via=old`.
// 307 keeps the method (and body); the client keeps its headers. OkHttp drops only Authorization across hosts, so
// X-Access-Token and the X-Stash-* install signature (over "<install>:td:<n>:<ts>", not the host) verify on the other
// side. /health, /dash/* (links this side signed, up to an hour old) and /admin/* are still served here.

/**
 * REDIRECT_ORIGIN as a bare https origin, or null = unset or unusable. A loopback host (localhost, 127.0.0.1, [::1]),
 * http or https, only with REDIRECT_ALLOW_LOCAL="1" (tests, wrangler dev): in production a typo must never send
 * every phone to localhost.
 */
function redirectOrigin(env) {
  const raw = typeof env.REDIRECT_ORIGIN === "string" ? env.REDIRECT_ORIGIN.trim() : "";
  if (!raw) return null;
  try {
    const u = new URL(raw);
    const loopback = u.hostname === "127.0.0.1" || u.hostname === "localhost" || u.hostname === "[::1]";
    const bare = !u.username && !u.password && u.pathname === "/" && !u.search && !u.hash && !raw.includes("?") && !raw.includes("#");
    const allowed = loopback ? env.REDIRECT_ALLOW_LOCAL === "1" && (u.protocol === "http:" || u.protocol === "https:") : u.protocol === "https:";
    if (bare && allowed) return u.origin;
  } catch { /* reported below */ }
  // Serving locally beats redirecting every phone to a typo; the old seats are parked as 'reserve' anyway (cutover step 4).
  if (!warnedBadRedirect) { warnedBadRedirect = true; console.error("REDIRECT_ORIGIN is not a bare https origin: ignored, serving locally"); }
  return null;
}
let warnedBadRedirect = false;

/**
 * The 307 for a redirected route, or null to serve it here. The path and the query are kept byte for byte and
 * `via=old` is appended (the other side counts that lane). A request that already carries `via` is never sent on again,
 * and neither is one whose target is this very origin: two shims pointed at each other must not loop phones.
 */
function redirectFor(url, env) {
  const moves = url.pathname === "/search" || url.pathname === "/quota"
    || ["/stream/", "/album/", "/track/"].some((prefix) => url.pathname.startsWith(prefix));
  if (!moves) return null;
  const origin = redirectOrigin(env);
  if (!origin || origin === url.origin || url.searchParams.has("via")) return null;
  const location = `${origin}${url.pathname}${url.search ? `${url.search}&` : "?"}via=old`;
  return json({ error: "moved" }, 307, { Location: location });
}

/** Every column of tidal_accounts (migrations 0001-0009), in schema order. The import copies all of them. */
export const SEAT_COLUMNS = ["id", "access_token", "refresh_token", "token_expires_at", "state", "hour_key", "hour_n", "day_key", "day_n",
  "last_used_at", "generation", "refresh_lock_until", "updated_at", "cooling_until", "dead_reason", "last_playback_at", "last_call_at", "strikes", "client"];
const SEAT_TOKEN_COLUMNS = new Set(["access_token", "refresh_token"]);
const SEAT_INT_COLUMNS = new Set(["token_expires_at", "hour_n", "day_n", "last_used_at", "generation", "refresh_lock_until", "updated_at",
  "cooling_until", "last_playback_at", "last_call_at", "strikes"]);
const MAX_IMPORT_BYTES = 2 * 1024 * 1024;
const MAX_IMPORT_SEATS = 500;

/** Why one imported seat is unusable ("seats[2].state"), or null. Names the field only, never its value. */
function badSeat(seat, i) {
  const at = (column) => `seats[${i}].${column}`;
  if (!seat || typeof seat !== "object" || Array.isArray(seat)) return `seats[${i}]`;
  for (const key of Object.keys(seat)) if (!SEAT_COLUMNS.includes(key)) return at(key);
  for (const column of SEAT_COLUMNS) {
    const v = seat[column];
    if (column === "id") { if (typeof v !== "string" || !/^[A-Za-z0-9-]{1,64}$/.test(v)) return at(column); continue; }
    if (SEAT_TOKEN_COLUMNS.has(column)) { if (typeof v !== "string" || v.length > 4096 || /\s/.test(v)) return at(column); continue; }
    if (SEAT_INT_COLUMNS.has(column)) { if (!Number.isSafeInteger(v) || v < 0) return at(column); continue; }
    if (column === "state") { if (!["live", "reserve", "dead"].includes(v)) return at(column); continue; }
    if (column === "client") { if (!["device", "pkce"].includes(v)) return at(column); continue; }
    if (column === "hour_key") { if (typeof v !== "string" || !/^(?:\d{4}-\d{2}-\d{2}T\d{2})?$/.test(v)) return at(column); continue; }
    if (column === "day_key") { if (typeof v !== "string" || !/^(?:\d{4}-\d{2}-\d{2})?$/.test(v)) return at(column); continue; }
    if (column === "dead_reason") { if (typeof v !== "string" || !/^[A-Za-z0-9_ .:-]{0,200}$/.test(v)) return at(column); continue; }
  }
  // A live seat (or a reserve one, which is promoted by hand) without its tokens fails at its first call: refused here,
  // before a cutover leans on it. Only dead seats may have had their tokens wiped.
  if (seat.state !== "dead") for (const column of SEAT_TOKEN_COLUMNS) if (!seat[column]) return at(column);
  return null;
}
export { badSeat };

/** The body as text, or null past `max` bytes: counted as it arrives, so a body without Content-Length is capped too. */
async function cappedText(request, max) {
  if (!request.body) return "";
  const reader = request.body.getReader();
  const chunks = [];
  let size = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    size += value.byteLength;
    if (size > max) { await reader.cancel().catch(() => {}); return null; }
    chunks.push(value);
  }
  const all = new Uint8Array(size);
  let at = 0;
  for (const c of chunks) { all.set(c, at); at += c.byteLength; }
  return new TextDecoder().decode(all);
}

/**
 * POST /admin/seats/import (ADMIN_TOKEN): copies seats from the other account, every column as given (tokens, state,
 * counters, last_call_at, generation), so caps and pacing carry on and nobody re-links an account. Body:
 * {"seats":[{<every SEAT_COLUMNS key>}, ...]}. Every seat must name every column and nothing else, so a copy between
 * two schemas fails loudly instead of resetting a counter. One atomic batch: all seats or none.
 * Never older over newer: a seat already here is overwritten only by a copy whose `generation` (bumped by every
 * refresh and re-link) is at least its own, so a re-run, or a copy in the wrong direction, cannot put stale tokens
 * (or a stale state) over fresh ones; those seats are counted as skipped_older.
 * Answers counts only. Token values are never logged or echoed, and an error names the field, never its value.
 */
async function importSeats(request, env) {
  if (!authorized(request, env.ADMIN_TOKEN)) return unauthorized();
  if (Number(request.headers.get("content-length") || 0) > MAX_IMPORT_BYTES) return json({ error: "bad_request", message: "body too large" }, 400);
  const text = await cappedText(request, MAX_IMPORT_BYTES).catch(() => "");
  if (text === null) return json({ error: "bad_request", message: "body too large" }, 400);
  let body = null;
  try { body = JSON.parse(text); } catch { /* reported below */ }
  const seats = body && typeof body === "object" ? body.seats : null;
  if (!Array.isArray(seats) || seats.length > MAX_IMPORT_SEATS || Object.keys(body).some((k) => k !== "seats")) {
    return json({ error: "bad_request", message: `need {"seats":[...]} with at most ${MAX_IMPORT_SEATS} seats` }, 400);
  }
  for (let i = 0; i < seats.length; i++) {
    const bad = badSeat(seats[i], i);
    if (bad) return json({ error: "bad_request", message: `invalid ${bad}` }, 400);
  }
  const ids = seats.map((s) => s.id);
  if (new Set(ids).size !== ids.length) return json({ error: "bad_request", message: "duplicate seat id" }, 400);
  if (!seats.length) return json({ status: "ok", imported: 0, inserted: 0, updated: 0, skipped_older: 0 });
  const { results: existing = [] } = await env.DB.prepare("SELECT id FROM tidal_accounts WHERE id IN (SELECT value FROM json_each(?1))")
    .bind(JSON.stringify(ids)).all();
  const updates = SEAT_COLUMNS.filter((c) => c !== "id").map((c) => `${c}=excluded.${c}`).join(",");
  const sql = `INSERT INTO tidal_accounts(${SEAT_COLUMNS.join(",")}) VALUES(${SEAT_COLUMNS.map(() => "?").join(",")})
    ON CONFLICT(id) DO UPDATE SET ${updates} WHERE excluded.generation>=tidal_accounts.generation RETURNING id`;
  const results = await env.DB.batch(seats.map((s) => env.DB.prepare(sql).bind(...SEAT_COLUMNS.map((c) => s[c]))));
  const written = results.reduce((n, r) => n + (Array.isArray(r?.results) ? r.results.length : 0), 0);
  const inserted = seats.length - existing.length;
  const counts = { imported: written, inserted, updated: written - inserted, skipped_older: seats.length - written };
  console.log(`tidal_seats_import ${JSON.stringify(counts)}`);
  return json({ status: "ok", ...counts });
}

/**
 * GET /admin/seats (ADMIN_TOKEN): the pool without its tokens: every other column, plus has_access_token /
 * has_refresh_token, and counts by state. The columns are named one by one (never SELECT *), so a token cannot leak
 * through a new column either.
 */
async function listSeats(request, env) {
  if (!authorized(request, env.ADMIN_TOKEN)) return unauthorized();
  const columns = SEAT_COLUMNS.filter((c) => !SEAT_TOKEN_COLUMNS.has(c));
  const { results = [] } = await env.DB.prepare(`SELECT ${columns.join(",")},access_token<>'' AS has_access_token,refresh_token<>'' AS has_refresh_token
    FROM tidal_accounts ORDER BY id`).all();
  const seats = results.map((row) => {
    const seat = Object.fromEntries(columns.map((c) => [c, row[c]]));
    return { ...seat, has_access_token: Boolean(row.has_access_token), has_refresh_token: Boolean(row.has_refresh_token) };
  });
  const counts = { live: 0, reserve: 0, dead: 0 };
  for (const s of seats) counts[s.state] = (counts[s.state] || 0) + 1;
  return json({ now: now(), counts, seats });
}
/**
 * 503 busy. Same body for every cause so clients need no change; only Retry-After differs:
 * 300 s when seats are capped/cooling, a short value when seats are only waiting out their gap.
 */
function busy(retryAfter = 300) {
  return json({ error: "busy" }, 503, { "Retry-After": String(retryAfter) });
}
const PACING_RETRY_AFTER = 15;

/** The busy answer for "takeAccount found no seat" (`client` = the seat kind that was asked for, "" = any). */
async function noSeat(env, client = "") {
  return busy(await onlyPacingBlocks(env, client) ? PACING_RETRY_AFTER : 300);
}

/** 404 web_flac_unavailable: ?web=mse cannot be served (no web seat, or Tidal gave a CDN host browsers can't use). */
function webFlacUnavailable() { return json({ error: "web_flac_unavailable" }, 404); }

/** True when the pool has at least one live web (PKCE) seat, cooling/capped or not. Never throws (false on error). */
async function hasLivePkceSeat(env) {
  try {
    return Boolean(await env.DB.prepare("SELECT 1 AS ok FROM tidal_accounts WHERE client='pkce' AND state='live' LIMIT 1").first());
  } catch { return false; }
}

/**
 * POST /admin/seats/pkce (ADMIN_TOKEN): adds or replaces a web seat from tokens obtained with python-tidal's PKCE
 * login, which the device flow cannot produce. Body: {access_token, refresh_token, expires_in, user_id}. The row is
 * keyed by the Tidal user id like device seats, so the same account as a device seat is converted to a web seat.
 * Token values are never logged or echoed.
 */
async function addPkceSeat(request, env) {
  if (!authorized(request, env.ADMIN_TOKEN)) return unauthorized();
  if (Number(request.headers.get("content-length") || 0) > 16384) return json({ error: "bad_request" }, 400);
  const body = await request.json().catch(() => null);
  const token = (v) => typeof v === "string" && v.length >= 16 && v.length <= 4096 && !/\s/.test(v);
  const userId = typeof body?.user_id === "number" || typeof body?.user_id === "string" ? String(body.user_id) : "";
  const expiresIn = Number(body?.expires_in);
  if (!token(body?.access_token) || !token(body?.refresh_token) || !/^\d{1,20}$/.test(userId)
    || !Number.isInteger(expiresIn) || expiresIn < 60 || expiresIn > 366 * 86400) {
    return json({ error: "bad_request", message: "need access_token, refresh_token, expires_in (s), user_id" }, 400);
  }
  const previous = await env.DB.prepare("SELECT client,state FROM tidal_accounts WHERE id=?").bind(userId).first();
  await env.DB.prepare(`INSERT INTO tidal_accounts(id,access_token,refresh_token,token_expires_at,state,client,updated_at)
    VALUES(?,?,?,?,'live','pkce',?) ON CONFLICT(id) DO UPDATE SET access_token=excluded.access_token,refresh_token=excluded.refresh_token,
    token_expires_at=excluded.token_expires_at,state='live',client='pkce',dead_reason='',cooling_until=0,strikes=0,refresh_lock_until=0,
    generation=tidal_accounts.generation+1,updated_at=excluded.updated_at`)
    .bind(userId, body.access_token, body.refresh_token, now() + expiresIn, now()).run();
  console.log(`tidal_pkce_seat ${JSON.stringify({ account: userId.slice(-4), replaced: previous ? `${previous.client}/${previous.state}` : null })}`);
  return json({ status: "ok", account_id: userId, client: "pkce", state: "live", replaced: previous ? { client: previous.client, state: previous.state } : null });
}

async function startDeviceAuth(request, env) {
  if (!authorized(request, env.ADMIN_TOKEN)) return unauthorized();
  const form = new URLSearchParams({ client_id: env.TIDAL_CLIENT_ID, scope: SCOPE });
  const r = await fetch(`${AUTH}/device_authorization`, { method: "POST", headers: oauthHeaders(), body: form });
  if (!r.ok) return json({ error: "device_authorization_failed", status: r.status }, 502);
  const d = await r.json();
  const deviceCode = d.deviceCode || d.device_code;
  const userCode = d.userCode || d.user_code;
  const expiresIn = Number(d.expiresIn || d.expires_in || 300);
  const interval = Math.max(Number(d.interval || 5), 4);
  if (!deviceCode || !userCode) return json({ error: "invalid_device_authorization" }, 502);
  const requestedState = await request.clone().json().catch(() => ({}));
  const accountState = requestedState.account_state === "reserve" ? "reserve" : "live";
  await env.DB.prepare("INSERT OR REPLACE INTO tidal_device_auth(device_code,user_code,expires_at,poll_interval,next_poll_at,account_state) VALUES(?,?,?,?,?,?)")
    .bind(deviceCode, userCode, now() + expiresIn, interval, now(), accountState).run();
  return json({ verification_uri: `https://link.tidal.com/${encodeURIComponent(userCode)}`, user_code: userCode, expires_in: expiresIn, interval });
}

async function pollDeviceAuth(request, env) {
  if (!authorized(request, env.ADMIN_TOKEN)) return unauthorized();
  const body = await request.json().catch(() => ({}));
  const code = String(body.user_code || "");
  if (!code) return json({ error: "bad_request" }, 400);
  const pending = await env.DB.prepare("SELECT * FROM tidal_device_auth WHERE user_code=? AND expires_at>? LIMIT 1").bind(code, now()).first();
  if (!pending) return json({ status: "expired" }, 404);
  if (pending.next_poll_at > now()) return json({ status: "pending", retry_after: pending.next_poll_at - now() }, 202);
  await env.DB.prepare("UPDATE tidal_device_auth SET next_poll_at=? WHERE device_code=?").bind(now() + pending.poll_interval, pending.device_code).run();
  const form = new URLSearchParams({ client_id: env.TIDAL_CLIENT_ID, device_code: pending.device_code, grant_type: "urn:ietf:params:oauth:grant-type:device_code", scope: SCOPE });
  if (env.TIDAL_CLIENT_SECRET) form.set("client_secret", env.TIDAL_CLIENT_SECRET);
  const r = await fetch(`${AUTH}/token`, { method: "POST", headers: oauthHeaders(), body: form });
  const data = await r.json().catch(() => ({}));
  if (!r.ok) {
    if (["authorization_pending", "slow_down"].includes(data.error)) return json({ status: "pending", retry_after: pending.poll_interval }, 202);
    if (["expired_token", "invalid_grant"].includes(data.error)) {
      await env.DB.prepare("DELETE FROM tidal_device_auth WHERE device_code=?").bind(pending.device_code).run();
      return json({ status: "expired" }, 410);
    }
    return json({ status: "pending", retry_after: pending.poll_interval }, 202);
  }
  const userId = String(data.user?.userId || data.user?.id || data.user_id || crypto.randomUUID());
  const lifetime = Number(data.expires_in || 604800);
  await env.DB.prepare(`INSERT INTO tidal_accounts(id,access_token,refresh_token,token_expires_at,state,updated_at)
    VALUES(?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET access_token=excluded.access_token,refresh_token=excluded.refresh_token,
    token_expires_at=excluded.token_expires_at,state=excluded.state,client='device',dead_reason='',cooling_until=0,
    generation=tidal_accounts.generation+1,updated_at=excluded.updated_at`)
    .bind(userId, data.access_token, data.refresh_token || "", now() + lifetime, pending.account_state || "live", now()).run();
  await env.DB.prepare("DELETE FROM tidal_device_auth WHERE device_code=?").bind(pending.device_code).run();
  return json({ status: "authorized", account_id: userId });
}

async function search(url, request, env) {
  const query = normaliseQuery(url.searchParams.get("q") || "");
  if (!query) return json({ tracks: [] });
  const country = env.TIDAL_COUNTRY_CODE || "US";
  const key = `search:${country}:${await cacheDigest(query)}`;
  const cached = await cachedJson(env, key);
  if (cached) return cached;
  // Cache hits are free; a miss is the only search that costs Tidal, so only a miss is metered.
  const quota = env.USER_SEAT ? {} : await admitSearch(request, env);
  if (quota.denial) return quota.denial;
  if (!env.USER_SEAT && await softOpenBlocks(env)) return busy();
  if (!env.USER_SEAT && !await upstreamAllowed(request, env)) return busy(UPSTREAM_RL_RETRY_AFTER);
  const response = await searchUncached(query, country, request, env, () => spendSearch(env, quota));
  if (response.status === 200) await cacheJson(env, key, response, RESPONSE_CACHE_TTL);
  return response;
}

/**
 * Per-network daily search quota (key s:<networkTag>). Uncached searches used to spend no
 * daily quota at all, so one network could keep every seat busy; this bounds it like streams.
 * Without IP_SALT there is no network tag and only the rate limiters apply.
 */
async function admitSearch(request, env, units = 1) {
  const day = new Date().toISOString().slice(0, 10);
  const tag = networkTag(env, networkOf(request.headers.get("CF-Connecting-IP")));
  if (!tag) return { day, tag };
  const used = await dailyUsed(env, day, [`s:${tag}`]);
  // `units`: what this request may spend (a search 1; an album up to its pages), all of it within the cap.
  if ((used[`s:${tag}`] || 0) + units > positive(env.NETWORK_SEARCH_DAILY_CAP, 2000)) {
    return { denial: json({ error: "network_daily_cap" }, 429, { "Retry-After": "3600" }) };
  }
  return { day, tag };
}

async function spendSearch(env, quota) {
  if (quota.tag) await bumpDailyQuotaStmt(env.DB, quota.day, `s:${quota.tag}`).run();
}

const UPSTREAM_RL_RETRY_AFTER = 30;

/**
 * Fair share of the seats: the pool makes ~12 upstream calls/min in total while REQUEST_RL lets
 * one network send 40 requests/min, so UPSTREAM_RL (keyed like REQUEST_RL) bounds how many of a
 * network's requests may take a seat. Consulted only on the way to a seat; no binding = no limit.
 */
async function upstreamAllowed(request, env) {
  if (!env.UPSTREAM_RL) return true;
  const { success } = await env.UPSTREAM_RL.limit({ key: networkOf(request.headers.get("CF-Connecting-IP")) });
  return success;
}

/** @param onSeat called once, when the first seat is taken: the search now reaches Tidal. */
async function searchUncached(query, cc, request, env, onSeat = async () => {}) {
  let data;
  let charged = false;
  for (let attempt = 0; attempt < 2; attempt++) {
    const selected = await takeAccount(env);
    if (!selected) return noSeat(env);
    if (!charged) { charged = true; await onSeat(); }
    const account = await refreshIfNeeded(selected, env);
    if (!account) { await coolAccount(env, selected.id, 300); continue; }
    const r = await tidalFetch(`/search/tracks?query=${encodeURIComponent(query)}&limit=30&offset=0&countryCode=${cc}`, account, env);
    if (r.status === 429) {
      await onUpstream429(env, selected, "search");
      return busy();
    }
    if (r.status === 401) {
      const denial = await r.clone().json().catch(() => ({}));
      if (denial.subStatus === 4005) return searchError();
      await onSessionRefused(env, selected, "search");
      return busy();
    }
    if (r.status >= 500) { await coolAccount(env, selected.id, 300); continue; }
    // Never a 200: search() caches 200s for 5 days and the app files an empty answer as
    // "not on Tidal" for 14, so an upstream refusal must not read as "no results".
    if (!r.ok) return searchError();
    data = await r.json();
    break;
  }
  if (!data) return json({ tracks: [] }, 503);
  const tracks = (data.items || []).filter((t) => t && t.id != null && t.type !== "video").map((t) => trackRow(t));
  return json({ tracks });
}

/** One Tidal track as a /search row (the relay's contract); /album and /track rows start from the same row. */
function trackRow(t) {
  const tags = t.mediaMetadata?.tags || [];
  const quality = t.audioQuality === "HI_RES_LOSSLESS" || tags.includes("HI_RES_LOSSLESS") ? "HI_RES_LOSSLESS"
    : t.audioQuality === "LOSSLESS" || tags.includes("LOSSLESS") ? "LOSSLESS" : "HIGH";
  const cover = t.album?.cover;
  const artists = [t.artist?.name, ...(t.artists || []).map((a) => a.name)].filter((v, i, a) => v && a.indexOf(v) === i);
  const title = `${t.title || ""}${t.version ? ` (${t.version})` : ""}`;
  const artwork = cover ? `https://resources.tidal.com/images/${cover.replaceAll("-", "/")}/1280x1280.jpg` : null;
  return {
    id: `td:${t.id}`,
    title,
    artist: artists.join(", "),
    album: t.album?.title || "",
    duration: Math.round(Number(t.duration) || 0),
    artwork,
    artworkURL: artwork,
    format: "flac",
    audioQuality: quality,
    bitrate: quality === "HI_RES_LOSSLESS" ? 9216 : quality === "LOSSLESS" ? 1411 : 320,
    isrc: t.isrc || null,
    // Preserve the live relay's parental-advisory flag for explicit/clean matching.
    explicit: typeof t.explicit === "boolean" ? t.explicit : null,
  };
}

/** An upstream search refusal: uncached here, and a transient error (not a miss) to the app. */
function searchError() { return json({ error: "upstream_error" }, 502); }

// ---- /album/<n> and /track/<n>: what a pasted Tidal link opens ----
//
// GET /album/<n>: the album and its track list (up to ALBUM_MAX_PAGES pages), each track with the id /stream takes and
// its ISRC, so a listener plays it with no search. GET /track/<n>: one track's details, with its album's id. Both take
// /search's admission (the access token, the pause, the request limiter) and are metered like a search: a cache hit is
// free; a miss must fit the network's daily searches (s:<network>, NETWORK_SEARCH_DAILY_CAP) with every unit it may
// spend, and counts one unit per seat it takes, never toward a listener's stream allowance or the stream caps. The
// network's fair share (UPSTREAM_RL) is asked once, at admission; its refusal is this network's alone, so it is a 429
// network_busy, never the pool-wide 503 busy (which the web face reads as everyone's and cools down for). Misses are
// 404s with codes of their own, cached CATALOG_MISS_TTL:
// album_not_found / track_not_found (Tidal has no such id in TIDAL_COUNTRY_CODE's catalog) and album_unavailable /
// track_unavailable (Tidal refuses it here: a rights refusal, 401 subStatus 4005, or an album none of whose tracks it
// lets play), so a client tells them from a relay without these routes (404 not_found).

/** A found album or track: catalog facts rarely change. */
const CATALOG_TTL = 7 * 86400;
/** An album with a track Tidal does not let play here (yet: a pre-release, a region gap), or one read short. */
const CATALOG_PARTIAL_TTL = 6 * 3600;
/** album_not_found and friends: short, like NOT_AVAILABLE_TTL (a 429 storm has answered misses for things Tidal has). */
const CATALOG_MISS_TTL = 3600;
/** Items asked per page of Tidal's album items (python-tidal pages it by 100). */
const ALBUM_PAGE = 100;
/**
 * Pages read at most: 200 items, as many tracks as an album answer may hold (SPEC v1's cap and the web player's), so no
 * page is read that no face answers. A bigger box set answers its first 200 with complete:false.
 */
const ALBUM_MAX_PAGES = 2;

/** GET /album/<n> or /track/<n> (`kind`): from the shared cache, else from Tidal. */
async function catalog(kind, id, request, env) {
  const country = env.TIDAL_COUNTRY_CODE || "US";
  const key = `${kind}:${country}:${id}`;
  const cached = await cachedJson(env, key);
  if (cached) return cached;
  // As /search: cache hits are free, and a miss is checked against the network's daily searches before any seat, for
  // all the units it may spend (an album: one per page).
  const quota = env.USER_SEAT ? {} : await admitSearch(request, env, kind === "album" ? ALBUM_MAX_PAGES : 1);
  if (quota.denial) return quota.denial;
  if (!env.USER_SEAT && await softOpenBlocks(env)) return busy();
  if (!env.USER_SEAT && !await upstreamAllowed(request, env)) {
    return json({ error: "network_busy" }, 429, { "Retry-After": String(UPSTREAM_RL_RETRY_AFTER) });
  }
  const onSeat = () => spendSearch(env, quota);
  const cc = encodeURIComponent(country);
  const { response, ttl } = kind === "album" ? await albumUncached(id, cc, request, env, onSeat) : await trackUncached(id, cc, env, onSeat);
  if (ttl) await cacheJson(env, key, response, ttl);
  return response;
}

/**
 * The album (GET /albums/<n>), then its items 100 at a time (GET /albums/<n>/items: tracks and videos, in disc and track
 * order; videos are left out). The first page rides the album call's seat, with its token as refreshed (two calls on
 * one seat, as the v2 stream lane makes); the second, only a box set's, takes a seat of its own and one more search
 * unit. It counts toward the network's fair share but is never refused by it: the album was admitted whole, and the
 * calls before it are paid for. A page that cannot be read leaves the album unanswered and uncached (busy or an error).
 * @returns {Promise<{response: Response, ttl?: number}>} ttl: how long the answer is cached; none: not cached.
 */
async function albumUncached(id, cc, request, env, onSeat) {
  const head = await catalogCall(`/albums/${id}?countryCode=${cc}`, "album", env, { onSeat });
  if (!head.data) return catalogMiss("album", head);
  const items = [];
  let total = null;
  let read = 0;
  for (let page = 0; page < ALBUM_MAX_PAGES; page++) {
    if (page > 0) await upstreamAllowed(request, env); // counted, never refused (above)
    // Page 0 on the album call's seat; should that seat fail, its stand-in is paid for (onSeat) like any seat taken.
    const r = await catalogCall(`/albums/${id}/items?countryCode=${cc}&limit=${ALBUM_PAGE}&offset=${read}`, "album_items", env,
      page === 0 ? { seat: head.seat, onSeat } : { onSeat });
    if (!r.data) return catalogMiss("album", r);
    const list = Array.isArray(r.data.items) ? r.data.items : [];
    items.push(...list);
    read += list.length;
    const n = r.data.totalNumberOfItems;
    if (Number.isSafeInteger(n) && n >= 0) total = n;
    if (!list.length || (total !== null ? read >= total : list.length < ALBUM_PAGE)) break;
  }
  const complete = total !== null ? read >= total : read < ALBUM_PAGE * ALBUM_MAX_PAGES;
  const album = albumRow(head.data, id);
  const tracks = items.filter((x) => x?.item?.id != null && x.type !== "video").map((x) => catalogTrackRow(x.item, album));
  // Nothing on it plays here: Tidal has the album, but not for this country (or not out yet). A miss, rechecked soon.
  if (!tracks.some((t) => t.available !== false)) return catalogMiss("album", { miss: "unavailable" });
  const ttl = complete && tracks.every((t) => t.available !== false) ? CATALOG_TTL : CATALOG_PARTIAL_TTL;
  return { response: json({ album, tracks, complete }), ttl };
}

/** The track (GET /tracks/<n>, the call the hires lookup makes): its /search row, its album's id and its place on it. */
async function trackUncached(id, cc, env, onSeat) {
  const r = await catalogCall(`/tracks/${id}?countryCode=${cc}`, "track", env, { onSeat });
  if (!r.data) return catalogMiss("track", r);
  if (r.data.id == null) return { response: json({ error: "upstream_error" }, 502) };
  const track = catalogTrackRow(r.data);
  return { response: json({ track }), ttl: track.available === false ? CATALOG_PARTIAL_TTL : CATALOG_TTL };
}

/** A catalogCall without data as the answer: a miss is the 404 `<kind>_<miss>`, cached; anything else is not cached. */
function catalogMiss(kind, r) {
  if (r.response) return { response: r.response };
  return { response: json({ error: `${kind}_${r.miss}` }, 404), ttl: CATALOG_MISS_TTL };
}

/**
 * One Tidal catalog call for /album and /track. On `seat` when given (a second call on a seat this lookup already took,
 * counted with bumpSeat); else on a seat of its own, paced and counted by takeAccount and paid with `onSeat` once taken.
 * The `seat` it answers with carries the token tidalFetch refreshed, if it did, for the next call on that seat.
 * As searchUncached: a second seat only after a seat-level failure (a failed refresh, a Tidal 5xx); a 429 strikes the
 * seat and a refused session (a 401 that survived tidalFetch's refresh) takes a strike, both busy.
 * @returns {Promise<{data: object, seat: object}|{miss: "not_found"|"unavailable"}|{response: Response}>}
 */
async function catalogCall(path, endpoint, env, { seat = null, onSeat = async () => {} } = {}) {
  let charged = false;
  for (let attempt = 0; attempt < 2; attempt++) {
    let selected = attempt === 0 ? seat : null;
    let account = selected;
    if (selected) await bumpSeat(env, selected.id);
    else {
      selected = await takeAccount(env);
      if (!selected) return { response: await noSeat(env) };
      if (!charged) { charged = true; await onSeat(); }
      account = await refreshIfNeeded(selected, env);
      if (!account) { await coolAccount(env, selected.id, 300); continue; }
    }
    const budget = { calls: 0 };
    const r = await tidalFetch(path, account, env, { budget });
    if (r.status === 429) {
      await onUpstream429(env, selected, endpoint);
      return { response: busy() };
    }
    if (r.status === 401) {
      if ((await r.clone().json().catch(() => ({}))).subStatus === 4005) return { miss: "unavailable" };
      await onSessionRefused(env, selected, endpoint);
      return { response: busy() };
    }
    if (r.status === 404) return { miss: "not_found" };
    if (r.status >= 500) { await coolAccount(env, selected.id, 300); continue; }
    const data = r.ok ? await r.json().catch(() => null) : null;
    if (!data || typeof data !== "object") {
      // Tidal refusing this one request (or an unreadable answer), not the seat: never cached, never a miss.
      const details = r.ok ? {} : await r.clone().json().catch(() => ({}));
      console.warn(`tidal_catalog ${JSON.stringify({ endpoint, account: String(selected.id).slice(-4), status: r.status, subStatus: details.subStatus ?? null })}`);
      return { response: json({ error: "upstream_error" }, 502) };
    }
    return { data, seat: budget.account || account };
  }
  // Both seats failed at seat level and rest; another seat may answer shortly.
  return { response: json({ error: "upstream_unavailable" }, 503, { "Retry-After": String(PACING_RETRY_AFTER) }) };
}

/** A Tidal album as /album's `album`. Tidal's own words where it has them (audioQuality, tags, type), null where it says nothing. */
function albumRow(a, id) {
  const artists = [a.artist?.name, ...(Array.isArray(a.artists) ? a.artists : []).map((x) => x?.name)]
    .filter((v, i, all) => typeof v === "string" && v && all.indexOf(v) === i);
  const cover = typeof a.cover === "string" && /^[A-Za-z0-9-]{1,64}$/.test(a.cover) ? a.cover : null;
  const artwork = cover ? `https://resources.tidal.com/images/${cover.replaceAll("-", "/")}/1280x1280.jpg` : null;
  const releaseDate = typeof a.releaseDate === "string" && /^\d{4}-\d{2}-\d{2}/.test(a.releaseDate) ? a.releaseDate.slice(0, 10) : null;
  const year = releaseDate ? Number(releaseDate.slice(0, 4)) : null;
  return {
    id: `td:${id}`,
    title: `${a.title || ""}${a.version ? ` (${a.version})` : ""}`,
    artist: artists.join(", "),
    artists,
    releaseDate,
    year: year >= 1000 && year <= 3000 ? year : null,
    artwork,
    artworkURL: artwork,
    trackCount: whole(a.numberOfTracks),
    volumeCount: whole(a.numberOfVolumes),
    duration: whole(a.duration),
    explicit: typeof a.explicit === "boolean" ? a.explicit : null,
    audioQuality: typeof a.audioQuality === "string" && a.audioQuality ? a.audioQuality : null,
    tags: tagsOf(a),
    type: typeof a.type === "string" && a.type ? a.type : null,
    upc: typeof a.upc === "string" && a.upc ? a.upc : null,
    available: playable(a),
  };
}

/**
 * A /search row plus what an album page needs: the album's id (`albumId`, td:<n>, the id /album takes), the track's
 * place on it (`trackNumber`, `volumeNumber`: a box set's disc), whether Tidal lets it play here (`available`) and
 * Tidal's quality tags. Inside an album (`album`), the album's id, title and cover stand in for what the track leaves out.
 */
function catalogTrackRow(t, album = null) {
  const row = trackRow(t);
  if (album && !row.album) row.album = album.title;
  if (album && !row.artwork && album.artwork) { row.artwork = album.artwork; row.artworkURL = album.artwork; }
  const own = String(t.album?.id ?? "");
  const albumId = album ? album.id : /^[1-9]\d{0,9}$/.test(own) ? `td:${own}` : null;
  return { ...row, albumId, trackNumber: whole(t.trackNumber), volumeNumber: whole(t.volumeNumber), available: playable(t), tags: tagsOf(t) };
}

/** false when Tidal says it will not stream it here (streamReady or allowStreaming false), true when it says it will, null when it says neither. */
function playable(x) {
  if (x?.streamReady === false || x?.allowStreaming === false) return false;
  return x?.streamReady === true || x?.allowStreaming === true ? true : null;
}

function tagsOf(x) { return Array.isArray(x?.mediaMetadata?.tags) ? x.mediaMetadata.tags.filter((s) => typeof s === "string") : []; }
function whole(v) { return Number.isSafeInteger(v) && v >= 0 ? v : null; }

/**
 * @returns {{response: Response, upstream: boolean}} upstream = the answer cost Tidal a call
 * (a cache miss), the only kind the global daily cap is charged for.
 */
async function stream(trackId, request, env, quota = {}, aac = aacMode(new URL(request.url))) {
  const url = new URL(request.url);
  const mse = mseMode(url);
  const web = mse ? "mse" : url.searchParams.get("web") === "1" ? "web" : "app";
  // With v2 on, lossless answers get their own namespace: the v1-era lossless_unavailable entries (5 days) must
  // not hide a track v2 can now serve as FLAC. ?aac=only stays on v1, so its keys never change. ?web=mse is always v2.
  const v2 = (v2Manifests(env) || mse) && aac !== "only" ? ":v2" : "";
  const keyFor = (mode) => `stream:${env.TIDAL_COUNTRY_CODE || "US"}:${trackId}:aac=${mode}:web=${web}${v2}`;
  const noHires = skipsHires(url, aac);
  const key = keyFor(noHires ? "only-nohires" : aac);
  // ?aac=only&hires=0 (the app's AAC downloads) is served by the full ?aac=only entry when that is
  // warm: the same AAC, with a hires field the app ignores.
  const cached = await cachedJson(env, key) || (noHires ? await cachedJson(env, keyFor("only")) : null);
  if (cached) return { response: cached, upstream: false };
  if (quota.globalFull) return { response: globalCapped(), upstream: false };
  // No live web seat at all: the player's cue to stay on AAC (a 503 would make it retry). Never cached, so a seat
  // added through /admin/seats/pkce serves on the next ask.
  if (mse && !await hasLivePkceSeat(env)) return { response: webFlacUnavailable(), upstream: false };
  if (!env.USER_SEAT && await softOpenBlocks(env)) return { response: busy(), upstream: false };
  if (!env.USER_SEAT && !await upstreamAllowed(request, env)) return { response: busy(UPSTREAM_RL_RETRY_AFTER), upstream: false };
  const trace = {};
  const response = await streamUncached(trackId, request, env, aac, trace);
  let body;
  try { body = await response.clone().json(); } catch { return { response, upstream: true }; }
  if (trace.path) logV2Stream(trackId, trace, response, body);
  if (response.status === 404 && body.error === "lossless_unavailable") {
    // After a transient v2 failure the v1 verdict is cached like not_available: v2 may serve it on the next ask.
    await cacheJson(env, key, response, trace.transient ? NOT_AVAILABLE_TTL : RESPONSE_CACHE_TTL);
  } else if (response.status === 404 && body.error === "not_available") {
    await cacheJson(env, key, response, NOT_AVAILABLE_TTL);
  } else if (response.status === 404 && body.error === "web_flac_unavailable") {
    await cacheJson(env, key, response, WEB_FLAC_UNAVAILABLE_TTL);
  } else if (response.status === 200) {
    const expiresAt = streamAnswerExpiry(body);
    const ttl = expiresAt - now() - STREAM_CACHE_SAFETY;
    if (ttl > 0) await cacheJson(env, key, response, ttl);
  }
  return { response, upstream: true };
}

/**
 * ?aac=only&hires=0: Tidal's AAC without the Hi-Res metadata lookup (one Tidal call fewer). The app's AAC
 * downloads ask this way; the web player keeps ?aac=only, which reports `hires`. Counted the same.
 */
function skipsHires(url, aac) {
  return aac === "only" && url.searchParams.get("hires") === "0";
}

/** ?web=mse: the browser-MSE FLAC lane (raw MPD on CORS-open CDN URLs), served by web (PKCE) seats only. */
function mseMode(url) { return url.searchParams.get("web") === "mse"; }

/** The web player has no app install/build identity. These are its existing relay lanes. */
function isWebRequest(url) {
  const webAac = url.searchParams.get("aac") === "only" && url.searchParams.get("hires") !== "0";
  return url.searchParams.get("web") === "1" || mseMode(url) || webAac;
}

function appBuildDenial(request, env, webRequest) {
  const rawMin = env.MIN_APP_BUILD;
  const min = typeof rawMin === "string" && /^\d+$/.test(rawMin) ? Number(rawMin) : 0;
  if (!Number.isSafeInteger(min) || min <= 0 || webRequest) return null;
  const rawBuild = request.headers.get("X-Stash-App-Build") || "";
  if (!/^\d+$/.test(rawBuild)) return appTooOld(min);
  const build = Number(rawBuild);
  return Number.isSafeInteger(build) && build >= min ? null : appTooOld(min);
}

function appTooOld(min) { return json({ error: "app_too_old", min_build: min }, 426); }

/** ?aac as one of "", "1", "only": anything else is "", so callers cannot mint unbounded cache namespaces. */
function aacMode(url) {
  const aac = url.searchParams.get("aac");
  return aac === "1" || aac === "only" ? aac : "";
}

/** @param trace filled for stream()'s log line and cache TTL when the v2 path runs: path, reason, formats, bits, rate, transient. */
async function streamUncached(trackId, request, env, aac = aacMode(new URL(request.url)), trace = {}) {
  // ?aac=1: when no account can play the track losslessly, answer with Tidal's AAC
  // stream (labelled codec "aac") instead of lossless_unavailable. Opt-in so the
  // download path, which must never save AAC as FLAC, keeps the lossless-only answer.
  // ?aac=only (the web player): ask Tidal for its 320 kbps AAC straight away, for any
  // track. A browser can only play Tidal's progressive file; Hi-Res comes as DASH.
  const aacOnly = aac === "only";
  const allowAac = aac === "1" || aacOnly;
  // ?web=mse: web (PKCE) seats only, always the v2 lane first (fetch() already refused it with ?aac).
  const mse = mseMode(new URL(request.url));
  const seatKind = mse ? { client: "pkce" } : {};
  // Upstream budget: one playbackinfo call per seat taken. A second seat is only tried
  // after a seat-level failure (failed refresh, Tidal 5xx, a preview), never for a
  // track-level answer: with this client ID CD-only tracks always come back HIGH (AAC),
  // and a 4005 is a track/rights refusal, so asking another seat just burns budget.
  // TIDAL_V2_MANIFESTS=1 (lossless modes only): v2 trackManifests first, v1 HI_RES_LOSSLESS (then the AAC handling
  // below) as the fallback on the same seat. `budget` counts real upstream calls (tidalFetch's refresh retry
  // included) and holds a stream to 2 on this path, except that a seat answering with a preview hands the next
  // seat 2 of its own (the isPreviewAnswer branch); with the flag off it is never consulted.
  const useV2 = (v2Manifests(env) || mse) && !aacOnly;
  let budget = { calls: 0 };
  // The seat that answered with a preview (isPreviewAnswer), once one has: with no seat left to ask, busy, never the
  // preview; a second, different seat's preview is the track's (see the isPreviewAnswer branch).
  let previewedBy = null;
  for (let attempt = 0; attempt < STREAM_SEATS; attempt++) {
    if (useV2 && budget.calls >= 2) break;
    const account = await takeAccount(env, seatKind);
    if (!account) return noSeat(env, seatKind.client);
    const fresh = await refreshIfNeeded(account, env);
    if (!fresh) {
      await coolAccount(env, account.id, 300);
      continue;
    }
    let data;
    if (useV2 && budget.calls === 0) {
      const v2 = await v2Stream(trackId, request, env, account, fresh, allowAac, budget, trace);
      if (v2.response) return v2.response;
      if (v2.seatFailed) { await coolAccount(env, account.id, 300); continue; } // v2's 401 refresh failed: like a v1 5xx
      // A second call straight after the first on this seat, counted like tidalFetch's refresh retry. Past the
      // budget (v2 already spent a refresh retry) the app retries shortly; the seat's token is fresh by then.
      if (budget.calls >= 2) { trace.reason += "+budget"; return busy(PACING_RETRY_AFTER); }
      await bumpSeat(env, account.id);
      // No refresh retry here: v2 just used (or refreshed) this token, so a 401 now is a refusal, not an expiry.
      data = await playbackInfo(trackId, budget.account || fresh, env, "HI_RES_LOSSLESS", { budget, refresh: false });
    } else {
      data = await playbackInfo(trackId, fresh, env, aacOnly ? "HIGH" : "HI_RES_LOSSLESS", useV2 ? { budget } : undefined);
    }
    if (data.status === 401) {
      const denial = await data.clone().json().catch(() => ({}));
      if (denial.subStatus === 4005) return json({ error: "not_available" }, 404);
      await onSessionRefused(env, account, "playbackinfo");
      return busy();
    }
    if (!data.ok) {
      if (data.status === 429) {
        await onUpstream429(env, account, "playbackinfo");
        return busy();
      }
      if (data.status === 404) return json({ error: "not_available" }, 404);
      // Any other 4xx is Tidal refusing this request, not this seat: another seat gets the same.
      if (data.status < 500) return json({ error: "upstream_error" }, 502);
      await coolAccount(env, account.id, 300);
      continue;
    }
    const info = await data.json();
    // v1 asks for assetpresentation=FULL, but a seat Tidal lets play only a preview still answers, with the 30 s
    // PREVIEW's manifest, and it used to be served as the track (td:575545 "Linger", 2026-11-13: it played and was
    // saved as 0:30 under the song's 4:35 header). This seat's answer, not the track's: another seat played the same
    // album whole minutes later. So it is cooled like a 5xx and the next seat asked; with none left, busy (never
    // cached) and the app asks again later. v2 refuses its own previews (v2Stream).
    if (isPreviewAnswer(info)) {
      // The listener's own account is the only seat there is: Tidal plays it the preview, so the track is not theirs to stream.
      if (env.USER_SEAT) return json({ error: "not_available" }, 404);
      if (previewedBy !== null && String(previewedBy) !== String(account.id)) {
        // A second, different seat with only the preview of this track: the track's preview (Tidal plays 30 s of it to
        // anyone), not a second lapsed seat. Resting seats for it would let one phone re-asking the song rest the whole
        // pool, 2 seats a time, so this seat does not rest, and the answer is the track's short miss: not_available,
        // cached 6 h here (NOT_AVAILABLE_TTL) and kept 6 h by the app (its non-definitive miss), which falls back once.
        // Not lossless_unavailable: the app keeps that one 14 days, as a definitive answer about the song.
        console.warn(`tidal_preview_track ${JSON.stringify({ track: String(trackId), accounts: [String(previewedBy).slice(-4), String(account.id).slice(-4)] })}`);
        trace.reason = "preview_track";
        return json({ error: "not_available" }, 404);
      }
      console.warn(`tidal_preview ${JSON.stringify({ account: String(account.id).slice(-4), track: String(trackId) })}`);
      await coolAccount(env, account.id, 300); // the seat's own rest; takeAccount skips it for the rest of this request
      previewedBy = account.id;
      if (attempt + 1 < STREAM_SEATS) {
        // The next seat is a second ask for a seat, so it is paid from this network's fair share like one (the app
        // re-asks within seconds now, so an unpaid second seat would double what a network can take): over it, the
        // limiter's own short busy.
        if (!await upstreamAllowed(request, env)) return busy(UPSTREAM_RL_RETRY_AFTER);
        if (useV2) {
          // The preview spent this request's two calls (v2, then v1) on a seat that cannot play the track, and the
          // listener used to get busy Retry-After 300: five minutes of Opus (the app's busy pause is device-wide).
          // The next seat gets its own two, as the first had (v2 first: v1 alone caps CD tracks at AAC), so a stream
          // is still at most 2 seats x 2 calls, the ceiling the v1 path always had.
          budget = { calls: 0 };
          trace.reason = "preview"; // the log line's reason until the next seat's v2 lane writes its own
        }
      }
      continue;
    }
    if (aacOnly) return aacInfo(info, skipsHires(new URL(request.url), aac) ? undefined : await trackHires(trackId, env, request));
    if (!["LOSSLESS", "HI_RES_LOSSLESS"].includes(info.audioQuality)) {
      // The normal answer for a CD-only track with this client, not a seat problem.
      return allowAac ? aacInfo(info) : json({ error: "lossless_unavailable" }, 404);
    }
    if (mse) return mseInfo(trackId, info, env);
    const web = webEdge(request, env);
    if (web) return await edgeInfo(trackId, info, env, web);
    return await streamInfo(trackId, request, env, info, allowAac);
  }
  // A preview is one seat's answer, not the pool's: the short pacing wait while any other seat is free or only
  // waiting out its gap, so the app asks again in 15 s. Every seat resting or capped is the pool's own five minutes,
  // as when no seat could be taken at all.
  if (previewedBy !== null) return noSeat(env, seatKind.client);
  // Both seats failed at seat level (Tidal 5xx, failed refresh) and rest; another seat may answer shortly. Without a
  // Retry-After the app paused Tidal for the whole phone for its five-minute default.
  return json({ error: "upstream_unavailable" }, 503, { "Retry-After": String(PACING_RETRY_AFTER) });
}

/** Seats one /stream may take: a second only after a seat-level failure (failed refresh, Tidal 5xx, a preview). */
const STREAM_SEATS = 2;

/**
 * True when a v1 playbackinfo answer is a preview, not the track: its assetPresentation is anything but FULL, or it
 * gives a previewReason (the same test v2Stream makes of trackPresentation). An answer that says neither is FULL.
 */
function isPreviewAnswer(info) {
  return Boolean((info?.assetPresentation && String(info.assetPresentation).toUpperCase() !== "FULL") || info?.previewReason);
}

/** TIDAL_V2_MANIFESTS: "1" = on; unset, "0" or anything else = off (v1 only, as before). */
function v2Manifests(env) { return env.TIDAL_V2_MANIFESTS === "1"; }

const V2_ACCEPT = "application/vnd.api+json";
// Reasons v2 is definitively not the answer for this track (cached as long as the v1 verdict). Anything else
// (5xx, 403, timeouts, parse failures, a bad MPD) is transient: a v1 lossless_unavailable after it is cached 6 h.
const V2_DEFINITIVE = new Set(["no_flac", "drm", "preview", "not_found", "not_flac"]);

/**
 * The v2 lossless lane: GET openapi v2 /trackManifests/{id} (FLAC + FLAC_HIRES, DASH, inline data: MPD) on the
 * seat streamUncached took, through tidalFetch (same headers, 401 refresh + retry, bumpSeat). A clear FLAC MPD
 * becomes a v1-shaped DASH playbackinfo and goes through streamInfo / edgeInfo, so the app gets the same answer
 * as a v1 hi-res DASH track, and tidal_hires_cache is written from it (no metadata call needed later).
 * @returns {Promise<{response?: Response, seatFailed?: boolean, fallback?: string}>} response = final answer
 * (FLAC, or busy on a 429/refused session); seatFailed = the 401 refresh failed (seat already cooled);
 * fallback = why v1 should answer instead. Never throws.
 */
async function v2Stream(trackId, request, env, seat, account, allowAac, budget, trace) {
  // The trace is this seat's: after a preview on an earlier seat, none of that seat's fields may describe this one.
  for (const field of ["reason", "formats", "bits", "rate", "transient"]) delete trace[field];
  trace.path = "v2";
  const fallback = (reason) => {
    trace.path = "v1";
    trace.reason = reason;
    trace.transient = !V2_DEFINITIVE.has(reason);
    return { fallback: reason };
  };
  try {
    const p = new URLSearchParams({ countryCode: env.TIDAL_COUNTRY_CODE || "US", adaptive: "false", manifestType: "MPEG_DASH", uriScheme: "DATA", usage: "PLAYBACK" });
    p.append("formats", "FLAC");
    p.append("formats", "FLAC_HIRES");
    let r;
    try {
      r = await tidalFetch(`/trackManifests/${trackId}?${p}`, account, env, { base: V2_API, accept: V2_ACCEPT, budget });
    } catch { return fallback("network"); }
    if (r.status === 429) {
      trace.reason = "429";
      await onUpstream429(env, seat, "trackmanifests");
      return { response: busy() };
    }
    if (r.status === 503 && (await r.clone().json().catch(() => ({}))).error === "refresh_failed") {
      // Transient like any seat failure: the next seat answers on v1 alone, and its lossless_unavailable (v1 caps CD
      // tracks at AAC) must be cached 6 h, not the 5 days that hid a track v2 could play.
      trace.path = "v1"; trace.reason = "refresh_failed"; trace.transient = true;
      return { seatFailed: true };
    }
    if (r.status === 401) { // survived tidalFetch's refresh + retry: the same strike v1 gives
      trace.reason = "401";
      await onSessionRefused(env, seat, "trackmanifests");
      return { response: busy() };
    }
    if (r.status === 404) return fallback("not_found");
    if (!r.ok) {
      console.warn(`tidal_trackmanifests ${JSON.stringify({ account: String(seat.id).slice(-4), status: r.status })}`);
      return fallback(`http_${r.status}`);
    }
    const doc = await r.json().catch(() => null);
    const a = doc?.data?.attributes;
    if (!a || typeof a !== "object") return fallback("parse");
    const formats = Array.isArray(a.formats) ? a.formats.map(String) : [];
    trace.formats = formats;
    if (a.drmData != null) return fallback("drm");
    // Defensive: the probe saw no preview marker, but a preview/sample answer must never play as the track.
    if ((a.trackPresentation && String(a.trackPresentation).toUpperCase() !== "FULL") || a.previewReason) return fallback("preview");
    if (!formats.includes("FLAC") && !formats.includes("FLAC_HIRES")) return fallback("no_flac");
    const xml = await v2Mpd(a.uri);
    if (!xml) return fallback("manifest");
    // Every Tidal MPD declares xmlns:cenc="urn:mpeg:cenc:2013", clear or not: only a ContentProtection or pssh
    // element, or a cenc:default_KID, means the stream is encrypted.
    if (/<(?:\w+:)?ContentProtection\b|<(?:\w+:)?pssh\b|cenc:default_KID/i.test(xml)) return fallback("drm");
    if (!/codecs="[^"]*flac/i.test(xml)) return fallback("not_flac");
    // Representation id "FLAC,44100,16" / "FLAC_HIRES,48000,24"; audioSamplingRate and the format as fallbacks.
    const rep = /<(?:\w+:)?Representation\b[^>]*\bid="(FLAC(?:_HIRES)?),(\d+),(\d+)"/i.exec(xml);
    const hires = rep ? rep[1].toUpperCase() === "FLAC_HIRES" : !formats.includes("FLAC");
    const rate = Number(rep?.[2]) || Number(/audioSamplingRate="(\d+)"/i.exec(xml)?.[1]) || 44100;
    const bits = Number(rep?.[3]) || (hires ? 24 : 16);
    const sampleRate = rate >= 8000 && rate <= 768000 ? rate : 44100;
    const bitDepth = [16, 24, 32].includes(bits) ? bits : (hires ? 24 : 16);
    Object.assign(trace, { bits: bitDepth, rate: sampleRate });
    const info = { audioQuality: hires ? "HI_RES_LOSSLESS" : "LOSSLESS", manifestMimeType: "application/dash+xml", manifest: b64(new TextEncoder().encode(xml)), bitDepth, sampleRate };
    const mse = mseMode(new URL(request.url));
    const web = mse ? null : webEdge(request, env);
    const response = mse ? mseInfo(trackId, info, env) : web ? await edgeInfo(trackId, info, env, web) : await streamInfo(trackId, request, env, info, allowAac);
    if (response.status !== 200) {
      const error = (await response.clone().json().catch(() => ({}))).error;
      // A seat-level CDN verdict (this seat gets a non-CORS host): v1 on the same seat gets the same host, so it is final.
      if (error === "web_flac_unavailable") { trace.reason = "web_cdn"; return { response }; }
      return fallback(`dash_${error || response.status}`);
    }
    // v2 offered its best of FLAC/FLAC_HIRES, so a FLAC-only answer also settles "not hi-res".
    await env.DB.prepare("INSERT OR REPLACE INTO tidal_hires_cache(track_id,hires,checked_at) VALUES(?,?,?)")
      .bind(String(trackId), hires ? 1 : 0, now()).run().catch(() => {});
    return { response };
  } catch {
    return fallback("error");
  }
}

/**
 * The MPD text from v2's `uri`: an inline data: URI (uriScheme=DATA, base64 or percent-encoded), or an https link
 * on a *.tidal.com host (fetched without credentials; ~1 h signed link). null when neither works.
 */
async function v2Mpd(uri) {
  if (typeof uri !== "string") return null;
  let xml = null;
  if (uri.startsWith("data:")) {
    const comma = uri.indexOf(",");
    if (comma < 0) return null;
    const meta = uri.slice(5, comma);
    let payload = uri.slice(comma + 1);
    try {
      if (payload.includes("%")) payload = decodeURIComponent(payload);
      xml = /;base64$/i.test(meta) ? new TextDecoder().decode(Uint8Array.from(atob(payload), (c) => c.charCodeAt(0))) : payload;
    } catch { return null; }
  } else if (uri.startsWith("https://")) {
    try {
      const host = new URL(uri).hostname;
      if (host !== "tidal.com" && !host.endsWith(".tidal.com")) return null;
      const r = await fetch(uri, { headers: { "User-Agent": UA }, signal: AbortSignal.timeout(9000) });
      if (!r.ok) return null;
      xml = await r.text();
    } catch { return null; }
  }
  return xml && /<(?:\w+:)?MPD\b/.test(xml) ? xml : null;
}

/** One line per stream on the v2 path, for `wrangler tail`: which lane answered and what it was. No tokens or URLs. */
function logV2Stream(trackId, trace, response, body) {
  const line = { track: String(trackId), path: trace.path };
  if (trace.reason) line.reason = trace.reason;
  if (trace.formats) line.formats = trace.formats;
  if (trace.bits) { line.bits = trace.bits; line.rate = trace.rate; }
  line.status = response.status;
  if (body?.codec) line.codec = body.codec;
  if (body?.error) line.error = body.error;
  console.log(`tidal_stream ${JSON.stringify(line)}`);
}

function b64(bytes) { let s = ""; for (const b of bytes) s += String.fromCharCode(b); return btoa(s); }

/**
 * After takeAccount found no seat: true when some seat is free under its caps and
 * cooling but was refused only by its pacing gap, so a short retry will work.
 */
async function onlyPacingBlocks(env, client = "") {
  try {
    const { hour, day, hourly, daily } = capWindow(env);
    const row = await env.DB.prepare(`SELECT COUNT(*) AS n FROM tidal_accounts WHERE state='live' AND cooling_until<=?3
      AND (hour_key!=?1 OR hour_n<?4) AND (day_key!=?2 OR day_n<?5) AND (?6='' OR client=?6)`).bind(hour, day, now(), hourly, daily, client).first();
    return Number(row?.n) > 0;
  } catch { return false; }
}

function normaliseQuery(query) { return query.trim().replace(/\s+/gu, " ").toLocaleLowerCase("en-US"); }

async function cacheDigest(value) {
  const bytes = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(value));
  return [...new Uint8Array(bytes)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

async function cachedJson(env, key) {
  if (env.USER_SEAT) return null; // an answer made for one listener's account is never shared, and a shared one is not theirs
  try {
    const row = await env.DB.prepare("SELECT response_json FROM tidal_response_cache WHERE cache_key=? AND expires_at>? LIMIT 1")
      .bind(key, now()).first();
    if (!row) return null;
    const entry = JSON.parse(row.response_json);
    if (!entry || !Number.isInteger(entry.status) || !entry.body) return null;
    return json(entry.body, entry.status);
  } catch { return null; }
}

async function cacheJson(env, key, response, ttl) {
  if (env.USER_SEAT) return;
  try {
    const body = await response.clone().json();
    await env.DB.prepare("INSERT OR REPLACE INTO tidal_response_cache(cache_key,response_json,expires_at) VALUES(?,?,?)")
      .bind(key, JSON.stringify({ status: response.status, body }), now() + Math.floor(ttl)).run();
  } catch { /* cache failures must never fail a relay request */ }
}

async function softOpenBlocks(env) {
  const percent = Number.parseInt(env.TIDAL_SOFT_OPEN_PERCENT, 10);
  if (!Number.isInteger(percent) || percent <= 0) return false;
  const startedAt = now();
  const seconds = positive(env.TIDAL_SOFT_OPEN_SECONDS, 600);
  try {
    await env.DB.prepare("INSERT OR IGNORE INTO tidal_soft_open_state(id,started_at) VALUES(1,?)").bind(startedAt).run();
    const state = await env.DB.prepare("SELECT started_at FROM tidal_soft_open_state WHERE id=1").first();
    return Boolean(state && state.started_at + seconds > now() && Math.random() * 100 < Math.min(percent, 100));
  } catch { return false; }
}

/** A Tidal 429 on a seat: log it (event row + warning) and strike the seat. */
async function onUpstream429(env, account, endpoint) {
  await recordUpstream429(env, account, endpoint);
  await strikeSeat(env, account);
}

/**
 * A non-4005 401 that survived tidalFetch's refresh + retry. A strike, never a kill: the session
 * was just refreshed (or could not be), so this is a Tidal auth blip, and killing on it retired
 * the whole pool in a few requests. Only a refresh Tidal rejects as invalid retires a seat.
 */
async function onSessionRefused(env, account, endpoint) {
  // The listener's own token was refused (a metadata nicety refusing it proves nothing): the request answers 401.
  if (account.id === USER_SEAT_ID) { if (endpoint !== "metadata") account.refused = true; return; }
  console.warn(`tidal_session_refused ${JSON.stringify({ account: String(account.id).slice(-4), endpoint })}`);
  await strikeSeat(env, account);
}

/**
 * Cools a seat for an escalating spell. Tidal's 429 is a short burst limit with no Retry-After,
 * so the first strike rests the seat TIDAL_429_COOLDOWN_SECONDS (default 120); each strike while
 * still "hot" doubles it, up to TIDAL_429_COOLDOWN_MAX_SECONDS (default 960). A seat whose last
 * cooldown ended more than TIDAL_429_FORGIVE_SECONDS (default 1800) ago starts again at strike 1.
 */
async function strikeSeat(env, account) {
  if (account.id === USER_SEAT_ID) return;
  const t = now();
  await env.DB.prepare(`UPDATE tidal_accounts SET
      strikes=CASE WHEN cooling_until<?1-?4 THEN 1 ELSE strikes+1 END,
      cooling_until=?1+MIN(?2*(1<<CASE WHEN cooling_until<?1-?4 THEN 0 ELSE MIN(strikes,8) END),?3)
    WHERE id=?5 AND state='live'`)
    .bind(t, positive(env.TIDAL_429_COOLDOWN_SECONDS, 120), positive(env.TIDAL_429_COOLDOWN_MAX_SECONDS, 960),
      positive(env.TIDAL_429_FORGIVE_SECONDS, 1800), account.id).run();
}

async function recordUpstream429(env, account, endpoint) {
  if (account.id === USER_SEAT_ID) return;
  const event = {
    account: String(account.id).slice(-4),
    endpoint,
    status: 429,
    hour_n: Number(account.hour_n) || 0,
    day_n: Number(account.day_n) || 0,
  };
  console.warn(`tidal_upstream_429 ${JSON.stringify(event)}`);
  await env.DB.prepare("INSERT INTO tidal_upstream_429_events(account_id,endpoint,hour_n,day_n,occurred_at) VALUES(?,?,?,?,?)")
    .bind(String(account.id), endpoint, event.hour_n, event.day_n, now()).run().catch(() => {});
}

function streamAnswerExpiry(body) {
  let expiry = Number(body.expiresAt) || 0;
  const url = typeof body.url === "string" ? body.url : "";
  try {
    const parsed = new URL(url);
    const paramExpiry = Number(parsed.searchParams.get("exp")) || 0;
    if (paramExpiry) expiry = expiry ? Math.min(expiry, paramExpiry) : paramExpiry;
    const tidalTokenExpiry = /^(\d{10})~/.exec(parsed.searchParams.get("token") || "");
    if (tidalTokenExpiry) {
      const tokenExpiry = Number(tidalTokenExpiry[1]);
      expiry = expiry ? Math.min(expiry, tokenExpiry) : tokenExpiry;
    }
  } catch { /* URLs without readable expiry are not cached */ }
  return expiry;
}

function earliestTidalExpiry(manifest) {
  let expiry = 0;
  for (const match of manifest.matchAll(/[?&]token=(\d{10})~/gu)) {
    const candidate = Number(match[1]);
    if (candidate > now() && (!expiry || candidate < expiry)) expiry = candidate;
  }
  return expiry;
}

/**
 * Whether a Tidal track has a Hi-Res lossless master: the only kind this client can
 * actually fetch as FLAC (CD-quality tracks come back as AAC). Cached in D1 for 30 days.
 * A cache miss costs one metadata call on a seat of its own (paced like any call; never
 * straight after the playback call on the same seat, which is a burst). The daily stream
 * quota is untouched. No free seat → unknown, and the next play asks again.
 * @returns {Promise<boolean|undefined>} undefined when unknown; never throws.
 */
async function trackHires(trackId, env, request) {
  try {
    const row = await env.DB.prepare("SELECT hires FROM tidal_hires_cache WHERE track_id=? AND checked_at>? LIMIT 1")
      .bind(String(trackId), now() - HIRES_TTL).first();
    if (row) return row.hires === 1;
    // Over the fair share: hires stays unknown rather than refusing a stream already answered.
    if (!env.USER_SEAT && !await upstreamAllowed(request, env)) return undefined;
    const seat = await takeAccount(env);
    if (!seat) return undefined;
    const account = await refreshIfNeeded(seat, env);
    if (!account) return undefined;
    const cc = encodeURIComponent(env.TIDAL_COUNTRY_CODE || "US");
    const r = await tidalFetch(`/tracks/${trackId}?countryCode=${cc}`, account, env);
    if (r.status === 429) {
      await onUpstream429(env, seat, "metadata");
      return undefined;
    }
    if (r.status === 401 && (await r.clone().json().catch(() => ({}))).subStatus !== 4005) {
      await onSessionRefused(env, seat, "metadata");
      return undefined;
    }
    if (!r.ok) return undefined;
    const track = await r.json();
    const tags = track?.mediaMetadata?.tags;
    if (!Array.isArray(tags) && typeof track?.audioQuality !== "string") return undefined;
    const hires = (Array.isArray(tags) && tags.includes("HIRES_LOSSLESS"))
      || ["HI_RES_LOSSLESS", "HI_RES"].includes(track.audioQuality);
    await env.DB.prepare("INSERT OR REPLACE INTO tidal_hires_cache(track_id,hires,checked_at) VALUES(?,?,?)")
      .bind(String(trackId), hires ? 1 : 0, now()).run().catch(() => {});
    return hires;
  } catch {
    return undefined; // metadata is a nicety: never block playback on it
  }
}

/** Tidal's progressive AAC stream from a below-lossless playbackinfo answer, or lossless_unavailable. */
function aacInfo(info, hires) {
  if (!String(info.manifestMimeType || "").toLowerCase().includes("bts") || !info.manifest) return json({ error: "lossless_unavailable" }, 404);
  const bts = JSON.parse(new TextDecoder().decode(Uint8Array.from(atob(info.manifest), (c) => c.charCodeAt(0))));
  const codecs = String(bts.codecs || "").toLowerCase();
  const audioUrl = bts.urls?.[0];
  if (!/mp4a|aac/.test(codecs) || !audioUrl?.startsWith("https://")) return json({ error: "lossless_unavailable" }, 404);
  return json({ url: audioUrl, codec: "aac", codecs, container: "mp4", manifest: "none", audioQuality: info.audioQuality, bitDepth: 0, sampleRate: 44100, bitrate: 320, ...urlExpiry(audioUrl), ...(typeof hires === "boolean" ? { hires } : {}) });
}

/**
 * { expiresAt } (epoch seconds) for a progressive Tidal URL, read the way streamAnswerExpiry
 * reads it (token=<unix>~ / exp=), so the app knows when to re-ask; {} when it is unreadable.
 */
function urlExpiry(audioUrl) {
  const expiresAt = streamAnswerExpiry({ url: audioUrl });
  return expiresAt > 0 ? { expiresAt } : {};
}

async function streamInfo(trackId, request, env, info, allowAac = false) {
  const encoded = info.manifest;
  if (!encoded) return json({ error: "manifest_missing" }, 404);
  const bytes = Uint8Array.from(atob(encoded), (c) => c.charCodeAt(0));
  const mime = String(info.manifestMimeType || "").toLowerCase();
  const bitDepth = Number(info.bitDepth) || 16;
  const sampleRate = Number(info.sampleRate) || 44100;
  if (mime.includes("bts")) {
    const bts = JSON.parse(new TextDecoder().decode(bytes));
    const codecs = String(bts.codecs || "").toLowerCase();
    const mtype = String(bts.mimeType || "").toLowerCase();
    // Tidal can label a playbackinfo LOSSLESS while the BTS file inside is AAC.
    if (/opus|mp4a|aac|mp3|he-aac/.test(codecs) || !(codecs.includes("flac") || mtype.includes("flac") || !codecs)) {
      return allowAac ? aacInfo(info) : json({ error: "lossless_unavailable" }, 404);
    }
    const audioUrl = bts.urls?.[0];
    if (!audioUrl?.startsWith("https://")) return json({ error: "invalid_media_url" }, 502);
    return json({ url: audioUrl, codec: "flac", container: audioUrl.toLowerCase().includes(".mp4") ? "mp4" : "flac", manifest: "none", bitDepth, sampleRate, bitrate: 1411, ...urlExpiry(audioUrl) });
  }
  if (mime.includes("dash")) {
    let xml = new TextDecoder().decode(bytes);
    const init = /initialization="([^"]+)"/.exec(xml)?.[1];
    if (!init || !init.startsWith("https://")) return json({ error: "invalid_dash_manifest" }, 502);
    const manifestExpiry = earliestTidalExpiry(xml);
    const exp = Math.min(now() + 3600, manifestExpiry ? manifestExpiry - 30 : Number.MAX_SAFE_INTEGER);
    if (exp <= now() + STREAM_CACHE_SAFETY) return json({ error: "manifest_expired" }, 503);
    // The listener's own account keeps its manifests apart from the pool's (`<tag>x<track>`, tag = a hash of their token),
    // so neither can overwrite or be served the other's.
    const manifestId = env.USER_SEAT ? `${env.USER_SEAT.tag}x${trackId}` : trackId;
    await env.DB.prepare(`INSERT OR REPLACE INTO tidal_dash_manifests(track_id,manifest_xml,init_url,expires_at) VALUES(?,?,?,?)`)
      .bind(manifestId, xml, init, exp).run();
    const origin = (env.PUBLIC_HOST || new URL(request.url).origin).replace(/\/$/, "");
    const mpdPath = `/dash/td/${manifestId}.mpd`;
    const signedMpd = `${origin}${mpdPath}?exp=${exp}&sig=${await signature(dashKey(env), mpdPath, exp)}`;
    return json({ url: signedMpd, codec: "flac", container: "fmp4", manifest: "dash", bitDepth, sampleRate, bitrate: Math.max(1411, Math.floor(sampleRate * bitDepth * 2 / 1000)) });
  }
  return json({ error: "unsupported_manifest" }, 404);
}

// ?web=1 (the web player's FLAC lane): Tidal's CDN refuses Cloudflare egress and browsers with a foreign Origin, so the
// web gets the FLAC through the tidal-edge service (Deno Deploy), which Tidal does serve. The relay signs an HMAC token
// (EDGE_SECRET, shared with the edge) naming exactly the Tidal URLs it would otherwise hand out; the edge only fetches
// those. No D1 write: the token carries the MPD. Without EDGE_SECRET/EDGE_BASE, ?web=1 is ignored (normal answer).
const EDGE_TTL_S = 3500;

/** The edge origin when ?web=1 is asked for and the edge is configured, else null. */
function webEdge(request, env) {
  if (new URL(request.url).searchParams.get("web") !== "1") return null;
  if (!env.EDGE_SECRET || env.EDGE_SECRET.length < 32 || !env.EDGE_BASE) return null;
  try {
    const u = new URL(env.EDGE_BASE);
    const local = u.hostname === "127.0.0.1" || u.hostname === "localhost";
    if (u.protocol !== "https:" && !(local && u.protocol === "http:")) return null;
    return u.origin;
  } catch { return null; }
}

/** Earliest of now+EDGE_TTL_S and the expiry in Tidal's own signed URL (token=<unix>~...), when readable. */
function edgeExpiry(tidalUrl) {
  let exp = now() + EDGE_TTL_S;
  try {
    const m = /^(\d{10})~/.exec(new URL(tidalUrl).searchParams.get("token") || "");
    if (m && Number(m[1]) > now() + 60) exp = Math.min(exp, Number(m[1]) - 30);
  } catch { /* keep the default */ }
  return exp;
}

function b64url(bytes) { let s = ""; for (const b of bytes) s += String.fromCharCode(b); return btoa(s).replaceAll("+", "-").replaceAll("/", "_").replace(/=+$/, ""); }

/** Same format the edge verifies: base64url(JSON) "." base64url(HMAC-SHA256(secret, base64url(JSON))). */
export async function edgeToken(secret, payload) {
  const body = b64url(new TextEncoder().encode(JSON.stringify(payload)));
  const key = await crypto.subtle.importKey("raw", new TextEncoder().encode(secret), { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  return `${body}.${b64url(new Uint8Array(await crypto.subtle.sign("HMAC", key, new TextEncoder().encode(body))))}`;
}

/** A lossless playbackinfo answer as edge URLs: DASH -> manifest.mpd + file.flac; progressive native FLAC -> stream.flac + file.flac. */
async function edgeInfo(trackId, info, env, edge) {
  if (!info.manifest) return json({ error: "manifest_missing" }, 404);
  const text = new TextDecoder().decode(Uint8Array.from(atob(info.manifest), (c) => c.charCodeAt(0)));
  const mime = String(info.manifestMimeType || "").toLowerCase();
  const bitDepth = Number(info.bitDepth) || 16;
  const sampleRate = Number(info.sampleRate) || 44100;
  const fn = `td-${trackId}`;
  let payload, kind;
  if (mime.includes("dash")) {
    const init = /initialization="([^"]+)"/.exec(text)?.[1];
    if (!init?.startsWith("https://")) return json({ error: "invalid_dash_manifest" }, 502);
    payload = { v: 1, k: "d", exp: edgeExpiry(init.replaceAll("&amp;", "&")), x: text, fn };
    kind = "dash";
  } else if (mime.includes("bts")) {
    const bts = JSON.parse(text);
    const codecs = String(bts.codecs || "").toLowerCase();
    const audioUrl = bts.urls?.[0];
    if (/opus|mp4a|aac|mp3/.test(codecs) || !audioUrl?.startsWith("https://")) return json({ error: "lossless_unavailable" }, 404);
    // The edge's file.flac / stream.flac pass the file through as FLAC: only a native .flac file qualifies.
    if (new URL(audioUrl).pathname.toLowerCase().includes(".mp4")) return json({ error: "lossless_unavailable" }, 404);
    payload = { v: 1, k: "p", exp: edgeExpiry(audioUrl), u: audioUrl, fn };
    kind = "none";
  } else return json({ error: "unsupported_manifest" }, 404);
  const token = await edgeToken(env.EDGE_SECRET, payload);
  const t = `${edge}/t/${token}`;
  return json({
    url: kind === "dash" ? `${t}/manifest.mpd` : `${t}/stream.flac`,
    download: `${t}/file.flac`,
    codec: "flac", container: kind === "dash" ? "fmp4" : "flac", manifest: kind, edge: true,
    expiresAt: payload.exp, audioQuality: info.audioQuality, bitDepth, sampleRate,
    bitrate: Math.max(1411, Math.floor(sampleRate * bitDepth * 2 / 1000)),
  });
}

// ?web=mse (the web player's MSE FLAC lane, no proxy): a web seat's DASH MPD is handed to the browser as-is. Its
// segment URLs are CloudFront-signed (Policy/Signature/Key-Pair-Id, ~1 h) on a host that sends
// Access-Control-Allow-Origin: *, so the player fetches init + segments itself and appends them to a
// MediaSource('audio/mp4; codecs="flac"'). Nothing is stored in D1 and no relay URL is involved.

/** XML attribute/text unescaping for the five predefined entities (all an MPD URL can carry). */
function xmlText(s) {
  return s.replaceAll("&lt;", "<").replaceAll("&gt;", ">").replaceAll("&quot;", '"').replaceAll("&apos;", "'").replaceAll("&amp;", "&");
}

/** Every URL an MPD names: BaseURL text and initialization/media/sourceURL attributes, unescaped. */
export function mpdUrls(xml) {
  const urls = [];
  for (const m of xml.matchAll(/<(?:\w+:)?BaseURL\b[^>]*>([^<]*)<\/(?:\w+:)?BaseURL>/gi)) urls.push({ kind: "base", value: xmlText(m[1].trim()) });
  for (const m of xml.matchAll(/\b(?:initialization|media|sourceURL)="([^"]*)"/g)) urls.push({ kind: "segment", value: xmlText(m[1].trim()) });
  return urls.filter((u) => u.value);
}

/**
 * Epoch seconds a signed Tidal CDN URL stops working: CloudFront custom policy (Policy = CloudFront's URL-safe base64
 * of {"Statement":[{"Condition":{"DateLessThan":{"AWS:EpochTime":n}}}]}), canned policy (Expires=n), Tidal's own
 * token=<n>~ or exp=n. The earliest one present; 0 when none is readable. Never throws.
 */
export function signedUrlExpiry(u) {
  const p = u.searchParams;
  const found = [Number(p.get("Expires")), Number(p.get("exp")), Number(/^(\d{10})~/.exec(p.get("token") || "")?.[1])];
  const policy = p.get("Policy");
  if (policy) {
    try {
      const raw = atob(policy.replaceAll("-", "+").replaceAll("_", "=").replaceAll("~", "/"));
      for (const s of JSON.parse(raw)?.Statement || []) found.push(Number(s?.Condition?.DateLessThan?.["AWS:EpochTime"]));
    } catch { /* unreadable policy: the other fields may still say */ }
  }
  const valid = found.filter((n) => Number.isInteger(n) && n > 1_000_000_000);
  return valid.length ? Math.min(...valid) : 0;
}

/** The CDN hosts ?web=mse may hand out (TIDAL_MSE_CDN_HOSTS, comma-separated; default the CloudFront host). */
function mseHosts(env) {
  return String(env.TIDAL_MSE_CDN_HOSTS || MSE_CDN_HOSTS).split(",").map((h) => h.trim().toLowerCase()).filter(Boolean);
}

/**
 * A lossless DASH playbackinfo (v2-converted or v1) as the ?web=mse answer:
 * { codec:"flac", container:"fmp4", manifest:"dash", mpd, bitDepth, sampleRate, hires, expiresAt, cdn }.
 * 404 web_flac_unavailable when the browser could not play it from here: not DASH, encrypted, a relative URL with no
 * absolute BaseURL, or any host that is not one of mseHosts (e.g. sp-ad-fa, which refuses foreign Origins). Logged
 * with the reason and host only (the URLs carry signatures).
 */
function mseInfo(trackId, info, env) {
  const refuse = (reason, host) => {
    console.warn(`tidal_web_mse ${JSON.stringify({ track: String(trackId), reason, ...(host ? { host } : {}) })}`);
    return webFlacUnavailable();
  };
  if (!info.manifest) return json({ error: "manifest_missing" }, 404);
  if (!String(info.manifestMimeType || "").toLowerCase().includes("dash")) return refuse("not_dash");
  const bytes = Uint8Array.from(atob(info.manifest), (c) => c.charCodeAt(0));
  if (bytes.length > MSE_MAX_MPD_BYTES) { console.warn(`tidal_web_mse ${JSON.stringify({ track: String(trackId), reason: "mpd_size", bytes: bytes.length })}`); return json({ error: "invalid_dash_manifest" }, 502); }
  const xml = new TextDecoder().decode(bytes);
  if (!/<(?:\w+:)?MPD\b/.test(xml)) return json({ error: "invalid_dash_manifest" }, 502);
  if (/<(?:\w+:)?ContentProtection\b|<(?:\w+:)?pssh\b|cenc:default_KID/i.test(xml)) return refuse("drm");
  if (!/codecs="[^"]*flac/i.test(xml)) return json({ error: "lossless_unavailable" }, 404);
  const allowed = mseHosts(env);
  const urls = mpdUrls(xml);
  const absolute = [];
  let relative = false;
  for (const { value } of urls) {
    if (!/^[a-z][a-z0-9+.-]*:/i.test(value)) { relative = true; continue; }
    let u;
    try { u = new URL(value); } catch { return refuse("bad_url"); }
    const host = u.hostname.toLowerCase();
    if (u.protocol !== "https:" || !host.endsWith(".audio.tidal.com")) return refuse("foreign_host", host);
    if (!allowed.includes(host)) return refuse("non_cors_host", host);
    absolute.push(u);
  }
  if (relative && !urls.some((u) => u.kind === "base" && /^https:/i.test(u.value))) return refuse("relative");
  if (!absolute.length) return json({ error: "invalid_dash_manifest" }, 502);
  const expiries = absolute.map(signedUrlExpiry).filter(Boolean);
  const signed = expiries.length ? Math.min(...expiries) : 0;
  if (signed && signed <= now() + STREAM_CACHE_SAFETY) return json({ error: "manifest_expired" }, 503);
  const bitDepth = Number(info.bitDepth) || 16;
  const sampleRate = Number(info.sampleRate) || 44100;
  return json({
    codec: "flac", container: "fmp4", manifest: "dash", mpd: xml, bitDepth, sampleRate,
    hires: info.audioQuality === "HI_RES_LOSSLESS" || bitDepth > 16 || sampleRate > 48000,
    // Unreadable signatures: a short assumed life (the answer is cached until 60 s before it).
    expiresAt: signed || now() + 600,
    cdn: absolute[0].hostname.toLowerCase(),
  });
}

/**
 * HMAC key for /dash links. ACCESS_TOKEN ships in every install (effectively public), so links
 * signed with it can be forged; DASH_SIGNING_KEY (secret, >= 32 chars) replaces it. The fallback
 * keeps a deploy made before the secret exists working; links signed earlier stop verifying
 * once it is set (they last at most an hour).
 */
function dashKey(env) {
  return typeof env.DASH_SIGNING_KEY === "string" && env.DASH_SIGNING_KEY.length >= 32 ? env.DASH_SIGNING_KEY : env.ACCESS_TOKEN;
}

async function dash(request, trackId, env, isInit) {
  const url = new URL(request.url);
  if (!await validSignature(dashKey(env), url.pathname, url.searchParams.get("exp"), url.searchParams.get("sig"))) return unauthorized();
  const row = await env.DB.prepare("SELECT manifest_xml,init_url,expires_at FROM tidal_dash_manifests WHERE track_id=? AND expires_at>? LIMIT 1").bind(trackId, now()).first();
  if (!row) return json({ error: "manifest_expired" }, 404);
  if (isInit) {
    const initUrl = row.init_url.replaceAll("&amp;", "&");
    const r = await fetch(initUrl, { headers: { "User-Agent": UA }, redirect: "follow" });
    if (!r.ok) {
      // Host + status only: the init URL carries Tidal's signed token.
      console.log(`init_unavailable track=${trackId} host=${new URL(initUrl).host} status=${r.status} body=${(await r.text().catch(() => "")).slice(0, 200)}`);
      return json({ error: "init_unavailable" }, 502);
    }
    const raw = new Uint8Array(await r.arrayBuffer());
    const flac = indexOfBytes(raw, [0x66, 0x4c, 0x61, 0x43]);
    if (flac >= 0 && raw.length >= flac + 32 && raw.slice(flac + 28, flac + 32).every((b) => b === 0)) raw.set([0xac, 0x44, 0x00, 0x00], flac + 28);
    return new Response(raw, { headers: { "content-type": "audio/mp4", "content-length": String(raw.length), "cache-control": "private, max-age=300", "access-control-allow-origin": "*" } });
  }
  // Tidal's CDN answers 403 to Cloudflare egress, so the Worker cannot proxy the
  // init segment: keep Tidal's own URL in the MPD and let the player fetch it,
  // like every media segment. Set PROXY_DASH_INIT=1 to restore the proxied path.
  if (env.PROXY_DASH_INIT !== "1") {
    return new Response(row.manifest_xml, { headers: { "content-type": "application/dash+xml", "cache-control": "no-store", "access-control-allow-origin": "*" } });
  }
  const initPath = `/dash/td/${trackId}/init.mp4`;
  const exp = Math.min(row.expires_at, now() + 3600);
  const origin = (env.PUBLIC_HOST || new URL(request.url).origin).replace(/\/$/, "");
  const initUrl = `${origin}${initPath}?exp=${exp}&sig=${await signature(dashKey(env), initPath, exp)}`;
  const xml = row.manifest_xml.replace(/initialization="[^"]+"/, `initialization="${initUrl.replaceAll("&", "&amp;")}"`);
  return new Response(xml, { headers: { "content-type": "application/dash+xml", "cache-control": "no-store", "access-control-allow-origin": "*" } });
}

/**
 * Exactly ONE upstream playbackinfo call: the configured country, the requested quality.
 * Tidal answers with the best quality available up to the requested level, so asking
 * HI_RES_LOSSLESS covers hi-res and (where this client gets it) CD FLAC; a HIGH answer
 * is final. The old quality x country walk cost up to 6 calls per stream for CD-only
 * tracks, which this client never receives as FLAC, and drew Tidal 429s.
 */
async function playbackInfo(trackId, account, env, quality, opts) {
  const p = new URLSearchParams({ countryCode: env.TIDAL_COUNTRY_CODE || "US", audioquality: quality, playbackmode: "STREAM", assetpresentation: "FULL" });
  const r = await tidalFetch(`/tracks/${trackId}/playbackinfopostpaywall?${p}`, account, env, opts);
  if (!r.ok && r.status !== 429) { // a 429 is logged by the caller's onUpstream429
    // Redacted: last 4 of the seat id, status and Tidal's user message only.
    const details = await r.clone().json().catch(() => ({}));
    const userMessage = typeof details.userMessage === "string" ? details.userMessage.replace(/[\r\n]/g, " ").slice(0, 240) : null;
    console.warn(`tidal_playbackinfo ${JSON.stringify({ account: String(account.id).slice(-4), status: r.status, subStatus: details.subStatus ?? null, userMessage })}`);
  }
  return r;
}

function capWindow(env) {
  return {
    hour: new Date().toISOString().slice(0, 13),
    day: new Date().toISOString().slice(0, 10),
    hourly: positive(env.TIDAL_ACCOUNT_HOURLY_CAP, 250),
    daily: positive(env.TIDAL_ACCOUNT_DAILY_CAP, 1600),
  };
}

/**
 * Takes the least-recently-used live seat under its caps and counts one upstream call
 * against it. Every caller (search, playback, metadata) is paced alike: the seat must have
 * made no call in the last TIDAL_SEAT_MIN_GAP_SECONDS (default 20), and last_call_at is
 * stamped. Tidal's 429 is a burst limit (5 calls in 14 s tripped an idle seat), so the gap,
 * not the hourly/daily caps, is what keeps a seat under it.
 *
 * Seat kinds (tidal_accounts.client): `{ client: "pkce" }` takes web seats only (?web=mse). Without it every live
 * seat qualifies but device seats come first: a web seat serves app traffic only when no device seat is free, as
 * spare capacity, so the scarce web seats keep their gap for the web player.
 */
async function takeAccount(env, { client = "" } = {}) {
  if (env.USER_SEAT) return env.USER_SEAT; // the listener's own account: no pool, no caps, no pacing gap
  const { hour, day, hourly, daily } = capWindow(env);
  const t = now();
  const gapCutoff = t - positive(env.TIDAL_SEAT_MIN_GAP_SECONDS, 20);
  return await env.DB.prepare(`UPDATE tidal_accounts SET
      hour_n=CASE WHEN hour_key=?1 THEN hour_n+1 ELSE 1 END,hour_key=?1,
      day_n=CASE WHEN day_key=?2 THEN day_n+1 ELSE 1 END,day_key=?2,last_used_at=?3,last_call_at=?3
    WHERE id=(SELECT id FROM tidal_accounts WHERE state='live' AND cooling_until<=?3 AND (hour_key!=?1 OR hour_n<?4) AND (day_key!=?2 OR day_n<?5)
      AND last_call_at<=?6 AND (?7='' OR client=?7) ORDER BY client='pkce',last_used_at,id LIMIT 1)
    RETURNING *`).bind(hour, day, t, hourly, daily, gapCutoff, client).first();
}

/**
 * Counts one extra upstream Tidal call against a seat already taken (takeAccount counts
 * the first): the post-refresh retry in tidalFetch. Keeps hour_n/day_n equal to real
 * upstream load and restarts the seat's gap. Never throws.
 */
async function bumpSeat(env, id) {
  if (id === USER_SEAT_ID) return;
  const { hour, day } = capWindow(env);
  await env.DB.prepare(`UPDATE tidal_accounts SET
      hour_n=CASE WHEN hour_key=?1 THEN hour_n+1 ELSE 1 END,hour_key=?1,
      day_n=CASE WHEN day_key=?2 THEN day_n+1 ELSE 1 END,day_key=?2,last_call_at=?4
    WHERE id=?3`).bind(hour, day, id, now()).run().catch(() => {});
}

/**
 * Per-network cap for every answered stream (cache hit or not). The global cap protects Tidal,
 * so it only gates cache misses (stream() checks quota.globalFull): cheap cached answers from
 * many networks must not be able to exhaust it and switch Tidal off for everyone.
 * A D1 error reading the counters admits the request (logged): the seats' own hourly/daily caps, checked in
 * the same database by takeAccount, still bound what reaches Tidal, and a cache hit should not become a 503.
 */
async function admitStream(request, env) {
  const day = new Date().toISOString().slice(0, 10);
  const network = networkOf(request.headers.get("CF-Connecting-IP"));
  const tag = networkTag(env, network);
  const keys = ["global", ...(tag ? [`n:${tag}`] : [])];
  let used;
  try {
    used = await dailyUsed(env, day, keys);
  } catch (e) {
    console.error(`stream quota read failed: ${e?.name || "Error"}`);
    used = {};
  }
  const globalCap = positive(env.GLOBAL_DAILY_CAP, 34667);
  const networkCap = positive(env.NETWORK_DAILY_CAP, 2000);
  if (tag && (used[`n:${tag}`] || 0) >= networkCap) {
    return { denial: json({ error: "network_daily_cap" }, 429, { "Retry-After": "3600" }) };
  }
  return { day, tag, globalFull: (used.global || 0) >= globalCap };
}

/**
 * The verified install behind /stream and /quota. The app signs X-Stash-Install/-Ts/-Auth with the Qobuz
 * relay's key (secrets RELAY_KEY / RELAY_KEY_PREV, same values) over "<install>:<middle>:<ts>".
 * @returns {{subject: string}|{denial: Response}|{none: "legacy"|"no_key"}} legacy = no install headers at all
 * (served uncounted, as before, unless REQUIRE_INSTALL=1); no_key = RELAY_KEY unset, so headers can't be
 * checked and the counter is off.
 * A signature that fails: with REQUIRE_INSTALL=1 always a 401 with X-Stash-Server-Time. Otherwise only a skewed
 * clock is a 401 (a genuine signature whose ts is outside ±MAX_SKEW_S, so the app corrects itself from
 * X-Stash-Server-Time); any other failure (bad HMAC, wrong key, malformed headers) is logged and served as legacy,
 * uncounted, so an app with a stale key or a bug keeps playing while the counter is still optional.
 */
function installOf(request, env, middle, enforceRequired = true) {
  const h = (name) => request.headers.get(name) || "";
  const install = h("X-Stash-Install"), ts = h("X-Stash-Ts"), auth = h("X-Stash-Auth");
  const requireInstall = enforceRequired && env.REQUIRE_INSTALL === "1";
  if (!install && !ts && !auth) return requireInstall ? { denial: installUnauthorized() } : { none: "legacy" };
  if (!env.RELAY_KEY) {
    if (requireInstall) return { denial: json({ error: "server_misconfigured", message: "RELAY_KEY not set" }, 500) };
    // Lets the app ship the headers before the secret exists; the counter just stays off until it does.
    if (!warnedNoRelayKey) { warnedNoRelayKey = true; console.warn("RELAY_KEY not set: install headers ignored, daily lossless counter OFF"); }
    return { none: "no_key" };
  }
  const headers = { install, ts, auth };
  const keys = [env.RELAY_KEY, env.RELAY_KEY_PREV];
  const t = now();
  if (verifySigned(headers, middle, t, keys)) return { subject: `i:${install}` };
  if (requireInstall) return { denial: installUnauthorized() };
  // Skewed clock: the signature verifies at its own ts. Checked by verifying at ts, so a forged or junk
  // signature with an old ts is never told the server time (it is served as legacy below instead).
  const skewed = /^\d{1,12}$/.test(ts) && Math.abs(t - Number(ts)) > MAX_SKEW_S && verifySigned(headers, middle, Number(ts), keys);
  if (skewed) return { denial: installUnauthorized() };
  // Redacted: the reason and the install id's last 4 characters only; never the signature or the full id.
  console.warn(`install_signature_failed ${JSON.stringify({ route: middle === "quota" ? "quota" : "stream", install: install.slice(-4), reason: badShape(install, ts, auth) ? "malformed" : "bad_signature" })}`);
  return { none: "legacy" };
}

/** True when the install headers are missing or not shaped like the app's (partial, junk), as opposed to a bad HMAC. */
function badShape(install, ts, auth) {
  return !/^[A-Za-z0-9-]{8,64}$/.test(install) || !/^\d{1,12}$/.test(ts) || !/^[0-9a-f]{64}$/.test(auth);
}
let warnedNoRelayKey = false;

/** Same body as the access-token 401; X-Stash-Server-Time (only here) tells the app it is the install signature, and lets a skewed clock correct itself. */
function installUnauthorized() { return json({ error: "unauthorized" }, 401, { "X-Stash-Server-Time": String(now()) }); }

/**
 * After a /stream answer: a 200 that is FLAC (progressive, DASH or edge) or Tidal's AAC (?aac=1 on a CD-only track,
 * ?aac=only), a relay cache hit included, costs one unit and carries the counter headers. 404s and errors are free.
 */
async function meterLossless(response, standing) {
  if (response.status !== 200) return;
  const body = await response.clone().json().catch(() => ({}));
  if (body.codec !== "flac" && body.codec !== "aac") return;
  await spendLossless(standing);
  for (const [k, v] of Object.entries(losslessHeaders(standing))) response.headers.set(k, v);
}

/**
 * GET /quota: where the install stands today, for the app's cold start. Signed over "<install>:quota:<ts>",
 * behind REQUEST_RL like every route, never counted. 404 quota_off when the counter is off (no QUOTA_DB or no
 * RELAY_KEY): the status an older relay without the route gives too.
 */
async function quotaRoute(request, env) {
  const caller = installOf(request, env, "quota");
  if (caller.denial) return caller.denial;
  if (caller.none === "legacy") return installUnauthorized();
  const standing = caller.subject ? await readStanding(request, env, caller.subject, now()) : null;
  if (!standing) return json({ error: "quota_off" }, 404);
  return json(quotaBody(standing), 200, losslessHeaders(standing));
}

function globalCapped() { return json({ error: "global_daily_cap" }, 503, { "Retry-After": "600" }); }

/**
 * Network key for every answered stream; `global` only when the answer came from Tidal.
 * Runs after the answer exists, so a D1 error is logged and swallowed: the caller still gets its answer
 * (the counters run one short), never a 503 for a stream Tidal already answered. Never throws.
 */
async function spendStream(request, env, quota, upstream) {
  try {
    const tag = quota.tag || networkTag(env, networkOf(request.headers.get("CF-Connecting-IP")));
    const statements = upstream ? [bumpDailyQuotaStmt(env.DB, quota.day, "global")] : [];
    if (tag) statements.push(bumpDailyQuotaStmt(env.DB, quota.day, `n:${tag}`));
    if (statements.length) await env.DB.batch(statements);
  } catch (e) {
    console.error(`stream quota bump failed: ${e?.name || "Error"}`);
  }
}

/** Today's counters for `keys` in tidal_daily_quotas, as { key: n } (absent = 0). */
async function dailyUsed(env, day, keys) {
  const { results = [] } = await env.DB.prepare(
    "SELECT key, n FROM tidal_daily_quotas WHERE day = ?1 AND key IN (SELECT value FROM json_each(?2))",
  ).bind(day, JSON.stringify(keys)).all();
  return Object.fromEntries(results.map((row) => [row.key, row.n]));
}

function bumpDailyQuotaStmt(db, day, key) {
  return db.prepare(
    "INSERT INTO tidal_daily_quotas (day, key, n) VALUES (?1, ?2, 1) ON CONFLICT(day, key) DO UPDATE SET n = n + 1",
  ).bind(day, key);
}

export function networkOf(addr) {
  if (!addr) return "?";
  if (!addr.includes(":") || addr.includes(".")) return addr;
  const [head, tail] = addr.toLowerCase().split("::");
  const left = head ? head.split(":") : [];
  const right = tail ? tail.split(":") : [];
  const groups = tail === undefined ? left : [...left, ...Array(Math.max(0, 8 - left.length - right.length)).fill("0"), ...right];
  const g = [0, 1, 2, 3].map((i) => parseInt(groups[i] || "0", 16) || 0);
  return `${g[0].toString(16)}:${g[1].toString(16)}:${g[2].toString(16)}:${(g[3] >> 8).toString(16)}/56`;
}

export function networkTag(env, network) {
  return env.IP_SALT && network !== "?"
    ? createHmac("sha256", env.IP_SALT).update(network).digest("hex").slice(0, 16)
    : null;
}

async function coolAccount(env, id, seconds) {
  if (id === USER_SEAT_ID) return;
  await env.DB.prepare("UPDATE tidal_accounts SET cooling_until=? WHERE id=? AND state='live'").bind(now() + seconds, id).run();
}

async function killAccount(env, id, reason) {
  if (id === USER_SEAT_ID) return;
  await env.DB.prepare("UPDATE tidal_accounts SET state='dead',dead_reason=? WHERE id=?").bind(reason, id).run();
}

async function refreshAccount(account, env) {
  if (!account.refresh_token) return null;
  const claimed = await env.DB.prepare(`UPDATE tidal_accounts SET refresh_lock_until=? WHERE id=? AND generation=? AND refresh_lock_until<=? RETURNING *`)
    .bind(now() + 30, account.id, account.generation, now()).first();
  if (!claimed) {
    for (let i = 0; i < 10; i++) {
      await new Promise((resolve) => setTimeout(resolve, 100));
      const latest = await env.DB.prepare("SELECT * FROM tidal_accounts WHERE id=?").bind(account.id).first();
      if (!latest) return null;
      if (latest.generation !== account.generation && latest.access_token) return latest;
    }
    return null;
  }
  const r = await fetch(`${AUTH}/token`, { method: "POST", headers: oauthHeaders(), body: refreshForm(claimed, env) }).catch(() => null);
  if (!r?.ok) {
    await env.DB.prepare("UPDATE tidal_accounts SET refresh_lock_until=0 WHERE id=? AND generation=?").bind(claimed.id, claimed.generation).run();
    // Only Tidal's verdict on THIS seat's grant retires it; 5xx/network failures are cooled by the caller.
    // invalid_client is about the shared client credentials, the same for every seat: retiring on it would
    // take the whole pool down one seat at a time, so it only cools (and logs) like a transient failure.
    const error = r && (r.status === 400 || r.status === 401) ? (await r.json().catch(() => ({}))).error : null;
    if (error === "invalid_grant") await killAccount(env, claimed.id, "refresh_invalid");
    else if (error === "invalid_client") console.error(`tidal refresh: invalid_client (shared ${claimed.client === "pkce" ? "PKCE client: TIDAL_PKCE_CLIENT_SECRET" : "client"} credentials?)`);
    return null;
  }
  const d = await r.json();
  await env.DB.prepare(`UPDATE tidal_accounts SET access_token=?,refresh_token=?,token_expires_at=?,generation=generation+1,refresh_lock_until=0,updated_at=? WHERE id=? AND generation=?`)
    .bind(d.access_token, d.refresh_token || claimed.refresh_token, now() + Number(d.expires_in || 604800), now(), claimed.id, claimed.generation).run();
  return { ...claimed, access_token: d.access_token, refresh_token: d.refresh_token || claimed.refresh_token, token_expires_at: now() + Number(d.expires_in || 604800), generation: claimed.generation + 1 };
}

/**
 * The refresh_token grant for a seat's own OAuth client. Device seats: TIDAL_CLIENT_ID (+ TIDAL_CLIENT_SECRET) and the
 * scope, as always. Web (PKCE) seats: python-tidal's Session.token_refresh exactly: grant_type, refresh_token,
 * the PKCE client_id and client_secret (TIDAL_PKCE_CLIENT_SECRET), no scope.
 */
function refreshForm(account, env) {
  if (account.client === "pkce") {
    const form = new URLSearchParams({ grant_type: "refresh_token", refresh_token: account.refresh_token, client_id: env.TIDAL_PKCE_CLIENT_ID || PKCE_CLIENT_ID });
    if (env.TIDAL_PKCE_CLIENT_SECRET) form.set("client_secret", env.TIDAL_PKCE_CLIENT_SECRET);
    else console.warn("tidal refresh: TIDAL_PKCE_CLIENT_SECRET not set; a PKCE seat refresh will likely be refused");
    return form;
  }
  const form = new URLSearchParams({ client_id: env.TIDAL_CLIENT_ID, refresh_token: account.refresh_token, grant_type: "refresh_token", scope: SCOPE });
  if (env.TIDAL_CLIENT_SECRET) form.set("client_secret", env.TIDAL_CLIENT_SECRET);
  return form;
}

async function refreshIfNeeded(account, env) {
  if (account.id === USER_SEAT_ID) return account; // never refreshed: Tidal's 401 is the verdict
  if (account.token_expires_at > now() + 120) return account;
  return refreshAccount(account, env);
}

/**
 * One Tidal API call (plus one retry after a 401-triggered refresh). opts (the v2 path only; omitted = v1 as always):
 * base = API root, accept = Accept header, refresh: false = no refresh retry, budget = { calls } counted per real
 * upstream call, and budget.account = the refreshed account when a refresh happened.
 */
async function tidalFetch(path, account, env, opts = {}) {
  const base = opts.base || API;
  const headers = tidalHeaders(account.access_token, opts.accept);
  if (opts.budget) opts.budget.calls++;
  let r = await fetch(`${base}${path}`, { headers, signal: AbortSignal.timeout(9000) });
  if (r.status === 401 && account.refresh_token && opts.refresh !== false) {
    // Tidal subStatus 4005 is an asset/rights refusal, not an expired session.
    const error = await r.clone().json().catch(() => ({}));
    if (error.subStatus === 4005) return r;
    const fresh = await refreshAccount(account, env);
    // Refresh failed (lock contention, 5xx, network, or rejected and the seat retired): a seat-level
    // failure like a Tidal 5xx, so callers cool it / try another seat instead of reading a 401.
    if (!fresh) {
      await coolAccount(env, account.id, 300);
      return json({ error: "refresh_failed" }, 503);
    }
    await bumpSeat(env, account.id); // the retry is a second upstream call on this seat
    if (opts.budget) { opts.budget.calls++; opts.budget.account = fresh; }
    r = await fetch(`${base}${path}`, { headers: tidalHeaders(fresh.access_token, opts.accept), signal: AbortSignal.timeout(9000) });
  }
  return r;
}

function oauthHeaders() { return { "User-Agent": UA, Accept: "application/json", "X-Platform": "android", "X-Tidal-Platform": "android", "content-type": "application/x-www-form-urlencoded" }; }
function tidalHeaders(accessToken, accept) {
  const headers = { ...oauthHeaders() };
  delete headers["content-type"];
  if (accept) headers.Accept = accept;
  if (accessToken?.startsWith("CzET")) headers["x-tidal-token"] = accessToken;
  else headers.authorization = `Bearer ${accessToken}`;
  return headers;
}
/**
 * The listener's seat from the raw X-Tidal-User-Token value, or null when it is not a JWT. Pure (no clock, no network).
 * `exp` is the token's own expiry claim (epoch seconds, 0 when it has none). `tag` is 15 decimal digits of the token's
 * SHA-256, a stable namespace for the listener's DASH manifests that reveals nothing about the token. Never logged.
 */
export async function readUserSeat(raw) {
  if (typeof raw !== "string") return null;
  const token = raw.trim();
  if (token.length > 8192 || !JWT_SHAPE.test(token)) return null;
  let claims;
  try {
    const b64 = token.split(".")[1].replaceAll("-", "+").replaceAll("_", "/");
    claims = JSON.parse(new TextDecoder().decode(Uint8Array.from(atob(b64 + "=".repeat((4 - (b64.length % 4)) % 4)), (c) => c.charCodeAt(0))));
  } catch { return null; }
  if (!claims || typeof claims !== "object" || Array.isArray(claims)) return null;
  const exp = Number.isSafeInteger(claims.exp) && claims.exp > 0 ? claims.exp : 0;
  const digest = new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(token)));
  let n = 0;
  for (let i = 0; i < 6; i++) n = n * 256 + digest[i];
  return { id: USER_SEAT_ID, access_token: token, refresh_token: null, token_expires_at: exp || now() + 3600, client: "user", generation: 0, exp, tag: String(n).padStart(15, "0"), refused: false };
}

/**
 * The listener's-own-account lane for one request: null when the request carries no X-Tidal-User-Token (or is not a
 * route that uses one), a { denial } when it must be refused, else { env, seat }: a per-request env whose USER_SEAT
 * every seat-taking path answers with instead of the pool. TIDAL_COUNTRY_CODE becomes the listener's own country
 * (X-Tidal-User-Country, from /account/check), since Tidal's catalogue and rights follow the account's country.
 */
async function openUserLane(request, env) {
  const raw = request.headers.get(USER_TOKEN_HEADER);
  if (raw === null) return null;
  if (!USER_LANE_PATH.test(new URL(request.url).pathname)) return null;
  if (!authorized(request, env.ACCESS_TOKEN)) return { denial: unauthorized() };
  const seat = await readUserSeat(raw);
  if (!seat) return { denial: json({ error: "user_token_invalid" }, 401) };
  if (seat.exp && seat.exp <= now() + 30) return { denial: json({ error: "user_token_expired" }, 401) };
  const userEnv = { ...env, USER_SEAT: seat };
  const country = (request.headers.get(USER_COUNTRY_HEADER) || "").toUpperCase();
  if (/^[A-Z]{2}$/.test(country)) userEnv.TIDAL_COUNTRY_CODE = country;
  return { env: userEnv, seat };
}

/**
 * GET /account/check: is the listener's token good, whose is it, and does the account play lossless. Answers
 * { status: "ok" | "no_lossless", userId, country, quality, expiresAt } or 401 { status: "invalid" }. `quality` is
 * Tidal's highestSoundQuality (null when the subscription lookup fails: then "ok", since nothing says otherwise).
 */
async function accountCheck(env) {
  const seat = env.USER_SEAT;
  let session;
  try { session = await tidalFetch("/sessions", seat, env); } catch { return json({ error: "upstream_unavailable" }, 503, { "Retry-After": "15" }); }
  if (session.status === 401 || session.status === 403) return json({ status: "invalid" }, 401);
  if (session.status === 429) return busy(60);
  if (!session.ok) return json({ error: "upstream_error" }, 502);
  const info = await session.json().catch(() => null);
  const userId = info?.userId;
  if (!Number.isSafeInteger(userId) || userId <= 0) return json({ error: "upstream_error" }, 502);
  const country = typeof info.countryCode === "string" && /^[A-Z]{2}$/.test(info.countryCode) ? info.countryCode : null;
  let quality = null;
  try {
    const sub = await tidalFetch(`/users/${userId}/subscription`, seat, env);
    const body = sub.ok ? await sub.json().catch(() => null) : null;
    if (typeof body?.highestSoundQuality === "string") quality = body.highestSoundQuality;
  } catch { /* the tier is a nicety here: the answer stands without it */ }
  const lossless = quality === null || ["LOSSLESS", "HI_RES", "HI_RES_LOSSLESS"].includes(quality);
  return json({ status: lossless ? "ok" : "no_lossless", userId, country, quality, expiresAt: seat.exp || null });
}

function authorized(request, token) { return Boolean(token && request.headers.get("X-Access-Token") && constantTime(request.headers.get("X-Access-Token"), token)); }
function unauthorized() { return json({ error: "unauthorized" }, 401); }
function json(data, status = 200, extra = {}) { return new Response(JSON.stringify(data), { status, headers: { "content-type": "application/json; charset=utf-8", "cache-control": "no-store", ...extra } }); }
function now() { return Math.floor(Date.now() / 1000); }
function positive(value, fallback) { const n = Number.parseInt(value, 10); return n > 0 ? n : fallback; }
function constantTime(a, b) { if (typeof a !== "string" || typeof b !== "string" || a.length !== b.length) return false; let x = 0; for (let i = 0; i < a.length; i++) x |= a.charCodeAt(i) ^ b.charCodeAt(i); return x === 0; }
async function signature(secret, path, exp) { const key = await crypto.subtle.importKey("raw", new TextEncoder().encode(secret), { name: "HMAC", hash: "SHA-256" }, false, ["sign"]); const mac = new Uint8Array(await crypto.subtle.sign("HMAC", key, new TextEncoder().encode(`${path}:${exp}`))); return [...mac].map((b) => b.toString(16).padStart(2, "0")).join(""); }
async function validSignature(secret, path, expRaw, sig) { const exp = Number(expRaw); if (!secret || !Number.isInteger(exp) || exp < now() || exp > now() + 3700 || typeof sig !== "string") return false; return constantTime(await signature(secret, path, exp), sig); }
function indexOfBytes(haystack, needle) { outer: for (let i = 0; i <= haystack.length - needle.length; i++) { for (let j = 0; j < needle.length; j++) if (haystack[i + j] !== needle[j]) continue outer; return i; } return -1; }
