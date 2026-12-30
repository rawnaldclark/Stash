import test from "node:test";
import assert from "node:assert/strict";
import worker, { networkOf, networkTag } from "../src/index.js";

const ACCESS_TOKEN = "test-access-token";
const MPD = '<MPD><SegmentTemplate initialization="https://sp-ad-fa.audio.tidal.com/init.mp4?token=test" media="https://audio.tidal.com/$Number$" /></MPD>';

/**
 * `pool: true` simulates tidal_accounts selection (caps, cooling, per-seat call gap, LRU)
 * and mutates `accounts` in place; otherwise takeAccount hands out `accounts` in order.
 */
function fixture({ tidalResponse, account = liveAccount(), accounts = [account], pool = false } = {}) {
  const eligible = (a, [hour, day, t, hourly, daily]) => (a.state || "live") === "live" && (a.cooling_until || 0) <= t
    && (a.hour_key !== hour || a.hour_n < hourly) && (a.day_key !== day || a.day_n < daily);
  const bump = (a, hour, day) => {
    a.hour_n = a.hour_key === hour ? a.hour_n + 1 : 1; a.hour_key = hour;
    a.day_n = a.day_key === day ? a.day_n + 1 : 1; a.day_key = day;
  };
  const manifests = new Map();
  const calls = [];
  const dbWrites = [];
  const dailyQuotas = new Map();
  const hiresCache = new Map();
  const responseCache = new Map();
  const upstream429Events = [];
  let softOpenState = null;
  const accountCaps = [];
  let nextAccount = 0;
  const env = {
    ACCESS_TOKEN,
    ADMIN_TOKEN: "test-admin-token",
    TIDAL_CLIENT_ID: "test-client-id",
    TIDAL_COUNTRY_CODE: "US",
    DB: {
      prepare(sql) {
        return {
          args: [],
          bind(...args) { this.args = args; return this; },
          async first() {
            if (sql.includes("hour_n=CASE") && sql.includes("RETURNING *")) {
              accountCaps.push({ hourly: this.args[3], daily: this.args[4] });
              if (!pool) return accounts[nextAccount++] || null;
              const [hour, day, t, , , gapCutoff] = this.args;
              const pick = accounts
                .filter((a) => eligible(a, this.args) && (a.last_call_at || 0) <= gapCutoff)
                .sort((x, y) => (x.last_used_at || 0) - (y.last_used_at || 0))[0];
              if (!pick) return null;
              bump(pick, hour, day);
              pick.last_used_at = t;
              pick.last_call_at = t;
              return { ...pick };
            }
            if (sql.includes("COUNT(*) AS n FROM tidal_accounts")) {
              return pool ? { n: accounts.filter((a) => eligible(a, this.args)).length } : null;
            }
            if (sql.includes("SELECT manifest_xml,init_url,expires_at")) return manifests.get(this.args[0]) || null;
            if (sql.includes("FROM tidal_response_cache")) {
              const hit = responseCache.get(this.args[0]);
              return hit && hit.expires_at > this.args[1] ? { response_json: hit.response_json } : null;
            }
            if (sql.includes("FROM tidal_soft_open_state")) return softOpenState;
            if (sql.includes("FROM tidal_hires_cache")) {
              const hit = hiresCache.get(this.args[0]);
              return hit && hit.checked_at > this.args[1] ? { hires: hit.hires } : null;
            }
            return null;
          },
          async run() {
            dbWrites.push({ sql, args: this.args });
            if (pool && sql.includes("hour_n=CASE") && sql.includes("WHERE id=?3")) {
              const [hour, day, id] = this.args;
              const seat = accounts.find((a) => a.id === id);
              if (seat) bump(seat, hour, day);
            }
            if (pool && sql.includes("SET cooling_until=? WHERE id=? AND state='live'")) { // coolAccount
              const [until, id] = this.args;
              const seat = accounts.find((a) => a.id === id && (a.state || "live") === "live");
              if (seat) seat.cooling_until = until;
            }
            if (sql.includes("INSERT INTO tidal_daily_quotas")) {
              const [day, key] = this.args;
              const mapKey = `${day}:${key}`;
              dailyQuotas.set(mapKey, (dailyQuotas.get(mapKey) || 0) + 1);
            }
            if (sql.includes("INTO tidal_hires_cache")) {
              const [trackId, hires, checkedAt] = this.args;
              hiresCache.set(trackId, { hires, checked_at: checkedAt });
            }
            if (sql.includes("INTO tidal_response_cache")) {
              const [key, responseJson, expiresAt] = this.args;
              responseCache.set(key, { response_json: responseJson, expires_at: expiresAt });
            }
            if (sql.includes("INTO tidal_soft_open_state")) {
              if (!softOpenState) softOpenState = { started_at: this.args[0] };
            }
            if (sql.includes("INTO tidal_upstream_429_events")) {
              const [accountId, endpoint, hourN, dayN, occurredAt] = this.args;
              upstream429Events.push({ account_id: accountId, endpoint, hour_n: hourN, day_n: dayN, occurred_at: occurredAt });
            }
            if (sql.includes("INSERT OR REPLACE INTO tidal_dash_manifests")) {
              const [trackId, manifestXml, initUrl, expiresAt] = this.args;
              manifests.set(trackId, { manifest_xml: manifestXml, init_url: initUrl, expires_at: expiresAt });
            }
            return { success: true };
          },
          async all() {
            if (sql.includes("FROM tidal_daily_quotas")) {
              const [day, keysJson] = this.args;
              const keys = JSON.parse(keysJson);
              return { results: keys.flatMap((key) => {
                const n = dailyQuotas.get(`${day}:${key}`) || 0;
                return n ? [{ key, n }] : [];
              }) };
            }
            return { results: [] };
          },
        };
      },
      async batch(statements) {
        for (const statement of statements) await statement.run();
        return statements.map(() => ({ success: true }));
      },
    },
  };

  const fetchTidal = async (url, options) => {
    calls.push({ url: String(url), options });
    if (tidalResponse) return tidalResponse(String(url), options);
    return new Response(JSON.stringify({ items: [] }), { status: 200 });
  };

  return { env, accounts, calls, manifests, fetchTidal, dbWrites, dailyQuotas, accountCaps, hiresCache, responseCache, upstream429Events, get softOpenState() { return softOpenState; } };
}

function liveAccount() {
  return {
    id: "test-account",
    access_token: "test-tidal-access-token",
    refresh_token: "test-tidal-refresh-token",
    token_expires_at: Math.floor(Date.now() / 1000) + 3600,
    generation: 1,
    hour_n: 1,
    day_n: 1,
  };
}

async function withFetch(t, fetchImpl, action) {
  const original = globalThis.fetch;
  globalThis.fetch = fetchImpl;
  try { return await action(); } finally { globalThis.fetch = original; }
}

function authorizedRequest(path, method = "GET", extraHeaders = {}) {
  return new Request(`https://relay.example${path}`, {
    method,
    headers: { "X-Access-Token": ACCESS_TOKEN, ...extraHeaders },
  });
}

function losslessResponse() {
  return playbackInfo("LOSSLESS", "application/vnd.tidal.bts",
    JSON.stringify({ mimeType: "audio/flac", codecs: "flac", urls: ["https://cdn.example/track.flac"] }));
}

function playbackInfo(audioQuality, manifestMimeType, payload) {
  return new Response(JSON.stringify({
    audioQuality,
    manifestMimeType,
    manifest: Buffer.from(payload).toString("base64"),
    bitDepth: 24,
    sampleRate: 96000,
  }), { status: 200 });
}

test("health and route/auth gates", async () => {
  const f = fixture();
  await withFetch(null, f.fetchTidal, async () => {
    const health = await worker.fetch(new Request("https://relay.example/health"), f.env);
    assert.equal(health.status, 200);
    assert.deepEqual(await health.json(), { ok: true, provider: "tidal" });

    const unauthorized = await worker.fetch(new Request("https://relay.example/search?q=test"), f.env);
    assert.equal(unauthorized.status, 401);
    assert.equal(f.calls.length, 0);

    const unknown = await worker.fetch(new Request("https://relay.example/nope"), f.env);
    assert.equal(unknown.status, 404);
  });
});

test("request limiter protects provider routes while health remains available", async () => {
  const f = fixture();
  f.env.REQUEST_RL = { limit: async () => ({ success: false }) };

  await withFetch(null, f.fetchTidal, async () => {
    const limited = await worker.fetch(authorizedRequest("/search?q=test"), f.env);
    assert.equal(limited.status, 429);
    assert.equal(limited.headers.get("retry-after"), "60");

    const health = await worker.fetch(new Request("https://relay.example/health"), f.env);
    assert.equal(health.status, 200);
  });
});

test("request limiter keys IPv6 clients by their /56 network", async () => {
  const f = fixture();
  let limitKey;
  f.env.REQUEST_RL = { limit: async ({ key }) => { limitKey = key; return { success: true }; } };
  await withFetch(null, f.fetchTidal, async () => {
    await worker.fetch(authorizedRequest("/search?q=test", "GET", { "CF-Connecting-IP": "2001:db8:abcd:12:3456::1" }), f.env);
  });
  assert.equal(limitKey, "2001:db8:abcd:0/56");
});

test("per-account cap defaults use the Tidal pool limits", async () => {
  const f = fixture();
  await withFetch(null, f.fetchTidal, async () => {
    await worker.fetch(authorizedRequest("/search?q=test"), f.env);
  });
  assert.deepEqual(f.accountCaps[0], { hourly: 250, daily: 1600 });
});

test("an exhausted pool returns busy with a five-minute retry before contacting Tidal", async () => {
  const f = fixture({ accounts: [] });
  await withFetch(null, f.fetchTidal, async () => {
    for (const path of ["/search?q=example", "/stream/td:321"]) {
      const response = await worker.fetch(authorizedRequest(path), f.env);
      assert.equal(response.status, 503);
      assert.equal(response.headers.get("retry-after"), "300");
      assert.deepEqual(await response.json(), { error: "busy" });
    }
  });
  assert.equal(f.calls.length, 0);
});

test("soft-open sheds the configured share of cache misses for its one-time window", async () => {
  const f = fixture();
  f.env.TIDAL_SOFT_OPEN_PERCENT = "100";
  f.env.TIDAL_SOFT_OPEN_SECONDS = "600";
  await withFetch(null, f.fetchTidal, async () => {
    const first = await worker.fetch(authorizedRequest("/search?q=soft-open"), f.env);
    const second = await worker.fetch(authorizedRequest("/stream/td:321"), f.env);
    for (const response of [first, second]) {
      assert.equal(response.status, 503);
      assert.equal(response.headers.get("retry-after"), "300");
      assert.deepEqual(await response.json(), { error: "busy" });
    }
  });
  assert.ok(f.softOpenState?.started_at);
  assert.equal(f.calls.length, 0);
  assert.equal(f.accountCaps.length, 0);
});

test("Tidal search 429 cools that account and returns busy without caching an empty result", async () => {
  const f = fixture({ tidalResponse: async () => new Response("{}", { status: 429, headers: { "Retry-After": "60" } }) });
  await withFetch(null, f.fetchTidal, async () => {
    const response = await worker.fetch(authorizedRequest("/search?q=example"), f.env);
    assert.equal(response.status, 503);
    assert.deepEqual(await response.json(), { error: "busy" });
    assert.equal(response.headers.get("retry-after"), "300");
  });
  assert.equal(f.calls.length, 1);
  assert.equal(f.responseCache.size, 0);
  assert.ok(f.dbWrites.some(({ sql, args }) => sql.includes("strikes=") && args[1] === 120 && args[2] === 960), "first strike: 120 s, capped at 960");
  assert.deepEqual(f.upstream429Events.map(({ endpoint, hour_n, day_n }) => ({ endpoint, hour_n, day_n })), [{ endpoint: "search", hour_n: 1, day_n: 1 }]);
});

test("Tidal playback-info 429 cools that account and returns busy without caching a track miss", async () => {
  const f = fixture({ tidalResponse: async () => new Response("{}", { status: 429, headers: { "Retry-After": "60" } }) });
  await withFetch(null, f.fetchTidal, async () => {
    const response = await worker.fetch(authorizedRequest("/stream/td:321"), f.env);
    assert.equal(response.status, 503);
    assert.deepEqual(await response.json(), { error: "busy" });
    assert.equal(response.headers.get("retry-after"), "300");
  });
  assert.equal(f.calls.length, 1, "a 429 is not retried across qualities or regions");
  assert.equal(f.responseCache.size, 0);
  assert.ok(f.dbWrites.some(({ sql, args }) => sql.includes("strikes=") && args[1] === 120 && args[2] === 960), "first strike: 120 s, capped at 960");
  assert.deepEqual(f.upstream429Events.map(({ endpoint, hour_n, day_n }) => ({ endpoint, hour_n, day_n })), [{ endpoint: "playbackinfo", hour_n: 1, day_n: 1 }]);
});

test("global daily stream cap allows requests to the cap and blocks the next one", async () => {
  const accounts = Array.from({ length: 4 }, (_, i) => ({ ...liveAccount(), id: `account-${i}` }));
  const f = fixture({ accounts, tidalResponse: async () => losslessResponse() });
  f.env.GLOBAL_DAILY_CAP = "2";
  f.env.NETWORK_DAILY_CAP = "10";
  f.env.IP_SALT = "test-salt";
  const headers = { "CF-Connecting-IP": "192.0.2.15" };

  await withFetch(null, f.fetchTidal, async () => {
    assert.equal((await worker.fetch(authorizedRequest("/stream/td:321", "GET", headers), f.env)).status, 200);
    assert.equal((await worker.fetch(authorizedRequest("/stream/td:322", "GET", headers), f.env)).status, 200);
    const limited = await worker.fetch(authorizedRequest("/stream/td:323", "GET", headers), f.env);
    assert.equal(limited.status, 503);
    assert.deepEqual(await limited.json(), { error: "global_daily_cap" });
  });

  const day = new Date().toISOString().slice(0, 10);
  const networkKey = `n:${networkTag(f.env, networkOf(headers["CF-Connecting-IP"]))}`;
  assert.equal(f.dailyQuotas.get(`${day}:global`), 2);
  assert.equal(f.dailyQuotas.get(`${day}:${networkKey}`), 2);
});

test("cache hits never charge or hit the global cap; the network key is charged for every answer", async () => {
  const expiry = Math.floor(Date.now() / 1000) + 1800;
  const cachedFlac = JSON.stringify({ mimeType: "audio/flac", codecs: "flac", urls: [`https://cdn.example/t.flac?token=${expiry}~sig`] });
  const f = fixture({ accounts: [liveAccount(), liveAccount()], tidalResponse: async () => playbackInfo("LOSSLESS", "application/vnd.tidal.bts", cachedFlac) });
  f.env.GLOBAL_DAILY_CAP = "1";
  f.env.NETWORK_DAILY_CAP = "10";
  f.env.IP_SALT = "test-salt";
  const day = new Date().toISOString().slice(0, 10);
  await withFetch(null, f.fetchTidal, async () => {
    assert.equal((await worker.fetch(authorizedRequest("/stream/td:321", "GET", { "CF-Connecting-IP": "192.0.2.15" }), f.env)).status, 200);
    for (const ip of ["192.0.2.16", "192.0.2.17", "192.0.2.15"]) {
      assert.equal((await worker.fetch(authorizedRequest("/stream/td:321", "GET", { "CF-Connecting-IP": ip }), f.env)).status, 200, `cache hit from ${ip}`);
    }
    const miss = await worker.fetch(authorizedRequest("/stream/td:999", "GET", { "CF-Connecting-IP": "192.0.2.16" }), f.env);
    assert.equal(miss.status, 503);
    assert.deepEqual(await miss.json(), { error: "global_daily_cap" });
  });
  assert.equal(f.calls.length, 1);
  assert.equal(f.accountCaps.length, 1, "the capped miss took no seat");
  assert.equal(f.dailyQuotas.get(`${day}:global`), 1, "only the upstream answer charged global");
  assert.equal(f.dailyQuotas.get(`${day}:n:${networkTag(f.env, networkOf("192.0.2.15"))}`), 2);
  assert.equal(f.dailyQuotas.get(`${day}:n:${networkTag(f.env, networkOf("192.0.2.16"))}`), 1, "the refused miss charged nothing");
});

