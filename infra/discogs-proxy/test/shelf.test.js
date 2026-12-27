import { test, beforeEach, afterEach } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { DatabaseSync } from "node:sqlite";
import worker, { limitKey, lookup } from "../src/index.js";
import { KEEP_RELEASE_MS, KEEP_VERSIONS_MS, PER_MINUTE, Shelf, trimmed } from "../src/shelf.js";

// Discogs' real answers, as the app's own tests keep them.
const fixture = (name) => JSON.parse(readFileSync(new URL(`../../../core/data/src/test/resources/backcover/${name}`, import.meta.url), "utf8"));
const RELEASE = fixture("discogs_release_rumours_vinyl.json");
const VERSIONS = fixture("discogs_versions_wwafawdwg.json");

let clock;
let upstream; // every call that reached "Discogs"
let reply; // what it answers: (path) => Response
let realFetch;

beforeEach(() => {
    clock = 1_798_400_000_000;
    upstream = [];
    reply = (path) => Response.json(path.startsWith("/releases/") ? RELEASE : VERSIONS);
    realFetch = globalThis.fetch;
    globalThis.fetch = async (url, init) => {
        const u = new URL(url);
        upstream.push({ url: u, headers: init.headers });
        return reply(u.pathname + u.search);
    };
});
afterEach(() => {
    globalThis.fetch = realFetch;
});

/** The Worker with one Shelf behind it, over a real SQLite in memory. */
function server(secrets = { DISCOGS_KEY: "K", DISCOGS_SECRET: "S" }) {
    const db = new DatabaseSync(":memory:");
    const storage = {
        alarmAt: null,
        sql: {
            exec(sql, ...args) {
                const s = db.prepare(sql);
                const rows = /^\s*SELECT/i.test(sql) ? s.all(...args) : (s.run(...args), []);
                return { toArray: () => rows };
            },
        },
        getAlarm: async () => storage.alarmAt,
        setAlarm: async (at) => void (storage.alarmAt = at),
    };
    const shelf = new Shelf({ storage }, secrets, () => clock);
    const env = { ...secrets, SHELF: { idFromName: (n) => n, get: () => shelf } };
    return {
        env,
        storage,
        rows: () => db.prepare("SELECT path FROM kept ORDER BY path").all().map((r) => r.path),
        async alarm() {
            storage.alarmAt = null;
            await shelf.alarm();
        },
        get: (path, init = {}) =>
            worker.fetch(new Request(`https://covers.stashfm.app${path}`, { headers: { "CF-Connecting-IP": "203.0.113.7" }, ...init }), env),
    };
}

test("a release is asked for with the key, cut down to what the app reads, and shared for an hour", async () => {
    const s = server();
    const first = await s.get("/discogs/releases/249504");
    assert.equal(first.status, 200);
    assert.equal(first.headers.get("X-Stash-Cache"), "MISS");
    const body = await first.json();
    assert.deepEqual(Object.keys(body).sort(), ["formats", "id", "images", "master_id", "uri"]);
    assert.equal(body.images.length, RELEASE.images.length);
    assert.equal(body.images[0].uri, RELEASE.images[0].uri);
    assert.equal(upstream[0].url.href, "https://api.discogs.com/releases/249504");
    assert.equal(upstream[0].headers.Authorization, "Discogs key=K, secret=S");

    clock += KEEP_RELEASE_MS - 1;
    assert.equal((await s.get("/discogs/releases/249504")).headers.get("X-Stash-Cache"), "HIT");
    assert.equal(upstream.length, 1);
    clock += 2;
    await s.get("/discogs/releases/249504");
    assert.equal(upstream.length, 2);
});

test("a master's versions keep what picks one, and nothing of Discogs' prices, sellers or users leaves", () => {
    const { versions } = trimmed("/masters/1/versions?format=Vinyl&per_page=100", VERSIONS);
    assert.equal(versions.length, VERSIONS.versions.length);
    const top = versions.find((v) => v.id === 13414611);
    assert.deepEqual(top, { id: 13414611, major_formats: ["Vinyl"], status: "Accepted", stats: { community: { in_collection: 34131 } } });
    const text = JSON.stringify([trimmed("/releases/1", { ...RELEASE, lowest_price: 9, community: { submitter: { username: "x" } } }), versions]);
    for (const word of ["price", "submitter", "username", "resource_url", "wantlist"]) assert.ok(!text.includes(word), word);
});

