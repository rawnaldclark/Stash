import { test } from "node:test";
import assert from "node:assert/strict";
import worker from "../src/index.js";
import { ANNOUNCEMENTS_KEY, announcementFields, documentProblems, textProblem } from "../src/announcements.js";
import { env } from "./fake-kv.js";

const BASE = "https://stash-tipjar.example.workers.dev";
const get = async (e) => JSON.parse(await (await worker.fetch(new Request(`${BASE}/`), e)).text());
const withDoc = (doc) => {
    const e = env();
    e.STASH_KV.map.set(ANNOUNCEMENTS_KEY, { value: typeof doc === "string" ? doc : JSON.stringify(doc), opts: {} });
    return e;
};
const TODAY = new Date().toISOString().slice(0, 10);
const day = (offset) => new Date(Date.now() + offset * 86400000).toISOString().slice(0, 10);

test("no key: the response has no announcement fields at all (clients keep their built-in lines)", async () => {
    const res = await worker.fetch(new Request(`${BASE}/`), env());
    assert.equal(await res.text(), '{"supporters":[]}');
});

test("the stored list is served with `every`, in order, next to the supporters", async () => {
    const e = withDoc({ announcements: [{ id: "a", text: " One " }, { id: "b", text: "Two", apps: ["web"] }], every: 4 });
    const body = await get(e);
    assert.deepEqual(body.supporters, []);
    assert.deepEqual(body.announcements, [{ id: "a", text: "One" }, { id: "b", text: "Two", apps: ["web"] }]);
    assert.equal(body.every, 4);
});

test("an empty list is served as an empty list (no announcements), not left out", async () => {
    assert.deepEqual((await get(withDoc({ announcements: [] }))).announcements, []);
});

test("only entries active today by the server date are served; from and until are inclusive", async () => {
    const e = withDoc({
        announcements: [
            { id: "future", text: "f", from: day(1) },
            { id: "today-from", text: "tf", from: TODAY },
            { id: "today-until", text: "tu", until: TODAY },
            { id: "past", text: "p", until: day(-1) },
            { id: "window", text: "w", from: day(-3), until: day(3) },
        ],
    });
    assert.deepEqual((await get(e)).announcements.map((a) => a.id), ["today-from", "today-until", "window"]);
});

test("no `every` in the document, none in the response", async () => {
    assert.equal("every" in (await get(withDoc({ announcements: [{ id: "a", text: "A" }] }))), false);
});

test("a bad entry, a repeated id or a bad `every` is dropped; the response still works", async () => {
    const e = withDoc({ announcements: [{ id: "a", text: "A" }, { id: "a", text: "again" }, { id: "Bad Id", text: "x" }, { id: "c", text: "<b>x</b>" }, { id: "d", text: "D" }], every: 0 });
    const body = await get(e);
    assert.deepEqual(body.announcements.map((a) => a.id), ["a", "d"]);
    assert.equal("every" in body, false);
});

test("a stored value that is not JSON, or not a document, leaves the fields out", async () => {
    assert.equal("announcements" in (await get(withDoc("{nope"))), false);
    assert.equal("announcements" in (await get(withDoc({ something: 1 }))), false);
});

test("a failing KV read leaves the fields out instead of failing the supporters response", async () => {
    const e = env();
    const read = e.STASH_KV.get.bind(e.STASH_KV);
    e.STASH_KV.get = async (k, t) => {
        if (k === ANNOUNCEMENTS_KEY) throw new Error("kv down");
        return read(k, t);
    };
    assert.deepEqual(await announcementFields(e, TODAY), {});
    assert.deepEqual(await get(e), { supporters: [] });
});

test("the response keeps its 60 s cache and open CORS", async () => {
    const res = await worker.fetch(new Request(`${BASE}/`), withDoc({ announcements: [] }));
    assert.equal(res.headers.get("Cache-Control"), "public, max-age=60");
    assert.equal(res.headers.get("Access-Control-Allow-Origin"), "*");
});

test("text rules: plain, trimmed, at most 280 characters, no links or markup", () => {
    assert.equal(textProblem("fine"), null);
    assert.equal(textProblem("x".repeat(280)), null);
    assert.match(textProblem("x".repeat(281)), /280/);
    assert.ok(textProblem("   "));
    assert.ok(textProblem("see https://example.com"));
    assert.ok(textProblem("<b>hi</b>"));
    assert.ok(textProblem("two\nlines"));
});

test("document check names every problem", () => {
    const p = documentProblems({ announcements: [{ id: "a", text: "A", from: "2026-02-30" }, { id: "a", text: "B" }, { id: "b", text: "C", apps: ["tv"] }, { id: "c", text: "D", from: "2026-05-02", until: "2026-05-01" }], every: 2.5 });
    assert.equal(p.length, 4);
    assert.deepEqual(documentProblems({ announcements: [], every: 3 }), []);
});
