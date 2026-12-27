/**
 * The one place Stash asks Discogs from. Every listener's lookups come through a single Durable Object, because
 * Discogs' limit is for the key, not for each listener: 60 calls a minute for everyone together. Here an answer is
 * fetched once and shared, and the calls are counted, so the key never runs over its limit.
 *
 * What is kept (SQLite, `kept`): the answer to a lookup, by its path, with nothing about who asked. A release, which
 * holds the pictures' addresses, for an hour; which releases a master has, only used to choose one, for a day. An alarm
 * deletes what has run out, within half an hour: Discogs' terms want nothing kept longer than it is needed.
 */

export const DISCOGS = "https://api.discogs.com";

/** Calls to Discogs in any 60 seconds: a little under its 60, whose window isn't exactly ours. */
export const PER_MINUTE = 55;

const HOUR = 60 * 60 * 1000;

/**
 * How long an answer is kept. The app keeps a picture's address for five hours after it got it, so an hour here stays
 * within the six Discogs' terms allow between its data and what is shown.
 */
export const KEEP_RELEASE_MS = HOUR;
export const KEEP_VERSIONS_MS = 24 * HOUR;

const CALL_TIMEOUT_MS = 8_000;

export class Shelf {
    constructor(ctx, env, now = () => Date.now()) {
        this.ctx = ctx;
        this.env = env;
        this.now = now;
        this.sql = ctx.storage.sql;
        this.sql.exec("CREATE TABLE IF NOT EXISTS kept (path TEXT PRIMARY KEY, status INTEGER NOT NULL, body TEXT NOT NULL, until INTEGER NOT NULL)");
        this.sql.exec("CREATE INDEX IF NOT EXISTS kept_until ON kept (until)");
        /** When each call of the last minute went out. */
        this.calls = [];
        /** No call before this: Discogs said it was asked too much. */
        this.restUntil = 0;
        /** Lookups on their way, by path: a second listener waits for the first one's answer. */
        this.onTheWay = new Map();
    }

    /** `request` is the Worker's own: its path is one [lookup] made (src/index.js). */
    async fetch(request) {
        const url = new URL(request.url);
        const path = url.pathname + url.search;
        const [kept] = this.sql.exec("SELECT status, body FROM kept WHERE path = ? AND until > ?", path, this.now()).toArray();
        if (kept) return answer(kept.status, kept.body, "HIT");
        let asking = this.onTheWay.get(path);
        if (!asking) {
            asking = this.ask(path).finally(() => this.onTheWay.delete(path));
            this.onTheWay.set(path, asking);
        }
        const { status, body, retryAfter } = await asking;
        return answer(status, body, "MISS", retryAfter);
    }

    /** Asks Discogs, and keeps what it says when it is an answer: a 200, or a 404 (deleted, or merged into another). */
    async ask(path) {
        const { DISCOGS_KEY: key, DISCOGS_SECRET: secret } = this.env;
        if (!key || !secret) return failed(401, "not_configured");
        const wait = this.waitMs();
        if (wait > 0) return failed(429, "slow_down", Math.ceil(wait / 1000));
        this.calls.push(this.now());

        let res;
        try {
            res = await fetch(DISCOGS + path, {
                headers: {
                    Authorization: `Discogs key=${key}, secret=${secret}`,
                    "User-Agent": "Stash/1.0 +https://github.com/rawnaldclark/Stash",
                },
                signal: AbortSignal.timeout(CALL_TIMEOUT_MS),
            });
        } catch {
            return failed(502, "discogs_unreachable");
        }
        if (res.status === 429) {
            const after = Math.min(300, Math.max(1, Number(res.headers.get("Retry-After")) || 60));
            this.restUntil = this.now() + after * 1000;
            return failed(429, "slow_down", after);
        }
        // The key no longer works: the app reads this as Discogs turning it away, and leaves it alone for hours.
        if (res.status === 401) return failed(401, "key_refused");
        if (res.status === 404) return this.keep(path, 404, '{"error":"not_found"}', KEEP_VERSIONS_MS);
        if (!res.ok) return failed(502, "discogs_failed");
        let body;
        try {
            body = JSON.stringify(trimmed(path, await res.json()));
        } catch {
            return failed(502, "discogs_unreadable");
        }
        return this.keep(path, 200, body, path.startsWith("/releases/") ? KEEP_RELEASE_MS : KEEP_VERSIONS_MS);
    }

    async keep(path, status, body, forMs) {
        this.sql.exec("INSERT OR REPLACE INTO kept (path, status, body, until) VALUES (?, ?, ?, ?)", path, status, body, this.now() + forMs);
        if ((await this.ctx.storage.getAlarm()) === null) await this.ctx.storage.setAlarm(this.now() + HOUR / 2);
        return { status, body };
    }

    /** Deletes what has run out, and comes back while anything is left. */
    async alarm() {
        this.sql.exec("DELETE FROM kept WHERE until <= ?", this.now());
        const [{ n }] = this.sql.exec("SELECT COUNT(*) AS n FROM kept").toArray();
        if (n > 0) await this.ctx.storage.setAlarm(this.now() + HOUR / 2);
    }

    /** How long until another call may go out; 0 when one may now. */
    waitMs() {
        const now = this.now();
        while (this.calls.length && this.calls[0] <= now - 60_000) this.calls.shift();
        const full = this.calls.length >= PER_MINUTE ? this.calls[0] + 60_000 - now : 0;
        return Math.max(full, this.restUntil - now, 0);
    }
}

/**
 * Only what the app reads of Discogs' answer (DiscogsClient.kt): a release's pictures, formats, page and master; of a
 * master's versions, what picks the most-collected one. The rest (prices, sellers, users, notes) never leaves here.
 */
export function trimmed(path, body) {
    if (path.startsWith("/releases/")) {
        return {
            id: body.id,
            uri: body.uri,
            master_id: body.master_id,
            images: (body.images ?? []).map(({ uri, uri150, width, height }) => ({ uri, uri150, width, height })),
            formats: (body.formats ?? []).map(({ name, text }) => ({ name, text })),
        };
    }
    return {
        versions: (body.versions ?? []).map((v) => ({
            id: v.id,
            major_formats: v.major_formats,
            status: v.status,
            stats: { community: { in_collection: v.stats?.community?.in_collection ?? 0 } },
        })),
    };
}

const failed = (status, error, retryAfter) => ({ status, body: JSON.stringify({ error }), retryAfter });

function answer(status, body, kept, retryAfter) {
    const headers = { "Content-Type": "application/json", "Cache-Control": "no-store", "X-Stash-Cache": kept };
    if (retryAfter) headers["Retry-After"] = String(retryAfter);
    return new Response(body, { status, headers });
}
