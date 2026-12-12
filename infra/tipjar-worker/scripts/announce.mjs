#!/usr/bin/env node
/**
 * Manages the Home ticker's announcements: the JSON document at KV key `ticker_announcements` in the tip jar
 * Worker's STASH_KV (see src/announcements.js), which the Worker serves inside GET / (the supporters response).
 * Every app shows a change within its refresh time, no update needed. See README "Ticker announcements".
 *
 *   node scripts/announce.mjs list
 *   node scripts/announce.mjs add "<text>" [--id slug] [--from YYYY-MM-DD] [--until YYYY-MM-DD] [--apps android,desktop,web]
 *   node scripts/announce.mjs edit <id> "<text>" [--from D|none] [--until D|none] [--apps a,b|all]
 *   node scripts/announce.mjs remove <id>
 *   node scripts/announce.mjs move <id> <position>          (1 = first)
 *   node scripts/announce.mjs every <n>|off                 (one announcement after every n supporters)
 *   node scripts/announce.mjs preview [--app android|desktop|web] [--date YYYY-MM-DD]
 *   node scripts/announce.mjs seed [--force]                (today's two built-in lines as `mission` and `bandcamp`)
 *
 * Needs a wrangler login on the main Cloudflare account (or CLOUDFLARE_API_TOKEN in the environment; it is never
 * printed). Refuses to run when the namespace id below doesn't match wrangler.toml. After a write it reads the KV
 * value back and prints what the public endpoint serves (KV propagates in about a minute; the edge caches 60 s).
 */
import { readFileSync } from "node:fs";
import { execFileSync } from "node:child_process";
import { mkdtempSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, dirname } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";
import { ANNOUNCEMENTS_KEY, APPS, MAX_TEXT, activeOn, announcementFields, documentProblems, entryProblem, everyProblem, isDay, showsIn, textProblem, todayUtc } from "../src/announcements.js";

export const SUPPORTERS_URL = "https://stash-tipjar.rawnaldclark.workers.dev/";
/** STASH_KV: the id committed in infra/tipjar-worker/wrangler.toml (checked against the file before every run). */
export const KV_NAMESPACE_ID = "fca1bc38b42741e6a8cac11f54de5abd";
/** What the apps ship with: `seed` writes these, so nothing visible changes. Keep in step with the apps' built-in lines. */
export const BUILT_IN = [
    { id: "mission", text: "Stash is a community powered open-source project dedicated to the love and growth of music. Thank you to our supporters." },
    { id: "bandcamp", text: "Supporting your favorite artists can cost as little as 50¢. On Bandcamp, buying a track is simple and the money goes straight to the artist." },
];
export const DEFAULT_EVERY = 3;

export class UsageError extends Error {}

/** The STASH_KV id wrangler.toml binds. */
export function tomlNamespaceId(toml) {
    const m = /binding\s*=\s*"STASH_KV"\s*\r?\nid\s*=\s*"([0-9a-f]+)"/.exec(toml);
    return m ? m[1] : null;
}

export function checkNamespace(toml) {
    const id = tomlNamespaceId(toml);
    if (id !== KV_NAMESPACE_ID) throw new UsageError(`wrangler.toml binds STASH_KV to ${id || "nothing I can read"}, but this script is for ${KV_NAMESPACE_ID}; refusing to run`);
}

/** The tape an app builds (same weave as the clients): one announcement after every `every` supporters, leftovers at the end. */
export function weave(supporters, announcements, every) {
    const out = [];
    let next = 0;
    supporters.forEach((s, i) => {
        out.push({ kind: "supporter", text: `${s.name} $${s.amountUsd}${s.message ? ` - ${s.message}` : ""}` });
        if ((i + 1) % every === 0 && announcements.length) out.push({ kind: "announcement", text: announcements[next++ % announcements.length].text });
    });
    while (next < announcements.length) out.push({ kind: "announcement", text: announcements[next++].text });
    return out;
}

