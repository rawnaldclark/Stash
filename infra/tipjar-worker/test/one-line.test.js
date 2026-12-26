import { test } from "node:test";
import assert from "node:assert/strict";
import worker from "../src/index.js";
import { oneLine, supporterEntry } from "../src/supporters.js";
import { textProblem } from "../src/announcements.js";
import { donation, env, fakeKV, kofiPost } from "./fake-kv.js";

// The apps' ticker is one line of text: a line break in one donor's message put every supporter after it on a
// second line the Android app never draws, so its tape ran blank for most of each loop.
const BASE = "https://stash-tipjar.example.workers.dev";
// Built from code points, so no invisible character sits in this file.
const BREAKS = ["\n", "\r", "\r\n", "\t", "\v", "\f", ...[0x85, 0x2028, 0x2029, 0x00, 0x1b].map((c) => String.fromCharCode(c))];
const hasBreak = (s) => BREAKS.some((b) => s.includes(b));

test("oneLine: every kind of line break becomes one space, runs fold, the ends are trimmed", () => {
    for (const b of BREAKS) {
        assert.equal(oneLine(`Love${b}this app`), "Love this app", JSON.stringify(b));
        assert.equal(oneLine(`Love ${b}${b}  this app${b}`), "Love this app", JSON.stringify(b));
    }
    assert.equal(oneLine(" \r\n\t "), "");
    assert.equal(oneLine(undefined), "");
    assert.equal(oneLine(null), "");
    for (const text of ["Amazing work!", "日本語 ありがとう", "café ☕ 🎧", "a - b · c"]) assert.equal(oneLine(text), text);
});

test("a donation's name and message are stored on one line, cut to their limits after the cleaning", async () => {
    const entry = supporterEntry(donation({ from_name: "Bo\nb", message: "Great app.\n\nKeep going!\r\nThanks" }));
    assert.equal(entry.name, "Bo b");
    assert.equal(entry.message, "Great app. Keep going! Thanks");
    // 300 characters of breaks before the text: nothing of the limit is spent on them.
    assert.equal(supporterEntry(donation({ message: `${"\n".repeat(300)}hello` })).message, "hello");
    assert.equal(supporterEntry(donation({ message: `${"ab\n".repeat(200)}` })).message.length, 280);
    // A name of breaks alone is no name.
    assert.equal(supporterEntry(donation({ from_name: "\n\n" })).name, "Anonymous");
    assert.equal(supporterEntry(donation({ message: undefined })).message, "");
    // Private stays private.
    assert.deepEqual(
        (({ name, message }) => ({ name, message }))(supporterEntry(donation({ is_public: false, from_name: "Sam\nS", message: "a\nb" }))),
        { name: "Anonymous", message: "" },
    );

    const e = env();
    assert.equal((await worker.fetch(kofiPost(donation({ message: "one\ntwo" })), e)).status, 200);
    for (const [key, { value, opts }] of e.STASH_KV.map) {
        if (!key.startsWith("supporter")) continue;
        assert.ok(!`${value} ${JSON.stringify(opts.metadata ?? {})}`.includes("\\n"), key);
    }
});

test("GET / serves entries stored with line breaks on one line, and leaves clean entries as they were", async () => {
    const stored = {
        supporters: [
            { name: "Ann", amountUsd: 5, message: "Thanks so much!", timestamp: "2026-05-07T14:30:00Z" },
            { name: "Bo\nb", amountUsd: 10, message: `Great app.\n\nKeep going!\r\nThanks${String.fromCharCode(0x2028)}again`, timestamp: "2026-05-06T00:00:00Z" },
            { name: "Cy", amountUsd: 3, message: "\n", timestamp: "2026-05-05T00:00:00Z" },
            { name: "Di", amountUsd: 1, timestamp: "2026-05-04T00:00:00Z" },
        ],
    };
    const e = env({ STASH_KV: fakeKV({ supporters: JSON.stringify(stored) }) });
    const body = await (await worker.fetch(new Request(`${BASE}/`), e)).json();
    assert.deepEqual(body.supporters, [
        { name: "Ann", amountUsd: 5, message: "Thanks so much!" },
        { name: "Bo b", amountUsd: 10, message: "Great app. Keep going! Thanks again" },
        { name: "Cy", amountUsd: 3, message: "" },
        { name: "Di", amountUsd: 1, message: "" },
    ]);
    for (const s of body.supporters) assert.ok(!hasBreak(s.name) && !hasBreak(s.message), s.name);
});

test("an announcement with any kind of line break is refused", () => {
    for (const b of BREAKS) assert.ok(textProblem(`One${b}line`), JSON.stringify(b));
    assert.equal(textProblem("One line"), null);
});