test("per-network daily cap is salted, shared across installs, and isolates other networks", async () => {
  const accounts = Array.from({ length: 4 }, (_, i) => ({ ...liveAccount(), id: `account-${i}` }));
  const f = fixture({ accounts, tidalResponse: async () => losslessResponse() });
  f.env.GLOBAL_DAILY_CAP = "10";
  f.env.NETWORK_DAILY_CAP = "1";
  f.env.IP_SALT = "test-salt";
  await withFetch(null, f.fetchTidal, async () => {
    assert.equal((await worker.fetch(authorizedRequest("/stream/td:321", "GET", { "CF-Connecting-IP": "192.0.2.15" }), f.env)).status, 200);
    const sameNetwork = await worker.fetch(authorizedRequest("/stream/td:322", "GET", { "CF-Connecting-IP": "192.0.2.15" }), f.env);
    assert.equal(sameNetwork.status, 429);
    assert.deepEqual(await sameNetwork.json(), { error: "network_daily_cap" });
    assert.equal((await worker.fetch(authorizedRequest("/stream/td:323", "GET", { "CF-Connecting-IP": "192.0.2.16" }), f.env)).status, 200);
  });
  assert.equal([...f.dailyQuotas.keys()].filter((key) => key.endsWith(":global")).length, 1);
  assert.equal([...f.dailyQuotas.values()].reduce((sum, n) => sum + n, 0), 4);
});

test("search spends an account slot and the network search quota, never the stream quotas", async () => {
  const f = fixture();
  f.env.IP_SALT = "test-salt";
  await withFetch(null, f.fetchTidal, async () => {
    const response = await worker.fetch(authorizedRequest("/search?q=example", "GET", { "CF-Connecting-IP": "192.0.2.15" }), f.env);
    assert.equal(response.status, 200);
  });
  assert.equal(f.accountCaps.length, 1);
  const tag = networkTag(f.env, networkOf("192.0.2.15"));
  assert.deepEqual([...f.dailyQuotas.entries()], [[`${new Date().toISOString().slice(0, 10)}:s:${tag}`, 1]]);
});

test("uncached searches are capped per network per day; cache hits are free and other networks unaffected", async () => {
  const f = fixture({ accounts: Array.from({ length: 6 }, (_, i) => ({ ...liveAccount(), id: `s-${i}` })) });
  f.env.IP_SALT = "test-salt";
  f.env.NETWORK_SEARCH_DAILY_CAP = "2";
  const from = (ip) => ({ "CF-Connecting-IP": ip });
  await withFetch(null, f.fetchTidal, async () => {
    assert.equal((await worker.fetch(authorizedRequest("/search?q=one", "GET", from("192.0.2.15")), f.env)).status, 200);
    assert.equal((await worker.fetch(authorizedRequest("/search?q=two", "GET", from("192.0.2.15")), f.env)).status, 200);
    const over = await worker.fetch(authorizedRequest("/search?q=three", "GET", from("192.0.2.15")), f.env);
    assert.equal(over.status, 429);
    assert.equal(over.headers.get("retry-after"), "3600");
    assert.deepEqual(await over.json(), { error: "network_daily_cap" });
    assert.equal((await worker.fetch(authorizedRequest("/search?q=one", "GET", from("192.0.2.15")), f.env)).status, 200, "a cache hit is free");
    assert.equal((await worker.fetch(authorizedRequest("/search?q=three", "GET", from("192.0.2.16")), f.env)).status, 200);
  });
  assert.equal(f.accountCaps.length, 3, "the refused search never took a seat");
  const day = new Date().toISOString().slice(0, 10);
  assert.equal(f.dailyQuotas.get(`${day}:s:${networkTag(f.env, networkOf("192.0.2.15"))}`), 2);
});

test("a search that finds no seat spends no search quota", async () => {
  const f = fixture({ accounts: [] });
  f.env.IP_SALT = "test-salt";
  await withFetch(null, f.fetchTidal, async () => {
    assert.equal((await worker.fetch(authorizedRequest("/search?q=x", "GET", { "CF-Connecting-IP": "192.0.2.15" }), f.env)).status, 503);
  });
  assert.equal(f.dailyQuotas.size, 0);
});

test("UPSTREAM_RL: over a network's fair share a cache miss is busy (Retry-After 30) before any seat; hits and health still answer", async () => {
  const f = fixture({ accounts: [liveAccount(), liveAccount(), liveAccount()], tidalResponse: async (url) => (url.includes("/search/")
    ? new Response(JSON.stringify({ items: [{ id: 1, title: "x" }] }), { status: 200 })
    : losslessResponse()) });
  const keys = [];
  let allow = true;
  f.env.UPSTREAM_RL = { limit: async ({ key }) => { keys.push(key); return { success: allow }; } };
  const ip = { "CF-Connecting-IP": "2001:db8:abcd:12:3456::1" };
  await withFetch(null, f.fetchTidal, async () => {
    assert.equal((await worker.fetch(authorizedRequest("/search?q=cached", "GET", ip), f.env)).status, 200);
    allow = false;
    for (const path of ["/search?q=fresh", "/stream/td:321"]) {
      const r = await worker.fetch(authorizedRequest(path, "GET", ip), f.env);
      assert.equal(r.status, 503, path);
      assert.equal(r.headers.get("retry-after"), "30");
      assert.deepEqual(await r.json(), { error: "busy" });
    }
    assert.equal((await worker.fetch(authorizedRequest("/search?q=cached", "GET", ip), f.env)).status, 200, "a cache hit takes no seat, so it is not limited");
    assert.equal((await worker.fetch(new Request("https://relay.example/health"), f.env)).status, 200);
  });
  assert.equal(f.accountCaps.length, 1);
  assert.equal(f.calls.length, 1);
  assert.deepEqual(keys, ["2001:db8:abcd:0/56", "2001:db8:abcd:0/56", "2001:db8:abcd:0/56"], "keyed by network, consulted only on a cache miss");
});

test("UPSTREAM_RL refusing the hires lookup leaves hires unknown and still answers the stream", async () => {
  let n = 0;
  const f = fixture({ accounts: [liveAccount(), liveAccount()], tidalResponse: aacWithMeta(() => new Response(JSON.stringify({ audioQuality: "HI_RES_LOSSLESS" }), { status: 200 })) });
  f.env.UPSTREAM_RL = { limit: async () => ({ success: n++ === 0 }) }; // the playback call passes, the lookup does not
  await withFetch(null, f.fetchTidal, async () => {
    const r = await worker.fetch(authorizedRequest("/stream/td:42?aac=only"), f.env);
    assert.equal(r.status, 200);
    assert.equal("hires" in await r.json(), false);
  });
  assert.equal(metaCalls(f).length, 0);
  assert.equal(f.accountCaps.length, 1);
});

test("search maps Tidal catalog entries to the relay contract", async () => {
  const f = fixture({ tidalResponse: async () => new Response(JSON.stringify({ items: [{
    id: 321,
    title: "Example",
    artist: { name: "Artist" },
    album: { title: "Album", cover: "abc-def" },
    duration: 180,
    audioQuality: "LOSSLESS",
    isrc: "USABC1234567",
  }] }), { status: 200 }) });

  await withFetch(null, f.fetchTidal, async () => {
    const response = await worker.fetch(authorizedRequest("/search?q=example"), f.env);
    assert.equal(response.status, 200);
    const body = await response.json();
    assert.equal(body.tracks[0].id, "td:321");
    assert.equal(body.tracks[0].audioQuality, "LOSSLESS");
    assert.equal(body.tracks[0].format, "flac");
    assert.equal(f.calls.length, 1);
  });
});

test("search carries Tidal's explicit flag, null when Tidal doesn't say", async () => {
  const f = fixture({ tidalResponse: async () => new Response(JSON.stringify({ items: [
    { id: 1, title: "Father Stretch My Hands Pt. 1", artist: { name: "Kanye West" }, duration: 135, explicit: true },
    { id: 2, title: "Father Stretch My Hands Pt. 1", artist: { name: "Kanye West" }, duration: 135, explicit: false },
    { id: 3, title: "Untagged", artist: { name: "Someone" }, duration: 200 },
  ] }), { status: 200 }) });
  await withFetch(null, f.fetchTidal, async () => {
    const body = await (await worker.fetch(authorizedRequest("/search?q=father%20stretch"), f.env)).json();
    assert.deepEqual(body.tracks.map((t) => t.explicit), [true, false, null]);
  });
});

test("search cache is shared across normalized query variants for five days", async () => {
  const f = fixture({ tidalResponse: async () => new Response(JSON.stringify({ items: [{ id: 88, title: "Birds" }] }), { status: 200 }) });
  await withFetch(null, f.fetchTidal, async () => {
    const first = await worker.fetch(authorizedRequest("/search?q=%20%20Birds%20%20of%20%20Feather%20"), f.env);
    const second = await worker.fetch(authorizedRequest("/search?q=birds%20of%20feather"), f.env);
    assert.deepEqual(await first.json(), await second.json());
  });
  assert.equal(f.calls.length, 1);
  assert.equal(f.accountCaps.length, 1);
  const [key, entry] = [...f.responseCache.entries()][0];
  assert.match(key, /^search:US:[a-f0-9]{64}$/);
  assert.equal(key.includes("birds"), false, "the normalized query is not stored as a cache key");
  assert.ok(entry.expires_at >= Math.floor(Date.now() / 1000) + 5 * 86400 - 2);
});

test("successful stream answers are shared only until shortly before the Tidal URL expires", async () => {
  const expiry = Math.floor(Date.now() / 1000) + 1800;
  const direct = JSON.stringify({ mimeType: "audio/flac", codecs: "flac", urls: [`https://cdn.example/track.flac?token=${expiry}~sig`] });
  const f = fixture({ tidalResponse: async (url) => {
    const quality = new URL(url).searchParams.get("audioquality");
    return playbackInfo(quality === "HI_RES_LOSSLESS" ? "HI_RES_LOSSLESS" : "LOSSLESS", "application/vnd.tidal.bts", direct);
  } });
  await withFetch(null, f.fetchTidal, async () => {
    const first = await worker.fetch(authorizedRequest("/stream/td:321"), f.env);
    const firstBody = await first.json();
    const firstCallCount = f.calls.length;
    const second = await worker.fetch(authorizedRequest("/stream/td:321"), f.env);
    assert.deepEqual(await second.json(), firstBody);
    assert.equal(f.calls.length, firstCallCount);
  });
  assert.equal(f.accountCaps.length, 1);
  const entry = [...f.responseCache.values()][0];
  assert.ok(entry.expires_at <= expiry - 60);
  assert.ok(entry.expires_at > Math.floor(Date.now() / 1000));
});

test("?aac is normalised to '', '1' or 'only' before the cache key: junk values share the plain namespace", async () => {
  const f = fixture({ accounts: [liveAccount(), liveAccount(), liveAccount()], tidalResponse: async () => playbackInfo("HIGH", "application/vnd.tidal.bts", AAC_BTS) });
  await withFetch(null, f.fetchTidal, async () => {
    for (const q of ["", "?aac=0", "?aac=x1", "?aac=ONLY", "?aac=only1"]) {
      const r = await worker.fetch(authorizedRequest(`/stream/td:5${q}`), f.env);
      assert.deepEqual(await r.json(), { error: "lossless_unavailable" }, q);
    }
  });
  assert.equal(f.calls.length, 1, "every junk ?aac is a cache hit on the plain answer");
  assert.deepEqual([...f.responseCache.keys()], ["stream:US:5:aac=:web=app"]);
});

test("progressive FLAC and AAC answers carry expiresAt from the Tidal URL; omitted when unreadable; DASH keeps its shape", async () => {
  const expiry = Math.floor(Date.now() / 1000) + 1800;
  const bts = (codecs, file) => JSON.stringify({ codecs, urls: [`https://cdn.example/${file}?token=${expiry}~sig`] });
  const cases = [
    ["/stream/td:1", () => playbackInfo("LOSSLESS", "application/vnd.tidal.bts", bts("flac", "a.flac")), expiry],
    ["/stream/td:2?aac=1", () => playbackInfo("HIGH", "application/vnd.tidal.bts", bts("mp4a.40.2", "a.m4a")), expiry],
    ["/stream/td:3?aac=only", () => playbackInfo("HIGH", "application/vnd.tidal.bts", bts("mp4a.40.2", "a.m4a")), expiry],
    ["/stream/td:4", () => losslessResponse(), undefined],
    ["/stream/td:5?aac=1", () => aacResponse(), undefined],
  ];
  for (const [path, tidal, want] of cases) {
    const f = fixture({ accounts: [liveAccount(), liveAccount()], tidalResponse: async (url) => (url.includes("/playbackinfopostpaywall") ? tidal() : new Response("{}", { status: 500 })) });
    await withFetch(null, f.fetchTidal, async () => {
      const body = await (await worker.fetch(authorizedRequest(path), f.env)).json();
      assert.equal(body.expiresAt, want, path);
      if (want === undefined) assert.equal("expiresAt" in body, false, path);
    });
  }
  const f = fixture({ tidalResponse: async () => playbackInfo("HI_RES_LOSSLESS", "application/dash+xml", MPD) });
  await withFetch(null, f.fetchTidal, async () => {
    const body = await (await worker.fetch(authorizedRequest("/stream/td:6"), f.env)).json();
    assert.equal("expiresAt" in body, false, "DASH answers carry their expiry in the signed URL");
  });
});

test("track-level lossless refusals are cached across app requests", async () => {
  const accounts = [liveAccount(), { ...liveAccount(), id: "second-account" }];
  const f = fixture({ accounts, tidalResponse: async () => playbackInfo("HIGH", "application/vnd.tidal.bts", "{}") });
  await withFetch(null, f.fetchTidal, async () => {
    const first = await worker.fetch(authorizedRequest("/stream/td:321"), f.env);
    assert.deepEqual(await first.json(), { error: "lossless_unavailable" });
    const callsAfterMiss = f.calls.length;
    const second = await worker.fetch(authorizedRequest("/stream/td:321"), f.env);
    assert.deepEqual(await second.json(), { error: "lossless_unavailable" });
    assert.equal(f.calls.length, callsAfterMiss);
  });
  assert.equal(f.responseCache.size, 1);
  assert.equal(f.accountCaps.length, 1, "the second request spends a relay request quota but takes no Tidal account");
});

const playbackCalls = (f) => f.calls.filter((c) => c.url.includes("/playbackinfopostpaywall"));
const FLAC_BTS = JSON.stringify({ mimeType: "audio/flac", codecs: "flac", urls: ["https://cdn.example/track.flac"] });
const AAC_BTS = JSON.stringify({ mimeType: "audio/mp4", codecs: "mp4a.40.2", urls: ["https://cdn.example/track.m4a"] });