/** Parses `--flag value` pairs out of `args`: { positional, flags }. */
export function parseArgs(args) {
    const positional = [];
    const flags = {};
    for (let i = 0; i < args.length; i++) {
        const a = args[i];
        if (a === "--force") flags.force = true;
        else if (a.startsWith("--")) {
            const name = a.slice(2);
            if (!["id", "from", "until", "apps", "app", "date"].includes(name)) throw new UsageError(`unknown option ${a}`);
            if (i + 1 >= args.length) throw new UsageError(`${a} needs a value`);
            flags[name] = args[++i];
        } else positional.push(a);
    }
    return { positional, flags };
}

function parseApps(v) {
    if (v === "all") return undefined;
    return v.split(",").map((s) => s.trim()).filter(Boolean);
}

const slugOf = (text) => text.toLowerCase().replace(/[^a-z0-9]+/g, "-").replace(/^-+|-+$/g, "").split("-").slice(0, 4).join("-").slice(0, 40).replace(/-+$/, "") || "note";

function uniqueId(doc, base) {
    let id = base;
    for (let n = 2; doc.announcements.some((e) => e.id === id); n++) id = `${base}-${n}`;
    return id;
}

/** Applies --from/--until/--apps to `entry` ("none"/"all" clears). */
function applyOptions(entry, flags) {
    for (const k of ["from", "until"]) {
        if (flags[k] === undefined) continue;
        if (flags[k] === "none") delete entry[k];
        else entry[k] = flags[k];
    }
    if (flags.apps !== undefined) {
        const apps = parseApps(flags.apps);
        if (apps === undefined) delete entry.apps;
        else entry.apps = apps;
    }
}

function find(doc, id) {
    const i = doc.announcements.findIndex((e) => e.id === id);
    if (i < 0) throw new UsageError(`no announcement "${id}" (ids: ${doc.announcements.map((e) => e.id).join(", ") || "none"})`);
    return i;
}

function describe(e, i, today) {
    const bits = [];
    if (e.from) bits.push(`from ${e.from}`);
    if (e.until) bits.push(`until ${e.until}`);
    if (e.apps) bits.push(`apps ${e.apps.join(",")}`);
    const state = activeOn(e, today) ? "live" : e.from && e.from > today ? "scheduled" : "expired";
    return `${String(i + 1).padStart(2)}. [${e.id}] (${state}${bits.length ? `, ${bits.join(", ")}` : ""})\n      ${e.text}`;
}

/**
 * Runs one command. `io` = { read(): doc|null, write(doc), supporters(): Promise<[{name,amountUsd,message}]>,
 * served(): Promise<object|null>, today: "YYYY-MM-DD", out(line) }. Returns nothing; throws UsageError on bad input.
 */
