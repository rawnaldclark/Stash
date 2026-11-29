/**
 * Just enough of the Durable Object runtime for the tests: SQLite storage (node:sqlite behind the `sql.exec` cursor API),
 * the key-value API, transactionSync, the alarm, namespaces whose RPC results are structured-cloned like the real ones,
 * and ratelimits bindings. The fake storage is synchronous and one object runs one call at a time only because the tests await
 * each call: the tests prove the rules (one answer, one claim, caps re-checked after an await), not the runtime's input gates. Plus devices, boxes and envelopes shaped like the clients' (random bytes stand in for ciphertext).
 */
import { DatabaseSync } from "node:sqlite";
import { randomBytes, webcrypto } from "node:crypto";
import { base64url, tokenHashOf } from "../src/http.js";
import { SyncSpace } from "../src/sync-space.js";
import { PairSlot } from "../src/pair-slot.js";
import { Quota } from "../src/quota.js";
import { Account } from "../src/account-object.js";
import worker from "../src/index.js";

export function sqlStorage() {
    const db = new DatabaseSync(":memory:");
    let depth = 0;
    return {
        db,
        exec(query, ...bindings) {
            const rows = db.prepare(query).all(...bindings).map((r) => ({ ...r }));
            return { toArray: () => rows, one: () => rows[0], [Symbol.iterator]: () => rows[Symbol.iterator]() };
        },
        transactionSync(fn) {
            if (depth > 0) return fn();
            depth++;
            db.exec("BEGIN");
            try {
                const r = fn();
                db.exec("COMMIT");
                return r;
            } catch (e) {
                db.exec("ROLLBACK");
                throw e;
            } finally {
                depth--;
            }
        },
        tables: () => db.prepare("SELECT name FROM sqlite_master WHERE type = 'table'").all().map((r) => r.name),
    };
}

/**
 * A hibernatable WebSocket as the object sees it: what was sent to it (parsed), how it was closed, its attachment, and when the
 * runtime last answered its `ping` (`pingedAt`, set by a test).
 */
export function fakeSocket() {
    let attachment = null;
    return {
        sent: [],
        closed: false,
        /** The client answered the close: only then does the runtime drop it from getWebSockets(). */
        gone: false,
        closeCode: null,
        closeReason: null,
        pingedAt: null,
        send(text) {
            if (this.closed) throw new Error("closed");
            this.sent.push(JSON.parse(text));
        },
        close(code, reason) {
            this.closed = true;
            this.closeCode ??= code;
            this.closeReason ??= reason;
        },
        serializeAttachment(v) { attachment = structuredClone(v); },
        deserializeAttachment() { return attachment; },
        /** The frames of type `t` it received. */
        of(t) { return this.sent.filter((m) => m.t === t); },
    };
}

export function fakeCtx() {
    const sql = sqlStorage();
    const kv = new Map();
    const sockets = [];
    const ctx = {
        sql,
        kv,
        sockets,
        alarm: null,
        acceptWebSocket(ws) { sockets.push(ws); },
        // As the runtime: a socket the object closed stays listed until the client answers the close (see `gone`).
        getWebSockets() { return sockets.filter((s) => !s.gone); },
        getWebSocketAutoResponseTimestamp(ws) { return ws.pingedAt === null ? null : new Date(ws.pingedAt); },
        storage: {
            sql,
            transactionSync: (fn) => sql.transactionSync(fn),
            async get(k) { return kv.has(k) ? structuredClone(kv.get(k)) : undefined; },
            async put(k, v) { kv.set(k, structuredClone(v)); },
            async delete(k) { return kv.delete(k); },
            async deleteAll() {
                kv.clear();
                for (const t of sql.tables()) sql.db.exec(`DROP TABLE "${t}"`);
            },
            async setAlarm(at) { ctx.alarm = at; },
            async getAlarm() { return ctx.alarm; },
            async deleteAlarm() { ctx.alarm = null; },
        },
    };
    return ctx;
}

/** A namespace: idFromName is the identity, get() makes one object per name; a stub only has fetch, as in production. */
export function namespace(make) {
    const objects = new Map();
    return {
        objects,
        ctxs: new Map(),
        idFromName: (name) => name,
        get(id) {
            if (!objects.has(id)) {
                const ctx = fakeCtx();
                this.ctxs.set(id, ctx);
                objects.set(id, make(ctx));
            }
            const o = objects.get(id);
            return { fetch: (input, init) => o.fetch(input instanceof Request ? input : new Request(input, init)) };
        },
    };
}

