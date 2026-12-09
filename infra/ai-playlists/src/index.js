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
 * Both need the tip jar's supporter token in `X-Stash-Entitlement` (entitlement.js). The AI service's key is the
 * secret ANTHROPIC_API_KEY and never leaves this Worker.
 *
 * What is kept: per supporter token and per month, what its answers cost and how many there were (ai_usage in the
 * stash-quota database). Nothing of a request or an answer is stored or logged.
 *
 * Limits: each supporter has AI_MONTHLY_MICROS a month (default 5,000,000 = $5), everyone together
 * AI_GLOBAL_MONTHLY_MICROS (default 100,000,000 = $100). A request is answered while the supporter and the month are
 * under their limits, so the last answer of a month may run a few cents over.
 */

import Anthropic from "@anthropic-ai/sdk";
import { supporterOf } from "./entitlement.js";
import { DEFAULT_COUNT, MAX_COUNT, messageRequest, planOf, playlistOf, songReader, songSieve } from "./prompt.js";

const DEFAULT_MODEL = "claude-opus-5-5";
const DEFAULT_MONTHLY_MICROS = 5_000_000;
const DEFAULT_GLOBAL_MICROS = 100_000_000;
/** What one playlist is counted as when the app shows "N left": the first answer plus a top-up, measured 12-08. */
const PLAYLIST_MICROS = 125_000;
const MAX_BODY_BYTES = 192 * 1024;
const BALANCES = ["mine", "blend", "new"];
const MAX_PROFILE_CHARS = 40_000;
const MAX_CANDIDATES = 500;

/**
 * Millionths of a dollar per token on Claude Opus 5.5: fresh input, cache write (5 minutes), cache read, output.
 * A different AI_MODEL needs its own prices here, or the allowance is counted wrong.
 */
const PRICE = { input: 4, cacheWrite: 5, cacheRead: 0.2, output: 20 };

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

/** What [usage] cost, in millionths of a dollar, rounded up. */
export function costMicros(usage) {
    const n = (v) => (Number.isFinite(v) && v > 0 ? v : 0);
    return Math.ceil(
        n(usage?.input_tokens) * PRICE.input + n(usage?.cache_creation_input_tokens) * PRICE.cacheWrite +
        n(usage?.cache_read_input_tokens) * PRICE.cacheRead + n(usage?.output_tokens) * PRICE.output,
    );
}

/** `{ mine, all }` spent this month, in millionths of a dollar. Throws when the database cannot be read. */
async function spent(env, month, tid) {
    const rows = await env.QUOTA_DB.prepare("SELECT subject, micros FROM ai_usage WHERE month = ?1 AND subject IN (?2, 'all')")
        .bind(month, "t:" + tid).all();
    const of = (s) => Number(rows.results?.find((r) => r.subject === s)?.micros ?? 0);
    return { mine: of("t:" + tid), all: of("all") };
}

async function record(env, month, tid, micros) {
    const sql = "INSERT INTO ai_usage (month, subject, micros, n) VALUES (?1, ?2, ?3, 1) " +
        "ON CONFLICT(month, subject) DO UPDATE SET micros = micros + ?3, n = n + 1";
    await env.QUOTA_DB.batch([
        env.QUOTA_DB.prepare(sql).bind(month, "t:" + tid, micros),
        env.QUOTA_DB.prepare(sql).bind(month, "all", micros),
    ]);
}

