import test from "node:test";
import assert from "node:assert/strict";
import { readFileSync, readdirSync } from "node:fs";
import { DatabaseSync } from "node:sqlite";
import worker, { cleaned, costMicros, hooks, weekOf } from "../src/index.js";
import { messageRequest, playlistOf, userMessage } from "../src/prompt.js";
import { keypair, pass, token as supporterToken, tidOf } from "./entitlement-keys.js";

const { publicKey, privateKey } = keypair();
const PROFILE = "Library: 100 songs. Top artists: Mazzy Star (54), Slowdive (25), Bicep (25).";

function quotaDb() {
    const db = new DatabaseSync(":memory:");
    const dir = new URL("./fixtures/", import.meta.url);
    for (const file of readdirSync(dir).filter((f) => f.endsWith(".sql")).sort()) db.exec(readFileSync(new URL(file, dir), "utf8"));
    return db;
}
function d1(db) {
    const statement = (sql) => ({
        args: [],
        bind(...args) { this.args = args; return this; },
        async first() { return db.prepare(sql).get(...this.args) ?? null; },
        async run() { db.prepare(sql).run(...this.args); return { success: true }; },
        async all() { return { results: db.prepare(sql).all(...this.args) }; },
    });
    return { prepare: statement, async batch(list) { for (const s of list) await s.run(); return list.map(() => ({ success: true })); } };
}
const env = (db, over = {}) => ({ ANTHROPIC_API_KEY: "test", ENTITLEMENT_PUBLIC_KEY: publicKey, QUOTA_DB: d1(db), ...over });
const answer = (songs, usage = { input_tokens: 1000, output_tokens: 2000 }, stop = "end_turn") => ({
    stop_reason: stop, usage,
    content: [{ type: "thinking", thinking: "" }, { type: "text", text: JSON.stringify({ name: "Low Lamps", note: "You play these late.", did: "", songs }) }],
});
const song = (title, artist, mine = true) => ({ title, artist, from_library: mine, why: "Liked" });
const post = (t, body) => new Request("https://x/v1/playlist", { method: "POST", headers: t ? { "X-Stash-Pass": t } : {}, body: JSON.stringify(body) });

/** Runs [fn] with the AI call replaced; returns the requests it was given. */
async function withAsk(reply, fn) {
    const asked = [];
    const original = hooks.ask;
    hooks.ask = async (_env, request) => { asked.push(request); if (reply instanceof Error) throw reply; return reply; };
    try { await fn(asked); } finally { hooks.ask = original; }
}

test("a request without a valid supporter token is refused before anything is asked", async () => {
    await withAsk(answer([song("Halah", "Mazzy Star")]), async (asked) => {
        const db = quotaDb();
        assert.equal((await worker.fetch(post(null, { ask: "x", profile: PROFILE }), env(db))).status, 401);
        assert.equal((await worker.fetch(post("junk.junk", { ask: "x", profile: PROFILE }), env(db))).status, 401);
        const other = keypair();
        assert.equal((await worker.fetch(post(pass(other.privateKey), { ask: "x", profile: PROFILE }), env(db))).status, 401);
        const revoked = pass(privateKey);
        db.prepare("INSERT INTO revoked_tokens (tid, revoked_at, reason) VALUES (?, 1, 't')").run(tidOf(revoked));
        assert.equal((await worker.fetch(post(revoked, { ask: "x", profile: PROFILE }), env(db))).status, 401);
        assert.equal(asked.length, 0);
    });
});

test("a playlist is returned, counted against the supporter and the month, and nothing else is stored", async () => {
    const usage = { input_tokens: 1000, cache_creation_input_tokens: 4000, cache_read_input_tokens: 0, output_tokens: 2500 };
    await withAsk(answer([song("Halah", "Mazzy Star"), song("Myth", "Beach House", false), song("Halah", "Mazzy Star")], usage), async (asked) => {
        const db = quotaDb();
        const t = pass(privateKey);
        const r = await worker.fetch(post(t, { ask: "Slow songs", profile: PROFILE, lean: ["Slowdive"], avoid: ["Bicep"] }), env(db));
        assert.equal(r.status, 200);
        const body = await r.json();
        assert.equal(body.name, "Low Lamps");
        assert.equal(body.songs.length, 2, "the repeat is dropped");
        const cost = 1000 * 4 + 4000 * 5 + 2500 * 20;
        assert.equal(costMicros(usage), cost);
        assert.deepEqual(db.prepare("SELECT subject, micros, n FROM ai_usage ORDER BY subject").all().map((x) => ({ ...x })),
            [{ subject: "all", micros: cost, n: 1 }, { subject: "t:" + tidOf(t), micros: cost, n: 1 }]);
        assert.equal(body.allowance.of, 40);
        assert.equal(body.allowance.left, Math.floor((5_000_000 - cost) / 125_000));
        assert.equal(asked[0].model, "claude-opus-5-5");
        assert.match(asked[0].messages[0].content, /Lean on: Slowdive/);
        assert.match(asked[0].messages[0].content, /Leave out: Bicep/);
        assert.equal(asked[0].system[1].cache_control.type, "ephemeral");
        assert.ok(asked[0].system[1].text.includes(PROFILE));
        const allowance = await (await worker.fetch(new Request("https://x/v1/allowance", { headers: { "X-Stash-Pass": t } }), env(db))).json();
        assert.equal(allowance.allowance.left, body.allowance.left);
    });
});

