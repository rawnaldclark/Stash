import { test } from "node:test";
import assert from "node:assert/strict";
import { generateKeyPairSync, verify as nodeVerify } from "node:crypto";
import worker from "../src/index.js";
import { hashEmail } from "../src/access.js";
import { clock, SUPPORT_DAYS } from "../src/claim.js";
import { mintSupporterToken } from "../src/entitlement.js";
import { env } from "./fake-kv.js";
import { fakeD1 } from "./fake-d1.js";

const BASE = "https://stash-tipjar.example.workers.dev";
const PEPPER = "pepper-for-tests";
const EMAIL = "ann@example.org";
const DAY = 86_400;
const NOW = Date.parse("2026-12-09T12:00:00Z");

const { privateKey, publicKey } = generateKeyPairSync("ed25519");
const PRIVATE_B64 = privateKey.export({ format: "der", type: "pkcs8" }).toString("base64");
const OTHER_B64 = generateKeyPairSync("ed25519").privateKey.export({ format: "der", type: "pkcs8" }).toString("base64");

function fakeMailer() {
    return { calls: [], async fetch(_url, init) { this.calls.push(JSON.parse(init.body)); return Response.json({ sent: true }); } };
}
function fakeRateLimit(limit = 1000) {
    const counts = new Map();
    return { async limit({ key }) { const n = (counts.get(key) ?? 0) + 1; counts.set(key, n); return { success: n <= limit }; } };
}
const passEnv = (over = {}) =>
    env({ EMAIL_PEPPER: PEPPER, MAILER: fakeMailer(), MAILER_TOKEN: "t", ENTITLEMENT_PRIVATE_KEY: PRIVATE_B64, CLAIM_RL: fakeRateLimit(), CLAIMS_DB: fakeD1(), ...over });
const post = (path, body) =>
    new Request(`${BASE}${path}`, { method: "POST", headers: { "content-type": "application/json", "cf-connecting-ip": "203.0.113.7" }, body: JSON.stringify(body) });

async function withClock(ms, fn) {
    const real = clock.now;
    clock.now = () => ms;
    try { return await fn(); } finally { clock.now = real; }
}

/** Gives [email] a Ko-fi entry whose latest payment was [lastAt]. */
async function donor(e, lastAt, email = EMAIL) {
    const h = await hashEmail(email, PEPPER);
    await e.ACCESS_KV.put(`access:${h}`, JSON.stringify({ source: "kofi", firstAt: "2026-06-01T00:00:00.000Z", lastAt }));
    return h;
}

/** Claims with the emailed code, as the app does; the supporter token. */
async function claim(e, email = EMAIL) {
    const ctx = { waiting: [], waitUntil(p) { this.waiting.push(p); } };
    await worker.fetch(post("/claim/email/start", { email }), e, ctx);
    await Promise.all(ctx.waiting);
    const code = e.MAILER.calls.findLast((c) => c.email === email && c.kind === "code").code;
    const res = await worker.fetch(post("/claim/email/verify", { email, code }), e, ctx);
    assert.equal(res.status, 200);
    return (await res.json()).token;
}

const passOf = (e, token) => worker.fetch(post("/claim/pass", { token }), e, {});
const payloadOf = (signed) => JSON.parse(Buffer.from(signed.split(".")[0], "base64url").toString("utf8"));

test("a donor who gave within the month gets a pass good until a month after their latest payment", async () => {
    await withClock(NOW, async () => {
        const e = passEnv();
        await donor(e, "2026-11-20T08:00:00.000Z");
        const token = await claim(e);
        const res = await passOf(e, token);
        assert.equal(res.status, 200);
        const { pass, exp } = await res.json();
        assert.equal(exp, Date.parse("2026-11-20T08:00:00.000Z") / 1000 + SUPPORT_DAYS * DAY);
        const [head, sig] = pass.split(".");
        assert.ok(nodeVerify(null, Buffer.from(head, "ascii"), publicKey, Buffer.from(sig, "base64url")), "signed with the tip jar's key");
        const p = payloadOf(pass);
        assert.deepEqual(Object.keys(p), ["tier", "exp", "sub", "tid", "v"]);
        assert.deepEqual([p.tier, p.exp, p.tid, p.v], ["opus", exp, payloadOf(token).tid, 1]);
        assert.match(p.sub, /^[0-9a-f]{32}$/);
        assert.ok(!pass.includes("ann") && !JSON.stringify(p).includes(await hashEmail(EMAIL, PEPPER)), "nothing of the address or its hash");
    });
});