function allowance(env, used, nowMs) {
    const cap = positive(env.AI_MONTHLY_MICROS, DEFAULT_MONTHLY_MICROS);
    return { left: Math.max(0, Math.floor((cap - used.mine) / PLAYLIST_MICROS)), of: Math.floor(cap / PLAYLIST_MICROS), resets_at: nextMonthSec(nowMs) };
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
function streamed(env, ctx, body, month, supporter, used, nowMs) {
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
        const read = songReader((raw) => { const s = take(raw); if (s) send("song", s); });
        send("start", {});
        try {
            message = await hooks.stream(env, messageRequest(body, env.AI_MODEL || DEFAULT_MODEL, true), (event) => {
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
        let now = used;
        if (usage) {
            const micros = costMicros(usage);
            try {
                await record(env, month, supporter.tid, micros);
                now = { mine: used.mine + micros, all: used.all + micros };
            } catch (e) {
                console.error(`ai_usage not written: ${e?.message || e}`);
            }
        }
        const made = body.plan ? planOf(message) : playlistOf(message, body.candidates);
        if (made) send("done", { ...made, allowance: allowance(env, now, nowMs) });
        else {
            if (message) console.error(`ai answer unusable: stop ${message.stop_reason}`);
            send("error", { error: "ai_failed", allowance: allowance(env, now, nowMs) });
        }
        if (open) await writer.close().catch(() => {});
    })();
    ctx?.waitUntil?.(work);
    return new Response(readable, { status: 200, headers: { "Content-Type": "text/event-stream; charset=utf-8", "Cache-Control": "no-store", "X-Accel-Buffering": "no" } });
}

async function playlist(request, env, ctx, supporter, nowMs) {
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
        const { success } = await env.PLAYLIST_RL.limit({ key: "t:" + supporter.tid });
        if (!success) return json(429, { error: "slow_down" }, { "Retry-After": "20" });
    }
    const month = monthOf(nowMs);
    let used;
    try {
        used = await spent(env, month, supporter.tid);
    } catch (e) {
        // Without the counter there is no limit on what a token can spend, so nothing is asked.
        console.error(`ai_usage unreadable: ${e?.message || e}`);
        return json(503, { error: "unavailable" }, { "Retry-After": "120" });
    }
    if (used.mine >= positive(env.AI_MONTHLY_MICROS, DEFAULT_MONTHLY_MICROS)) return json(429, { error: "allowance_used", allowance: allowance(env, used, nowMs) });
    if (used.all >= positive(env.AI_GLOBAL_MONTHLY_MICROS, DEFAULT_GLOBAL_MICROS)) return json(429, { error: "month_full", allowance: allowance(env, used, nowMs) });

    if ((request.headers.get("Accept") || "").includes("text/event-stream")) return streamed(env, ctx, body, month, supporter, used, nowMs);

    let message;
    try {
        message = await hooks.ask(env, messageRequest(body, env.AI_MODEL || DEFAULT_MODEL));
    } catch (e) {
        // The status only: an error body could repeat part of the request.
        console.error(`ai service failed: ${e?.status || e?.name || "error"}`);
        return json(e?.status === 429 || e?.status === 529 ? 503 : 502, { error: "ai_failed" }, { "Retry-After": "30" });
    }
    const micros = costMicros(message?.usage);
    try {
        await record(env, month, supporter.tid, micros);
        used = { mine: used.mine + micros, all: used.all + micros };
    } catch (e) {
        console.error(`ai_usage not written: ${e?.message || e}`);
    }
    const made = body.plan ? planOf(message) : playlistOf(message, body.candidates);
    if (!made) {
        console.error(`ai answer unusable: stop ${message?.stop_reason}`);
        return json(502, { error: "ai_failed", allowance: allowance(env, used, nowMs) });
    }
    return json(200, { ...made, allowance: allowance(env, used, nowMs) });
}

export default {
    async fetch(request, env, ctx) {
        const url = new URL(request.url);
        const route = `${request.method} ${url.pathname}`;
        if (route !== "GET /v1/allowance" && route !== "POST /v1/playlist") return json(404, { error: "not_found" });
        if (!env.ANTHROPIC_API_KEY || !env.QUOTA_DB || !env.ENTITLEMENT_PUBLIC_KEY) return json(503, { error: "not_configured" });
        const supporter = await supporterOf(request, env);
        if (!supporter?.tid) return json(401, { error: "not_supporter" });
        const nowMs = Date.now();
        if (route === "GET /v1/allowance") {
            try {
                return json(200, { allowance: allowance(env, await spent(env, monthOf(nowMs), supporter.tid), nowMs) });
            } catch (e) {
                console.error(`ai_usage unreadable: ${e?.message || e}`);
                return json(503, { error: "unavailable" }, { "Retry-After": "120" });
            }
        }
        return playlist(request, env, ctx, supporter, nowMs);
    },
};
