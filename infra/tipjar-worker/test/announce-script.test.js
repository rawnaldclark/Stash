import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { BUILT_IN, KV_NAMESPACE_ID, UsageError, checkNamespace, confirmWrite, isMissingKey, run, tomlNamespaceId, weave } from "../scripts/announce.mjs";

/** An in-memory stand-in for the KV key and the public endpoint. */
function rig(initial = null, today = "2026-12-12") {
    const lines = [];
    const state = { doc: initial, writes: 0 };
    const io = {
        today,
        out: (l) => lines.push(l),
        read: async () => (state.doc ? JSON.parse(JSON.stringify(state.doc)) : null),
        write: async (d) => ((state.doc = JSON.parse(JSON.stringify(d))), state.writes++),
        supporters: async () => [{ name: "Ann", amountUsd: 5, message: "hi" }, { name: "Bo", amountUsd: 10, message: "" }],
        served: async () => null,
    };
    return { io, state, lines, text: () => lines.join("\n") };
}
const seeded = () => ({ announcements: BUILT_IN.map((e) => ({ ...e })) });
const ids = (r) => r.state.doc.announcements.map((e) => e.id);

test("the namespace id in the script matches wrangler.toml, and a different one is refused", () => {
    const toml = readFileSync(new URL("../wrangler.toml", import.meta.url), "utf8");
    assert.equal(tomlNamespaceId(toml), KV_NAMESPACE_ID);
    assert.doesNotThrow(() => checkNamespace(toml));
    assert.throws(() => checkNamespace(toml.replace(KV_NAMESPACE_ID, "0".repeat(32))), UsageError);
});

test("seed writes the two built-in lines; again it refuses unless forced", async () => {
    const r = rig();
    await run(["seed"], r.io);
    assert.deepEqual(r.state.doc, seeded());
    await assert.rejects(run(["seed"], r.io), UsageError);
    await run(["seed", "--force"], r.io);
    assert.equal(r.state.writes, 2);
});

test("the built-in lines are the Android strings (so the seed changes nothing visible)", () => {
    const xml = readFileSync(new URL("../../../feature/home/src/main/res/values/strings.xml", import.meta.url), "utf8");
    for (const [i, e] of BUILT_IN.entries()) assert.ok(xml.includes(`>${e.text}</string>`), `announcement ${i + 1}`);
});

test("add: makes a slug id, appends, takes options; edit, move, every, remove", async () => {
    const r = rig(seeded());
    await run(["add", "New feature is out", "--until", "2026-12-31", "--apps", "android,web"], r.io);
    assert.deepEqual(r.state.doc.announcements[2], { id: "new-feature-is-out", text: "New feature is out", until: "2026-12-31", apps: ["android", "web"] });
    await run(["add", "New feature is out"], r.io);
    assert.equal(ids(r)[3], "new-feature-is-out-2");
    await run(["edit", "new-feature-is-out", "Newer text", "--until", "none", "--apps", "all"], r.io);
    assert.deepEqual(r.state.doc.announcements[2], { id: "new-feature-is-out", text: "Newer text" });
    await run(["move", "new-feature-is-out", "1"], r.io);
    assert.deepEqual(ids(r), ["new-feature-is-out", "mission", "bandcamp", "new-feature-is-out-2"]);
    await run(["every", "5"], r.io);
    assert.equal(r.state.doc.every, 5);
    await run(["every", "off"], r.io);
    assert.equal("every" in r.state.doc, false);
    await run(["remove", "new-feature-is-out-2"], r.io);
    assert.equal(ids(r).length, 3);
});

test("bad input is refused and nothing is written", async () => {
    const r = rig(seeded());
    const bad = [["add", "x".repeat(281)], ["add", "see https://x.io"], ["add", "ok", "--id", "Bad Id"], ["add", "ok", "--id", "mission"], ["add", "ok", "--from", "2026-13-01"],
        ["add", "ok", "--apps", "tv"], ["add", "ok", "--from", "2026-05-02", "--until", "2026-05-01"], ["edit", "nope", "t"], ["remove", "nope"], ["move", "mission", "9"],
        ["every", "0"], ["every", "x"], ["add", "ok", "--bogus", "1"], ["frobnicate"], ["add"]];
    for (const argv of bad) await assert.rejects(run(argv, r.io), UsageError, argv.join(" "));
    assert.equal(r.state.writes, 0);
});