test("a donor whose latest payment is more than a month old is told so, with the day it ran out; a new payment covers them again", async () => {
    await withClock(NOW, async () => {
        const e = passEnv();
        const h = await donor(e, "2026-10-30T00:00:00.000Z");
        const token = await claim(e);
        const lapsed = await passOf(e, token);
        assert.deepEqual([lapsed.status, await lapsed.json()], [403, { error: "lapsed", until: Date.parse("2026-10-30T00:00:00.000Z") / 1000 + SUPPORT_DAYS * DAY }]);
        // December's payment moves lastAt (src/access.js), and the same token gets a pass again.
        await e.ACCESS_KV.put(`access:${h}`, JSON.stringify({ source: "kofi", firstAt: "2026-06-01T00:00:00.000Z", lastAt: "2026-12-09T11:00:00.000Z" }));
        assert.equal((await passOf(e, token)).status, 200);
    });
});

test("two phones of one donor get the same handle, so one allowance; another donor gets another", async () => {
    await withClock(NOW, async () => {
        const e = passEnv();
        await donor(e, "2026-12-01T00:00:00.000Z");
        await donor(e, "2026-12-01T00:00:00.000Z", "bob@example.org");
        const subOf = async (token) => payloadOf((await (await passOf(e, token)).json()).pass);
        const [a, b, c] = [await subOf(await claim(e)), await subOf(await claim(e)), await subOf(await claim(e, "bob@example.org"))];
        assert.equal(a.sub, b.sub);
        assert.notEqual(a.tid, b.tid);
        assert.notEqual(a.sub, c.sub);
    });
});

test("a comped email is always covered; payments that add up to the entry without an access entry count from the latest", async () => {
    await withClock(NOW, async () => {
        const comp = passEnv({ COMPED_EMAILS: "mod@example.org" });
        const res = await passOf(comp, await claim(comp, "mod@example.org"));
        assert.deepEqual([res.status, (await res.json()).exp], [200, NOW / 1000 + SUPPORT_DAYS * DAY]);

        const e = passEnv();
        const h = await hashEmail(EMAIL, PEPPER);
        for (const [id, at] of [["a", "2026-11-15T00:00:00.000Z"], ["b", "2026-12-02T00:00:00.000Z"]]) {
            const pay = { cents: 300, at };
            await e.ACCESS_KV.put(`kofipay:${h}:${id}`, JSON.stringify(pay), { metadata: pay });
        }
        const two = await passOf(e, await claim(e));
        assert.deepEqual([two.status, (await two.json()).exp], [200, Date.parse("2026-12-02T00:00:00.000Z") / 1000 + SUPPORT_DAYS * DAY]);
    });
});

test("only a supporter token of ours, with a known owner, gets a pass", async () => {
    await withClock(NOW, async () => {
        const e = passEnv();
        await donor(e, "2026-12-01T00:00:00.000Z");
        const token = await claim(e);
        const bad = async (t) => { const r = await passOf(e, t); return [r.status, (await r.json()).error]; };
        assert.deepEqual(await bad(await mintSupporterToken(OTHER_B64, NOW)), [401, "bad_token"], "signed by another key");
        assert.deepEqual(await bad(token.slice(0, -2) + (token.endsWith("AA") ? "BB" : "AA")), [401, "bad_token"], "a changed signature");
        assert.deepEqual(await bad("x".repeat(600)), [401, "bad_token"]);
        const [head, sig] = token.split(".");
        const forged = Buffer.from(JSON.stringify({ ...payloadOf(token), tid: "f".repeat(32) })).toString("base64url");
        assert.deepEqual(await bad(`${forged}.${sig}`), [401, "bad_token"], "another tid under the old signature");
        assert.ok(head);
        // A token from before owners were kept: ours, but nobody's on record.
        assert.deepEqual(await bad(await mintSupporterToken(PRIVATE_B64, NOW)), [401, "reclaim"]);
        // A pass is not a supporter token: it cannot be traded for another pass.
        const pass = (await (await passOf(e, token)).json()).pass;
        assert.deepEqual(await bad(pass), [401, "bad_token"]);
        assert.equal((await worker.fetch(post("/claim/pass", { nope: 1 }), e, {})).status, 400);
        assert.equal((await passOf(passEnv({ CLAIMS_DB: undefined }), token)).status, 503);
    });
});

test("pass requests are limited per address and per token", async () => {
    await withClock(NOW, async () => {
        const e = passEnv({ CLAIM_RL: fakeRateLimit(4) });
        await donor(e, "2026-12-01T00:00:00.000Z");
        const token = await claim(e);
        const codes = [];
        for (let i = 0; i < 6; i++) codes.push((await passOf(e, token)).status);
        assert.deepEqual(codes, [200, 200, 200, 200, 429, 429]);
    });
});
