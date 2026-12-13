import test from "node:test";
import assert from "node:assert/strict";
import worker, { readUserSeat } from "../src/index.js";

/**
 * The listener's-own-account lane (X-Tidal-User-Token): a request carrying their JWT is served from a throwaway seat,
 * never touching the pool's D1 state (seats, caches, counters), never refreshing, and 401s when Tidal refuses the token.
 */
const ACCESS_TOKEN = "test-access-token";
const b64url = (o) => Buffer.from(JSON.stringify(o)).toString("base64url");
const jwt = (claims = {}) => `${b64url({ alg: "none" })}.${b64url({ uid: 4242, exp: Math.floor(Date.now() / 1000) + 3600, ...claims })}.c2ln`;

/** A D1 stub that records every statement and fails on any pool state; `allow` names the only tables a test lets through. */
function env({ allow = [] } = {}) {
  const writes = [];
  return {
    writes,
    ACCESS_TOKEN,
    TIDAL_COUNTRY_CODE: "US",
    DB: {
      prepare(sql) {
        if (!allow.some((t) => sql.includes(t))) throw new Error(`user lane touched D1: ${sql.slice(0, 80)}`);
        return { bind(...args) { writes.push({ sql, args }); return this; }, async run() {}, async first() { return null; } };
      },
    },
  };
}

function tidal(handler) {
  const real = globalThis.fetch;
  const calls = [];
  globalThis.fetch = async (url, init = {}) => {
    const u = new URL(String(url));
    calls.push({ url: u, headers: init.headers || {} });
    return handler(u) ?? new Response("{}", { status: 404 });
  };
  return { calls, restore: () => { globalThis.fetch = real; } };
}
const ok = (body) => new Response(JSON.stringify(body), { status: 200, headers: { "content-type": "application/json" } });
const req = (path, token, extra = {}) =>
  new Request(`https://relay.test${path}`, { headers: { "X-Access-Token": ACCESS_TOKEN, "X-Tidal-User-Token": token, ...extra } });

test("readUserSeat accepts a JWT, reads exp, and refuses anything else", async () => {
  const exp = Math.floor(Date.now() / 1000) + 600;
  const seat = await readUserSeat(`  ${jwt({ exp })}  `);
  assert.equal(seat.exp, exp);
  assert.equal(seat.refresh_token, null);
  assert.match(seat.tag, /^\d{15}$/);
  assert.equal((await readUserSeat(jwt({ exp }))).tag, seat.tag, "the tag is stable per token");
  assert.notEqual((await readUserSeat(jwt({ exp: exp + 1 }))).tag, seat.tag);
  for (const bad of ["", "abc", "a.b", "not a jwt.at.all", `${b64url({})}.${Buffer.from("nope").toString("base64url")}.x`, null, undefined, 5]) {
    assert.equal(await readUserSeat(bad), null, String(bad));
  }
  assert.equal((await readUserSeat(jwt({ exp: "soon" }))).exp, 0, "no usable exp claim: 0, not a crash");
});

test("the lane needs the app's access token, a JWT, and a live one", async () => {
  const e = env();
  const noApp = await worker.fetch(new Request("https://relay.test/search?q=x", { headers: { "X-Tidal-User-Token": jwt() } }), e);
  assert.equal(noApp.status, 401);
  assert.equal((await worker.fetch(req("/search?q=x", "garbage"), e)).status, 401);
  assert.equal((await (await worker.fetch(req("/search?q=x", "garbage"), e)).json()).error, "user_token_invalid");
  const expired = await worker.fetch(req("/search?q=x", jwt({ exp: Math.floor(Date.now() / 1000) - 5 })), e);
  assert.equal(expired.status, 401);
  assert.equal((await expired.json()).error, "user_token_expired");
});

test("/account/check: Bearer to Tidal, session and subscription read, no D1", async () => {
  const token = jwt();
  const t = tidal((u) => {
    if (u.pathname === "/v1/sessions") return ok({ userId: 4242, countryCode: "DE" });
    if (u.pathname === "/v1/users/4242/subscription") return ok({ highestSoundQuality: "HI_RES_LOSSLESS" });
  });
  try {
    const r = await worker.fetch(req("/account/check", token), env());
    assert.equal(r.status, 200);
    assert.deepEqual(await r.json(), { status: "ok", userId: 4242, country: "DE", quality: "HI_RES_LOSSLESS", expiresAt: (await readUserSeat(token)).exp });
    assert.equal(t.calls[0].headers.authorization, `Bearer ${token}`);
  } finally { t.restore(); }
});