/** A ratelimits binding with a fixed limit per key over the whole test. */
export function limiter(limit) {
    const counts = new Map();
    return {
        counts,
        async limit({ key }) {
            const n = (counts.get(key) ?? 0) + 1;
            counts.set(key, n);
            return { success: n <= limit };
        },
    };
}

export const PLAYER_KEY = "player-key-for-tests-0123456789";
/** A dummy for the tests: the real ACCOUNT_SALT_KEY is a secret only the deployed Worker holds. */
export const ACCOUNT_SALT_KEY = "account-salt-key-for-tests-only";

/** A whole Worker: both namespaces on one clock, pairing long-polls that wait for `timers.fire()` or a change. */
export function world({ t = 1_760_000_000_000, limits = {} } = {}) {
    const clock = { t };
    const now = () => clock.t;
    const timers = [];
    const sleep = (ms, signal) => new Promise((resolve) => {
        const timer = { ms, fire() { clock.t += ms; resolve(); } };
        timers.push(timer);
        signal.addEventListener("abort", () => { timers.splice(timers.indexOf(timer), 1); resolve(); }, { once: true });
    });
    const env = { PLAYER_KEY, ACCOUNT_SALT_KEY };
    env.ACCOUNTS = namespace((ctx) => new Account(ctx, env, { now }));
    env.ACCOUNT_RL = limiter(limits.account ?? 100_000);
    env.PAIRS = namespace((ctx) => new PairSlot(ctx, env, { now, sleep }));
    // A live socket's upgrade answers `{ status: 101, webSocket: { server } }`: the test drives the object's side.
    const pair = () => {
        const server = fakeSocket();
        return [{ server }, server];
    };
    env.SPACES = namespace((ctx) => new SyncSpace(ctx, env, { now, pair, upgraded: (client) => ({ status: 101, webSocket: client }) }));
    env.PAIR_RL = limiter(limits.pair ?? 1000);
    env.QUOTAS = namespace((ctx) => new Quota(ctx, env, { now }));
    env.SAFE_RL = limiter(limits.safe ?? 1000);
    env.OPEN_RL = limiter(limits.open ?? 1000);
    env.API_RL = limiter(limits.api ?? 100_000);
    const fire = () => { for (const tm of timers.splice(0)) tm.fire(); };
    /** Resolves once a long-poll is waiting (a fixed delay is flaky when the test files run in parallel). */
    const polling = async () => {
        for (let i = 0; i < 2000 && timers.length === 0; i++) await new Promise((r) => setTimeout(r, 1));
        if (timers.length === 0) throw new Error("no long-poll started");
    };
    return { clock, env, timers, fire, polling, fetch: (req) => worker.fetch(req, env, {}) };
}

const random = (n) => new Uint8Array(randomBytes(n));

/** An encrypted value of `bytes` random bytes, `{ e, n, c }` (epoch 0: a pairing message), plus `p` for a key envelope. */
export function box(e = 0, bytes = 48, p) {
    return { e, n: base64url(random(12)), c: base64url(random(bytes)), ...(p ? { p } : {}) };
}

export async function makeDevice(prefix = "d") {
    const token = base64url(random(32));
    const pair = await webcrypto.subtle.generateKey({ name: "ECDH", namedCurve: "P-256" }, true, ["deriveBits"]);
    const pub = base64url(new Uint8Array(await webcrypto.subtle.exportKey("raw", pair.publicKey)));
    const id = `${prefix}_${base64url(random(9))}`;
    const tokenHash = await tokenHashOf(token);
    return { id, token, tokenHash, pub, labelCt: box(1), auth: `Stash-Device ${id}:${token}`, caller: { deviceId: id, tokenHash } };
}

/** The record a device introduces itself with at pairing. */
export const record = (d) => ({ id: d.id, tokenHash: d.tokenHash, pub: d.pub, labelCt: d.labelCt });

export const ORIGIN = "https://sync.stashfm.app";

/** A request; `player: true` adds the player key, `device` signs it, `body` makes it JSON. */
export function req(method, path, { body, device, player = false, headers = {}, ip = "203.0.113.7" } = {}) {
    const h = { "CF-Connecting-IP": ip, ...headers };
    if (player) h["X-Stash-Player-Key"] = PLAYER_KEY;
    if (device) h.Authorization = device.auth;
    if (body !== undefined) h["content-type"] = "application/json";
    return new Request(ORIGIN + path, { method, headers: h, body: body === undefined ? undefined : typeof body === "string" ? body : JSON.stringify(body) });
}

/** A key envelope (ECIES) for `epoch`: a box with the sender's ephemeral public key (any valid point will do here). */
export const keyBox = (epoch, d) => box(epoch, 64, d.pub);
