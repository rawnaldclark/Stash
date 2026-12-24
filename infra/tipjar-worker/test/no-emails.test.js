import { test } from "node:test";
import assert from "node:assert/strict";
import worker from "../src/index.js";
import { publicMessage, publicName, supporterEntry } from "../src/supporters.js";
import { donation, env, fakeKV, kofiPost } from "./fake-kv.js";

// Ko-fi asks a donor for a name, and some type their email address there. The list goes to every Stash install
// (the Home ticker) and to anybody who opens it, so an address must never be in it.
const BASE = "https://stash-tipjar.example.workers.dev";

test("publicName: an email address is no name", () => {
    assert.equal(publicName("sam.doe22@example.com"), "Anonymous");
    assert.equal(publicName(" Sam.Doe+tip@mail.example.co.uk \n"), "Anonymous");
    assert.equal(publicName("Sam sam.doe22@example.com"), "Sam");
    assert.equal(publicName("sam.doe22@example.com (Sam)"), "(Sam)");
    // Cut to 40 characters by an older webhook: half an address is one, too.
    const long = "a.donor.with.a.very.long.address@example.com";
    for (let n = 34; n <= 40; n++) assert.equal(publicName(long.slice(0, n).padStart(40, "x")), "Anonymous", String(n));
    assert.equal(publicName(long), "Anonymous");
    assert.equal(publicName(undefined), "Anonymous");
});

test("publicName: names with an @ that are no address stay", () => {
    for (const name of ["Ann", "@ann", "ann @ work", "DJ @night", "a@b", "AC@DC", "mesmer.escargot", "日本語", "Anonymous"]) assert.equal(publicName(name), name);
});

test("publicMessage: only the address goes", () => {
    assert.equal(publicMessage("Love it! Write me at sam@example.com please"), "Love it! Write me at … please");
    assert.equal(publicMessage("a@example.com or b@example.com"), "… or …");
    assert.equal(publicMessage("sam.doe22@example.com"), "");
    assert.equal(publicMessage("a@example.com b@example.com"), "");
    assert.equal(publicMessage(`${"x".repeat(270)} sam.doe22@example.com`), `${"x".repeat(270)} …`);
    assert.equal(publicMessage(`${"x".repeat(269)} sam.doe22@`), `${"x".repeat(269)} …`);
    assert.equal(publicMessage("Follow @stash, 5$ @ month"), "Follow @stash, 5$ @ month");
    assert.equal(publicMessage(undefined), "");
});

test("one very long word takes no time", () => {
    for (const unit of ["a", "!", "@", "a@", "a@a.", "."]) {
        const word = unit.repeat(200_000 / unit.length);
        const start = performance.now();
        publicMessage(word);
        publicMessage(`a@${word}`);
        publicName(word);
        assert.ok(performance.now() - start < 1000, unit);
    }
});

test("a donation with an address for a name is stored without it", async () => {
    const e = env();
    const fields = { from_name: "sam.doe22@example.com", message: "from sam.doe22@example.com with love" };
    assert.equal(supporterEntry(donation(fields)).name, "Anonymous");
    assert.equal((await worker.fetch(kofiPost(donation(fields)), e)).status, 200);
    const stored = [...e.STASH_KV.map].filter(([key]) => key.startsWith("supporter"));
    assert.ok(stored.length >= 2);
    for (const [key, { value, opts }] of stored) assert.ok(!`${value} ${JSON.stringify(opts.metadata ?? {})}`.includes("sam.doe22"), key);
});

test("GET / hides the addresses of entries stored before, for every app already installed", async () => {
    const stored = {
        supporters: [
            { name: "sam.doe22@example.com", amountUsd: 5, message: "Really great app", timestamp: "2026-05-07T14:30:00Z" },
            { name: "Ann", amountUsd: 3, message: "I'm ann@example.com", timestamp: "2026-05-06T00:00:00Z" },
        ],
    };
    const e = env({ STASH_KV: fakeKV({ supporters: JSON.stringify(stored) }) });
    const body = await (await worker.fetch(new Request(`${BASE}/`), e)).json();
    assert.deepEqual(body.supporters, [
        { name: "Anonymous", amountUsd: 5, message: "Really great app" },
        { name: "Ann", amountUsd: 3, message: "I'm …" },
    ]);
});
