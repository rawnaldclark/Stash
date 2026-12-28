/**
 * Supporter playlists ("Made for you"): the Stash app sends a summary of one supporter's listening and what they
 * asked for, and gets a playlist back from the AI service.
 *
 *   GET  /v1/allowance   what this supporter has left this month
 *   POST /v1/playlist    make a playlist, or change one
 *
 * A playlist asked for with `Accept: text/event-stream` comes back as it is made, as server-sent events:
 *   thought  { text }        the next piece of a summary of the thinking
 *   song     { title, ... }  one song, the moment it is written
 *   done     the whole answer, as the plain call gives it
 *
 * A playlist may be made in two steps, so that no new song in it is written from memory: with `plan: true` the
 * answer is `{ idea, artists }`; the app looks up those artists' real songs and asks again with `idea` and
 * `candidates`, and a new song that is not one of the candidates is left out of the answer.
 *   error    { error }       it could not be made
 *
 * Both take a supporter's Opus pass in `X-Stash-Pass` (entitlement.js): the tip jar gives one while the donor's
 * latest payment still covers the month, so support that has lapsed stops counting here without anything being
 * withdrawn. A supporter's month is counted by the pass's donor handle, the same on all their phones. Without a
 * pass, a listener's
 * app sends the id it made up at install in `X-Stash-Install` and gets a few free playlists a week from a
 * smaller model (see INSTALL_HEADER below), and changes to them from the same one. The AI service's key is the
 * secret ANTHROPIC_API_KEY and never leaves this Worker.
 *
 * What is kept: per supporter token (or install id) and per month, what its answers cost and how many there were,
 * and for free listeners how many playlists came from one network address, under a hash of the address that
 * changes every week (ai_usage in the stash-quota database). A nightly run deletes the address counts of weeks that
 * are over. Nothing of a request or an answer is stored or logged.
 *
 * Limits: each supporter has AI_MONTHLY_MICROS a month (default 5,000,000 = $5), everyone together
 * AI_GLOBAL_MONTHLY_MICROS (default 60,000,000 = $60). A request is answered while the supporter and the month are
 * under their limits, so the last answer of a month may run a few cents over.
 *
 * Until AI_UNLIMITED_UNTIL (unset: never) no one person has a limit, supporter or not: only what everyone together may
 * cost still holds. `allowance` is null for as long, and the app then shows no counter and asks for as many as it likes.
 */

import Anthropic from "@anthropic-ai/sdk";
import { passOf } from "./entitlement.js";
import { cutShort, DEFAULT_COUNT, MAX_COUNT, messageRequest, planOf, playlistOf, songReader, songSieve } from "./prompt.js";

const DEFAULT_MODEL = "claude-opus-5-5";
const DEFAULT_MONTHLY_MICROS = 5_000_000;
const DEFAULT_GLOBAL_MICROS = 60_000_000;
/** What one playlist is counted as when the app shows "N left": the first answer plus a top-up, measured 12-08. */
const PLAYLIST_MICROS = 125_000;
const MAX_BODY_BYTES = 192 * 1024;
const BALANCES = ["mine", "blend", "new"];
const MAX_PROFILE_CHARS = 40_000;
const MAX_CANDIDATES = 500;

/**
 * Millionths of a dollar per token, by model: fresh input, cache write (5 minutes), cache read, output.
 * A model that is not here is counted at the dearest prices, so an allowance is never counted too low.
 */
const PRICES = {
    "claude-opus-5-5": { input: 4, cacheWrite: 5, cacheRead: 0.2, output: 20 },
    "claude-sonnet-5-5": { input: 2, cacheWrite: 2.5, cacheRead: 0.1, output: 10 },
    "claude-haiku-5-5": { input: 0.1, cacheWrite: 0.125, cacheRead: 0.005, output: 0.5 },
};

/**
 * Listeners who are not supporters get AI_FREE_PLAYLISTS playlists a week (0 or unset: none) from AI_FREE_MODEL.
 * They are told apart by an id their app made up when it was installed (X-Stash-Install); reinstalling gives a
 * new one, so two more limits hold: playlists a week from one network address, and what all of them together
 * may cost a month (AI_FREE_GLOBAL_MICROS). The address is kept only as a hash that changes every week. Weeks start
 * on Monday, 00:00 UTC.
 *
 * Changing a playlist does not use up one of the week's. It costs like any answer, and a listener's week as a whole
 * may cost AI_FREE_PLAYLISTS times FREE_PLAYLIST_MICROS: well over what the playlists themselves take, so the rest is
 * for changes. When changes have used even that, there is nothing left of the week, and `left` says so.
 */
