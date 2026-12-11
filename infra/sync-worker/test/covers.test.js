/** Playlist covers (sync-v1 "Playlist covers"; README "Routes"): the `covers` table, its routes, limits and answers. */
import { test } from "node:test";
import assert from "node:assert/strict";
import { SyncSpace } from "../src/sync-space.js";
import { spaceRoute } from "../src/index.js";
import { LIMITS } from "../src/validate.js";
import { box, fakeCtx, keyBox, makeDevice, record, req, world } from "./fakes.js";
import { linkNew } from "./link.js";

const T0 = 1_760_000_000_000;
const SPACE_ID = "S".repeat(22);
const dev = (d, type) => ({ ...record(d), type });
const code = (r) => r.body?.error?.code;
/** A sealed cover as clients upload it: epoch 0, `bytes` of ciphertext. */
const cover = (bytes = 2000) => ({ env: box(0, bytes) });
/** Cover id `n` in the one form the routes take: `c_` + 16 bytes as canonical base64url. */
const cid = (n) => "c_" + Buffer.from(Array.from({ length: 16 }, (_, i) => (n * 16 + i) & 255)).toString("base64url");

async function setup() {
    const clock = { t: T0 };
    const ctx = fakeCtx();
    const so = new SyncSpace(ctx, {}, { now: () => clock.t });
    const phone = await makeDevice("p");
    const browser = await makeDevice("w");
    assert.equal((await so.create({ spaceId: SPACE_ID, phone: dev(phone, "phone"), browser: dev(browser, "web") })).status, 201);
    const call = (d, op, params = {}, body) => so.call({ op, caller: d.caller, params, body, player: true });
    return { clock, ctx, so, phone, browser, call };
}

async function withLimit(name, value, fn) {
    const old = LIMITS[name];
    LIMITS[name] = value;
    try { await fn(); } finally { LIMITS[name] = old; }
}

test("covers: stored once by id, read back by any member, listed with sizes and times, deleted by any member", async () => {
    const { clock, ctx, call, phone, browser } = await setup();
    const a = cover(3000);
    const put = await call(browser, "coverPut", { cid: "c_cover0001" }, a);
    const size = JSON.stringify(a.env).length;
    assert.deepEqual(put, { status: 201, body: { cid: "c_cover0001", size, uploadedAt: T0 } });
    assert.deepEqual((await call(phone, "coverGet", { cid: "c_cover0001" })).body, { cid: "c_cover0001", uploadedAt: T0, env: a.env });
    // A retried upload (the same envelope) answers as the first time; another envelope under a taken id is refused.
    clock.t += 5;
    assert.deepEqual((await call(browser, "coverPut", { cid: "c_cover0001" }, a)).body, { cid: "c_cover0001", size, uploadedAt: T0 });
    const taken = await call(phone, "coverPut", { cid: "c_cover0001" }, cover(3000));
    assert.equal(taken.status, 409);
    assert.equal(code(taken), "exists");
    await call(phone, "coverPut", { cid: "c_cover0002" }, cover(100));
    const list = (await call(browser, "coverList")).body;
    assert.deepEqual(list.covers.map((c) => [c.cid, c.uploadedAt]), [["c_cover0001", T0], ["c_cover0002", T0 + 5]]);
    assert.equal(list.count, 2);
    assert.equal(list.bytes, list.covers[0].size + list.covers[1].size);
    assert.equal(list.serverTime, T0 + 5);
    // Not part of the space's 32 MiB: the log, slots and sends keep their whole budget.
    assert.equal(ctx.sql.exec("SELECT bytesUsed FROM meta").toArray()[0].bytesUsed, 0);

    assert.equal((await call(phone, "coverDelete", { cid: "c_cover0001" })).status, 204, "not only the uploader");
    assert.equal((await call(phone, "coverDelete", { cid: "c_cover0001" })).status, 204, "deleting what is gone is fine");
    const missing = await call(browser, "coverGet", { cid: "c_cover0001" });
    assert.equal(missing.status, 404);
    assert.equal(code(missing), "not_found");
    assert.deepEqual((await call(browser, "coverList")).body.covers.map((c) => c.cid), ["c_cover0002"]);
});