test("a supporter over their month, or a full month, is told so and nothing is asked", async () => {
    await withAsk(answer([song("Halah", "Mazzy Star")]), async (asked) => {
        const db = quotaDb();
        const t = pass(privateKey);
        const month = new Date().toISOString().slice(0, 7);
        db.prepare("INSERT INTO ai_usage (month, subject, micros, n) VALUES (?, ?, 5000000, 40)").run(month, "t:" + tidOf(t));
        const mine = await worker.fetch(post(t, { ask: "x", profile: PROFILE }), env(db));
        assert.equal(mine.status, 429);
        assert.deepEqual([(await mine.json()).error], ["allowance_used"]);
        db.prepare("INSERT INTO ai_usage (month, subject, micros, n) VALUES (?, 'all', 100000000, 900)").run(month);
        const full = await worker.fetch(post(pass(privateKey), { ask: "x", profile: PROFILE }), env(db));
        assert.equal((await full.json()).error, "month_full");
        // Last month's spending does not count.
        db.prepare("UPDATE ai_usage SET month = '2020-01'").run();
        assert.equal((await worker.fetch(post(t, { ask: "x", profile: PROFILE }), env(db))).status, 200);
        assert.equal(asked.length, 1);
    });
});

test("an answer that is not a playlist is a failure, and is still counted", async () => {
    await withAsk(answer([], { input_tokens: 10, output_tokens: 10 }, "max_tokens"), async () => {
        const db = quotaDb();
        const r = await worker.fetch(post(pass(privateKey), { ask: "x", profile: PROFILE }), env(db));
        assert.equal(r.status, 502);
        assert.equal(db.prepare("SELECT micros FROM ai_usage WHERE subject = 'all'").get().micros, 240);
    });
    await withAsk(Object.assign(new Error("secret request text"), { status: 529 }), async () => {
        const db = quotaDb();
        const errors = [];
        const original = console.error;
        console.error = (...a) => errors.push(a.join(" "));
        try {
            assert.equal((await worker.fetch(post(pass(privateKey), { ask: "x", profile: PROFILE }), env(db))).status, 503);
        } finally { console.error = original; }
        assert.ok(errors.every((e) => !e.includes("secret request text")));
        assert.equal(db.prepare("SELECT count(*) AS c FROM ai_usage").get().c, 0);
    });
});

test("bad bodies, missing setup and other routes", async () => {
    const db = quotaDb();
    const t = pass(privateKey);
    assert.equal((await worker.fetch(post(t, { ask: "x" }), env(db))).status, 400);
    assert.equal((await worker.fetch(new Request("https://x/v1/playlist", { method: "POST", headers: { "X-Stash-Pass": t }, body: "{" }), env(db))).status, 400);
    assert.equal((await worker.fetch(post(t, { ask: "x", profile: "p".repeat(200_000) }), env(db))).status, 413);
    assert.equal((await worker.fetch(post(t, { ask: "x", profile: PROFILE }), env(db, { ANTHROPIC_API_KEY: "" }))).status, 503);
    assert.equal((await worker.fetch(new Request("https://x/"), env(db))).status, 404);
});

test("the request body is bounded and a change carries the playlist it changes", () => {
    const body = cleaned({
        profile: PROFILE, ask: "a".repeat(5000), count: 500, lean: Array(50).fill("Artist"), change: "No live versions",
        prior: [song("Halah", "Mazzy Star"), song("Myth", "Beach House", false), { title: "", artist: "x" }],
        around: [{ name: "Late drive", songs: [song("Roygbiv", "Boards of Canada")] }, { name: "", songs: [] }],
        removed: [song("Alison", "Slowdive")], owned: [song("Glue", "Bicep")], missing: [song("Nope", "Nobody")],
        used: [song("Fade Into You", "Mazzy Star")],
        said: ["Soul Left Waiting: a soul shelf you stopped visiting.", 7, ...Array(9).fill("x".repeat(900))],
    });
    assert.equal(body.ask.length, 600);
    assert.equal(body.count, 50);
    assert.equal(body.balance, "blend");
    assert.equal(body.lean.length, 12);
    assert.equal(body.prior.length, 2);
    const text = userMessage(body);
    assert.match(text, /1\. Halah \| Mazzy Star \| theirs\n2\. Myth \| Beach House \| new/);
    assert.match(text, /Balance: blend/);
    assert.match(text, /their playlist "Late drive" \(1 of its songs\):\n- Roygbiv \| Boards of Canada/);
    assert.match(text, /took these out by hand[^\n]*\n- Alison \| Slowdive/);
    assert.match(text, /already has these[^\n]*\n- Glue \| Bicep/);
    assert.match(text, /made for them lately[^\n]*\n- Fade Into You \| Mazzy Star/);
    assert.deepEqual(cleaned({ profile: PROFILE }).used, []);
    assert.match(text, /Notes written on the playlists made for them before[^\n]*\n- Soul Left Waiting: a soul shelf/);
    assert.deepEqual([body.said.length, body.said[1].length, cleaned({ profile: PROFILE }).said.length], [6, 400, 0]);
    assert.match(text, /could not be found[^\n]*\n- Nope \| Nobody/);
    assert.match(text, /Change asked for: No live versions$/);
    assert.equal(messageRequest(body, "m").output_config.format.type, "json_schema");
    assert.equal(cleaned({ profile: "short" }), null);
    assert.equal(playlistOf({ stop_reason: "end_turn", content: [{ type: "text", text: "not json" }] }, 20), null);
});

