/**
 * Supporter playlists ("Made for you"): the Stash app sends a summary of one supporter's listening and what they
 * asked for, and gets a playlist back from the AI service.
 *
 *   GET  /v1/allowance   what this supporter has left this month
 *   POST /v1/playlist    make a playlist, or change one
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
import { DEFAULT_COUNT, MAX_COUNT, messageRequest, playlistOf } from "./prompt.js";

const DEFAULT_MODEL = "claude-opus-5-5";
const DEFAULT_MONTHLY_MICROS = 5_000_000;
const DEFAULT_GLOBAL_MICROS = 100_000_000;
/** What one playlist is counted as when the app shows "N left": the first answer plus a top-up, measured 12-08. */
const PLAYLIST_MICROS = 125_000;
const MAX_BODY_BYTES = 128 * 1024;
const BALANCES = ["mine", "blend", "new"];
const MAX_PROFILE_CHARS = 40_000;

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
    };
}

async function playlist(request, env, supporter, nowMs) {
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
    const made = playlistOf(message);
    if (!made) {
        console.error(`ai answer unusable: stop ${message?.stop_reason}`);
        return json(502, { error: "ai_failed", allowance: allowance(env, used, nowMs) });
    }
    return json(200, { ...made, allowance: allowance(env, used, nowMs) });
}

export default {
    async fetch(request, env) {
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
        return playlist(request, env, supporter, nowMs);
    },
};