test("a CD-only track (HIGH answer) costs one playbackinfo call, one seat, and is never cross-checked", async () => {
  const accounts = [liveAccount(), { ...liveAccount(), id: "second-account", access_token: "second-token" }];
  const f = fixture({ accounts, tidalResponse: async () => playbackInfo("HIGH", "application/vnd.tidal.bts", AAC_BTS) });
  await withFetch(null, f.fetchTidal, async () => {
    const response = await worker.fetch(authorizedRequest("/stream/td:321"), f.env);
    assert.equal(response.status, 404);
    assert.deepEqual(await response.json(), { error: "lossless_unavailable" });
  });
  assert.equal(f.calls.length, 1);
  const p = new URL(f.calls[0].url).searchParams;
  assert.equal(p.get("audioquality"), "HI_RES_LOSSLESS");
  assert.equal(p.get("countryCode"), "US");
  assert.equal(f.accountCaps.length, 1, "no second seat is taken for a below-lossless answer");
  assert.equal(f.calls.some(({ options }) => options.headers.authorization === "Bearer second-token"), false);
  assert.equal(f.dbWrites.some(({ sql }) => sql.includes("SET cooling_until") || sql.includes("state='dead'")), false);
});

test("?aac=1 answers a CD-only track with AAC from the same single call", async () => {
  const accounts = [liveAccount(), { ...liveAccount(), id: "second-account" }];
  const f = fixture({ accounts, tidalResponse: async () => playbackInfo("HIGH", "application/vnd.tidal.bts", AAC_BTS) });
  await withFetch(null, f.fetchTidal, async () => {
    const body = await (await worker.fetch(authorizedRequest("/stream/td:1550546?aac=1"), f.env)).json();
    assert.equal(body.codec, "aac");
    assert.equal(body.bitrate, 320);
  });
  assert.equal(f.calls.length, 1);
  assert.equal(f.accountCaps.length, 1);
});

test("a hi-res track costs one playbackinfo call", async () => {
  const f = fixture({ tidalResponse: async () => playbackInfo("HI_RES_LOSSLESS", "application/dash+xml", MPD) });
  await withFetch(null, f.fetchTidal, async () => {
    const response = await worker.fetch(authorizedRequest("/stream/td:654"), f.env);
    assert.equal(response.status, 200);
    assert.equal((await response.json()).manifest, "dash");
  });
  assert.equal(playbackCalls(f).length, 1);
  assert.equal(f.calls.length, 1);
});

test("a LOSSLESS answer to the HI_RES_LOSSLESS request is served as FLAC", async () => {
  const f = fixture({ tidalResponse: async () => playbackInfo("LOSSLESS", "application/vnd.tidal.bts", FLAC_BTS) });
  await withFetch(null, f.fetchTidal, async () => {
    const body = await (await worker.fetch(authorizedRequest("/stream/td:321"), f.env)).json();
    assert.equal(body.codec, "flac");
    assert.equal(body.url, "https://cdn.example/track.flac");
  });
  assert.equal(f.calls.length, 1);
});

/** A v1 playbackinfo answer that states its assetPresentation (Tidal's own field: "FULL" or "PREVIEW"). */
function presentedInfo(assetPresentation, audioQuality, manifestMimeType, payload) {
  return new Response(JSON.stringify({
    trackId: 575545,
    assetPresentation,
    audioQuality,
    manifestMimeType,
    manifest: Buffer.from(payload).toString("base64"),
    bitDepth: 16,
    sampleRate: 44100,
  }), { status: 200 });
}
const bearer = (options) => options.headers.authorization;
/** A pool seat of its own (id, `<id>-token`), unused today and past its gap; `extra` overrides any field. */
const poolSeat = (id, extra = {}) => ({ ...liveAccount(), id, access_token: `${id}-token`, hour_n: 0, day_n: 0, last_call_at: 0, last_used_at: 0, ...extra });
const seatOf = (options) => bearer(options).slice("Bearer ".length).replace(/-token$/, "");
/** Tidal stub answering per seat: `answers[id](url)` for the seat whose token made the call. */
const perSeat = (answers) => async (url, options) => answers[seatOf(options)](url);
/** A seat Tidal lets play only previews: v2 refuses (`v2`), and v1 hands out the 30 s PREVIEW. */
const lapsed = (v2 = () => v2Answer({ attributes: { trackPresentation: "PREVIEW" } })) => (url) => (isV2(url) ? v2() : presentedInfo("PREVIEW", "LOSSLESS", "application/dash+xml", MPD));
/** Each upstream call as "<seat>:<lane>", in order. */
const seatsAsked = (f) => f.calls.map((c) => `${seatOf(c.options)}:${isV2(c.url) ? "v2" : "v1"}`);
const nowS = () => Math.floor(Date.now() / 1000);

test("a v1 PREVIEW answer is never served: that seat cools down and the next seat's whole track is", async () => {
  // td:575545 "Linger", 2026-11-13: one seat answered with the 30 s PREVIEW's manifest, which played and was saved as
  // the song; another seat played the same album whole minutes later.
  const accounts = [liveAccount(), { ...liveAccount(), id: "whole-account", access_token: "whole-token" }];
  const f = fixture({ accounts, tidalResponse: async (_url, options) => (bearer(options) === "Bearer test-tidal-access-token"
    ? presentedInfo("PREVIEW", "LOSSLESS", "application/dash+xml", MPD)
    : presentedInfo("FULL", "LOSSLESS", "application/vnd.tidal.bts", FLAC_BTS)) });

  await withFetch(null, f.fetchTidal, async () => {
    const response = await worker.fetch(authorizedRequest("/stream/td:575545"), f.env);
    assert.equal(response.status, 200);
    const body = await response.json();
    assert.equal(body.codec, "flac");
    assert.equal(body.url, "https://cdn.example/track.flac");
  });
  assert.equal(playbackCalls(f).length, 2);
  assert.ok(f.dbWrites.some(({ sql, args }) => sql.includes("SET cooling_until=?") && args[1] === "test-account"), "the preview seat cools");
  assert.equal(f.dbWrites.some(({ sql, args }) => sql.includes("SET cooling_until=?") && args[1] === "whole-account"), false);
  assert.equal(f.dbWrites.some(({ sql }) => sql.includes("state='dead'")), false, "never retired for it");
  assert.equal(f.manifests.size, 0, "the preview's manifest is never stored");
});

test("when a second, different seat also has only the preview, it is the track's preview: not_available cached 6 h, that seat does not rest", async () => {
  const lines = [];
  const original = console.warn;
  console.warn = (line) => lines.push(String(line));
  try {
    for (const [path, preview] of [
      ["/stream/td:575545", () => presentedInfo("PREVIEW", "LOSSLESS", "application/dash+xml", MPD)],
      ["/stream/td:575545?aac=1", () => presentedInfo("PREVIEW", "LOSSLESS", "application/dash+xml", MPD)],
      ["/stream/td:575545?aac=only", () => presentedInfo("PREVIEW", "HIGH", "application/vnd.tidal.bts", AAC_BTS)],
    ]) {
      lines.length = 0;
      const t = nowS();
      const f = fixture({ accounts: [{ ...liveAccount(), id: "900001111" }, { ...liveAccount(), id: "900002222" }], tidalResponse: async () => preview() });
      await withFetch(null, f.fetchTidal, async () => {
        const response = await worker.fetch(authorizedRequest(path), f.env);
        assert.equal(response.status, 404, path);
        assert.deepEqual(await response.json(), { error: "not_available" }, `${path}: the app's 6 h miss, never the preview`);
        const again = await worker.fetch(authorizedRequest(path), f.env);
        assert.equal(again.status, 404, `${path}: asked again, from the cache`);
      });
      assert.equal(playbackCalls(f).length, 2, `${path}: two seats asked, once; the second ask costs Tidal nothing`);
      const [entry] = [...f.responseCache.values()];
      assert.equal(f.responseCache.size, 1, path);
      assert.ok(entry.expires_at - t <= 6 * 3600 + 2 && entry.expires_at - t > 5 * 3600, `${path}: cached 6 h, not the 5-day miss`);
      assert.equal(f.manifests.size, 0, `${path}: no manifest stored`);
      const rests = f.dbWrites.filter(({ sql }) => sql.includes("SET cooling_until=?")).map(({ args }) => args[1]);
      assert.deepEqual(rests, ["900001111"], `${path}: only the first seat rests; the second does not`);
      assert.deepEqual(lines.filter((l) => l.startsWith("tidal_preview_track ")).map((l) => JSON.parse(l.slice("tidal_preview_track ".length))),
        [{ track: "575545", accounts: ["1111", "2222"] }], `${path}: logged as the track's preview, last 4 only`);
    }
  } finally { console.warn = original; }
});

test("v1 lanes (v2 off, ?aac=only): after a preview, a second seat that fails (Tidal 5xx) is busy Retry-After 15 while a seat waits out its gap, 300 when the pool rests", async () => {
  for (const path of ["/stream/td:575545", "/stream/td:575545?aac=only"]) {
    const preview = path.endsWith("aac=only")
      ? () => presentedInfo("PREVIEW", "HIGH", "application/vnd.tidal.bts", AAC_BTS)
      : () => presentedInfo("PREVIEW", "LOSSLESS", "application/dash+xml", MPD);
    for (const [name, others, retryAfter] of [
      ["a third seat inside its gap", [poolSeat("c", { last_call_at: nowS() })], "15"],
      ["no other seat", [], "300"],
    ]) {
      const f = fixture({ pool: true, accounts: [poolSeat("a"), poolSeat("b"), ...others], tidalResponse: perSeat({ a: preview, b: () => new Response("{}", { status: 500 }) }) });
      let limits = 0;
      f.env.UPSTREAM_RL = { limit: async () => { limits++; return { success: true }; } };
      await withFetch(null, f.fetchTidal, async () => {
        const r = await worker.fetch(authorizedRequest(path), f.env);
        assert.equal(r.status, 503, `${path}, ${name}`);
        assert.deepEqual(await r.json(), { error: "busy" });
        assert.equal(r.headers.get("retry-after"), retryAfter, `${path}, ${name}`);
      });
      assert.deepEqual(f.calls.map((c) => seatOf(c.options)), ["a", "b"], `${path}, ${name}: each seat once, two at most`);
      assert.equal(limits, 2, `${path}, ${name}: the second seat is paid from the network's fair share`);
    }
  }
  // Over the fair share, the second seat is not asked on these lanes either.
  let n = 0;
  const f = fixture({ pool: true, accounts: [poolSeat("a"), poolSeat("b")], tidalResponse: async () => presentedInfo("PREVIEW", "LOSSLESS", "application/dash+xml", MPD) });
  f.env.UPSTREAM_RL = { limit: async () => ({ success: n++ === 0 }) };
  await withFetch(null, f.fetchTidal, async () => {
    assert.equal((await worker.fetch(authorizedRequest("/stream/td:575545"), f.env)).headers.get("retry-after"), "30");
  });
  assert.deepEqual(f.calls.map((c) => seatOf(c.options)), ["a"]);
});

test("both seats failing with a Tidal 5xx is 503 upstream_unavailable with Retry-After 15, not the app's five-minute default", async () => {
  for (const v2 of [false, true]) {
    const f = fixture({ accounts: [liveAccount(), { ...liveAccount(), id: "second" }], tidalResponse: async () => new Response("{}", { status: 500 }) });
    if (v2) f.env.TIDAL_V2_MANIFESTS = "1";
    await withFetch(null, f.fetchTidal, async () => {
      const r = await worker.fetch(authorizedRequest("/stream/td:321"), f.env);
      assert.equal(r.status, 503, `v2 ${v2}`);
      assert.deepEqual(await r.json(), { error: "upstream_unavailable" }, `v2 ${v2}`);
      assert.equal(r.headers.get("retry-after"), "15", `v2 ${v2}`);
    });
    assert.equal(f.responseCache.size, 0, `v2 ${v2}: never cached`);
  }
});

test("a previewReason alone marks a preview; an answer that says FULL, or nothing, is the track as before", async () => {
  const withReason = () => new Response(JSON.stringify({ audioQuality: "LOSSLESS", manifestMimeType: "application/vnd.tidal.bts",
    manifest: Buffer.from(FLAC_BTS).toString("base64"), previewReason: "FULL_REQUIRES_SUBSCRIPTION" }), { status: 200 });
  const f = fixture({ accounts: [liveAccount(), liveAccount()], tidalResponse: async () => withReason() });
  await withFetch(null, f.fetchTidal, async () => {
    assert.equal((await worker.fetch(authorizedRequest("/stream/td:1"), f.env)).status, 503);
  });

  for (const answer of [() => presentedInfo("FULL", "LOSSLESS", "application/vnd.tidal.bts", FLAC_BTS), () => losslessResponse()]) {
    const g = fixture({ tidalResponse: async () => answer() });
    await withFetch(null, g.fetchTidal, async () => {
      const body = await (await worker.fetch(authorizedRequest("/stream/td:2"), g.env)).json();
      assert.equal(body.codec, "flac");
    });
    assert.equal(playbackCalls(g).length, 1);
  }
});

test("a 401 whose refresh cannot complete cools that seat (never kills it) and the next account serves", async () => {
  const accounts = [liveAccount(), { ...liveAccount(), id: "reserve-account", access_token: "reserve-token" }];
  const f = fixture({ accounts, tidalResponse: async (_url, options) => {
    if (options.headers.authorization === "Bearer test-tidal-access-token") return new Response("{}", { status: 401 });
    return playbackInfo("LOSSLESS", "application/vnd.tidal.bts", FLAC_BTS);
  } });

  await withFetch(null, f.fetchTidal, async () => {
    const response = await worker.fetch(authorizedRequest("/stream/td:321"), f.env);
    assert.equal(response.status, 200);
  });
  assert.ok(f.dbWrites.some(({ sql, args }) => sql.includes("SET cooling_until=?") && args[1] === "test-account"));
  assert.equal(f.dbWrites.some(({ sql }) => sql.includes("state='dead'")), false);
});

test("/stream answers another upstream 4xx with 502 upstream_error, on one seat and no quota", async () => {
  for (const status of [400, 403]) {
    const f = fixture({ accounts: [liveAccount(), liveAccount()], tidalResponse: async () => new Response("{}", { status }) });
    f.env.IP_SALT = "test-salt";
    await withFetch(null, f.fetchTidal, async () => {
      const r = await worker.fetch(authorizedRequest("/stream/td:321", "GET", { "CF-Connecting-IP": "192.0.2.15" }), f.env);
      assert.equal(r.status, 502);
      assert.deepEqual(await r.json(), { error: "upstream_error" });
    });
    assert.equal(f.accountCaps.length, 1, `${status}: no second seat`);
    assert.equal(f.dailyQuotas.size, 0);
    assert.equal(f.responseCache.size, 0);
  }
});

test("Tidal subStatus 4005 is a track-level not_available: no second seat, account never retired", async () => {
  const accounts = ["a", "b", "c"].map((id) => ({ ...liveAccount(), id }));
  const f = fixture({ accounts, tidalResponse: async () => new Response(JSON.stringify({ subStatus: 4005 }), { status: 401 }) });

  await withFetch(null, f.fetchTidal, async () => {
    for (const path of ["/stream/td:321", "/stream/td:322?aac=only", "/stream/td:323?aac=1"]) {
      const response = await worker.fetch(authorizedRequest(path), f.env);
      assert.equal(response.status, 404);
      assert.deepEqual(await response.json(), { error: "not_available" });
    }
  });
  assert.equal(f.calls.length, 3, "one upstream call per stream");
  assert.equal(f.accountCaps.length, 3, "one seat per stream: no second-seat retry");
  assert.equal(f.dbWrites.some(({ sql }) => sql.includes("SET cooling_until") || sql.includes("state='dead'")), false);
});