const INSTALL_HEADER = "X-Stash-Install";
const INSTALL_ID = /^[0-9a-f]{8}-?[0-9a-f]{4}-?[0-9a-f]{4}-?[0-9a-f]{4}-?[0-9a-f]{12}$/i;
const DEFAULT_FREE_MODEL = "claude-haiku-5-5";
const DEFAULT_FREE_GLOBAL_MICROS = 40_000_000;
/**
 * The most one free playlist's calls together may cost, changes to it included. A plan is about 1,700 and a 50-song playlist 4,000 to 8,000
 * (measured 2026-12-09), with a top-up the same again; lower than that and the last of a week's playlists is refused.
 */
const FREE_PLAYLIST_MICROS = 30_000;
/** Free playlists a week from one network address: a household's phones, not a script's. */
const FREE_PER_ADDRESS = 12;

/** Swapped by tests; the real one calls the AI service. */
export const hooks = {
    async ask(env, request) {
        const client = new Anthropic({ apiKey: env.ANTHROPIC_API_KEY, maxRetries: 1, timeout: 90_000 });
        return client.messages.create(request);
    },
    /** The same call, with [on] given every event as it arrives; [signal] stops it. Gives the whole message. */
    async stream(env, request, on, signal) {
        const client = new Anthropic({ apiKey: env.ANTHROPIC_API_KEY, maxRetries: 1, timeout: 120_000 });
        const stream = client.messages.stream(request, { signal });
        for await (const event of stream) on(event);
        return stream.finalMessage();
    },
};

const json = (status, body, headers = {}) =>
    new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json", "Cache-Control": "no-store", ...headers } });

const positive = (v, fallback) => {
    const n = Number.parseInt(v, 10);
    return n > 0 ? n : fallback;
};
const monthOf = (ms) => new Date(ms).toISOString().slice(0, 7);
function nextMonthSec(ms) {
    const d = new Date(ms);
    return Math.floor(Date.UTC(d.getUTCFullYear(), d.getUTCMonth() + 1, 1) / 1000);
}
/** The Monday (UTC) that starts the week of [ms], in ms. A free listener's playlists are counted by the week. */
function weekStartMs(ms) {
    const d = new Date(ms);
    return Date.UTC(d.getUTCFullYear(), d.getUTCMonth(), d.getUTCDate() - ((d.getUTCDay() + 6) % 7));
}
/** The week's key in ai_usage's `month` column, e.g. "2026-12-07w": never the same text as a month's. */
export const weekOf = (ms) => new Date(weekStartMs(ms)).toISOString().slice(0, 10) + "w";
/**
 * Whether [ms] is in the time without a limit for each person. The setting is a date with its time zone; one that is
 * missing or cannot be read means the limits hold.
 */
const unlimitedAt = (env, ms) => ms < Date.parse(env.AI_UNLIMITED_UNTIL || "");
const nextWeekSec = (ms) => Math.floor(weekStartMs(ms) / 1000) + 7 * 86_400;

/** What [usage] cost on [model], in millionths of a dollar, rounded up. */
export function costMicros(usage, model = DEFAULT_MODEL) {
    const n = (v) => (Number.isFinite(v) && v > 0 ? v : 0);
    const price = PRICES[model] || PRICES[DEFAULT_MODEL];
    return Math.ceil(
        n(usage?.input_tokens) * price.input + n(usage?.cache_creation_input_tokens) * price.cacheWrite +
        n(usage?.cache_read_input_tokens) * price.cacheRead + n(usage?.output_tokens) * price.output,
    );
}

/**
 * Who is asking, and what they have used this month: a supporter (counted by what their answers cost) or a free
 * listener (counted by playlists started). `refusal(starts)` is why a request cannot be answered, or null;
 * `count(micros, started)` writes down an answer; `allowance()` is what the app shows, null while there is no limit.
 */