export async function run(argv, io) {
    const [cmd, ...rest] = argv;
    const { positional, flags } = parseArgs(rest);
    const today = io.today;
    const stored = await io.read();
    const doc = stored ? { ...stored, announcements: [...stored.announcements] } : { announcements: [] };
    const save = async (what) => {
        const problems = documentProblems(doc);
        if (problems.length) throw new UsageError(`not saved:\n  ${problems.join("\n  ")}`);
        await io.write(doc);
        io.out(what);
        await showServed(io, doc, today);
    };

    switch (cmd) {
        case "list": {
            if (!stored) io.out("nothing stored yet: the apps show their built-in lines. Run `seed` to start from them.");
            else {
                io.out(`${doc.announcements.length} announcement(s), one after every ${doc.every ?? `${DEFAULT_EVERY} (default)`} supporters:`);
                doc.announcements.forEach((e, i) => io.out(describe(e, i, today)));
            }
            return;
        }
        case "add": {
            if (positional.length !== 1) throw new UsageError('usage: add "<text>" [--id slug] [--from D] [--until D] [--apps a,b]');
            if (!stored) throw new UsageError("nothing stored yet: run `seed` first, so the built-in lines are not lost the moment you add one");
            const text = positional[0].trim();
            const bad = textProblem(text);
            if (bad) throw new UsageError(bad);
            const entry = { id: flags.id ?? uniqueId(doc, slugOf(text)), text };
            applyOptions(entry, flags);
            const p = entryProblem(entry);
            if (p) throw new UsageError(p);
            if (doc.announcements.some((e) => e.id === entry.id)) throw new UsageError(`id "${entry.id}" is already used`);
            doc.announcements.push(entry);
            return save(`added [${entry.id}] at position ${doc.announcements.length}`);
        }
        case "edit": {
            if (positional.length !== 2) throw new UsageError('usage: edit <id> "<text>" [--from D|none] [--until D|none] [--apps a,b|all]');
            const i = find(doc, positional[0]);
            const text = positional[1].trim();
            const bad = textProblem(text);
            if (bad) throw new UsageError(bad);
            const entry = { ...doc.announcements[i], text };
            applyOptions(entry, flags);
            const p = entryProblem(entry);
            if (p) throw new UsageError(p);
            doc.announcements[i] = entry;
            return save(`edited [${entry.id}]`);
        }
        case "remove": {
            if (positional.length !== 1) throw new UsageError("usage: remove <id>");
            if (!stored) throw new UsageError("nothing stored yet");
            doc.announcements.splice(find(doc, positional[0]), 1);
            return save(`removed [${positional[0]}]${doc.announcements.length ? "" : " (none left: the apps show no announcements, not their built-in lines)"}`);
        }
        case "move": {
            if (positional.length !== 2) throw new UsageError("usage: move <id> <position>");
            const pos = Number(positional[1]);
            if (!Number.isInteger(pos) || pos < 1 || pos > doc.announcements.length) throw new UsageError(`position must be 1 to ${doc.announcements.length}`);
            const [e] = doc.announcements.splice(find(doc, positional[0]), 1);
            doc.announcements.splice(pos - 1, 0, e);
            return save(`moved [${e.id}] to position ${pos}`);
        }
        case "every": {
            if (positional.length !== 1) throw new UsageError("usage: every <n>|off");
            if (!stored) throw new UsageError("nothing stored yet: run `seed` first");
            if (positional[0] === "off") delete doc.every;
            else {
                const n = Number(positional[0]);
                const p = everyProblem(n);
                if (p) throw new UsageError(p);
                doc.every = n;
            }
            return save(doc.every ? `one announcement after every ${doc.every} supporters` : `back to the apps' default (every ${DEFAULT_EVERY})`);
        }
        case "seed": {
            if (stored && !flags.force) throw new UsageError("announcements already stored; `seed --force` replaces them with the two built-in lines");
            doc.announcements = BUILT_IN.map((e) => ({ ...e }));
            delete doc.every;
            return save("seeded the two built-in lines: [mission], [bandcamp]");
        }
        case "preview": {
            const app = flags.app;
            if (app !== undefined && !APPS.includes(app)) throw new UsageError(`--app is one of ${APPS.join(", ")}`);
            const day = flags.date ?? today;
            if (!isDay(day)) throw new UsageError("--date must be YYYY-MM-DD");
            let list;
            let every = DEFAULT_EVERY;
            if (!stored) io.out("(nothing stored: apps show their built-in lines)");
            if (stored) {
                list = doc.announcements.filter((e) => activeOn(e, day) && (!app || showsIn(e, app)));
                every = doc.every ?? DEFAULT_EVERY;
            } else list = BUILT_IN;
            const supporters = (await io.supporters()).slice(0, 8);
            io.out(`the tape${app ? ` in ${app}` : ""} on ${day}, one announcement after every ${every} supporters (first ${supporters.length} supporters):`);
            for (const seg of weave(supporters, list, every)) io.out(seg.kind === "announcement" ? `  >> ${seg.text}` : `  -  ${seg.text}`);
            if (!list.length) io.out("  (no announcements active)");
            return;
        }
        default:
            throw new UsageError("usage: list | add | edit | remove | move | every | preview | seed (see the header of scripts/announce.mjs)");
    }
}

async function showServed(io, doc, today) {
    io.out(`stored: ${doc.announcements.length} announcement(s), every ${doc.every ?? "(default)"}. The public endpoint will serve (entries active ${today}):`);
    const expected = await announcementFields({ STASH_KV: { get: async () => JSON.stringify(doc) } }, today);
    io.out(JSON.stringify(expected, null, 2));
    const live = await io.served();
    if (live === null) io.out("(public endpoint not reachable right now; check later)");
    else if (JSON.stringify(live.announcements) === JSON.stringify(expected.announcements) && live.every === expected.every) io.out("the public endpoint already serves exactly this.");
    else io.out("the public endpoint still serves the previous list: KV propagates in about a minute and the edge caches for 60 s; run `list` or `preview` again later.");
}