test("a change may make the playlist longer than the count first asked for, up to the limit", async () => {
    const db = quotaDb();
    const many = (n) => Array.from({ length: n }, (_, i) => song("Song " + i, "Artist " + i));
    const real = hooks.ask;
    try {
        hooks.ask = async () => answer(many(33));
        let r = await worker.fetch(post(pass(privateKey), { profile: PROFILE, count: 20, change: "make it 33", prior: many(20) }), env(db));
        let body = await r.json();
        assert.equal(body.songs.length, 33);
        assert.equal(body.note, "You play these late.");
        hooks.ask = async () => answer(many(90));
        r = await worker.fetch(post(pass(privateKey), { profile: PROFILE, count: 50 }), env(db));
        body = await r.json();
        assert.equal(body.songs.length, 55);
    } finally {
        hooks.ask = real;
    }
});

/** The events of a server-sent response, as `[name, data]` pairs. */
async function events(response) {
    return (await response.text()).split("\n\n").filter(Boolean).map((block) => {
        const [first, second] = block.split("\n");
        return [first.replace("event: ", ""), JSON.parse(second.replace("data: ", ""))];
    });
}
const live = (t, body) => new Request("https://x/v1/playlist", { method: "POST", headers: { "X-Stash-Pass": t, Accept: "text/event-stream" }, body: JSON.stringify(body) });

test("asked for as a stream, the thinking and each song come as they are written, then the whole answer", async () => {
    const db = quotaDb();
    const t = pass(privateKey);
    const usage = { input_tokens: 1000, output_tokens: 2000 };
    const songs = [{ ...song("Halah", "Mazzy Star"), aside: "Starting {where} you \"loop\"." }, song("Myth", "Beach House", false), song("Halah", "Mazzy Star")];
    const message = answer(songs, usage);
    const text = message.content[1].text;
    const real = hooks.stream;
    const asked = [];
    hooks.stream = async (_env, request, on) => {
        asked.push(request);
        on({ type: "message_start", message: { usage: { input_tokens: 1000, output_tokens: 1 } } });
        on({ type: "content_block_delta", delta: { type: "thinking_delta", thinking: "Mazzy Star is the centre. " } });
        // The answer arrives in pieces that cut through strings and objects.
        for (let i = 0; i < text.length; i += 7) on({ type: "content_block_delta", delta: { type: "text_delta", text: text.slice(i, i + 7) } });
        return message;
    };
    try {
        const pending = [];
        const r = await worker.fetch(live(t, { ask: "Slow songs", profile: PROFILE }), env(db), { waitUntil: (p) => pending.push(p) });
        assert.equal(r.status, 200);
        assert.match(r.headers.get("Content-Type"), /text\/event-stream/);
        const got = await events(r);
        await Promise.all(pending);
        assert.deepEqual(got.map((e) => e[0]), ["start", "thought", "song", "song", "done"], "the repeat is not sent");
        assert.equal(got[1][1].text, "Mazzy Star is the centre. ");
        assert.deepEqual(got[2][1], { title: "Halah", artist: "Mazzy Star", from_library: true, why: "Liked", aside: "Starting {where} you \"loop\"." });
        assert.equal(got[3][1].from_library, false);
        const done = got[4][1];
        assert.equal(done.name, "Low Lamps");
        assert.equal(done.songs.length, 2);
        assert.equal(done.allowance.left, Math.floor((5_000_000 - costMicros(usage)) / 125_000));
        assert.equal(db.prepare("SELECT micros FROM ai_usage WHERE subject = 'all'").get().micros, costMicros(usage));
        assert.deepEqual(asked[0].thinking, { type: "adaptive", display: "summarized" });
        assert.equal(messageRequest(cleaned({ profile: PROFILE }), "m").thinking, undefined, "the plain call asks for no summary");
    } finally {
        hooks.stream = real;
    }
});

test("a stream that fails says so, and what it had cost by then is counted", async () => {
    const db = quotaDb();
    const real = hooks.stream;
    const original = console.error;
    console.error = () => {};
    try {
        hooks.stream = async (_env, _request, on) => {
            on({ type: "message_start", message: { usage: { input_tokens: 1000, output_tokens: 1 } } });
            on({ type: "content_block_delta", delta: { type: "text_delta", text: "x".repeat(300) } });
            throw Object.assign(new Error("gone"), { status: 529 });
        };
        const pending = [];
        let got = await events(await worker.fetch(live(pass(privateKey), { profile: PROFILE }), env(db), { waitUntil: (p) => pending.push(p) }));
        await Promise.all(pending);
        assert.deepEqual(got.map((e) => e[0]), ["start", "error"]);
        assert.equal(got[1][1].error, "ai_failed");
        assert.equal(db.prepare("SELECT micros FROM ai_usage WHERE subject = 'all'").get().micros, 1000 * 4 + 100 * 20);
        // A supporter over their month is still told so plainly, before any stream.
        const t = pass(privateKey);
        db.prepare("INSERT INTO ai_usage (month, subject, micros, n) VALUES (?, ?, 5000000, 40)").run(new Date().toISOString().slice(0, 7), "t:" + tidOf(t));
        assert.equal((await worker.fetch(live(t, { profile: PROFILE }), env(db))).status, 429);
    } finally {
        hooks.stream = real;
        console.error = original;
    }
});