async function meterFor(env, who, nowMs) {
    // A free listener's own counts (and their address's) are the week's; what everyone costs together, and a
    // supporter's spending, are the month's. Both live in the `month` column: a week's key ends in "w".
    // What one person makes while there is no limit is written under a key of its own ("2026-12-28w+", "2026-12+"), so
    // that none of it counts against them on the day the limits return. What everyone costs together always counts.
    const unlimited = unlimitedAt(env, nowMs);
    const month = monthOf(nowMs), own = (who.free ? weekOf(nowMs) : month) + (unlimited ? "+" : "");
    const periodOf = (subject) => (subject === "free" || subject === "all" ? month : own);
    const subjects = who.free ? ["f:" + who.id, "fs:" + who.id, "fi:" + who.address, "free"] : ["t:" + who.id, "all"];
    const rows = await env.QUOTA_DB.prepare(`SELECT month, subject, micros, n FROM ai_usage WHERE month IN (?1, ?2) AND subject IN (${subjects.map((_, i) => "?" + (i + 3)).join(", ")})`)
        .bind(month, own, ...subjects).all();
    const at = (s, field) => Number(rows.results?.find((r) => r.subject === s && r.month === periodOf(s))?.[field] ?? 0);
    const add = "INSERT INTO ai_usage (month, subject, micros, n) VALUES (?1, ?2, ?3, 1) ON CONFLICT(month, subject) DO UPDATE SET micros = micros + ?3, n = n + 1";
    const write = (list) => env.QUOTA_DB.batch(list.map(([subject, micros]) => env.QUOTA_DB.prepare(add).bind(periodOf(subject), subject, micros)));
    const resets_at = who.free ? nextWeekSec(nowMs) : nextMonthSec(nowMs);

    if (!who.free) {
        const cap = positive(env.AI_MONTHLY_MICROS, DEFAULT_MONTHLY_MICROS);
        let mine = at("t:" + who.id, "micros"), all = at("all", "micros");
        return {
            model: env.AI_MODEL || DEFAULT_MODEL,
            refusal: () => (!unlimited && mine >= cap ? "allowance_used" : all >= positive(env.AI_GLOBAL_MONTHLY_MICROS, DEFAULT_GLOBAL_MICROS) ? "month_full" : null),
            async count(micros) { await write([["t:" + who.id, micros], ["all", micros]]); mine += micros; all += micros; },
            allowance: () => (unlimited ? null : { left: Math.max(0, Math.floor((cap - mine) / PLAYLIST_MICROS)), of: Math.floor(cap / PLAYLIST_MICROS), resets_at }),
        };
    }
    const playlists = positive(env.AI_FREE_PLAYLISTS, 0);
    let mine = at("f:" + who.id, "micros"), started = at("fs:" + who.id, "n"), address = at("fi:" + who.address, "n"), all = at("free", "micros");
    return {
        free: true,
        model: env.AI_FREE_MODEL || DEFAULT_FREE_MODEL,
        refusal: (starts) =>
            !unlimited && ((starts && started >= playlists) || mine >= playlists * FREE_PLAYLIST_MICROS || (starts && address >= FREE_PER_ADDRESS)) ? "allowance_used"
                : all >= positive(env.AI_FREE_GLOBAL_MICROS, DEFAULT_FREE_GLOBAL_MICROS) ? "month_full" : null,
        async count(micros, starts) {
            await write([["f:" + who.id, micros], ["free", micros], ...(starts ? [["fs:" + who.id, 0], ["fi:" + who.address, 0]] : [])]);
            mine += micros; all += micros;
            if (starts) { started++; address++; }
        },
        // No more are left than the week's cost has room for: the app never offers a playlist that would be refused.
        allowance: () => (unlimited ? null : { left: Math.max(0, Math.min(playlists - started, Math.ceil(playlists - mine / FREE_PLAYLIST_MICROS))), of: playlists, resets_at, free: true }),
    };
}

/** A playlist begins with its plan, or with the playlist itself when it is asked for in one call. */
const startsPlaylist = (body) => body.plan || (!body.idea && !body.candidates.length && !body.prior.length);

async function addressKey(request, nowMs) {
    const text = `${weekOf(nowMs)}|${request.headers.get("CF-Connecting-IP") || "none"}`;
    const hash = new Uint8Array(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text)));
    return [...hash.slice(0, 12)].map((x) => x.toString(16).padStart(2, "0")).join("");
}

/**
 * Deletes the address counts ("fi:") of the weeks before the one [nowMs] is in: they are only read in their own week.
 * This week's stay, with a limit ("2026-12-21w") or without ("2026-12-21w+"), and so does every other row. Keys sort by
 * date, so every older one is less than this week's, and so is a month's ("2026-12"), should one ever have been written.
 */
export async function forgetAddresses(env, nowMs) {
    await env.QUOTA_DB.prepare("DELETE FROM ai_usage WHERE month < ?1 AND subject LIKE 'fi:%'").bind(weekOf(nowMs)).run();
}