test("add before seed is refused, so the built-in lines are not silently dropped", async () => {
    await assert.rejects(run(["add", "hello"], rig().io), /seed/);
});

test("removing the last one is allowed and says so", async () => {
    const r = rig({ announcements: [{ id: "a", text: "A" }] });
    await run(["remove", "a"], r.io);
    assert.deepEqual(r.state.doc.announcements, []);
    assert.match(r.text(), /no announcements/);
});

test("after a write it prints what the public endpoint will serve, only entries active today", async () => {
    const r = rig({ announcements: [{ id: "old", text: "Old", until: "2026-12-01" }, { id: "a", text: "A" }] });
    await run(["every", "4"], r.io);
    const served = JSON.parse(r.text().slice(r.text().indexOf("{"), r.text().lastIndexOf("}") + 1));
    assert.deepEqual(served, { announcements: [{ id: "a", text: "A" }], every: 4 });
});

test("list and preview", async () => {
    const r = rig({ announcements: [{ id: "a", text: "A" }, { id: "w", text: "Web only", apps: ["web"] }, { id: "later", text: "L", from: "2027-01-01" }], every: 1 });
    await run(["list"], r.io);
    assert.match(r.text(), /scheduled/);
    r.lines.length = 0;
    await run(["preview", "--app", "android"], r.io);
    assert.deepEqual(r.lines.slice(1), ["  -  Ann $5 - hi", "  >> A", "  -  Bo $10", "  >> A"]);
    assert.equal(r.state.writes, 0);
});

test("read-back after a write: a new key's first 404s are waited out, not reported as a failure", async () => {
    const doc = seeded();
    const notFound = () => Object.assign(new Error("Command failed"), { stderr: "Failed to fetch https://api.example/values/ticker_announcements - 404: Not Found", stdout: "" });
    const waits = [];
    const opts = { tries: 4, waitMs: 5, sleep: async (ms) => waits.push(ms) };
    const answers = (list) => () => {
        const a = list.shift();
        if (a instanceof Error) throw a;
        return a;
    };

    assert.equal(await confirmWrite(answers([notFound(), notFound(), JSON.stringify(doc)]), doc, opts), true);
    assert.deepEqual(waits, [5, 5]);
    // Never readable: says so (false) instead of failing; the write itself went through.
    assert.equal(await confirmWrite(answers([notFound(), notFound(), notFound(), notFound()]), doc, opts), false);
    // The previous value for a moment, then the new one.
    assert.equal(await confirmWrite(answers([JSON.stringify({ announcements: [] }), JSON.stringify(doc)]), doc, opts), true);
    // Still another value at the end, or a failure that isn't "no such key": an error.
    await assert.rejects(confirmWrite(answers(Array(4).fill(JSON.stringify({ announcements: [] }))), doc, opts), /differs/);
    await assert.rejects(confirmWrite(answers([Object.assign(new Error("x"), { stderr: "You are not logged in" })]), doc, opts), /reading it back failed/);
});

test("a missing key is told apart from a missing program or login", () => {
    assert.equal(isMissingKey({ stderr: "… - 404: Not Found" }), true);
    assert.equal(isMissingKey({ stdout: "Value not found" }), true);
    assert.equal(isMissingKey({ stderr: "key not found [code: 10009]" }), true);
    assert.equal(isMissingKey({ stderr: "npx: command not found" }), false);
    assert.equal(isMissingKey({ stderr: "Not logged in." }), false);
});

test("weave: one announcement after every N supporters, leftovers at the end", () => {
    const s = (n) => Array.from({ length: n }, (_, i) => ({ name: `s${i}`, amountUsd: 1, message: "" }));
    const kinds = (n, a, every) => weave(s(n), a.map((t) => ({ text: t })), every).map((x) => (x.kind === "announcement" ? x.text : "s"));
    assert.deepEqual(kinds(4, ["A", "B"], 2), ["s", "s", "A", "s", "s", "B"]);
    assert.deepEqual(kinds(1, ["A", "B"], 3), ["s", "A", "B"]);
});