test("an answer that runs out of room, or is dropped, keeps the songs it had written; with none it fails", async () => {
    const db = quotaDb();
    const real = hooks.stream;
    const original = console.error;
    console.error = () => {};
    const whole = answer([song("Halah", "Mazzy Star"), song("Myth", "Beach House", false), song("Lullaby", "Low", false)]).content[1].text;
    // Cut inside the third song, before the name and the note.
    const cut = whole.slice(0, whole.indexOf("Lullaby") + 3);
    const run = async (body, ending) => {
        hooks.stream = async (_env, _request, on) => {
            on({ type: "message_start", message: { usage: { input_tokens: 1000, output_tokens: 1 } } });
            for (let i = 0; i < cut.length; i += 5) on({ type: "content_block_delta", delta: { type: "text_delta", text: cut.slice(i, i + 5) } });
            return ending();
        };
        const pending = [];
        const got = await events(await worker.fetch(live(pass(privateKey), { profile: PROFILE, ...body }), env(db), { waitUntil: (p) => pending.push(p) }));
        await Promise.all(pending);
        return got;
    };
    const outOfRoom = () => ({ stop_reason: "max_tokens", usage: { input_tokens: 1000, output_tokens: 20000 }, content: [{ type: "text", text: cut }] });
    try {
        let got = await run({}, outOfRoom);
        assert.deepEqual(got.map((e) => e[0]), ["start", "song", "song", "done"]);
        assert.deepEqual([got[3][1].songs.map((s) => s.title), got[3][1].name, got[3][1].note], [["Halah", "Myth"], "Made for you", ""]);
        got = await run({}, () => { throw Object.assign(new Error("gone"), { status: 529 }); });
        assert.deepEqual([got.map((e) => e[0]), got[3][1].songs.length], [["start", "song", "song", "done"], 2], "dropped by the AI service");
        // A plan cut short is no plan.
        got = await run({ plan: true }, outOfRoom);
        assert.equal(got.at(-1)[0], "error");
        assert.equal(messageRequest(cleaned({ profile: PROFILE }), "m").max_tokens, 20000);
    } finally {
        hooks.stream = real;
        console.error = original;
    }
});

test("a plan names artists and no songs; the playlist asked for with songs to choose from keeps no other new song", async () => {
    const db = quotaDb();
    const t = pass(privateKey);
    const plan = { stop_reason: "end_turn", usage: { input_tokens: 10, output_tokens: 10 },
        content: [{ type: "text", text: JSON.stringify({ songs: [], name: "", did: "", note: "The quiet end of it.", artists: ["Low", "low", "", "Grouper"] }) }] };
    await withAsk(plan, async (asked) => {
        const r = await worker.fetch(post(t, { profile: PROFILE, plan: true }), env(db));
        assert.deepEqual([r.status, (({ idea, artists }) => ({ idea, artists }))(await r.json())], [200, { idea: "The quiet end of it.", artists: ["Low", "Grouper"] }]);
        const said = asked[0].messages[0].content;
        assert.match(said, /Do not choose songs yet/);
        assert.equal(asked[0].system[1].text, messageRequest(cleaned({ profile: PROFILE }), "m").system[1].text, "the cached part is the playlist call's");
    });
    const made = answer([song("Halah", "Mazzy Star"), song("Lullaby", "Low", false), song("Made Up", "Low", false), song("HEAVY WATER", "grouper", false)]);
    await withAsk(made, async (asked) => {
        const r = await worker.fetch(post(t, { profile: PROFILE, idea: "The quiet end of it.", candidates: [song("Lullaby", "Low"), song("Heavy Water", "Grouper")] }), env(db));
        assert.deepEqual((await r.json()).songs.map((s) => s.title), ["Halah", "Lullaby", "HEAVY WATER"]);
        const said = asked[0].messages[0].content;
        assert.match(said, /idea already decided[^\n]*The quiet end of it\./);
        assert.match(said, /must be one of these, exactly as written:\n- Lullaby \| Low\n- Heavy Water \| Grouper/);
        assert.doesNotMatch(said, /Do not choose songs yet/);
    });
    assert.equal(db.prepare("SELECT n FROM ai_usage WHERE subject = 'all'").get().n, 2, "both calls are counted");
});