test("the seat gap paces every upstream call: a search right after a stream waits too", async () => {
  const f = fixture({ pool: true, accounts: [liveAccount()], tidalResponse: async (url) => (url.includes("/search/")
    ? new Response(JSON.stringify({ items: [] }), { status: 200 })
    : playbackInfo("LOSSLESS", "application/vnd.tidal.bts", FLAC_BTS)) });
  await withFetch(null, f.fetchTidal, async () => {
    assert.equal((await worker.fetch(authorizedRequest("/stream/td:1"), f.env)).status, 200);
    const stampedAt = f.accounts[0].last_call_at;
    assert.ok(stampedAt > 0);
    for (const path of ["/stream/td:2", "/search?q=anything"]) {
      const paced = await worker.fetch(authorizedRequest(path), f.env);
      assert.equal(paced.status, 503, path);
      assert.deepEqual(await paced.json(), { error: "busy" });
      assert.equal(paced.headers.get("retry-after"), "15", "gap-busy asks for a short retry");
    }
    f.accounts[0].last_call_at = stampedAt - 21;
    assert.equal((await worker.fetch(authorizedRequest("/search?q=anything"), f.env)).status, 200);
    assert.ok(f.accounts[0].last_call_at >= stampedAt, "search stamps the gap too");
  });
  assert.equal(f.calls.length, 2);
});

test("the gap lets a call through once it has passed, and busy when every seat is inside it", async () => {
  const old = Math.floor(Date.now() / 1000) - 21;
  const accounts = [{ ...liveAccount(), id: "a", last_call_at: old }, { ...liveAccount(), id: "b", last_call_at: old }];
  const f = fixture({ pool: true, accounts, tidalResponse: async () => playbackInfo("LOSSLESS", "application/vnd.tidal.bts", FLAC_BTS) });
  await withFetch(null, f.fetchTidal, async () => {
    assert.equal((await worker.fetch(authorizedRequest("/stream/td:1"), f.env)).status, 200);
    assert.equal((await worker.fetch(authorizedRequest("/stream/td:2"), f.env)).status, 200);
    const third = await worker.fetch(authorizedRequest("/stream/td:3"), f.env);
    assert.equal(third.status, 503, "both seats inside their gap");
    assert.deepEqual(await third.json(), { error: "busy" });
    assert.equal(third.headers.get("retry-after"), "15");
  });
  assert.ok(f.accounts.every((a) => a.last_call_at > old));
  assert.equal(f.calls.length, 2);
});

test("capped seats keep the five-minute busy, not the pacing retry", async () => {
  const hour = new Date().toISOString().slice(0, 13);
  const f = fixture({ pool: true, accounts: [{ ...liveAccount(), hour_key: hour, hour_n: 250 }] });
  await withFetch(null, f.fetchTidal, async () => {
    const response = await worker.fetch(authorizedRequest("/stream/td:1"), f.env);
    assert.equal(response.status, 503);
    assert.equal(response.headers.get("retry-after"), "300");
  });
  assert.equal(f.calls.length, 0);
});

test("the hires metadata lookup takes its own paced seat, never a second call on the playback seat", async () => {
  const seats = [{ ...liveAccount(), id: "a", hour_n: 0, day_n: 0 }, { ...liveAccount(), id: "b", hour_n: 0, day_n: 0 }];
  const f = fixture({ pool: true, accounts: seats, tidalResponse: (url) => (url.includes("/playbackinfopostpaywall")
    ? playbackInfo("HIGH", "application/vnd.tidal.bts", AAC_BTS)
    : new Response(JSON.stringify({ mediaMetadata: { tags: ["HIRES_LOSSLESS"] } }), { status: 200 })) });
  await withFetch(null, f.fetchTidal, async () => {
    const body = await (await worker.fetch(authorizedRequest("/stream/td:42?aac=only"), f.env)).json();
    assert.equal(body.codec, "aac");
    assert.equal(body.hires, true);
  });
  assert.equal(f.calls.length, 2);
  assert.deepEqual(f.accounts.map((a) => a.hour_n), [1, 1], "one call per seat");
  assert.equal(new URL(playbackCalls(f)[0].url).searchParams.get("audioquality"), "HIGH");
});

test("with no free seat for the hires lookup, playback still answers and hires is omitted", async () => {
  const f = fixture({ pool: true, accounts: [liveAccount()], tidalResponse: aacWithMeta(() => new Response("{}", { status: 200 })) });
  await withFetch(null, f.fetchTidal, async () => {
    const body = await (await worker.fetch(authorizedRequest("/stream/td:43?aac=only"), f.env)).json();
    assert.equal(body.codec, "aac");
    assert.equal("hires" in body, false);
  });
  assert.equal(f.calls.length, 1);
  assert.equal(f.hiresCache.size, 0);
});

test("an upstream search refusal is a 502 and is never cached as an empty result", async () => {
  for (const tidal of [() => new Response("{}", { status: 403 }), () => new Response(JSON.stringify({ subStatus: 4005 }), { status: 401 })]) {
    const f = fixture({ tidalResponse: async () => tidal() });
    await withFetch(null, f.fetchTidal, async () => {
      const response = await worker.fetch(authorizedRequest("/search?q=example"), f.env);
      assert.equal(response.status, 502);
    });
    assert.equal(f.responseCache.size, 0);
  }
});

test("not_available is cached for hours, lossless_unavailable for days", async () => {
  const t = Math.floor(Date.now() / 1000);
  const f = fixture({ accounts: [liveAccount(), liveAccount()], tidalResponse: async (url) => (url.includes("/tracks/1/")
    ? new Response(JSON.stringify({ subStatus: 4005 }), { status: 401 })
    : playbackInfo("HIGH", "application/vnd.tidal.bts", AAC_BTS)) });
  await withFetch(null, f.fetchTidal, async () => {
    assert.equal((await worker.fetch(authorizedRequest("/stream/td:1"), f.env)).status, 404);
    assert.equal((await worker.fetch(authorizedRequest("/stream/td:2"), f.env)).status, 404);
  });
  const ttl = (id) => [...f.responseCache.entries()].find(([k]) => k.includes(`:${id}:`))[1].expires_at - t;
  assert.ok(ttl(1) <= 6 * 3600 + 2 && ttl(1) > 6 * 3600 - 5, "not_available: 6 h");
  assert.ok(ttl(2) > 4 * 86400, "lossless_unavailable: 5 days");
});

test("DASH manifest route passes Tidal's init URL through unchanged", async () => {
  const f = fixture({ tidalResponse: async () => playbackInfo("HI_RES_LOSSLESS", "application/dash+xml", MPD) });

  await withFetch(null, f.fetchTidal, async () => {
    const stream = await worker.fetch(authorizedRequest("/stream/td:654?client=media3"), f.env);
    assert.equal(stream.status, 200);
    const streamBody = await stream.json();
    assert.equal(streamBody.manifest, "dash");

    const manifest = await worker.fetch(new Request(streamBody.url), f.env);
    assert.equal(manifest.status, 200);
    assert.equal(manifest.headers.get("content-type"), "application/dash+xml");
    assert.equal(await manifest.text(), MPD);
    assert.equal(f.calls.length, 1); // serving the MPD does not proxy the CDN init segment
  });
});

test("DASH links are signed with DASH_SIGNING_KEY when set; an ACCESS_TOKEN-signed link is refused", async () => {
  const { createHmac } = await import("node:crypto");
  const sign = (key, path, exp) => createHmac("sha256", key).update(`${path}:${exp}`).digest("hex");
  for (const [key, expected] of [["k".repeat(32), "k".repeat(32)], ["too-short", ACCESS_TOKEN], [undefined, ACCESS_TOKEN]]) {
    const f = fixture({ tidalResponse: async () => playbackInfo("HI_RES_LOSSLESS", "application/dash+xml", MPD) });
    if (key) f.env.DASH_SIGNING_KEY = key;
    await withFetch(null, f.fetchTidal, async () => {
      const url = new URL((await (await worker.fetch(authorizedRequest("/stream/td:654"), f.env)).json()).url);
      const exp = url.searchParams.get("exp");
      assert.equal(url.searchParams.get("sig"), sign(expected, url.pathname, exp), `key ${key}`);
      assert.equal((await worker.fetch(new Request(url), f.env)).status, 200);
      if (expected !== ACCESS_TOKEN) {
        const forged = `${url.origin}${url.pathname}?exp=${exp}&sig=${sign(ACCESS_TOKEN, url.pathname, exp)}`;
        assert.equal((await worker.fetch(new Request(forged), f.env)).status, 401);
      }
    });
  }
});

test("DASH stream cache expires before the signed Tidal segment URLs", async () => {
  const tidalExpiry = Math.floor(Date.now() / 1000) + 1200;
  const mpd = `<MPD><SegmentTemplate initialization="https://audio.tidal.com/init.mp4?token=${tidalExpiry}~sig&amp;x=1" media="https://audio.tidal.com/$Number$?token=${tidalExpiry}~sig" /></MPD>`;
  const f = fixture({ tidalResponse: async () => playbackInfo("HI_RES_LOSSLESS", "application/dash+xml", mpd) });
  await withFetch(null, f.fetchTidal, async () => {
    const response = await worker.fetch(authorizedRequest("/stream/td:655"), f.env);
    const body = await response.json();
    assert.equal(response.status, 200);
    assert.equal(Number(new URL(body.url).searchParams.get("exp")), tidalExpiry - 30);
  });
  const entry = [...f.responseCache.values()][0];
  assert.ok(entry.expires_at <= tidalExpiry - 90);
  assert.ok(entry.expires_at > Math.floor(Date.now() / 1000));
});

const EDGE = { EDGE_SECRET: "e".repeat(64), EDGE_BASE: "https://tidal-edge.example.deno.net" };
const decodeToken = (url) => JSON.parse(Buffer.from(new URL(url).pathname.split("/")[2].split(".")[0], "base64url").toString());

test("?web=1 answers a DASH track with signed edge URLs and writes nothing to D1", async () => {
  const f = fixture({ tidalResponse: async () => playbackInfo("HI_RES_LOSSLESS", "application/dash+xml", MPD) });
  Object.assign(f.env, EDGE);
  await withFetch(null, f.fetchTidal, async () => {
    const r = await worker.fetch(authorizedRequest("/stream/td:654?web=1"), f.env);
    assert.equal(r.status, 200);
    const b = await r.json();
    assert.equal(b.edge, true);
    assert.equal(b.manifest, "dash");
    assert.match(b.url, /^https:\/\/tidal-edge\.example\.deno\.net\/t\/[\w-]+\.[\w-]+\/manifest\.mpd$/);
    assert.match(b.download, /\/file\.flac$/);
    assert.equal(b.sampleRate, 96000);
    const p = decodeToken(b.download);
    assert.equal(p.k, "d");
    assert.equal(p.x, MPD);
    assert.ok(p.exp > Date.now() / 1000 && p.exp <= Date.now() / 1000 + 3500);
    assert.equal(b.expiresAt, p.exp);
    assert.equal(f.dbWrites.filter(({ sql }) => sql.includes("tidal_dash_manifests")).length, 0);
  });
});

test("?web=1 token signature is what the edge verifies (HMAC-SHA256 over the base64url body)", async () => {
  const { edgeToken } = await import("../src/index.js");
  const t = await edgeToken(EDGE.EDGE_SECRET, { v: 1, k: "p", exp: 1, u: "https://x.audio.tidal.com/a.flac" });
  const [body, sig] = t.split(".");
  const { createHmac } = await import("node:crypto");
  assert.equal(sig, createHmac("sha256", EDGE.EDGE_SECRET).update(body).digest("base64url"));
});

test("?web=1 progressive FLAC uses stream.flac; a progressive .mp4 FLAC is refused", async () => {
  const flac = JSON.stringify({ mimeType: "audio/flac", codecs: "flac", urls: ["https://sp-pr-cf.audio.tidal.com/a.flac?token=1~x"] });
  const f = fixture({ tidalResponse: async () => playbackInfo("LOSSLESS", "application/vnd.tidal.bts", flac) });
  Object.assign(f.env, EDGE);
  await withFetch(null, f.fetchTidal, async () => {
    const b = await (await worker.fetch(authorizedRequest("/stream/td:7?web=1"), f.env)).json();
    assert.match(b.url, /\/stream\.flac$/);
    assert.equal(decodeToken(b.url).u, "https://sp-pr-cf.audio.tidal.com/a.flac?token=1~x");
  });
  const mp4 = JSON.stringify({ mimeType: "audio/mp4", codecs: "flac", urls: ["https://sp-pr-cf.audio.tidal.com/a.mp4"] });
  const g = fixture({ tidalResponse: async () => playbackInfo("LOSSLESS", "application/vnd.tidal.bts", mp4) });
  Object.assign(g.env, EDGE);
  await withFetch(null, g.fetchTidal, async () => {
    assert.equal((await worker.fetch(authorizedRequest("/stream/td:7?web=1"), g.env)).status, 404);
  });
});

test("?web=1 without an edge configured keeps the normal answer; no ?web keeps it too", async () => {
  const cases = [[{}, "/stream/td:654?web=1"], [EDGE, "/stream/td:654"], [{ EDGE_SECRET: "short", EDGE_BASE: EDGE.EDGE_BASE }, "/stream/td:654?web=1"], [{ ...EDGE, EDGE_BASE: "http://evil.example" }, "/stream/td:654?web=1"]];
  for (const [env, path] of cases) {
    const f = fixture({ tidalResponse: async () => playbackInfo("HI_RES_LOSSLESS", "application/dash+xml", MPD) });
    Object.assign(f.env, env);
    await withFetch(null, f.fetchTidal, async () => {
      const b = await (await worker.fetch(authorizedRequest(path), f.env)).json();
      assert.equal(b.edge, undefined);
      assert.match(b.url, /^https:\/\/relay\.example\/dash\/td\/654\.mpd/);
    });
  }
});

function aacResponse() {
  return playbackInfo("HIGH", "application/vnd.tidal.bts",
    JSON.stringify({ mimeType: "audio/mp4", codecs: "mp4a.40.2", urls: ["https://cdn.example/track.m4a"] }));
}

/** Tidal stub: AAC playbackinfo plus a /tracks/<id> metadata answer from `meta(url)`. */
function aacWithMeta(meta) {
  return (url) => (url.includes("/playbackinfopostpaywall") ? aacResponse() : meta(url));
}
const metaCalls = (f) => f.calls.filter((c) => /\/tracks\/\d+\?/.test(c.url));

test("?aac=only reports hires=true from mediaMetadata HIRES_LOSSLESS, then serves it from the cache", async () => {
  const f = fixture({ accounts: [liveAccount(), liveAccount(), liveAccount()], tidalResponse: aacWithMeta(() => new Response(JSON.stringify({ audioQuality: "LOSSLESS", mediaMetadata: { tags: ["LOSSLESS", "HIRES_LOSSLESS"] } }), { status: 200 })) });
  await withFetch(null, f.fetchTidal, async () => {
    const first = await (await worker.fetch(authorizedRequest("/stream/42?aac=only"), f.env)).json();
    assert.equal(first.codec, "aac");
    assert.equal(first.hires, true);
    assert.equal(metaCalls(f).length, 1);
    assert.match(metaCalls(f)[0].url, /\/tracks\/42\?countryCode=US$/);

    const second = await (await worker.fetch(authorizedRequest("/stream/42?aac=only"), f.env)).json();
    assert.equal(second.hires, true);
    assert.equal(metaCalls(f).length, 1, "cache hit makes no metadata call");
  });
  // One daily stream-quota unit per stream; the metadata lookup adds none.
  assert.equal(f.dailyQuotas.get(`${new Date().toISOString().slice(0, 10)}:global`), 2);
});