test("covers: only epoch-0 envelopes without a key, at most 512 KiB of ciphertext; writes count against the daily cap", async () => {
    const { ctx, call, phone } = await setup();
    for (const body of [undefined, {}, { env: "x" }, { env: box(1, 64) }, { env: box(0, 64, phone.pub) }, { env: { e: 0, n: "short", c: "A".repeat(40) } },
        { env: { e: 0, n: "A".repeat(16), c: "not base64url!!!!!!!!!!" } }, { env: { e: 0, n: "A".repeat(16), c: "A".repeat(LIMITS.coverChars + 1) } }]) {
        assert.equal((await call(phone, "coverPut", { cid: "c_badcover" }, body)).status, 400, JSON.stringify(body)?.slice(0, 80));
    }
    assert.equal((await call(phone, "coverGet", { cid: "c_badcover" })).status, 404, "nothing was stored");
    const big = { env: { e: 0, n: "A".repeat(16), c: "A".repeat(LIMITS.coverChars) } };
    assert.equal((await call(phone, "coverPut", { cid: "c_bigcover" }, big)).status, 201, "the largest allowed");
    const extra = { env: { ...box(0, 64), x: "dropped" } };
    await call(phone, "coverPut", { cid: "c_extra001" }, extra);
    assert.deepEqual(Object.keys((await call(phone, "coverGet", { cid: "c_extra001" })).body.env).sort(), ["c", "e", "n"]);
    const writes = () => ctx.sql.exec("SELECT writesToday FROM devices WHERE id = ?", phone.id).toArray()[0].writesToday;
    const before = writes();
    await call(phone, "coverDelete", { cid: "c_extra001" });
    await call(phone, "coverGet", { cid: "c_bigcover" });
    await call(phone, "coverList");
    assert.equal(writes(), before + 1, "a delete is a write; reads are not");
    // An upload that stores nothing (refused, or the same one again) gives its write back: a device retrying into a full
    // space keeps the day's writes its likes, plays and playlists need.
    const w0 = writes();
    await call(phone, "coverPut", { cid: "c_badcover" }, {});
    await call(phone, "coverPut", { cid: "c_bigcover" }, big);
    await call(phone, "coverPut", { cid: "c_bigcover" }, cover(64));
    await withLimit("covers", 1, async () => assert.equal(code(await call(phone, "coverPut", { cid: "c_toomany1" }, cover(64))), "covers_full"));
    assert.equal(writes(), w0, "refused, the same again, exists, full: no writes");
    assert.equal((await call(phone, "coverPut", { cid: "c_stored01" }, cover(64))).status, 201);
    assert.equal(writes(), w0 + 1, "a stored one is a write");
});

test("covers: 300 per space and 24 MiB of their own; deleting makes room; a full space doesn't stop them", async () => {
    const { call, phone, browser } = await setup();
    await withLimit("covers", 3, async () => {
        for (const i of [1, 2, 3]) assert.equal((await call(phone, "coverPut", { cid: `c_count00${i}` }, cover(64))).status, 201);
        const full = await call(browser, "coverPut", { cid: "c_count004" }, cover(64));
        assert.equal(full.status, 413);
        assert.equal(code(full), "covers_full");
        await call(browser, "coverDelete", { cid: "c_count001" });
        assert.equal((await call(browser, "coverPut", { cid: "c_count004" }, cover(64))).status, 201);
    });
    for (const i of [2, 3, 4]) await call(phone, "coverDelete", { cid: `c_count00${i}` });
    const one = JSON.stringify(cover(3000).env).length;
    await withLimit("coverBytes", one * 2 + 10, async () => {
        assert.equal((await call(phone, "coverPut", { cid: "c_bytes001" }, cover(3000))).status, 201);
        assert.equal((await call(phone, "coverPut", { cid: "c_bytes002" }, cover(3000))).status, 201);
        assert.equal(code(await call(phone, "coverPut", { cid: "c_bytes003" }, cover(3000))), "covers_full");
    });
    await withLimit("spaceBytes", 10, async () => {
        assert.equal(code(await call(phone, "logAppend", {}, { env: box(1, 64) })), "space_full");
        assert.equal((await call(phone, "coverPut", { cid: "c_full0001" }, cover(64))).status, 201);
    });
});

test("covers outlive key changes and device removals, and go with the space", async () => {
    const { ctx, so, call, phone, browser } = await setup();
    await call(browser, "coverPut", { cid: "c_keep0001" }, cover(64));
    const envelopes = { [phone.id]: keyBox(2, phone), [browser.id]: keyBox(2, browser) };
    assert.equal((await call(phone, "rotate", {}, { epoch: 2, envelopes, config: box(2) })).status, 200);
    assert.equal((await call(phone, "coverGet", { cid: "c_keep0001" })).status, 200, "a key change keeps covers (their keys travel in the mirror's documents)");
    const laptop = await makeDevice("w");
    ctx.storage.transactionSync(() => so.space.insertDevice(dev(laptop, "web"), T0));
    assert.equal((await call(laptop, "coverPut", { cid: "c_laptop01" }, cover(64))).status, 201);
    assert.equal((await call(phone, "removeDevice", { target: laptop.id })).status, 204);
    assert.equal((await call(phone, "coverGet", { cid: "c_laptop01" })).status, 200, "the others still use what it uploaded");
    assert.equal((await call(laptop, "coverGet", { cid: "c_keep0001" })).status, 401, "a removed device reads nothing");
    assert.equal((await call(browser, "deleteSpace")).status, 204);
    assert.deepEqual(ctx.sql.tables(), []);
});