test("a listener who is not a supporter gets a few playlists a week from the smaller model, and can change them", async () => {
    const db = quotaDb();
    const free = { AI_FREE_PLAYLISTS: "2" };
    const id = "0f8fad5b-d9cb-469f-a165-70867728950e";
    const ask = (body, install = id, ip = "203.0.113.7") => worker.fetch(new Request("https://x/v1/playlist", {
        method: "POST", headers: { "X-Stash-Install": install, "CF-Connecting-IP": ip }, body: JSON.stringify({ profile: PROFILE, ...body }),
    }), env(db, free));
    const plan = { stop_reason: "end_turn", usage: { input_tokens: 10_000, output_tokens: 1000 },
        content: [{ type: "text", text: JSON.stringify({ songs: [], name: "", did: "", note: "An idea.", artists: ["Low"] }) }] };
    const made = answer([song("Halah", "Mazzy Star"), song("Lullaby", "Low", false)], { input_tokens: 10_000, output_tokens: 4000 });

    // Off unless it is set; an id that is not one is nobody.
    assert.equal((await worker.fetch(new Request("https://x/v1/allowance", { headers: { "X-Stash-Install": id } }), env(db))).status, 401);
    assert.equal((await ask({}, "me")).status, 401);

    await withAsk(plan, async (asked) => {
        const r = await ask({ plan: true });
        // The week turns on Monday, 00:00 UTC.
        const now = new Date();
        const resets_at = Math.floor(Date.UTC(now.getUTCFullYear(), now.getUTCMonth(), now.getUTCDate() - ((now.getUTCDay() + 6) % 7) + 7) / 1000);
        assert.deepEqual([r.status, (await r.json()).allowance], [200, { left: 1, of: 2, resets_at, free: true }]);
        assert.equal(asked[0].model, "claude-haiku-5-5");
    });
    await withAsk(made, async (asked) => {
        // The playlist of that plan is not another playlist.
        const r = await ask({ idea: "An idea.", candidates: [song("Lullaby", "Low")] });
        assert.equal((await r.json()).allowance.left, 1);
        // One asked for in a single call is.
        assert.equal((await (await ask({ balance: "mine" })).json()).allowance.left, 0);
        const over = await ask({ plan: true });
        assert.deepEqual([over.status, (await over.json()).error], [429, "allowance_used"]);
        // The last one can still be changed: that is not another playlist, and the same model does it.
        const before = asked.length;
        const changed = await ask({ change: "Longer", prior: [song("Halah", "Mazzy Star")] });
        assert.deepEqual([changed.status, (await changed.json()).allowance.left, asked.length], [200, 0, before + 1]);
        assert.equal(asked.at(-1).model, "claude-haiku-5-5");
        assert.match(JSON.stringify(asked.at(-1).messages), /Change asked for: Longer/);
        // A change to nothing would be a playlist like any other, and is counted as one.
        assert.equal((await ask({ change: "Longer" })).status, 429);
        // Another install on the same address still has its own.
        assert.equal((await ask({ balance: "mine" }, "1f8fad5bd9cb469fa16570867728950e")).status, 200);
    });
    // The listener's own counts are the week's; what everyone costs together is the month's.
    const month = new Date().toISOString().slice(0, 7), week = weekOf(Date.now());
    const row = (s) => ({ ...db.prepare("SELECT micros, n FROM ai_usage WHERE month = ? AND subject = ?").get(s === "free" ? month : week, s) });
    const key = id.replace(/-/g, "");
    assert.deepEqual(row("fs:" + key), { micros: 0, n: 2 });
    // Haiku's prices: 10,000 in and 1,000 out, then two playlists and a change of 10,000 in and 4,000 out.
    assert.deepEqual(row("f:" + key), { micros: 1500 + 3000 * 3, n: 4 });
    assert.equal(row("free").micros, 1500 + 3000 * 4);
    assert.equal(db.prepare("SELECT COUNT(*) AS c FROM ai_usage WHERE subject = 'all' OR subject LIKE 't:%'").get().c, 0, "nothing of it counts as a supporter's");
    assert.equal(db.prepare("SELECT n FROM ai_usage WHERE subject LIKE 'fi:%'").get().n, 3, "three playlists from this address");

    // Last week's playlists do not count: the listener has this week's again.
    db.prepare("UPDATE ai_usage SET month = '2020-01-06w' WHERE month = ?").run(week);
    await withAsk(made, async () => {
        const r = await ask({ balance: "mine" });
        assert.deepEqual([r.status, (await r.json()).allowance.left], [200, 1]);
    });

    // Everyone's free month is full.
    await withAsk(made, async (asked) => {
        const r = await worker.fetch(new Request("https://x/v1/playlist", { method: "POST", headers: { "X-Stash-Install": "2f8fad5bd9cb469fa16570867728950e" }, body: JSON.stringify({ profile: PROFILE }) }),
            env(db, { ...free, AI_FREE_GLOBAL_MICROS: "9000" }));
        assert.deepEqual([r.status, (await r.json()).error, asked.length], [429, "month_full", 0]);
    });
});