test("?aac=only accepts audioQuality HI_RES_LOSSLESS as hires", async () => {
  const f = fixture({ accounts: [liveAccount(), liveAccount()], tidalResponse: aacWithMeta(() => new Response(JSON.stringify({ audioQuality: "HI_RES_LOSSLESS" }), { status: 200 })) });
  await withFetch(null, f.fetchTidal, async () => {
    const body = await (await worker.fetch(authorizedRequest("/stream/7?aac=only"), f.env)).json();
    assert.equal(body.hires, true);
  });
});

test("?aac=only reports hires=false for a CD-quality track and caches the false", async () => {
  const f = fixture({ accounts: [liveAccount(), liveAccount(), liveAccount()], tidalResponse: aacWithMeta(() => new Response(JSON.stringify({ audioQuality: "LOSSLESS", mediaMetadata: { tags: ["LOSSLESS"] } }), { status: 200 })) });
  await withFetch(null, f.fetchTidal, async () => {
    assert.equal((await (await worker.fetch(authorizedRequest("/stream/8?aac=only"), f.env)).json()).hires, false);
    assert.equal((await (await worker.fetch(authorizedRequest("/stream/8?aac=only"), f.env)).json()).hires, false);
    assert.equal(metaCalls(f).length, 1);
  });
  assert.deepEqual(f.hiresCache.get("8").hires, 0);
});

test("?aac=only omits hires when metadata fails, is unparseable, or throws; playback still answers", async () => {
  for (const meta of [
    () => new Response("", { status: 500 }),
    () => new Response("not json", { status: 200 }),
    () => new Response(JSON.stringify({ title: "no quality fields" }), { status: 200 }),
    () => { throw new TypeError("network down"); },
  ]) {
    const f = fixture({ accounts: [liveAccount(), liveAccount()], tidalResponse: aacWithMeta(meta) });
    await withFetch(null, f.fetchTidal, async () => {
      const res = await worker.fetch(authorizedRequest("/stream/9?aac=only"), f.env);
      assert.equal(res.status, 200);
      const body = await res.json();
      assert.equal(body.codec, "aac");
      assert.equal("hires" in body, false);
    });
    assert.equal(f.hiresCache.size, 0, "unknown is never cached");
  }
});

test("only ?aac=only looks up hires; lossless streams make no metadata call", async () => {
  const f = fixture({ tidalResponse: () => losslessResponse() });
  await withFetch(null, f.fetchTidal, async () => {
    const body = await (await worker.fetch(authorizedRequest("/stream/10"), f.env)).json();
    assert.equal("hires" in body, false);
    assert.equal(metaCalls(f).length, 0);
  });
});

test("?aac=only&hires=0 (the app's AAC downloads) makes no metadata call; ?aac=only keeps it", async () => {
  const f = fixture({ accounts: [liveAccount(), liveAccount(), liveAccount()], tidalResponse: aacWithMeta(() => new Response(JSON.stringify({ audioQuality: "LOSSLESS", mediaMetadata: { tags: ["LOSSLESS", "HIRES_LOSSLESS"] } }), { status: 200 })) });
  await withFetch(null, f.fetchTidal, async () => {
    const lean = await (await worker.fetch(authorizedRequest("/stream/43?aac=only&hires=0"), f.env)).json();
    assert.equal(lean.codec, "aac");
    assert.equal("hires" in lean, false);
    assert.equal(metaCalls(f).length, 0);

    // The web player's ?aac=only keeps its hires lookup.
    const full = await (await worker.fetch(authorizedRequest("/stream/44?aac=only"), f.env)).json();
    assert.equal(full.hires, true);
    assert.equal(metaCalls(f).length, 1);
  });
});

// ---- TIDAL_V2_MANIFESTS: openapi v2 trackManifests ahead of v1 playbackinfo for lossless streams ----

const isV2 = (url) => url.startsWith("https://openapi.tidal.com/v2/trackManifests/");
const v2Calls = (f) => f.calls.filter((c) => isV2(c.url));
/** A Tidal-shaped v2 MPD: one FLAC Representation "<label>,<rate>,<bits>", absolute segment URLs, no DRM. */
const v2Mpd = (label = "FLAC", rate = 44100, bits = 16, extra = "") => `<?xml version="1.0" encoding="UTF-8"?><MPD xmlns="urn:mpeg:dash:schema:mpd:2011" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xmlns:cenc="urn:mpeg:cenc:2013" type="static"><Period><AdaptationSet mimeType="audio/mp4" contentType="audio">${extra}<Representation id="${label},${rate},${bits}" codecs="flac" bandwidth="${rate * bits * 2}" audioSamplingRate="${rate}"><SegmentTemplate timescale="${rate}" initialization="https://sp-ad-fa.audio.tidal.com/mediatracks/x/0.mp4?token=t" media="https://sp-ad-fa.audio.tidal.com/mediatracks/x/$Number$.mp4?token=t" startNumber="1"><SegmentTimeline><S d="176128" r="3"/></SegmentTimeline></SegmentTemplate></Representation></AdaptationSet></Period></MPD>`;
/** A v2 trackManifests JSON:API answer; `uri` defaults to the uriScheme=DATA inline MPD. */
function v2Answer({ formats = ["FLAC"], drmData = null, mpd = v2Mpd(), uri, status = 200, attributes = {} } = {}) {
  return new Response(JSON.stringify({ data: { id: "1", type: "trackManifests", attributes: {
    trackPresentation: "FULL", formats, drmData, uri: uri ?? `data:application/dash+xml;base64,${Buffer.from(mpd).toString("base64")}`, ...attributes,
  } } }), { status, headers: { "content-type": "application/vnd.api+json" } });
}
/** Tidal stub: v2 answer from `v2()`, v1 playbackinfo from `v1()` (default HIGH AAC, the capped CD answer). */
const tidalV2 = (v2, v1 = () => aacResponse()) => async (url) => (isV2(url) ? v2(url) : v1(url));
function v2Fixture(opts) {
  const f = fixture(opts);
  f.env.TIDAL_V2_MANIFESTS = "1";
  return f;
}

test("v2 flag off (unset or \"0\"): no openapi call, v1 cache keys, byte-identical answers", async () => {
  for (const flag of [undefined, "0", "true"]) {
    const f = fixture({ tidalResponse: tidalV2(() => v2Answer(), () => playbackInfo("HI_RES_LOSSLESS", "application/dash+xml", MPD)) });
    if (flag !== undefined) f.env.TIDAL_V2_MANIFESTS = flag;
    await withFetch(null, f.fetchTidal, async () => {
      const body = await (await worker.fetch(authorizedRequest("/stream/td:654"), f.env)).json();
      assert.equal(body.bitDepth, 24, String(flag));
      assert.equal(body.sampleRate, 96000);
    });
    assert.equal(v2Calls(f).length, 0, String(flag));
    assert.equal(f.calls.length, 1);
    assert.deepEqual([...f.responseCache.keys()], ["stream:US:654:aac=:web=app"]);
    assert.equal(f.hiresCache.size, 0);
  }
});

test("v2 FLAC (CD): one call, the v1 hi-res DASH answer shape at 16/44.1, MPD served from D1, hires=false cached", async () => {
  const f = v2Fixture({ tidalResponse: tidalV2(() => v2Answer({ formats: ["FLAC"] })) });
  await withFetch(null, f.fetchTidal, async () => {
    const r = await worker.fetch(authorizedRequest("/stream/td:5004797"), f.env);
    assert.equal(r.status, 200);
    const body = await r.json();
    assert.deepEqual(Object.keys(body).sort(), ["bitDepth", "bitrate", "codec", "container", "manifest", "sampleRate", "url"], "same fields as a v1 DASH answer");
    assert.equal(body.codec, "flac");
    assert.equal(body.container, "fmp4");
    assert.equal(body.manifest, "dash");
    assert.equal(body.bitDepth, 16);
    assert.equal(body.sampleRate, 44100);
    assert.equal(body.bitrate, 1411);
    assert.match(body.url, /^https:\/\/relay\.example\/dash\/td\/5004797\.mpd\?exp=\d+&sig=[0-9a-f]{64}$/);
    const mpd = await worker.fetch(new Request(body.url), f.env);
    assert.equal(mpd.status, 200);
    assert.equal(mpd.headers.get("content-type"), "application/dash+xml");
    assert.equal(await mpd.text(), v2Mpd());
  });
  assert.equal(f.calls.length, 1, "no v1 call, no metadata call");
  const call = new URL(f.calls[0].url);
  assert.equal(call.pathname, "/v2/trackManifests/5004797");
  assert.deepEqual(call.searchParams.getAll("formats"), ["FLAC", "FLAC_HIRES"]);
  for (const [k, v] of [["countryCode", "US"], ["adaptive", "false"], ["manifestType", "MPEG_DASH"], ["uriScheme", "DATA"], ["usage", "PLAYBACK"]]) assert.equal(call.searchParams.get(k), v, k);
  assert.equal(f.calls[0].options.headers.Accept, "application/vnd.api+json");
  assert.equal(f.calls[0].options.headers.authorization, "Bearer test-tidal-access-token");
  assert.equal(f.accountCaps.length, 1);
  assert.deepEqual(f.hiresCache.get("5004797").hires, 0);
  assert.deepEqual([...f.responseCache.keys()], ["stream:US:5004797:aac=:web=app:v2"]);
});

test("v2 FLAC_HIRES: hi-res DASH at 24/48 and hires=true cached, so ?aac=only needs no metadata call", async () => {
  const f = v2Fixture({ accounts: [liveAccount(), liveAccount()], tidalResponse: tidalV2(() => v2Answer({ formats: ["FLAC_HIRES"], mpd: v2Mpd("FLAC_HIRES", 48000, 24) })) });
  await withFetch(null, f.fetchTidal, async () => {
    const body = await (await worker.fetch(authorizedRequest("/stream/td:491159843"), f.env)).json();
    assert.equal(body.manifest, "dash");
    assert.equal(body.bitDepth, 24);
    assert.equal(body.sampleRate, 48000);
    assert.equal(body.bitrate, 2304);
    assert.equal(f.hiresCache.get("491159843").hires, 1);
    const aac = await (await worker.fetch(authorizedRequest("/stream/td:491159843?aac=only"), f.env)).json();
    assert.equal(aac.codec, "aac");
    assert.equal(aac.hires, true);
  });
  assert.equal(v2Calls(f).length, 1);
  assert.equal(metaCalls(f).length, 0, "hires came from the v2 answer");
});

test("v2 answers ?aac=1 with FLAC when it has it; ?web=1 gets the signed edge DASH answer", async () => {
  const f = v2Fixture({ tidalResponse: tidalV2(() => v2Answer()) });
  await withFetch(null, f.fetchTidal, async () => {
    const body = await (await worker.fetch(authorizedRequest("/stream/td:1?aac=1"), f.env)).json();
    assert.equal(body.codec, "flac");
    assert.equal(body.bitDepth, 16);
  });
  const g = v2Fixture({ tidalResponse: tidalV2(() => v2Answer()) });
  Object.assign(g.env, EDGE);
  await withFetch(null, g.fetchTidal, async () => {
    const b = await (await worker.fetch(authorizedRequest("/stream/td:2?web=1"), g.env)).json();
    assert.equal(b.edge, true);
    assert.equal(b.manifest, "dash");
    assert.equal(b.audioQuality, "LOSSLESS");
    assert.equal(b.bitDepth, 16);
    assert.equal(b.sampleRate, 44100);
    assert.equal(decodeToken(b.url).x, v2Mpd());
  });
  assert.equal(g.calls.length, 1);
  assert.equal(g.dbWrites.filter(({ sql }) => sql.includes("tidal_dash_manifests")).length, 0);
});

// ---- how loud Tidal says a track is: replayGain and peakAmplitude ----

/** [response]'s JSON with [extra] beside its own fields: a v1 playbackinfo that states the track's loudness. */
const withLevel = async (response, extra) => new Response(JSON.stringify({ ...(await response.json()), ...extra }), { status: 200 });
const level = (b) => ({ replayGain: b.replayGain, peakAmplitude: b.peakAmplitude });

test("Tidal's loudness numbers are passed on: v2's trackAudioNormalizationData and v1's trackReplayGain, FLAC and AAC, no extra call", async () => {
  const v1Level = { trackReplayGain: -8.91, trackPeakAmplitude: 0.970377, albumReplayGain: -7.5, albumPeakAmplitude: 1 };
  const v2Level = { trackAudioNormalizationData: { replayGain: -10.1, peakAmplitude: 0.901468 }, albumAudioNormalizationData: { replayGain: -10.81, peakAmplitude: 0.901572 } };
  const cases = [
    ["v2 DASH FLAC", "/stream/td:1", () => v2Answer({ attributes: v2Level }), undefined, { replayGain: -10.1, peakAmplitude: 0.901468 }],
    ["v2 DASH FLAC under ?aac=1", "/stream/td:2?aac=1", () => v2Answer({ attributes: v2Level }), undefined, { replayGain: -10.1, peakAmplitude: 0.901468 }],
    ["v1 DASH", "/stream/td:3", () => v2Answer({ formats: ["HEAACV1"] }), () => withLevel(playbackInfo("HI_RES_LOSSLESS", "application/dash+xml", MPD), v1Level), { replayGain: -8.91, peakAmplitude: 0.970377 }],
    ["v1 progressive FLAC", "/stream/td:4", () => v2Answer({ formats: ["HEAACV1"] }), () => withLevel(playbackInfo("LOSSLESS", "application/vnd.tidal.bts", FLAC_BTS), v1Level), { replayGain: -8.91, peakAmplitude: 0.970377 }],
    ["v1 AAC", "/stream/td:5?aac=1", () => v2Answer({ formats: ["HEAACV1"] }), () => withLevel(playbackInfo("HIGH", "application/vnd.tidal.bts", AAC_BTS), v1Level), { replayGain: -8.91, peakAmplitude: 0.970377 }],
    ["AAC only", "/stream/td:6?aac=only&hires=0", undefined, () => withLevel(playbackInfo("HIGH", "application/vnd.tidal.bts", AAC_BTS), v1Level), { replayGain: -8.91, peakAmplitude: 0.970377 }],
  ];
  for (const [name, path, v2, v1, want] of cases) {
    const f = v2Fixture({ tidalResponse: tidalV2(v2, v1) });
    await withFetch(null, f.fetchTidal, async () => {
      const first = await (await worker.fetch(authorizedRequest(path), f.env)).json();
      assert.deepEqual(level(first), want, name);
      const calls = f.calls.length;
      assert.equal(calls, (v2 ? 1 : 0) + (v1 ? 1 : 0), `${name}: the calls it always made`);
      if (!name.includes("DASH")) return; // these links' expiry is unreadable here, so they aren't kept
      const kept = await (await worker.fetch(authorizedRequest(path), f.env)).json();
      assert.deepEqual(level(kept), want, `${name}: from the cache too`);
      assert.equal(f.calls.length, calls, `${name}: a kept answer costs nothing`);
    });
  }
});

test("numbers no recording has, or none at all, leave the answer exactly as it was", async () => {
  const plain = async (attributes) => {
    const f = v2Fixture({ tidalResponse: tidalV2(() => v2Answer({ attributes })) });
    return withFetch(null, f.fetchTidal, async () => (await worker.fetch(authorizedRequest("/stream/td:9"), f.env)).json());
  };
  const keys = ["bitDepth", "bitrate", "codec", "container", "manifest", "sampleRate", "url"];
  const track = (replayGain, peakAmplitude) => ({ trackAudioNormalizationData: { replayGain, peakAmplitude } });
  for (const attributes of [{}, { trackAudioNormalizationData: null }, { trackAudioNormalizationData: "x" }, track(undefined, 1), track("-9", 1), track(null, null), track(900, 1), track(0, 0), track(0, undefined)]) {
    assert.deepEqual(Object.keys(await plain(attributes)).sort(), keys, JSON.stringify(attributes));
  }
  // A gain without a peak that can be right is still a gain; a track that needs none (0 with a peak) says so.
  for (const peak of [undefined, 0, -1, "1", 40]) assert.deepEqual(level(await plain(track(-9.5, peak))), { replayGain: -9.5, peakAmplitude: undefined }, String(peak));
  assert.deepEqual(level(await plain(track(0, 0.5))), { replayGain: 0, peakAmplitude: 0.5 });
  assert.deepEqual(level(await plain(track(-9.5, 1.12))), { replayGain: -9.5, peakAmplitude: 1.12 }, "a lossy copy can go over full scale");
});