test("covers: a space made before covers gets the table on first use", async () => {
    const { ctx, call, phone } = await setup();
    ctx.sql.db.exec("DROP TABLE covers");
    assert.deepEqual((await call(phone, "coverList")).body.covers, []);
    ctx.sql.db.exec("DROP TABLE covers");
    assert.equal((await call(phone, "coverGet", { cid: "c_nothing1" })).status, 404);
    ctx.sql.db.exec("DROP TABLE covers");
    assert.equal((await call(phone, "coverPut", { cid: "c_first001" }, cover(64))).status, 201);
    ctx.sql.db.exec("DROP TABLE covers");
    assert.equal((await call(phone, "coverDelete", { cid: "c_first001" })).status, 204);
});

test("cover routes: ids in the path only, private no-store answers, uploads cut off at 512 KiB", async () => {
    assert.deepEqual(spaceRoute(["covers"], "GET"), { op: "coverList", params: {} });
    assert.deepEqual(spaceRoute(["covers", cid(1)], "PUT"), { op: "coverPut", params: { cid: cid(1) } });
    assert.deepEqual(spaceRoute(["covers", cid(1)], "GET"), { op: "coverGet", params: { cid: cid(1) } });
    assert.deepEqual(spaceRoute(["covers", cid(1)], "DELETE"), { op: "coverDelete", params: { cid: cid(1) } });
    assert.deepEqual(spaceRoute(["covers"], "PUT"), { allow: "GET" });
    assert.deepEqual(spaceRoute(["covers", cid(1)], "POST"), { allow: "GET, PUT, DELETE" });
    assert.equal(cid(0), "c_AAECAwQFBgcICQoLDA0ODw");
    // Only `c_` + 22 canonical base64url: not another length, prefix or alphabet, nor a last character with unused bits set.
    for (const s of [["covers", "short"], ["covers", "c_bad.id99"], ["covers", "x".repeat(65)], ["covers", cid(1), "x"], ["covers", "c_AbC-12_x"], ["covers", "c_AAECAwQFBgcICQoLDA0ODx"],
        ["covers", "d_AAECAwQFBgcICQoLDA0ODw"], ["covers", "c_AAECAwQFBgcICQoLDA0OD"], ["covers", "c_AAECAwQFBgcICQoLDA0ODwA"], ["covers", "AAECAwQFBgcICQoLDA0ODw"]]) {
        assert.equal(spaceRoute(s, "GET"), null, s.join("/"));
    }

    const w = world();
    const { phone, browser, spaceId } = await linkNew(w);
    const path = `/v1/spaces/${spaceId}/covers`;
    const a = cover(5000);
    const put = await w.fetch(req("PUT", `${path}/${cid(11)}`, { device: browser, player: true, body: a }));
    assert.equal(put.status, 201);
    assert.equal(put.headers.get("cache-control"), "private, no-store");
    const got = await w.fetch(req("GET", `${path}/${cid(11)}`, { device: phone }));
    assert.equal(got.headers.get("cache-control"), "private, no-store");
    assert.deepEqual((await got.json()).env, a.env);
    const list = await w.fetch(req("GET", path, { device: phone }));
    assert.equal(list.headers.get("cache-control"), "private, no-store");
    assert.deepEqual((await list.json()).covers.map((c) => c.cid), [cid(11)]);
    const missing = await w.fetch(req("GET", `${path}/${cid(12)}`, { device: phone }));
    assert.equal(missing.status, 404);
    assert.equal(missing.headers.get("cache-control"), "private, no-store");
    const del = await w.fetch(req("DELETE", `${path}/${cid(11)}`, { device: browser, player: true }));
    assert.equal(del.status, 204);
    assert.equal(del.headers.get("cache-control"), "private, no-store");

    // A body over 512 KiB is refused before the space is asked (another route's 1 MiB doesn't apply).
    const huge = JSON.stringify({ env: { e: 0, n: "A".repeat(16), c: "A".repeat(LIMITS.coverBody) } });
    const big = await w.fetch(req("PUT", `${path}/${cid(13)}`, { device: phone, body: huge }));
    assert.equal(big.status, 413);
    assert.equal((await big.json()).error.code, "too_large");
    // Members only, a browser only through the player, no query strings.
    assert.equal((await w.fetch(req("GET", path))).status, 401);
    assert.equal((await w.fetch(req("GET", path, { device: browser }))).status, 403);
    assert.equal((await w.fetch(req("GET", `${path}?cid=${cid(11)}`, { device: phone }))).status, 400);
    const stranger = await makeDevice("p");
    assert.equal((await w.fetch(req("GET", `${path}/${cid(11)}`, { device: stranger }))).status, 401);
});