test("only a pass that still holds makes a supporter's playlist: a supporter token alone, an expired pass and a forged one do not", async () => {
    await withAsk(answer([song("Halah", "Mazzy Star")]), async (asked) => {
        const db = quotaDb();
        const ask = (headers) => worker.fetch(new Request("https://x/v1/playlist", { method: "POST", headers, body: JSON.stringify({ profile: PROFILE }) }), env(db));
        const status = async (headers) => { const r = await ask(headers); return [r.status, (await r.json()).error]; };
        // The supporter token unlocks lossless for good; the month of playlists is the pass's to say.
        assert.deepEqual(await status({ "X-Stash-Entitlement": supporterToken(privateKey) }), [401, "not_supporter"]);
        assert.deepEqual(await status({ "X-Stash-Pass": supporterToken(privateKey) }), [401, "not_supporter"]);
        assert.deepEqual(await status({ "X-Stash-Pass": pass(privateKey, { exp: Math.floor(Date.now() / 1000) - 5 }) }), [401, "pass_expired"]);
        assert.deepEqual(await status({ "X-Stash-Pass": pass(privateKey, { sub: "me" }) }), [401, "not_supporter"]);
        const good = pass(privateKey);
        const forged = Buffer.from(JSON.stringify({ tier: "opus", exp: 9999999999, sub: "a".repeat(32), tid: "a".repeat(32), v: 1 })).toString("base64url") + "." + good.split(".")[1];
        assert.deepEqual(await status({ "X-Stash-Pass": forged }), [401, "not_supporter"]);
        assert.equal(asked.length, 0);
        // An expired pass is not answered as a free listener either, even with free playlists on.
        const r = await worker.fetch(new Request("https://x/v1/allowance", { headers: { "X-Stash-Pass": pass(privateKey, { exp: 5 }), "X-Stash-Install": "0f8fad5b-d9cb-469f-a165-70867728950e" } }), env(db, { AI_FREE_PLAYLISTS: "3" }));
        assert.deepEqual([r.status, (await r.json()).error], [401, "pass_expired"]);
        // Two phones of one donor share the month.
        const sub = "b".repeat(32);
        await ask({ "X-Stash-Pass": pass(privateKey, { sub }) });
        await ask({ "X-Stash-Pass": pass(privateKey, { sub }) });
        assert.equal(db.prepare("SELECT n FROM ai_usage WHERE subject = ?").get("t:" + sub).n, 2);
    });
});

test("the nightly run deletes the address counts of weeks that are over, and nothing else", async (t) => {
    const db = quotaDb();
    const put = (month, subject) => db.prepare("INSERT INTO ai_usage (month, subject, micros, n) VALUES (?, ?, 700, 3)").run(month, subject);
    const all = () => db.prepare("SELECT month, subject, micros, n FROM ai_usage ORDER BY month, subject").all().map((r) => `${r.month} ${r.subject} ${r.micros} ${r.n}`);
    // Everything the table holds, for a month, weeks that are over and this one, each with a limit and without.
    const months = ["2026-11", "2026-12", "2026-12+"], over = ["2026-12-07w", "2026-12-14w", "2026-12-14w+"], current = ["2026-12-21w", "2026-12-21w+"];
    for (const m of months) { put(m, "t:" + "b".repeat(32)); put(m, "all"); put(m, "free"); }
    for (const w of [...over, ...current]) { put(w, "f:0f8fad5b"); put(w, "fs:0f8fad5b"); }
    for (const w of current) put(w, "fi:9a1c");
    const kept = all();
    // Before December 20 addresses were counted by the month.
    for (const w of [...over, "2026-12"]) { put(w, "fi:9a1c"); put(w, "fi:77de"); }

    // Sunday night, the last moment of the week, then the first run of the next one.
    t.mock.timers.enable({ apis: ["Date"], now: Date.UTC(2026, 11, 27, 23, 59, 59) });
    await worker.scheduled({}, env(db));
    assert.deepEqual(all(), kept);
    await worker.scheduled({}, env(db));
    assert.deepEqual(all(), kept, "a second run finds nothing");

    t.mock.timers.setTime(Date.UTC(2026, 11, 28, 4, 17));
    await worker.scheduled({}, env(db));
    assert.deepEqual(all(), kept.filter((r) => !r.includes(" fi:")));
});

test("a network address is still held to its 12 after the nightly run", async (t) => {
    const db = quotaDb();
    t.mock.timers.enable({ apis: ["Date"], now: Date.UTC(2027, 0, 13, 12) });
    const settings = env(db, { AI_FREE_PLAYLISTS: "7" });
    const make = (n) => worker.fetch(new Request("https://x/v1/playlist", {
        method: "POST", headers: { "X-Stash-Install": `${n}f8fad5bd9cb469fa16570867728950e`, "CF-Connecting-IP": "203.0.113.7" }, body: JSON.stringify({ profile: PROFILE }),
    }), settings);
    await withAsk(answer([song("Halah", "Mazzy Star")]), async () => {
        for (let i = 0; i < 12; i++) assert.equal((await make(i % 5)).status, 200);
        t.mock.timers.setTime(Date.UTC(2027, 0, 14, 4, 17));
        await worker.scheduled({}, settings);
        assert.equal((await make(6)).status, 429);
    });
});

test("the nightly run is set in wrangler.toml", () => {
    const toml = readFileSync(new URL("../wrangler.toml", import.meta.url), "utf8");
    // A table's keys end at the next table, so the schedule must stand under [triggers].
    assert.match(toml, /^\[triggers\]\ncrons = \["17 4 \* \* \*"\]$/m);
});