test("the web player's lanes stay as they were: no loudness on ?web=1 or ?web=mse", async () => {
  const attributes = { trackAudioNormalizationData: { replayGain: -10.1, peakAmplitude: 0.9 } };
  const g = v2Fixture({ tidalResponse: tidalV2(() => v2Answer({ attributes })) });
  Object.assign(g.env, EDGE);
  await withFetch(null, g.fetchTidal, async () => {
    const b = await (await worker.fetch(authorizedRequest("/stream/td:2?web=1"), g.env)).json();
    assert.equal(b.edge, true);
    assert.deepEqual(level(b), level({}));
  });
});

test("the tidal_stream log line names the gain when Tidal gives one", async () => {
  const lines = [];
  const original = console.log;
  console.log = (s) => lines.push(String(s));
  try {
    for (const attributes of [{ trackAudioNormalizationData: { replayGain: -10.1, peakAmplitude: 0.9 } }, {}]) {
      const f = v2Fixture({ tidalResponse: tidalV2(() => v2Answer({ attributes })) });
      await withFetch(null, f.fetchTidal, async () => { await worker.fetch(authorizedRequest("/stream/td:11"), f.env); });
    }
  } finally { console.log = original; }
  const said = lines.filter((l) => l.startsWith("tidal_stream ")).map((l) => JSON.parse(l.slice("tidal_stream ".length)));
  assert.deepEqual(said.map((l) => l.gain), [-10.1, undefined]);
});

test("v2 refusals fall back to v1 on the same seat: two calls, bumpSeat counts the second; v1's answer per mode", async () => {
  const t = Math.floor(Date.now() / 1000);
  const cases = [
    ["drm", () => v2Answer({ drmData: { drmSystem: "WIDEVINE" } }), true],
    ["drm in MPD", () => v2Answer({ mpd: v2Mpd("FLAC", 44100, 16, '<ContentProtection schemeIdUri="urn:mpeg:dash:mp4protection:2011" value="cenc"/>') }), true],
    ["no FLAC", () => v2Answer({ formats: ["AACLC"] }), true],
    ["empty formats", () => v2Answer({ formats: [] }), true],
    ["preview", () => v2Answer({ attributes: { trackPresentation: "PREVIEW" } }), true],
    ["404", () => new Response(JSON.stringify({ errors: [{ status: "404" }] }), { status: 404 }), true],
    ["500", () => new Response("", { status: 500 }), false],
    ["403", () => new Response("{}", { status: 403 }), false],
    ["not JSON", () => new Response("<html>", { status: 200 }), false],
    ["no attributes", () => new Response(JSON.stringify({ data: {} }), { status: 200 }), false],
    ["bad data URI", () => v2Answer({ uri: "data:application/dash+xml;base64,!!!" }), false],
    ["not an MPD", () => v2Answer({ uri: `data:text/plain;base64,${Buffer.from("hello").toString("base64")}` }), false],
    ["foreign manifest host", () => v2Answer({ uri: "https://evil.example/a.mpd" }), false],
    ["network error", () => { throw new TypeError("connection reset"); }, false],
  ];
  for (const [name, v2, definitive] of cases) {
    const f = v2Fixture({ pool: true, accounts: [{ ...liveAccount(), hour_n: 0, day_n: 0 }, { ...liveAccount(), id: "spare", hour_n: 0, day_n: 0 }], tidalResponse: tidalV2(v2) });
    await withFetch(null, f.fetchTidal, async () => {
      const r = await worker.fetch(authorizedRequest("/stream/td:77"), f.env);
      assert.equal(r.status, 404, name);
      assert.deepEqual(await r.json(), { error: "lossless_unavailable" }, name);
    });
    assert.equal(f.calls.length, 2, `${name}: v2 then v1`);
    assert.ok(isV2(f.calls[0].url), name);
    assert.equal(new URL(f.calls[1].url).searchParams.get("audioquality"), "HI_RES_LOSSLESS", name);
    assert.equal(f.accountCaps.length, 1, `${name}: one seat`);
    assert.equal(f.accounts[0].hour_n, 2, `${name}: both calls counted on the seat`);
    assert.equal(f.accounts[1].hour_n, 0, `${name}: the spare seat untouched`);
    assert.equal(f.hiresCache.size, 0, name);
    const ttl = f.responseCache.get("stream:US:77:aac=:web=app:v2").expires_at - t;
    if (definitive) assert.ok(ttl > 4 * 86400, `${name}: definitive, cached 5 days`);
    else assert.ok(ttl <= 6 * 3600 + 2, `${name}: transient, cached 6 h`);
  }
  // The same fallback for ?aac=1 is v1's AAC; a v1 hi-res DASH answer still plays.
  const f = v2Fixture({ tidalResponse: tidalV2(() => v2Answer({ drmData: {} })) });
  const g = v2Fixture({ tidalResponse: tidalV2(() => v2Answer({ formats: ["AACLC"] }), () => playbackInfo("HI_RES_LOSSLESS", "application/dash+xml", MPD)) });
  await withFetch(null, f.fetchTidal, async () => {
    assert.equal((await (await worker.fetch(authorizedRequest("/stream/td:78?aac=1"), f.env)).json()).codec, "aac");
  });
  await withFetch(null, g.fetchTidal, async () => {
    const b = await (await worker.fetch(authorizedRequest("/stream/td:79"), g.env)).json();
    assert.equal(b.bitDepth, 24);
    assert.equal(b.sampleRate, 96000);
  });
});

test("v2 on: a preview v2 refuses is not served by v1 on the same seat either; the next seat gets two calls of its own", async () => {
  const f = v2Fixture({ accounts: [liveAccount(), liveAccount()], tidalResponse: tidalV2(
    () => v2Answer({ attributes: { trackPresentation: "PREVIEW" } }),
    () => presentedInfo("PREVIEW", "LOSSLESS", "application/dash+xml", MPD),
  ) });
  await withFetch(null, f.fetchTidal, async () => {
    const r = await worker.fetch(authorizedRequest("/stream/td:575545"), f.env);
    assert.equal(r.status, 503);
    assert.deepEqual(await r.json(), { error: "busy" });
  });
  assert.deepEqual(f.calls.map((c) => (isV2(c.url) ? "v2" : "v1")), ["v2", "v1", "v2", "v1"], "v2 then v1 on each of two seats");
  assert.equal(f.accountCaps.length, 2);
  assert.equal(f.responseCache.size, 0);
  assert.equal(f.manifests.size, 0);
});

test("v2 on: after a seat answers with a preview the next seat is asked (v2 first) and its whole track served, not busy 300", async () => {
  for (const [name, lapsedV2] of [["v2 preview", undefined], ["v2 no FLAC", () => v2Answer({ formats: ["AACLC"] })]]) {
    const f = v2Fixture({ pool: true, accounts: [poolSeat("lapsed"), poolSeat("whole")], tidalResponse: perSeat({
      lapsed: lapsed(lapsedV2),
      whole: (url) => (isV2(url) ? v2Answer() : aacResponse()),
    }) });
    const limits = [];
    f.env.UPSTREAM_RL = { limit: async ({ key }) => { limits.push(key); return { success: true }; } };
    const lines = [];
    const original = console.log;
    console.log = (line) => lines.push(String(line));
    try {
      await withFetch(null, f.fetchTidal, async () => {
        const r = await worker.fetch(authorizedRequest("/stream/td:575545"), f.env);
        assert.equal(r.status, 200, name);
        const body = await r.json();
        assert.equal(body.codec, "flac", name);
        assert.equal(body.manifest, "dash", name);
      });
    } finally { console.log = original; }
    assert.deepEqual(seatsAsked(f), ["lapsed:v2", "lapsed:v1", "whole:v2"], name);
    assert.equal(limits.length, 2, `${name}: the second seat is paid from the network's fair share`);
    assert.ok(f.accounts[0].cooling_until >= nowS() + 299, `${name}: the preview seat keeps its five-minute rest`);
    assert.equal(f.accounts[1].cooling_until || 0, 0, name);
    assert.deepEqual([...f.responseCache.keys()], ["stream:US:575545:aac=:web=app:v2"], `${name}: the whole track is cached as usual`);
    const streams = lines.filter((l) => l.startsWith("tidal_stream ")).map((l) => JSON.parse(l.slice(13)));
    assert.deepEqual(streams, [{ track: "575545", path: "v2", formats: ["FLAC"], bits: 16, rate: 44100, status: 200, codec: "flac" }],
      `${name}: the log line is the seat that answered, nothing left over from the preview seat`);
  }
});

test("v2 on: a preview seat is never asked twice in one request; a second seat's preview is the track's: not_available 6 h, that seat does not rest", async () => {
  const t = nowS();
  const accounts = [poolSeat("a"), poolSeat("b"), poolSeat("c")];
  const f = v2Fixture({ pool: true, accounts, tidalResponse: perSeat({
    // Once it has answered, seat a looks the most rested and past its gap: only its rest keeps it out.
    a: (url) => { if (!isV2(url)) Object.assign(accounts[0], { last_call_at: 0, last_used_at: 0 }); return lapsed()(url); },
    b: lapsed(),
    c: (url) => (isV2(url) ? v2Answer() : aacResponse()),
  }) });
  const lines = [];
  const original = console.log;
  console.log = (line) => lines.push(String(line));
  try {
    await withFetch(null, f.fetchTidal, async () => {
      const r = await worker.fetch(authorizedRequest("/stream/td:575545"), f.env);
      assert.equal(r.status, 404);
      assert.deepEqual(await r.json(), { error: "not_available" });
    });
  } finally { console.log = original; }
  assert.deepEqual(seatsAsked(f), ["a:v2", "a:v1", "b:v2", "b:v1"], "each seat once, two calls each, never a third seat");
  assert.ok(accounts[0].cooling_until > t, "the first preview seat rests");
  assert.equal(accounts[1].cooling_until || 0, 0, "the second does not: the preview is the track's");
  const ttl = f.responseCache.get("stream:US:575545:aac=:web=app:v2").expires_at - t;
  assert.ok(ttl <= 6 * 3600 + 2 && ttl > 5 * 3600, `cached ${ttl} s: 6 h`);
  assert.equal(f.manifests.size, 0);
  const streams = lines.filter((l) => l.startsWith("tidal_stream ")).map((l) => JSON.parse(l.slice(13)));
  assert.equal(streams.length, 1);
  assert.equal(streams[0].reason, "preview_track");
  assert.equal(streams[0].error, "not_available");
});

test("v2 on: with no seat free for the second ask, a preview is busy Retry-After 15 while a seat waits out its gap, 300 when the pool rests", async () => {
  for (const [name, other, retryAfter] of [
    ["another seat inside its gap", poolSeat("other", { last_call_at: nowS() }), "15"],
    ["every other seat resting", poolSeat("other", { cooling_until: nowS() + 120 }), "300"],
  ]) {
    const f = v2Fixture({ pool: true, accounts: [poolSeat("lapsed"), other], tidalResponse: perSeat({ lapsed: lapsed() }) });
    await withFetch(null, f.fetchTidal, async () => {
      const r = await worker.fetch(authorizedRequest("/stream/td:575545"), f.env);
      assert.equal(r.status, 503, name);
      assert.deepEqual(await r.json(), { error: "busy" }, name);
      assert.equal(r.headers.get("retry-after"), retryAfter, name);
    });
    assert.deepEqual(seatsAsked(f), ["lapsed:v2", "lapsed:v1"], name);
  }
});

test("v2 on: over the network's fair share, a preview's second seat is not asked: the limiter's own short busy (30), not 300", async () => {
  let n = 0;
  const f = v2Fixture({ pool: true, accounts: [poolSeat("lapsed"), poolSeat("whole")], tidalResponse: perSeat({ lapsed: lapsed(), whole: () => v2Answer() }) });
  f.env.UPSTREAM_RL = { limit: async () => ({ success: n++ === 0 }) }; // the request's own ask passes, the second does not
  await withFetch(null, f.fetchTidal, async () => {
    const r = await worker.fetch(authorizedRequest("/stream/td:575545"), f.env);
    assert.equal(r.status, 503);
    assert.deepEqual(await r.json(), { error: "busy" });
    assert.equal(r.headers.get("retry-after"), "30");
  });
  assert.deepEqual(seatsAsked(f), ["lapsed:v2", "lapsed:v1"]);
  assert.equal(f.accounts[1].last_call_at, 0, "the whole seat was never taken");
  assert.equal(f.responseCache.size, 0);
});

test("v2 429 cools the seat like a v1 429 and answers busy: no v1 call, nothing cached", async () => {
  const f = v2Fixture({ accounts: [liveAccount(), liveAccount()], tidalResponse: tidalV2(() => new Response("{}", { status: 429 })) });
  await withFetch(null, f.fetchTidal, async () => {
    const r = await worker.fetch(authorizedRequest("/stream/td:321"), f.env);
    assert.equal(r.status, 503);
    assert.deepEqual(await r.json(), { error: "busy" });
    assert.equal(r.headers.get("retry-after"), "300");
  });
  assert.equal(f.calls.length, 1);
  assert.equal(playbackCalls(f).length, 0);
  assert.equal(f.accountCaps.length, 1, "no second seat");
  assert.equal(f.responseCache.size, 0);
  assert.ok(f.dbWrites.some(({ sql, args }) => sql.includes("strikes=") && args[1] === 120 && args[2] === 960));
  assert.deepEqual(f.upstream429Events.map(({ endpoint }) => endpoint), ["trackmanifests"]);
});

test("v2 401 refresh: a failed refresh cools the seat and the next seat answers on v1 (2 calls in all)", async () => {
  const accounts = [liveAccount(), { ...liveAccount(), id: "b", access_token: "b-token" }];
  const f = v2Fixture({ accounts, tidalResponse: async (url, options) => {
    if (isV2(url)) return new Response(JSON.stringify({ errors: [{ status: "401" }] }), { status: 401 });
    return options.headers.authorization === "Bearer b-token" ? playbackInfo("HI_RES_LOSSLESS", "application/dash+xml", MPD) : new Response("{}", { status: 500 });
  } });
  await withFetch(null, f.fetchTidal, async () => {
    assert.equal((await worker.fetch(authorizedRequest("/stream/td:9"), f.env)).status, 200);
  });
  assert.equal(f.calls.length, 2);
  assert.ok(isV2(f.calls[0].url));
  assert.ok(f.calls[1].url.includes("/playbackinfopostpaywall"));
  assert.ok(f.dbWrites.some(({ sql, args }) => sql.includes("SET cooling_until=?") && args[1] === "test-account"));
  assert.equal(f.dbWrites.some(({ sql }) => sql.includes("state='dead'")), false);
});