test("/account/check: a lossy plan is no_lossless; Tidal refusing the token is 401 invalid; a missing user token is 400", async () => {
  let t = tidal((u) => u.pathname === "/v1/sessions" ? ok({ userId: 7, countryCode: "US" }) : ok({ highestSoundQuality: "HIGH" }));
  try {
    assert.equal((await (await worker.fetch(req("/account/check", jwt()), env())).json()).status, "no_lossless");
  } finally { t.restore(); }
  t = tidal(() => new Response("{}", { status: 401 }));
  try {
    const r = await worker.fetch(req("/account/check", jwt()), env());
    assert.equal(r.status, 401);
    assert.deepEqual(await r.json(), { status: "invalid" });
  } finally { t.restore(); }
  const none = await worker.fetch(new Request("https://relay.test/account/check", { headers: { "X-Access-Token": ACCESS_TOKEN } }), env());
  assert.equal(none.status, 400);
});

test("search runs on the listener's token and country, skips every cache, counter and seat", async () => {
  const token = jwt();
  const t = tidal((u) => u.pathname === "/v1/search/tracks" ? ok({ items: [{ id: 99, title: "Song", artist: { name: "A" }, album: { title: "B" }, duration: 200 }] }) : null);
  try {
    const e = env(); // any D1 use throws
    const r = await worker.fetch(req("/search?q=song", token, { "X-Tidal-User-Country": "de" }), e);
    assert.equal(r.status, 200);
    assert.equal((await r.json()).tracks[0].id, "td:99");
    assert.equal(t.calls.length, 1);
    assert.equal(t.calls[0].url.searchParams.get("countryCode"), "DE");
    assert.equal(t.calls[0].headers.authorization, `Bearer ${token}`);
    assert.equal(e.writes.length, 0);
  } finally { t.restore(); }
});

test("Tidal refusing the token mid-request is 401 user_token_rejected, never busy", async () => {
  const t = tidal(() => new Response("{}", { status: 401 }));
  try {
    const r = await worker.fetch(req("/search?q=song", jwt()), env());
    assert.equal(r.status, 401);
    assert.equal((await r.json()).error, "user_token_rejected");
  } finally { t.restore(); }
});

test("stream: FLAC from the listener's seat with no install headers, no counter, no cache", async () => {
  const token = jwt();
  const manifest = Buffer.from(JSON.stringify({ codecs: "flac", mimeType: "audio/flac", urls: ["https://lgf.audio.tidal.com/x.flac?token=1"] })).toString("base64");
  const t = tidal((u) => u.pathname.endsWith("/playbackinfopostpaywall")
    ? ok({ audioQuality: "LOSSLESS", manifestMimeType: "application/vnd.tidal.bts", manifest, bitDepth: 16, sampleRate: 44100 }) : null);
  try {
    const e = env();
    const r = await worker.fetch(req("/stream/td:555", token), e);
    assert.equal(r.status, 200);
    const body = await r.json();
    assert.equal(body.codec, "flac");
    assert.equal(e.writes.length, 0);
    assert.equal(t.calls.length, 1);
  } finally { t.restore(); }
});

test("stream: a preview-only answer is not_available (their account cannot play it), and the web lanes are refused", async () => {
  const t = tidal((u) => u.pathname.endsWith("/playbackinfopostpaywall") ? ok({ audioQuality: "LOSSLESS", assetPresentation: "PREVIEW", manifest: "e30=", manifestMimeType: "application/vnd.tidal.bts" }) : null);
  try {
    const r = await worker.fetch(req("/stream/td:555", jwt()), env());
    assert.equal(r.status, 404);
    assert.equal((await r.json()).error, "not_available");
    assert.equal((await worker.fetch(req("/stream/td:555?web=mse", jwt()), env())).status, 400);
    assert.equal((await worker.fetch(req("/stream/td:555?web=1", jwt()), env())).status, 400);
  } finally { t.restore(); }
});

test("stream: a Hi-Res DASH manifest is stored under the listener's own id, not the track's", async () => {
  const mpd = '<MPD><SegmentTemplate initialization="https://sp-ad-fa.audio.tidal.com/init.mp4?token=test" media="https://audio.tidal.com/$Number$" /></MPD>';
  const t = tidal((u) => u.pathname.endsWith("/playbackinfopostpaywall")
    ? ok({ audioQuality: "HI_RES_LOSSLESS", manifestMimeType: "application/dash+xml", manifest: Buffer.from(mpd).toString("base64"), bitDepth: 24, sampleRate: 96000 }) : null);
  try {
    const token = jwt();
    const e = env({ allow: ["tidal_dash_manifests"] });
    const r = await worker.fetch(req("/stream/td:555", token), e);
    assert.equal(r.status, 200);
    const { tag } = await readUserSeat(token);
    const insert = e.writes.find((w) => w.sql.includes("INSERT OR REPLACE INTO tidal_dash_manifests"));
    assert.equal(insert.args[0], `${tag}x555`);
    assert.match((await r.json()).url, new RegExp(`/dash/td/${tag}x555\\.mpd\\?exp=\\d+&sig=`));
  } finally { t.restore(); }
});