test("a free listener's week starts on Monday, 00:00 UTC", () => {
    assert.equal(weekOf(Date.UTC(2026, 11, 7, 0, 0, 0)), "2026-12-07w", "Monday itself");
    assert.equal(weekOf(Date.UTC(2026, 11, 10, 15, 0, 0)), "2026-12-07w", "a Thursday");
    assert.equal(weekOf(Date.UTC(2026, 11, 13, 23, 59, 59)), "2026-12-07w", "Sunday night");
    assert.equal(weekOf(Date.UTC(2026, 11, 14, 0, 0, 0)), "2026-12-14w", "the next Monday");
    assert.equal(weekOf(Date.UTC(2027, 0, 1, 12, 0, 0)), "2026-12-28w", "a week that crosses the year");
});

// ── No limit for each person until a date (AI_UNLIMITED_UNTIL) ────────────────────────────────

const UNTIL = "2027-01-01T00:00:00-05:00";
const NEW_YEAR = Date.UTC(2027, 0, 1, 5);
const HOUR = 3_600_000;

/** A Worker whose clock is [t]'s, on one database, with what everyone together may cost as set or in [over]. */
function world(t, over = {}) {
    const db = quotaDb();
    t.mock.timers.enable({ apis: ["Date"], now: NEW_YEAR - 60 * HOUR });
    const settings = { AI_FREE_PLAYLISTS: "7", AI_MONTHLY_MICROS: "5000000", AI_UNLIMITED_UNTIL: UNTIL, ...over };
    const fetch = async (path, headers, body) => {
        const r = await worker.fetch(new Request("https://x" + path, { method: body ? "POST" : "GET", headers, body: body && JSON.stringify({ profile: PROFILE, ...body }) }), env(db, settings));
        return { status: r.status, ...(await r.json()) };
    };
    const as = (headers) => ({ make: (body = {}) => fetch("/v1/playlist", headers(), body), left: async () => (await fetch("/v1/allowance", headers())).allowance });
    return {
        at: (ms) => t.mock.timers.setTime(ms),
        free: (n = 0, ip = "203.0.113.7") => as(() => ({ "X-Stash-Install": `${n}f8fad5bd9cb469fa16570867728950e`, "CF-Connecting-IP": ip })),
        // A new pass for each call, as the app gets one from the tip jar when the last has run out.
        supporter: (sub = "b".repeat(32)) => as(() => ({ "X-Stash-Pass": pass(privateKey, { sub }) })),
        spent: (month, subject) => db.prepare("SELECT micros FROM ai_usage WHERE month = ? AND subject = ?").get(month, subject)?.micros ?? 0,
        put: (month, subject, micros) => db.prepare("INSERT INTO ai_usage (month, subject, micros, n) VALUES (?, ?, ?, 1)").run(month, subject, micros),
    };
}
/** Costs a supporter $1.00 on Opus, and a free listener 2.5 cents on Haiku. */
const DEAR = { input_tokens: 0, output_tokens: 50_000 };
const dear = () => answer([song("Halah", "Mazzy Star")], DEAR);
const LONGER = { change: "Longer", prior: [song("Halah", "Mazzy Star")] };

test("until the date a free listener makes as many as they like, and starts the new year with the week's 7", async (t) => {
    const w = world(t);
    const me = w.free();
    await withAsk(dear(), async (asked) => {
        for (let i = 0; i < 40; i++) {
            const made = await me.make();
            assert.deepEqual([made.status, made.allowance], [200, null]);
        }
        assert.equal(await me.left(), null);
        assert.deepEqual((({ status, allowance }) => [status, allowance])(await me.make(LONGER)), [200, null], "and changes them as often as they like");
        assert.equal(asked.length, 41);
        // What it cost is written down, for the listener and for everyone.
        assert.deepEqual([w.spent("2026-12-28w+", "f:0f8fad5bd9cb469fa16570867728950e"), w.spent("2026-12", "free")], [41 * 25_000, 41 * 25_000]);

        w.at(NEW_YEAR - 1);
        assert.equal((await me.make()).allowance, null, "the last moment of the year");
        w.at(NEW_YEAR);
        // The week is still that of December 28: none of the 42 counts, and it turns on Monday, January 4.
        assert.deepEqual(await me.left(), { left: 7, of: 7, resets_at: Date.UTC(2027, 0, 4) / 1000, free: true });
        for (let left = 6; left >= 0; left--) assert.equal((await me.make()).allowance.left, left);
        const over = await me.make();
        assert.deepEqual([over.status, over.error, over.allowance.left], [429, "allowance_used", 0]);
        w.at(Date.UTC(2027, 0, 4));
        assert.equal((await me.left()).left, 7);
    });
});