test("v2 401 refresh failed: the next seat's v1 lossless_unavailable is cached 6 h (transient), not 5 days", async () => {
  const t = nowS();
  const accounts = [liveAccount(), { ...liveAccount(), id: "b", access_token: "b-token" }];
  const f = v2Fixture({ accounts, tidalResponse: async (url) => (isV2(url)
    ? new Response(JSON.stringify({ errors: [{ status: "401" }] }), { status: 401 })
    : aacResponse()) }); // v1 caps the CD track at AAC: lossless_unavailable
  await withFetch(null, f.fetchTidal, async () => {
    const r = await worker.fetch(authorizedRequest("/stream/td:9"), f.env);
    assert.equal(r.status, 404);
    assert.deepEqual(await r.json(), { error: "lossless_unavailable" });
  });
  const ttl = f.responseCache.get("stream:US:9:aac=:web=app:v2").expires_at - t;
  assert.ok(ttl <= 6 * 3600 + 2, `cached ${ttl} s: v2 never answered for this track, so v2 may serve it on a later ask`);
});

test("v2 401 after a successful refresh is a strike + busy, like v1; the refreshed token is used for the retry", async () => {
  const f = v2Fixture({ tidalResponse: async (url) => (url.startsWith("https://auth.tidal.com/")
    ? new Response(JSON.stringify({ access_token: "fresh-token", expires_in: 3600 }), { status: 200 })
    : new Response("{}", { status: 401 })) });
  // The mocked D1 cannot claim the refresh lock; let it, so refreshAccount completes.
  const prepare = f.env.DB.prepare.bind(f.env.DB);
  f.env.DB.prepare = (sql) => {
    const s = prepare(sql);
    if (sql.includes("SET refresh_lock_until=?") && sql.includes("RETURNING *")) s.first = async () => ({ ...liveAccount() });
    return s;
  };
  await withFetch(null, f.fetchTidal, async () => {
    const r = await worker.fetch(authorizedRequest("/stream/td:9"), f.env);
    assert.equal(r.status, 503);
    assert.deepEqual(await r.json(), { error: "busy" });
  });
  const api = f.calls.filter((c) => !c.url.startsWith("https://auth.tidal.com/"));
  assert.equal(api.length, 2, "v2 + its refresh retry; no v1 on top (budget of 2)");
  assert.ok(api.every((c) => isV2(c.url)));
  assert.equal(api[1].options.headers.authorization, "Bearer fresh-token");
  assert.ok(f.dbWrites.some(({ sql }) => sql.includes("strikes=")));
});

test("?aac=only never calls v2 and keeps its v1 cache key", async () => {
  const f = v2Fixture({ accounts: [liveAccount(), liveAccount(), liveAccount()], tidalResponse: tidalV2(() => v2Answer(), (url) => (url.includes("/playbackinfopostpaywall") ? aacResponse() : new Response("{}", { status: 200 }))) });
  await withFetch(null, f.fetchTidal, async () => {
    for (const q of ["?aac=only&hires=0", "?aac=only"]) {
      const body = await (await worker.fetch(authorizedRequest(`/stream/td:5${q}`), f.env)).json();
      assert.equal(body.codec, "aac", q);
    }
  });
  assert.equal(v2Calls(f).length, 0);
  assert.equal(new URL(playbackCalls(f)[0].url).searchParams.get("audioquality"), "HIGH");
  assert.ok([...f.responseCache.keys()].every((k) => !k.endsWith(":v2")));
});

test("v2 with an https uri fetches the MPD from Tidal's manifest host (no credentials)", async () => {
  const f = v2Fixture({ tidalResponse: async (url) => {
    if (isV2(url)) return v2Answer({ uri: "https://im-fa.manifest.tidal.com/1/manifests/x.mpd?token=1700000000~sig" });
    if (url.startsWith("https://im-fa.manifest.tidal.com/")) return new Response(v2Mpd(), { status: 200 });
    return aacResponse();
  } });
  await withFetch(null, f.fetchTidal, async () => {
    const body = await (await worker.fetch(authorizedRequest("/stream/td:3"), f.env)).json();
    assert.equal(body.manifest, "dash");
    assert.equal(body.bitDepth, 16);
  });
  assert.equal(f.calls.length, 2);
  assert.equal(f.calls[1].options.headers.authorization, undefined);
});

test("v2 logs one tidal_stream line per stream with the lane and result; flag off logs none", async () => {
  const lines = [];
  const original = console.log;
  console.log = (line) => lines.push(String(line));
  try {
    const f = v2Fixture({ accounts: [liveAccount(), liveAccount()], tidalResponse: async (url) => (isV2(url)
      ? (url.includes("/trackManifests/1?") ? v2Answer() : v2Answer({ drmData: {} }))
      : aacResponse()) });
    const off = fixture({ tidalResponse: async () => losslessResponse() });
    await withFetch(null, f.fetchTidal, async () => {
      await worker.fetch(authorizedRequest("/stream/td:1"), f.env);
      await worker.fetch(authorizedRequest("/stream/td:2"), f.env);
      await worker.fetch(authorizedRequest("/stream/td:2"), f.env); // cache hit: no upstream, no line
    });
    await withFetch(null, off.fetchTidal, async () => { await worker.fetch(authorizedRequest("/stream/td:3"), off.env); });
  } finally { console.log = original; }
  const streams = lines.filter((l) => l.startsWith("tidal_stream ")).map((l) => JSON.parse(l.slice(13)));
  assert.deepEqual(streams, [
    { track: "1", path: "v2", formats: ["FLAC"], bits: 16, rate: 44100, status: 200, codec: "flac" },
    { track: "2", path: "v1", reason: "drm", formats: ["FLAC"], status: 404, error: "lossless_unavailable" },
  ]);
  assert.ok(lines.every((l) => !l.includes("token")), "no tokens in the log");
});

// ---- /album/<n> and /track/<n>: what a pasted Tidal link opens ----

/** A Tidal v1 track as /albums/<n>/items and /tracks/<n> give it. */
function tidalTrack(id, over = {}) {
  return {
    id, title: `Song ${id}`, version: null, duration: 200, trackNumber: 1, volumeNumber: 1, isrc: `USAB1${String(id).padStart(7, "0")}`,
    explicit: false, audioQuality: "LOSSLESS", mediaMetadata: { tags: ["LOSSLESS"] }, streamReady: true, allowStreaming: true,
    artist: { id: 7, name: "Artist" }, artists: [{ id: 7, name: "Artist", type: "MAIN" }], album: { id: 9000, title: "Album", cover: "aaaa-bbbb" },
    ...over,
  };
}

const COVER = "1234abcd-5678-90ef-1234-567890abcdef";
const COVER_URL = "https://resources.tidal.com/images/1234abcd/5678/90ef/1234/567890abcdef/1280x1280.jpg";

/** A Tidal v1 album (GET /albums/<n>) and its items (tracks and videos), which /albums/<n>/items pages. */
function tidalAlbum(id, items, over = {}) {
  return {
    meta: {
      id, title: `Album ${id}`, version: null, cover: COVER, releaseDate: "2019-05-03", numberOfTracks: items.filter((x) => x.type === "track").length,
      numberOfVolumes: Math.max(1, ...items.map((x) => x.item.volumeNumber || 1)), duration: 3600, explicit: false, audioQuality: "LOSSLESS",
      mediaMetadata: { tags: ["LOSSLESS", "HIRES_LOSSLESS"] }, type: "ALBUM", upc: "00602577000000", streamReady: true, allowStreaming: true,
      artist: { id: 7, name: "Artist" }, artists: [{ id: 7, name: "Artist", type: "MAIN" }], ...over,
    },
    items,
  };
}

const asItem = (track) => ({ item: track, type: "track" });
const onAlbum = (id, title = `Album ${id}`) => ({ album: { id, title, cover: COVER } });

/**
 * fixture()'s tidalResponse for Tidal's catalog: /albums/<n>, /albums/<n>/items (limit, offset), /tracks/<n>. `misses`
 * answers an id with a Tidal error ({ status, body }); anything unknown is Tidal's 404.
 */
function catalogTidal({ albums = {}, tracks = {}, misses = {} } = {}) {
  return async (url) => {
    const u = new URL(url);
    const m = /^\/v1\/(albums|tracks)\/(\d+)(\/items)?$/.exec(u.pathname);
    const miss = m && misses[m[2]];
    if (miss) return new Response(JSON.stringify(miss.body), { status: miss.status });
    if (m?.[1] === "albums" && albums[m[2]]) {
      const a = albums[m[2]];
      if (!m[3]) return new Response(JSON.stringify(a.meta), { status: 200 });
      const limit = Number(u.searchParams.get("limit")), offset = Number(u.searchParams.get("offset"));
      return new Response(JSON.stringify({ limit, offset, totalNumberOfItems: a.items.length, items: a.items.slice(offset, offset + limit) }), { status: 200 });
    }
    if (m?.[1] === "tracks" && !m[3] && tracks[m[2]]) return new Response(JSON.stringify(tracks[m[2]]), { status: 200 });
    return new Response(JSON.stringify({ status: 404, subStatus: 2001, userMessage: "The requested resource could not be found" }), { status: 404 });
  };
}

const RIGHTS = { status: 401, body: { status: 401, subStatus: 4005, userMessage: "Asset is not ready for playback" } };
const seatsOf = (n) => Array.from({ length: n }, (_, i) => ({ ...liveAccount(), id: `seat-${i}` }));
const today = () => new Date().toISOString().slice(0, 10);
const tidalPath = (call) => { const u = new URL(call.url); return u.pathname + u.search; };

/** An explicit album with a clean skit that has no ISRC and no cover of its own. */
const LOUD = tidalAlbum(9002, [
  asItem(tidalTrack(31, { title: "Intro", explicit: true, album: { id: 9002, title: "Loud", cover: "c0ffee00-0000-0000-0000-000000000000" } })),
  asItem(tidalTrack(32, { title: "Skit", version: "Clean", trackNumber: 2, explicit: false, isrc: null, album: { id: 9002, title: "Loud" } })),
], { title: "Loud", version: "Deluxe", explicit: true, artists: [{ id: 7, name: "Artist", type: "MAIN" }, { id: 8, name: "Guest", type: "FEATURED" }] });

/** A 2-volume box set: 60 + 70 tracks, a video between the discs, one track without an ISRC (131 items, 2 pages). */
const BOX = tidalAlbum(9001, [
  ...Array.from({ length: 60 }, (_, i) => asItem(tidalTrack(1001 + i, { trackNumber: i + 1, volumeNumber: 1, ...onAlbum(9001) }))),
  { item: { id: 555, title: "A video", type: "Music Video" }, type: "video" },
  ...Array.from({ length: 70 }, (_, i) => asItem(tidalTrack(2001 + i, { trackNumber: i + 1, volumeNumber: 2, ...onAlbum(9001), ...(i === 4 ? { isrc: null } : {}) }))),
]);

test("/album: the album and every track, with the ids /stream takes, ISRCs and places; one seat, two calls, one search unit; cached a week", async () => {
  const f = fixture({ tidalResponse: catalogTidal({ albums: { 9002: LOUD } }) });
  f.env.IP_SALT = "test-salt";
  await withFetch(null, f.fetchTidal, async () => {
    const r = await worker.fetch(authorizedRequest("/album/td:9002", "GET", { "CF-Connecting-IP": "192.0.2.15" }), f.env);
    assert.equal(r.status, 200);
    const body = await r.json();
    assert.deepEqual(body.album, {
      id: "td:9002", title: "Loud (Deluxe)", artist: "Artist, Guest", artists: ["Artist", "Guest"], releaseDate: "2019-05-03", year: 2019,
      artwork: COVER_URL, artworkURL: COVER_URL, trackCount: 2, volumeCount: 1, duration: 3600, explicit: true, audioQuality: "LOSSLESS",
      tags: ["LOSSLESS", "HIRES_LOSSLESS"], type: "ALBUM", upc: "00602577000000", available: true,
    });
    assert.equal(body.complete, true);
    const intro = "https://resources.tidal.com/images/c0ffee00/0000/0000/0000/000000000000/1280x1280.jpg";
    assert.deepEqual(body.tracks[0], {
      id: "td:31", title: "Intro", artist: "Artist", album: "Loud", duration: 200, artwork: intro, artworkURL: intro, format: "flac",
      audioQuality: "LOSSLESS", bitrate: 1411, isrc: "USAB10000031", explicit: true,
      albumId: "td:9002", trackNumber: 1, volumeNumber: 1, available: true, tags: ["LOSSLESS"],
    });
    // The clean skit: no ISRC from Tidal is null, and the album's cover stands in for its own.
    assert.deepEqual([body.tracks[1].title, body.tracks[1].isrc, body.tracks[1].explicit, body.tracks[1].artwork, body.tracks[1].trackNumber], ["Skit (Clean)", null, false, COVER_URL, 2]);
  });
  assert.deepEqual(f.calls.map(tidalPath), ["/v1/albums/9002?countryCode=US", "/v1/albums/9002/items?countryCode=US&limit=100&offset=0"]);
  assert.equal(f.accountCaps.length, 1, "one seat");
  assert.equal(f.dbWrites.filter((w) => w.sql.includes("hour_n=CASE") && w.sql.includes("WHERE id=?3")).length, 1, "the items call counted on that seat");
  assert.equal(f.dailyQuotas.get(`${today()}:s:${networkTag(f.env, networkOf("192.0.2.15"))}`), 1, "one search unit");
  assert.equal([...f.dailyQuotas.keys()].some((k) => /:(n:|global)/.test(k)), false, "no stream counter");
  assert.ok(f.responseCache.get("album:US:9002").expires_at >= Math.floor(Date.now() / 1000) + 7 * 86400 - 2);
});

test("/album: a 2-volume box set past 100 tracks is read 100 at a time, the second page on a seat of its own; videos are left out", async () => {
  const f = fixture({ accounts: seatsOf(2), tidalResponse: catalogTidal({ albums: { 9001: BOX } }) });
  f.env.IP_SALT = "test-salt";
  await withFetch(null, f.fetchTidal, async () => {
    const body = await (await worker.fetch(authorizedRequest("/album/9001", "GET", { "CF-Connecting-IP": "192.0.2.15" }), f.env)).json();
    assert.equal(body.complete, true);
    assert.equal(body.tracks.length, 130);
    assert.equal(new Set(body.tracks.map((t) => t.id)).size, 130);
    assert.deepEqual([body.album.trackCount, body.album.volumeCount], [130, 2]);
    assert.deepEqual(body.tracks.slice(58, 62).map((t) => [t.id, t.volumeNumber, t.trackNumber]),
      [["td:1059", 1, 59], ["td:1060", 1, 60], ["td:2001", 2, 1], ["td:2002", 2, 2]]);
    assert.equal(body.tracks.at(-1).id, "td:2070");
    assert.ok(body.tracks.every((t) => t.albumId === "td:9001" && t.album === "Album 9001"));
    assert.equal(body.tracks.find((t) => t.id === "td:2005").isrc, null);
  });
  assert.deepEqual(f.calls.map(tidalPath), ["/v1/albums/9001?countryCode=US", "/v1/albums/9001/items?countryCode=US&limit=100&offset=0",
    "/v1/albums/9001/items?countryCode=US&limit=100&offset=100"]);
  assert.equal(f.accountCaps.length, 2, "the album and its first page on one seat, the second page on another");
  assert.equal(f.dailyQuotas.get(`${today()}:s:${networkTag(f.env, networkOf("192.0.2.15"))}`), 2, "one search unit per seat");
});