// ---- the real world: wrangler + the public endpoint ---------------------------------------------------------------

const here = dirname(fileURLToPath(import.meta.url));
const shell = process.platform === "win32";

function wrangler(args) {
    return execFileSync("npx", ["wrangler", ...args], { cwd: join(here, ".."), encoding: "utf8", stdio: ["ignore", "pipe", "pipe"], shell });
}

/** wrangler's failure for a key that isn't there (the API's 404 / error 10009), as opposed to no login or no network. */
export const isMissingKey = (err) => /404:? not found|value not found|10009/i.test(`${err?.stderr ?? ""}${err?.stdout ?? ""}${err?.message ?? ""}`);

/**
 * Reads the key back after a write. A key written for the first time can answer "not found" for a moment, so that
 * is retried, not treated as a failure (the first `seed` did exactly this: the write landed and the script said it
 * failed). True = the stored value is `doc`; false = still not readable after `tries`; throws when a different
 * value comes back or the read fails for another reason.
 */
export async function confirmWrite(get, doc, { tries = 6, waitMs = 2000, sleep = (ms) => new Promise((r) => setTimeout(r, ms)) } = {}) {
    const want = JSON.stringify(doc);
    for (let i = 0; i < tries; i++) {
        if (i) await sleep(waitMs);
        let raw;
        try {
            raw = get();
        } catch (err) {
            if (isMissingKey(err)) continue;
            throw new UsageError("the write went through, but reading it back failed; run `list` and check");
        }
        let back;
        try {
            back = JSON.stringify(JSON.parse(raw));
        } catch {
            back = null;
        }
        if (back === want) return true;
        if (i === tries - 1) throw new UsageError("read-back differs from what was written; run `list` and check");
    }
    return false;
}

export function realIo() {
    checkNamespace(readFileSync(join(here, "..", "wrangler.toml"), "utf8"));
    const kv = (...a) => ["kv", "key", ...a, "--namespace-id", KV_NAMESPACE_ID, "--remote"];
    return {
        today: todayUtc(),
        out: (l) => console.log(l),
        async read() {
            let raw;
            try {
                raw = wrangler(kv("get", ANNOUNCEMENTS_KEY));
            } catch (err) {
                if (isMissingKey(err)) return null;
                throw new UsageError("could not read the KV key (is wrangler logged in? `npx wrangler login`)");
            }
            const doc = JSON.parse(raw);
            const problems = documentProblems(doc);
            if (problems.length) throw new UsageError(`the stored document is invalid; fix it by hand or \`seed --force\`:\n  ${problems.join("\n  ")}`);
            return doc;
        },
        async write(doc) {
            const dir = mkdtempSync(join(tmpdir(), "announce-"));
            const path = join(dir, "ticker_announcements.json");
            writeFileSync(path, JSON.stringify(doc));
            try {
                wrangler(kv("put", ANNOUNCEMENTS_KEY, "--path", path));
            } catch {
                throw new UsageError("the KV write failed (is wrangler logged in on the main account?)");
            }
            const confirmed = await confirmWrite(() => wrangler(kv("get", ANNOUNCEMENTS_KEY)), doc);
            if (!confirmed) console.log("written, but the key can't be read back yet (a new key can take a moment); run `list` in a minute to check.");
        },
        async supporters() {
            const j = await this.served();
            return j?.supporters ?? [{ name: "Ann", amountUsd: 5, message: "Love it" }, { name: "Bo", amountUsd: 10, message: "" }, { name: "Cy", amountUsd: 5, message: "Thanks" }];
        },
        async served() {
            try {
                const r = await fetch(SUPPORTERS_URL, { headers: { "Cache-Control": "no-cache" } });
                return r.ok ? await r.json() : null;
            } catch {
                return null;
            }
        },
    };
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
    try {
        await run(process.argv.slice(2), realIo());
    } catch (err) {
        if (err instanceof UsageError) {
            console.error(err.message);
            process.exit(2);
        }
        console.error(`failed: ${err && err.message}`);
        process.exit(1);
    }
}