test("only the two lookups the app makes get through, rebuilt so nothing a caller adds counts", async () => {
    const path = (p) => lookup(new URL(`https://covers.stashfm.app${p}`));
    assert.equal(path("/discogs/masters/38722/versions?per_page=5&format=CD&x=1"), "/masters/38722/versions?format=CD&per_page=100");
    assert.equal(path("/discogs/releases/77?curr_abbr=USD"), "/releases/77");
    for (const p of ["/", "/discogs/releases/77/rating", "/discogs/releases/0", "/discogs/releases/abc", "/discogs/database/search?q=x",
        "/discogs/masters/1/versions", "/discogs/masters/1/versions?format=Cassette", "/discogs/users/x", "/discogs/releases/12345678901"]) {
        assert.equal(path(p), null, p);
    }
    const s = server();
    assert.equal((await s.get("/discogs/database/search?q=x")).status, 404);
    assert.equal((await s.get("/discogs/releases/77", { method: "POST" })).status, 405);
    assert.equal(upstream.length, 0);
});

test("listeners asking for one album at once make one call", async () => {
    const s = server();
    const all = await Promise.all(Array.from({ length: 8 }, () => s.get("/discogs/releases/77")));
    assert.ok(all.every((r) => r.status === 200));
    assert.equal(upstream.length, 1);
});

test("everyone together stays under Discogs' limit; past it, what is kept is still answered", async () => {
    const s = server();
    for (let i = 1; i <= PER_MINUTE; i++) assert.equal((await s.get(`/discogs/releases/${i}`)).status, 200);
    const over = await s.get("/discogs/releases/999");
    assert.equal(over.status, 429);
    assert.equal(over.headers.get("Retry-After"), "60");
    assert.equal(upstream.length, PER_MINUTE);
    assert.equal((await s.get("/discogs/releases/1")).status, 200);

    clock += 60_001;
    assert.equal((await s.get("/discogs/releases/999")).status, 200);
});

test("Discogs saying slow down is a rest for everyone, not another call", async () => {
    const s = server();
    reply = () => new Response("", { status: 429, headers: { "Retry-After": "20" } });
    assert.equal((await s.get("/discogs/releases/1")).status, 429);
    reply = () => Response.json(RELEASE);
    assert.equal((await s.get("/discogs/releases/2")).status, 429);
    assert.equal(upstream.length, 1);
    clock += 20_001;
    assert.equal((await s.get("/discogs/releases/2")).status, 200);
});

test("no key, or one Discogs no longer takes, is a 401 the app rests on; it is never kept", async () => {
    const none = server({});
    assert.equal((await none.get("/discogs/releases/1")).status, 401);
    assert.equal(upstream.length, 0);

    const s = server();
    reply = () => Response.json({ message: "Invalid consumer key/secret." }, { status: 401 });
    assert.equal((await s.get("/discogs/releases/1")).status, 401);
    assert.deepEqual(s.rows(), []);
    reply = () => Response.json(RELEASE);
    assert.equal((await s.get("/discogs/releases/1")).status, 200);
});

test("a failure of Discogs' is a failure, not kept; a deleted release is an answer, kept", async () => {
    const s = server();
    for (const bad of [() => new Response("", { status: 503 }), () => new Response("<html>"), () => Promise.reject(new Error("down"))]) {
        reply = bad;
        assert.equal((await s.get("/discogs/releases/1")).status, 502);
    }
    reply = () => Response.json({ message: "Release not found." }, { status: 404 });
    assert.equal((await s.get("/discogs/releases/1")).status, 404);
    const calls = upstream.length;
    assert.equal((await s.get("/discogs/releases/1")).status, 404);
    assert.equal(upstream.length, calls);
});

test("what has run out is deleted by the alarm, which stops once nothing is left", async () => {
    const s = server();
    await s.get("/discogs/releases/1");
    await s.get("/discogs/masters/1/versions?format=Vinyl");
    assert.equal(s.rows().length, 2);
    assert.ok(s.storage.alarmAt <= clock + KEEP_RELEASE_MS);

    clock += KEEP_RELEASE_MS + 1;
    await s.alarm();
    assert.deepEqual(s.rows(), ["/masters/1/versions?format=Vinyl&per_page=100"]);
    assert.ok(s.storage.alarmAt > clock);

    clock += KEEP_VERSIONS_MS;
    await s.alarm();
    assert.deepEqual(s.rows(), []);
    assert.equal(s.storage.alarmAt, null);
});

test("one network can't use up everyone's calls", async () => {
    const s = server();
    const keys = [];
    s.env.LOOKUP_RL = { limit: async ({ key }) => (keys.push(key), { success: false }) };
    assert.equal((await s.get("/discogs/releases/1")).status, 429);
    assert.deepEqual(keys, ["203.0.113.7"]);
    assert.equal(limitKey("2001:db8:1:2::9"), limitKey("2001:0db8:0001:ffff::1"));
    assert.equal(upstream.length, 0);
});