test("/album: past 200 items (all an album answer holds) the first 200 are answered with complete:false (cached 6 h): two pages, two seats, two search units", async () => {
  const huge = tidalAlbum(9010, Array.from({ length: 650 }, (_, i) => asItem(tidalTrack(100000 + i, { trackNumber: i + 1, ...onAlbum(9010) }))));
  const f = fixture({ accounts: seatsOf(5), tidalResponse: catalogTidal({ albums: { 9010: huge } }) });
  f.env.IP_SALT = "test-salt";
  await withFetch(null, f.fetchTidal, async () => {
    const body = await (await worker.fetch(authorizedRequest("/album/9010", "GET", { "CF-Connecting-IP": "192.0.2.15" }), f.env)).json();
    assert.equal(body.tracks.length, 200);
    assert.equal(body.complete, false);
    assert.equal(body.album.trackCount, 650);
    assert.equal(body.tracks.at(-1).id, "td:100199");
  });
  assert.deepEqual(f.calls.map(tidalPath), ["/v1/albums/9010?countryCode=US", "/v1/albums/9010/items?countryCode=US&limit=100&offset=0",
    "/v1/albums/9010/items?countryCode=US&limit=100&offset=100"]);
  assert.equal(f.accountCaps.length, 2);
  assert.equal(f.dailyQuotas.get(`${today()}:s:${networkTag(f.env, networkOf("192.0.2.15"))}`), 2);
  const ttl = f.responseCache.get("album:US:9010").expires_at - Math.floor(Date.now() / 1000);
  assert.ok(ttl > 6 * 3600 - 5 && ttl <= 6 * 3600);
});

test("/album and /track: a cache hit takes no seat, no call and no search unit; td:<n>, td%3A<n> and <n> share it", async () => {
  const f = fixture({ accounts: seatsOf(2), tidalResponse: catalogTidal({ albums: { 9002: LOUD }, tracks: { 31: tidalTrack(31) } }) });
  f.env.IP_SALT = "test-salt";
  const ip = { "CF-Connecting-IP": "192.0.2.15" };
  await withFetch(null, f.fetchTidal, async () => {
    const albums = [];
    for (const path of ["/album/9002", "/album/td:9002", "/album/td%3A9002"]) albums.push(await (await worker.fetch(authorizedRequest(path, "GET", ip), f.env)).json());
    assert.deepEqual(albums[1], albums[0]);
    assert.deepEqual(albums[2], albums[0]);
    const tracks = [];
    for (const path of ["/track/td:31", "/track/31"]) tracks.push(await (await worker.fetch(authorizedRequest(path, "GET", ip), f.env)).json());
    assert.deepEqual(tracks[1], tracks[0]);
  });
  assert.equal(f.calls.length, 3);
  assert.equal(f.accountCaps.length, 2);
  assert.equal(f.dailyQuotas.get(`${today()}:s:${networkTag(f.env, networkOf("192.0.2.15"))}`), 2);
});

test("/album misses: Tidal's 404 is album_not_found; a 4005, or an album with nothing playable here, album_unavailable; cached an hour; a partly playable album is served, cached 6 h", async () => {
  const dark = tidalAlbum(9005, [asItem(tidalTrack(51, { streamReady: false, allowStreaming: false })), asItem(tidalTrack(52, { streamReady: false }))]);
  const partial = tidalAlbum(9006, [asItem(tidalTrack(61)), asItem(tidalTrack(62, { allowStreaming: false })), asItem(tidalTrack(63, { streamReady: undefined, allowStreaming: undefined }))]);
  const f = fixture({ accounts: seatsOf(4), tidalResponse: catalogTidal({ albums: { 9005: dark, 9006: partial }, misses: { 9004: RIGHTS } }) });
  const now = Math.floor(Date.now() / 1000);
  await withFetch(null, f.fetchTidal, async () => {
    for (const [id, code] of [["9003", "album_not_found"], ["9004", "album_unavailable"], ["9005", "album_unavailable"]]) {
      const r = await worker.fetch(authorizedRequest(`/album/${id}`), f.env);
      assert.equal(r.status, 404, id);
      assert.deepEqual(await r.json(), { error: code }, id);
      const ttl = f.responseCache.get(`album:US:${id}`).expires_at - now;
      assert.ok(ttl > 3600 - 5 && ttl <= 3600 + 1, `${id} is cached an hour`);
    }
    const r = await worker.fetch(authorizedRequest("/album/9006"), f.env);
    assert.equal(r.status, 200);
    assert.deepEqual((await r.json()).tracks.map((t) => t.available), [true, false, null]);
    const ttl = f.responseCache.get("album:US:9006").expires_at - now;
    assert.ok(ttl > 6 * 3600 - 5 && ttl <= 6 * 3600 + 1);
  });
  assert.deepEqual(f.calls.map(tidalPath), ["/v1/albums/9003?countryCode=US", "/v1/albums/9004?countryCode=US", "/v1/albums/9005?countryCode=US",
    "/v1/albums/9005/items?countryCode=US&limit=100&offset=0", "/v1/albums/9006?countryCode=US", "/v1/albums/9006/items?countryCode=US&limit=100&offset=0"]);
  assert.equal(f.dbWrites.some((w) => w.sql.includes("strikes=CASE") || w.sql.includes("cooling_until=? WHERE")), false, "a miss rests no seat");
});

test("/album: a Tidal 429 strikes the seat and is busy, uncached; a Tidal 5xx rests that seat and the next one answers", async () => {
  const ok = catalogTidal({ albums: { 9002: LOUD } });
  let n = 0;
  const f = fixture({ accounts: seatsOf(1), tidalResponse: async (url) => (++n === 2 ? new Response("", { status: 429 }) : ok(url)) });
  await withFetch(null, f.fetchTidal, async () => {
    const r = await worker.fetch(authorizedRequest("/album/9002"), f.env);
    assert.equal(r.status, 503);
    assert.equal(r.headers.get("retry-after"), "300");
    assert.deepEqual(await r.json(), { error: "busy" });
  });
  assert.equal(f.upstream429Events[0].endpoint, "album_items");
  assert.equal(f.responseCache.size, 0);

  let m = 0;
  const g = fixture({ accounts: seatsOf(2), tidalResponse: async (url) => (++m === 1 ? new Response("{}", { status: 502 }) : ok(url)) });
  await withFetch(null, g.fetchTidal, async () => {
    assert.equal((await worker.fetch(authorizedRequest("/album/9002"), g.env)).status, 200);
  });
  assert.equal(g.accountCaps.length, 2);
  assert.ok(g.dbWrites.some((w) => w.sql.includes("SET cooling_until=? WHERE id=? AND state='live'") && w.args[1] === "seat-0"));
});

test("/album and /track take /search's admission: the token, the pause, the network's daily searches (all the units an album may spend) and the seat fair share, all before a seat", async () => {
  const f = fixture({ accounts: seatsOf(3), tidalResponse: catalogTidal({ albums: { 9001: BOX, 9002: LOUD }, tracks: { 31: tidalTrack(31), 41: tidalTrack(41) } }) });
  f.env.IP_SALT = "test-salt";
  f.env.NETWORK_SEARCH_DAILY_CAP = "2";
  const ip = { "CF-Connecting-IP": "192.0.2.15" };
  await withFetch(null, f.fetchTidal, async () => {
    assert.equal((await worker.fetch(new Request("https://relay.example/album/9002"), f.env)).status, 401);
    assert.equal((await worker.fetch(authorizedRequest("/track/31", "GET", { "X-Access-Token": "wrong" }), f.env)).status, 401);
    f.env.TIDAL_RELAY_PAUSED = "1";
    const paused = await worker.fetch(authorizedRequest("/album/9002", "GET", ip), f.env);
    assert.equal(paused.status, 503);
    assert.deepEqual(await paused.json(), { error: "tidal_relay_paused" });
    delete f.env.TIDAL_RELAY_PAUSED;
    // An album may spend 2 units (its two pages): 0 used + 2 fits a cap of 2. It spends 1 (one page).
    assert.equal((await worker.fetch(authorizedRequest("/album/9002", "GET", ip), f.env)).status, 200);
    // 1 used: another album (up to 2) no longer fits; a track (1) still does.
    const album = await worker.fetch(authorizedRequest("/album/9001", "GET", ip), f.env);
    assert.equal(album.status, 429);
    assert.equal(album.headers.get("retry-after"), "3600");
    assert.deepEqual(await album.json(), { error: "network_daily_cap" });
    assert.equal((await worker.fetch(authorizedRequest("/track/31", "GET", ip), f.env)).status, 200);
    const over = await worker.fetch(authorizedRequest("/track/41", "GET", ip), f.env);
    assert.equal(over.status, 429);
    assert.deepEqual(await over.json(), { error: "network_daily_cap" });
    assert.equal((await worker.fetch(authorizedRequest("/album/9002", "GET", ip), f.env)).status, 200, "a cache hit is free");
    // The fair share's refusal is this network's alone: 429 network_busy, never the pool's 503 busy.
    f.env.UPSTREAM_RL = { limit: async () => ({ success: false }) };
    const unfair = await worker.fetch(authorizedRequest("/track/41", "GET", { "CF-Connecting-IP": "192.0.2.99" }), f.env);
    assert.equal(unfair.status, 429);
    assert.equal(unfair.headers.get("retry-after"), "30");
    assert.deepEqual(await unfair.json(), { error: "network_busy" });
    for (const path of ["/album/0", "/album/abc", "/album/td:", "/albums/9002", "/track/1234567890123", "/album/12345678901"]) {
      const r = await worker.fetch(authorizedRequest(path), f.env);
      assert.equal(r.status, 404, path);
      assert.deepEqual(await r.json(), { error: "not_found" }, path);
    }
  });
  assert.equal(f.accountCaps.length, 2, "only the admitted misses took a seat");
  assert.equal(f.dailyQuotas.get(`${today()}:s:${networkTag(f.env, networkOf("192.0.2.15"))}`), 2);
});

test("/album: admitted once, a box set's second page counts toward the network's fair share but is never refused by it", async () => {
  let asked = 0;
  const f = fixture({ accounts: seatsOf(2), tidalResponse: catalogTidal({ albums: { 9001: BOX } }) });
  f.env.UPSTREAM_RL = { limit: async () => ({ success: ++asked === 1 }) };
  await withFetch(null, f.fetchTidal, async () => {
    const r = await worker.fetch(authorizedRequest("/album/9001"), f.env);
    assert.equal(r.status, 200);
    const body = await r.json();
    assert.deepEqual([body.tracks.length, body.complete], [130, true]);
  });
  assert.equal(asked, 2, "the second page's seat was counted");
  assert.equal(f.accountCaps.length, 2);
  assert.ok(f.responseCache.has("album:US:9001"));
});

test("/album: a token refreshed on the album call is the one its first page sends", async () => {
  const ok = catalogTidal({ albums: { 9002: LOUD } });
  const f = fixture({ tidalResponse: async (url, options) => {
    if (url.startsWith("https://auth.tidal.com/")) return new Response(JSON.stringify({ access_token: "fresh-token", expires_in: 3600 }), { status: 200 });
    if (options.headers.authorization !== "Bearer fresh-token") return new Response(JSON.stringify({ status: 401, subStatus: 11003 }), { status: 401 });
    return ok(url);
  } });
  // The mocked D1 cannot claim the refresh lock; let it, so refreshAccount completes.
  const prepare = f.env.DB.prepare.bind(f.env.DB);
  f.env.DB.prepare = (sql) => {
    const s = prepare(sql);
    if (sql.includes("SET refresh_lock_until=?") && sql.includes("RETURNING *")) s.first = async () => ({ ...liveAccount() });
    return s;
  };
  await withFetch(null, f.fetchTidal, async () => {
    assert.equal((await worker.fetch(authorizedRequest("/album/9002"), f.env)).status, 200);
  });
  const api = f.calls.filter((c) => !c.url.startsWith("https://auth.tidal.com/"));
  assert.deepEqual(api.map((c) => [tidalPath(c), c.options.headers.authorization]), [
    ["/v1/albums/9002?countryCode=US", "Bearer test-tidal-access-token"],
    ["/v1/albums/9002?countryCode=US", "Bearer fresh-token"],
    ["/v1/albums/9002/items?countryCode=US&limit=100&offset=0", "Bearer fresh-token"],
  ]);
});

test("/album: should the album call's seat fail on the first page, the seat that stands in pays its search unit", async () => {
  const ok = catalogTidal({ albums: { 9002: LOUD } });
  let pages = 0;
  const f = fixture({ accounts: seatsOf(2), tidalResponse: async (url) => (url.includes("/items") && ++pages === 1 ? new Response("{}", { status: 503 }) : ok(url)) });
  f.env.IP_SALT = "test-salt";
  await withFetch(null, f.fetchTidal, async () => {
    assert.equal((await worker.fetch(authorizedRequest("/album/9002", "GET", { "CF-Connecting-IP": "192.0.2.15" }), f.env)).status, 200);
  });
  assert.equal(f.calls.length, 3);
  assert.equal(f.accountCaps.length, 2);
  assert.ok(f.dbWrites.some((w) => w.sql.includes("SET cooling_until=? WHERE id=? AND state='live'") && w.args[1] === "seat-0"));
  assert.equal(f.dailyQuotas.get(`${today()}:s:${networkTag(f.env, networkOf("192.0.2.15"))}`), 2, "one unit per seat taken");
});

test("/album and /track: ids are 1 to 10 digits; a longer one is not_found here and never reaches Tidal", async () => {
  const f = fixture({ accounts: seatsOf(2), tidalResponse: catalogTidal() });
  await withFetch(null, f.fetchTidal, async () => {
    for (const path of ["/album/12345678901", "/track/td:999999999999", "/album/td%3A99999999999"]) {
      const r = await worker.fetch(authorizedRequest(path), f.env);
      assert.equal(r.status, 404, path);
      assert.deepEqual(await r.json(), { error: "not_found" }, path);
    }
    assert.deepEqual(await (await worker.fetch(authorizedRequest("/album/1234567890"), f.env)).json(), { error: "album_not_found" });
  });
  assert.deepEqual(f.calls.map(tidalPath), ["/v1/albums/1234567890?countryCode=US"]);
});

test("/track: one track's /search row with its album's id, place and availability; no ISRC is null; misses are track_not_found and track_unavailable", async () => {
  const tracks = {
    31: tidalTrack(31, { title: "Intro", explicit: true, trackNumber: 3, volumeNumber: 2, album: { id: 9002, title: "Loud", cover: COVER } }),
    41: tidalTrack(41, { isrc: null, explicit: undefined, album: { id: 9002, title: "Loud" } }),
  };
  const f = fixture({ accounts: seatsOf(4), tidalResponse: catalogTidal({ tracks, misses: { 42: RIGHTS } }) });
  await withFetch(null, f.fetchTidal, async () => {
    const r = await worker.fetch(authorizedRequest("/track/td:31"), f.env);
    assert.equal(r.status, 200);
    assert.deepEqual(await r.json(), { track: {
      id: "td:31", title: "Intro", artist: "Artist", album: "Loud", duration: 200, artwork: COVER_URL, artworkURL: COVER_URL, format: "flac",
      audioQuality: "LOSSLESS", bitrate: 1411, isrc: "USAB10000031", explicit: true,
      albumId: "td:9002", trackNumber: 3, volumeNumber: 2, available: true, tags: ["LOSSLESS"],
    } });
    const bare = (await (await worker.fetch(authorizedRequest("/track/41"), f.env)).json()).track;
    assert.deepEqual([bare.isrc, bare.explicit, bare.artwork, bare.albumId], [null, null, null, "td:9002"]);
    for (const [id, code] of [["43", "track_not_found"], ["42", "track_unavailable"]]) {
      const miss = await worker.fetch(authorizedRequest(`/track/${id}`), f.env);
      assert.equal(miss.status, 404);
      assert.deepEqual(await miss.json(), { error: code });
    }
  });
  assert.deepEqual(f.calls.map(tidalPath), ["/v1/tracks/31?countryCode=US", "/v1/tracks/41?countryCode=US", "/v1/tracks/43?countryCode=US", "/v1/tracks/42?countryCode=US"]);
  assert.ok(f.responseCache.get("track:US:31").expires_at >= Math.floor(Date.now() / 1000) + 7 * 86400 - 2);
});