test("a free listener's changes use up none of the week's 7, until what the week may cost is spent", async (t) => {
    const w = world(t);
    w.at(NEW_YEAR);
    const me = w.free();
    // Half a cent, as one costs on Haiku.
    await withAsk(answer([song("Halah", "Mazzy Star")], { input_tokens: 0, output_tokens: 10_000 }), async () => {
        assert.equal((await me.make()).allowance.left, 6);
        for (let i = 0; i < 5; i++) assert.deepEqual((({ status, allowance }) => [status, allowance.left])(await me.make(LONGER)), [200, 6]);
        for (let left = 5; left >= 0; left--) assert.equal((await me.make()).allowance.left, left);
        // All 7 made, and the last can still be changed.
        for (let i = 0; i < 5; i++) assert.equal((await me.make(LONGER)).status, 200);
        assert.equal((await me.make()).error, "allowance_used");
    });
    // Another listener does little but change: the week may cost them 21 cents, and these are 2.5 each.
    const other = w.free(1);
    await withAsk(dear(), async (asked) => {
        assert.equal((await other.make()).allowance.left, 6);
        const left = [];
        for (let i = 0; i < 8; i++) left.push((await other.make(LONGER)).allowance.left);
        assert.deepEqual(left, [6, 5, 4, 3, 2, 2, 1, 0], "no more than the rest of the 21 cents has room for");
        const [change, playlist] = [await other.make(LONGER), await other.make()];
        assert.deepEqual([change.error, change.allowance.left, playlist.error, asked.length], ["allowance_used", 0, "allowance_used", 9]);
        w.at(Date.UTC(2027, 0, 4));
        assert.equal((await other.make(LONGER)).allowance.left, 7, "Monday");
    });
});

test("until the date a network address has no limit either, and has its 12 a week again after it", async (t) => {
    const w = world(t);
    await withAsk(dear(), async () => {
        for (let i = 0; i < 20; i++) assert.equal((await w.free(i % 5).make()).status, 200);
        w.at(NEW_YEAR);
        for (let i = 0; i < 12; i++) assert.equal((await w.free(i % 5).make()).status, 200);
        assert.equal((await w.free(6).make()).error, "allowance_used");
        assert.equal((await w.free(6, "198.51.100.4").make()).status, 200, "another address");
    });
});

test("until the date a supporter has no month's limit, used up before it or not, and starts January with all of it", async (t) => {
    const w = world(t);
    const me = w.supporter();
    w.put("2026-12", "t:" + "b".repeat(32), 5_000_000);
    await withAsk(dear(), async () => {
        for (let i = 0; i < 12; i++) assert.deepEqual((({ status, allowance }) => [status, allowance])(await me.make()), [200, null]);
        assert.equal((await me.make({ change: "Longer", prior: [song("Halah", "Mazzy Star")] })).status, 200);
        assert.deepEqual([w.spent("2026-12+", "t:" + "b".repeat(32)), w.spent("2026-12", "all")], [13_000_000, 13_000_000]);

        // From 7 PM in New York the month is January by the counts' clock (UTC): everyone's January pays, the supporter's does not.
        w.at(NEW_YEAR - HOUR);
        assert.equal((await me.make()).allowance, null);
        assert.deepEqual([w.spent("2027-01", "all"), w.spent("2027-01", "t:" + "b".repeat(32))], [1_000_000, 0]);
        w.at(NEW_YEAR);
        assert.deepEqual(await me.left(), { left: 40, of: 40, resets_at: Date.UTC(2027, 1, 1) / 1000 });
        for (let i = 0; i < 5; i++) assert.equal((await me.make()).status, 200);
        assert.equal((await me.make()).error, "allowance_used");
    });
});

test("what everyone together may cost still holds until the date, for each group", async (t) => {
    const w = world(t, { AI_FREE_GLOBAL_MICROS: "50000", AI_GLOBAL_MONTHLY_MICROS: "3000000" });
    await withAsk(dear(), async (asked) => {
        for (let i = 0; i < 2; i++) assert.equal((await w.free(i).make()).status, 200);
        const free = await w.free(3).make();
        assert.deepEqual([free.status, free.error, free.allowance], [429, "month_full", null]);
        for (let i = 0; i < 3; i++) assert.equal((await w.supporter().make()).status, 200, "the free listeners' month is not the supporters'");
        const full = await w.supporter("c".repeat(32)).make();
        assert.deepEqual([full.status, full.error, full.allowance], [429, "month_full", null]);
        assert.equal(asked.length, 5);
    });
});

test("the burst limit still holds until the date", async (t) => {
    const w = world(t, { PLAYLIST_RL: { limit: async () => ({ success: false }) } });
    await withAsk(dear(), async (asked) => {
        assert.deepEqual([(await w.free().make()).error, (await w.supporter().make()).error, asked.length], ["slow_down", "slow_down", 0]);
    });
});

test("without a date, or with one that cannot be read, the limits hold", async (t) => {
    for (const AI_UNLIMITED_UNTIL of [undefined, "", "new year", "2026-12-01T00:00:00Z"]) {
        await t.test(String(AI_UNLIMITED_UNTIL), async (each) => {
            const w = world(each, { AI_UNLIMITED_UNTIL });
            assert.deepEqual([(await w.free().left()).left, (await w.supporter().left()).left], [7, 40]);
        });
    }
});

test("the date in wrangler.toml can be read and names its time zone", () => {
    const set = /^AI_UNLIMITED_UNTIL = "(.*)"$/m.exec(readFileSync(new URL("../wrangler.toml", import.meta.url), "utf8"))?.[1];
    // Without a zone it would be read as UTC, five hours early in New York.
    if (set) assert.ok(/T.*(Z|[+-]\d\d:\d\d)$/.test(set) && Date.parse(set) > 0, set);
});