const line = (v, max) => (typeof v === "string" ? v.replace(/\s+/g, " ").trim().slice(0, max) : "");
const names = (v, max) => (Array.isArray(v) ? v.map((x) => line(x, 120)).filter(Boolean).slice(0, max) : []);
const songs = (v, max) =>
    (Array.isArray(v) ? v : []).map((s) => ({ title: line(s?.title, 200), artist: line(s?.artist, 200), from_library: s?.from_library === true }))
        .filter((s) => s.title && s.artist).slice(0, max);

/** The request body with every field bounded, or null when it is not a usable request. */
export function cleaned(raw) {
    if (!raw || typeof raw !== "object") return null;
    const profile = typeof raw.profile === "string" ? raw.profile.trim().slice(0, MAX_PROFILE_CHARS) : "";
    if (profile.length < 40) return null;
    const count = Number.isInteger(raw.count) ? Math.min(MAX_COUNT, Math.max(10, raw.count)) : DEFAULT_COUNT;
    const around = (Array.isArray(raw.around) ? raw.around : []).slice(0, 4)
        .map((l) => ({ name: line(l?.name, 80), songs: songs(l?.songs, 60) })).filter((l) => l.name && l.songs.length);
    return {
        profile, count, around,
        balance: BALANCES.includes(raw.balance) ? raw.balance : "blend",
        ask: line(raw.ask, 600), change: line(raw.change, 400),
        lean: names(raw.lean, 12), avoid: names(raw.avoid, 24),
        prior: songs(raw.prior, MAX_COUNT + 5), removed: songs(raw.removed, 60), owned: songs(raw.owned, 60), missing: songs(raw.missing, 60),
        used: songs(raw.used, 160),
        // A playlist made in two steps: the plan names artists, the app looks up their real songs, and the
        // playlist is chosen from those ([candidates]) to the plan's [idea].
        plan: raw.plan === true, idea: line(raw.idea, 500), candidates: songs(raw.candidates, MAX_CANDIDATES),
        said: (Array.isArray(raw.said) ? raw.said : []).map((s) => line(s, 400)).filter(Boolean).slice(0, 6),
    };
}

/**
 * The playlist as it is made. What it cost is counted when the answer ends; when the app goes away first, the call
 * is stopped and what it had cost by then is counted (the output by its length, since no count comes for it).
 */
function streamed(env, ctx, body, meter) {
    const { readable, writable } = new TransformStream();
    const writer = writable.getWriter();
    const encoder = new TextEncoder();
    const stop = new AbortController();
    let open = true;
    const gone = () => { open = false; stop.abort(); };
    const send = (event, data) => {
        if (open) writer.write(encoder.encode(`event: ${event}\ndata: ${JSON.stringify(data)}\n\n`)).catch(gone);
    };
    writer.closed.catch(gone);

    const work = (async () => {
        let started = null, chars = 0, message = null;
        const take = songSieve(body.candidates);
        const landed = [];
        const read = songReader((raw) => { const s = take(raw); if (s) { landed.push(s); send("song", s); } });
        send("start", {});
        try {
            message = await hooks.stream(env, messageRequest(body, meter.model, true), (event) => {
                if (event.type === "message_start") started = event.message?.usage ?? null;
                if (event.type !== "content_block_delta") return;
                if (event.delta?.type === "thinking_delta" && event.delta.thinking) {
                    chars += event.delta.thinking.length;
                    send("thought", { text: event.delta.thinking });
                } else if (event.delta?.type === "text_delta" && event.delta.text) {
                    chars += event.delta.text.length;
                    read(event.delta.text);
                }
            }, stop.signal);
        } catch (e) {
            if (open) console.error(`ai service failed: ${e?.status || e?.name || "error"}`);
        }
        const usage = message?.usage ?? (started ? { ...started, output_tokens: Math.ceil(chars / 3) } : null);
        // An answer that ended early keeps the songs it got to: the listener watched them arrive.
        const whole = body.plan ? planOf(message) : playlistOf(message, body.candidates);
        const made = whole ?? (body.plan || !open ? null : cutShort(landed));
        if (made && !whole) console.error(`ai answer cut short: stop ${message?.stop_reason ?? "none"}, ${landed.length} songs kept`);
        if (usage) {
            try {
                // A playlist that could not be made is paid for, and is not one of a free listener's playlists.
                await meter.count(costMicros(usage, meter.model), !!made && startsPlaylist(body));
            } catch (e) {
                console.error(`ai_usage not written: ${e?.message || e}`);
            }
        }
        if (made) send("done", { ...made, allowance: meter.allowance() });
        else {
            if (message) console.error(`ai answer unusable: stop ${message.stop_reason}`);
            send("error", { error: "ai_failed", allowance: meter.allowance() });
        }
        if (open) await writer.close().catch(() => {});
    })();
    ctx?.waitUntil?.(work);
    return new Response(readable, { status: 200, headers: { "Content-Type": "text/event-stream; charset=utf-8", "Cache-Control": "no-store", "X-Accel-Buffering": "no" } });
}

async function playlist(request, env, ctx, who, nowMs) {
    const length = Number(request.headers.get("Content-Length") || 0);
    if (length > MAX_BODY_BYTES) return json(413, { error: "too_large" });
    let raw;
    try {
        const body = await request.text();
        if (body.length > MAX_BODY_BYTES) return json(413, { error: "too_large" });
        raw = JSON.parse(body);
    } catch {
        return json(400, { error: "bad_request" });
    }
    const body = cleaned(raw);
    if (!body) return json(400, { error: "bad_request" });

    if (env.PLAYLIST_RL) {
        const { success } = await env.PLAYLIST_RL.limit({ key: (who.free ? "f:" : "t:") + who.id });
        if (!success) return json(429, { error: "slow_down" }, { "Retry-After": "20" });
    }
    let meter;
    try {
        meter = await meterFor(env, who, nowMs);
    } catch (e) {
        // Without the counter there is no limit on what a token can spend, so nothing is asked.
        console.error(`ai_usage unreadable: ${e?.message || e}`);
        return json(503, { error: "unavailable" }, { "Retry-After": "120" });
    }
    const refusal = meter.refusal(startsPlaylist(body));
    if (refusal) return json(429, { error: refusal, allowance: meter.allowance() });

    if ((request.headers.get("Accept") || "").includes("text/event-stream")) return streamed(env, ctx, body, meter);

    let message;
    try {
        message = await hooks.ask(env, messageRequest(body, meter.model));
    } catch (e) {
        // The status only: an error body could repeat part of the request.
        console.error(`ai service failed: ${e?.status || e?.name || "error"}`);
        return json(e?.status === 429 || e?.status === 529 ? 503 : 502, { error: "ai_failed" }, { "Retry-After": "30" });
    }
    const made = body.plan ? planOf(message) : playlistOf(message, body.candidates);
    try {
        await meter.count(costMicros(message?.usage, meter.model), !!made && startsPlaylist(body));
    } catch (e) {
        console.error(`ai_usage not written: ${e?.message || e}`);
    }
    if (!made) {
        console.error(`ai answer unusable: stop ${message?.stop_reason}`);
        return json(502, { error: "ai_failed", allowance: meter.allowance() });
    }
    return json(200, { ...made, allowance: meter.allowance() });
}

export default {
    /** Nightly (wrangler.toml, triggers). A run that fails is made up for by the next one. */
    async scheduled(_controller, env) {
        await forgetAddresses(env, Date.now());
    },

    async fetch(request, env, ctx) {
        const url = new URL(request.url);
        const route = `${request.method} ${url.pathname}`;
        if (route !== "GET /v1/allowance" && route !== "POST /v1/playlist") return json(404, { error: "not_found" });
        if (!env.ANTHROPIC_API_KEY || !env.QUOTA_DB || !env.ENTITLEMENT_PUBLIC_KEY) return json(503, { error: "not_configured" });
        const nowMs = Date.now();
        const pass = await passOf(request, env, Math.floor(nowMs / 1000));
        // A pass that ran out is said to be so, and never quietly answered as a free listener: the app gets a new
        // one from the tip jar, or learns there that the donation no longer covers.
        if (pass?.expired) return json(401, { error: "pass_expired" });
        const install = (request.headers.get(INSTALL_HEADER) || "").replace(/-/g, "").toLowerCase();
        let who;
        if (pass?.sub) who = { id: pass.sub };
        else if (positive(env.AI_FREE_PLAYLISTS, 0) && INSTALL_ID.test(install)) who = { free: true, id: install, address: await addressKey(request, nowMs) };
        else return json(401, { error: "not_supporter" });
        if (route === "GET /v1/allowance") {
            try {
                return json(200, { allowance: (await meterFor(env, who, nowMs)).allowance() });
            } catch (e) {
                console.error(`ai_usage unreadable: ${e?.message || e}`);
                return json(503, { error: "unavailable" }, { "Retry-After": "120" });
            }
        }
        return playlist(request, env, ctx, who, nowMs);
    },
};
