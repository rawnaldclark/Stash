/**
 * One sync space (spec 2026-10-10 §6): 1 phone + up to 4 browsers, their key envelopes, the mirror log and snapshot,
 * the handoff and config slots, and one-off sends. Everything stored is ciphertext; the server sees sizes, times and
 * random device ids only.
 *
 * Pure logic over a SQLite handle (`sql.exec(query, ...bindings)` with `.toArray()`, the Durable Object API) and an
 * injectable clock, so `node --test` runs it against node:sqlite. src/sync-space.js is the thin Durable Object around it.
 * Every operation returns `{ status, body?, headers?, deleteSpace? }`; the wrapper deletes all storage on `deleteSpace`.
 *
 * A space may belong to a Stash account (plan 2026-11-28 A1; its one row in `account`). Then it holds 3 phones and 7
 * browsers and computers, every rotation also seals the key to the account (an envelope under the id `acct`, which is what a
 * device that signs in opens), a device joins with a sign-in's ticket instead of a pairing code, and the space outlives its
 * last device: only its account deletes it. A space with no account behaves exactly as before.
 */
import { err, ok, sameText, tokenHashOf } from "./http.js";
import { ACCOUNT_KEY_ID, cleanBox, cleanCover, cleanEnv, isAccountName, isKey32, isPairId, LIMITS } from "./validate.js";

/** A device not seen for this long is removed (spec §6.5); README and privacy text quote it. */
export const DEVICE_IDLE_DAYS = 90;
/** `now` and `queue` slots, and sends, are dropped this long after they were written. */
export const SLOT_KEEP_DAYS = 7;
export const SEND_KEEP_DAYS = 7;
/**
 * An unfinished send with no new part for this long was abandoned (the sender crashed or lost the network and never sent
 * again or took it back): it stops counting against the receiver's inbox and goes. A sender puts its parts one after
 * another, each at most 1 MiB, so an hour between two parts is a part crawling at under ~2.3 kbit/s; nothing still
 * uploading waits that long. Short enough that the receiver isn't held at `inbox_full` for long.
 */
export const SEND_STALL_MS = 3_600_000;
/** An unfinished snapshot upload is dropped after this. */
export const STAGING_KEEP_MS = 24 * 3_600_000;
/** `lastSeenAt` is written at most this often per device. */
export const SEEN_WRITE_MS = 3_600_000;
/** The retention alarm runs this often while the space exists. */
export const RETENTION_EVERY_MS = 24 * 3_600_000;

const DAY_MS = 86_400_000;
const IDLE_MS = DEVICE_IDLE_DAYS * DAY_MS;
const SLOT_MS = SLOT_KEEP_DAYS * DAY_MS;
const SEND_MS = SEND_KEEP_DAYS * DAY_MS;

/**
 * Which device the staged snapshot parts belong to (one row). Its own table, created on first use too, so spaces made
 * before it existed need no migration of `snapshot`.
 */
const STAGED_BY_TABLE = "CREATE TABLE IF NOT EXISTS stagedBy (id INTEGER PRIMARY KEY CHECK (id = 1), deviceId TEXT NOT NULL)";

/**
 * The account this space belongs to (one row, or none): its name (set once), the epoch of the account key the `acct`
 * envelopes are sealed to (it moves with "sign out everywhere"), when it was attached, when the account was last told a device
 * was seen, and when its password last changed (devices read that in the space's status). Its own table, created on first use
 * too, for the same reason as `stagedBy`: spaces made before accounts need no migration of `meta`.
 */
const ACCOUNT_TABLE = `CREATE TABLE IF NOT EXISTS account (id INTEGER PRIMARY KEY CHECK (id = 1), name TEXT NOT NULL, keyEpoch INTEGER NOT NULL,
    attachedAt INTEGER NOT NULL, toldAt INTEGER NOT NULL, pwChangedAt INTEGER NOT NULL)`;
/** The daily check that the account still exists waits this long after the account was attached (the sign-up may still be running). */
export const ACCOUNT_CHECK_AFTER_MS = 3_600_000;

/**
 * Playlist covers (sync-v1 "Playlist covers"): sealed JPEGs by cover id, each stored once (a cover never changes; a new picture
 * is a new id), with its size and when it was uploaded. Not part of `bytesUsed`: they have their own count and byte cap. Kept
 * through key changes and device removals (each is sealed under its own key, carried in the mirror's documents); deleted by any
 * member (clients delete the covers they learn are dead, sync-v1 §12.6) or with the space. Created on first use too, like
 * `stagedBy`.
 */
const COVERS_TABLE = "CREATE TABLE IF NOT EXISTS covers (cid TEXT PRIMARY KEY, size INTEGER NOT NULL, uploadedAt INTEGER NOT NULL, body TEXT NOT NULL)";

const SCHEMA = [
    `CREATE TABLE IF NOT EXISTS meta (id INTEGER PRIMARY KEY CHECK (id = 1), spaceId TEXT NOT NULL, createdAt INTEGER NOT NULL,
        epoch INTEGER NOT NULL, rotationDue INTEGER NOT NULL, compactDue INTEGER NOT NULL, bytesUsed INTEGER NOT NULL,
        head INTEGER NOT NULL, snapUpto INTEGER NOT NULL)`,
    `CREATE TABLE IF NOT EXISTS devices (id TEXT PRIMARY KEY, type TEXT NOT NULL, tokenHash TEXT NOT NULL, pub TEXT NOT NULL,
        labelCt TEXT NOT NULL, addedAt INTEGER NOT NULL, lastSeenAt INTEGER NOT NULL, writesToday INTEGER NOT NULL, day INTEGER NOT NULL)`,
    `CREATE TABLE IF NOT EXISTS envelopes (deviceId TEXT NOT NULL, epoch INTEGER NOT NULL, ct TEXT NOT NULL, PRIMARY KEY (deviceId, epoch))`,
    `CREATE TABLE IF NOT EXISTS log (seq INTEGER PRIMARY KEY, deviceId TEXT NOT NULL, epoch INTEGER NOT NULL, serverAt INTEGER NOT NULL, body TEXT NOT NULL)`,
    `CREATE TABLE IF NOT EXISTS snapshot (staged INTEGER NOT NULL, part INTEGER NOT NULL, count INTEGER NOT NULL, uptoSeq INTEGER NOT NULL,
        epoch INTEGER NOT NULL, serverAt INTEGER NOT NULL, body TEXT NOT NULL, PRIMARY KEY (staged, part))`,
    `CREATE TABLE IF NOT EXISTS slots (name TEXT PRIMARY KEY, deviceId TEXT NOT NULL, epoch INTEGER NOT NULL, serverAt INTEGER NOT NULL, body TEXT NOT NULL)`,
    `CREATE TABLE IF NOT EXISTS inbox (sendId TEXT NOT NULL, toDevice TEXT NOT NULL, fromDevice TEXT NOT NULL, part INTEGER NOT NULL,
        count INTEGER NOT NULL, epoch INTEGER NOT NULL, serverAt INTEGER NOT NULL, body TEXT NOT NULL, PRIMARY KEY (sendId, part))`,
    STAGED_BY_TABLE,
    ACCOUNT_TABLE,
    COVERS_TABLE,
];

/**
 * Operations that change the space; they count against the caller's daily write cap. Everything else is a read. The `account…`
 * operations are the Worker's own steps of an account route (src/index.js): no path maps to them, so a client can't name one.
 */
const WRITES = new Set(["label", "removeDevice", "deleteSpace", "rotate", "logAppend", "snapshotPut", "configPut", "nowPut", "queuePut", "inboxPut", "inboxDelete", "join",
    "accountAttach", "accountReset", "accountNote", "coverPut", "coverDelete"]);
/**
 * The owner's safety actions and what they need: never refused by the daily caps, so a device that floods the space (a stolen
 * laptop, a client in a loop) can't stop the others from seeing it, removing it, rotating the key or unlinking everything.
 * They have their own per-device rate limit at the Worker (SAFE_RL). For an account's space that includes "sign out
 * everywhere" (`accountReset`) and the membership check every account route starts with (`accountGate`).
 */
const EXEMPT = new Set(["get", "key", "removeDevice", "deleteSpace", "rotate", "accountGate", "accountReset", "accountNote"]);
/**
 * Writes sealed under the current key: refused with `409 rotation_due` while a removal waits for its rotation (sync-v1 §3.5).
 * Attaching an account seals the current key to it, so it waits too.
 */
const SEALED = new Set(["logAppend", "snapshotPut", "nowPut", "queuePut", "configPut", "inboxPut", "label", "accountAttach"]);
/** Key envelopes kept per device: a device more rotations behind than this links again (sync-v1 §3.5). */
export const KEY_ENVELOPES_KEPT = 32;

/** A space that doesn't exist and a device that isn't in it get the same answer, so nobody learns which ids exist. */
const revoked = () => err(401, "revoked", "This device is no longer linked");
const gone = revoked;
const epochErr = () => err(409, "epoch", "The key changed: fetch your key and try again");
const notFound = (what = "Nothing here") => err(404, "not_found", what);
const bad = (what) => err(400, "bad_request", what);
const spaceFull = () => err(413, "space_full", "This link holds too much: compact and try again");
const parse = (text) => JSON.parse(text);

export class Space {
    /**
     * @param {{ sql: { exec(q: string, ...b: unknown[]): { toArray(): object[] } }, transaction?: (fn: () => unknown) => unknown,
     *           now?: () => number, claimPair?: (pairId: string, caller: object, mode: string) => Promise<object>,
     *           releasePair?: (pairId: string) => Promise<unknown>,
     *           ticket?: (name: string, method: "claim" | "release", arg: object) => Promise<object> }} deps
     *        `ticket` asks the account's object to redeem (or give back) a sign-in's join ticket.
     */
    constructor({ sql, transaction, now, claimPair, releasePair, ticket }) {
        this.sql = sql;
        this.tx = transaction ?? ((fn) => fn());
        this.now = now ?? (() => Date.now());
        this.claimPair = claimPair;
        this.releasePair = releasePair;
        this.ticket = ticket;
        /** Set by admit() when the account is due to hear that a device was seen; the object takes it after the call (takeTell). */
        this.tell = null;
        /**
         * Reads per device are counted in memory: a brake on floods (a flood keeps the object awake, which is when it matters),
         * not an exact daily quota, since the count starts over when the object is evicted.
         */
        this.reads = new Map();
    }

    rows(q, ...b) {
        return this.sql.exec(q, ...b).toArray();
    }

    one(q, ...b) {
        return this.rows(q, ...b)[0] ?? null;
    }

    /** The meta row, or null when this object holds no space (never created, or deleted). Creates nothing. */
    meta() {
        try {
            return this.one("SELECT * FROM meta WHERE id = 1");
        } catch {
            return null; // no such table
        }
    }

    /**
     * The account row, or null when this space has none. Call it only where the space exists. A space made before accounts
     * has no such table: it gets the (empty) table on the first ask, so the question is answered from a table every time after.
     */
    acct() {
        try {
            return this.one("SELECT * FROM account WHERE id = 1");
        } catch {
            this.sql.exec(ACCOUNT_TABLE);
            return null;
        }
    }

    /** Whether this space exists and belongs to an account (src/live.js: it may hold more sockets). */
    hasAccount() {
        return this.tx(() => !!this.meta() && !!this.acct());
    }

    /** `{ name, spaceId }` once, when admit() found the account due to hear that a device was seen; else null. */
    takeTell() {
        const t = this.tell;
        this.tell = null;
        return t;
    }

    // ---------------------------------------------------------------- creation

    /**
     * A new space from a claimed pairing: the phone and the browser, epoch 1. `labels` (sync-v1 §3.4): both devices' labels
     * re-sealed under the data key (`label:<deviceId>`), replacing the pairing-time ones; the Worker checked their shape and ids.
     */
    create({ spaceId, phone, browser, labels }) {
        const now = this.now();
        return this.tx(() => {
            if (this.meta()) return err(409, "exists", "This link id is taken");
            for (const q of SCHEMA) this.sql.exec(q);
            this.sql.exec("INSERT INTO meta VALUES (1, ?, ?, 1, 0, 0, 0, 0, 0)", spaceId, now);
            for (const d of [phone, browser]) this.insertDevice(labels?.[d.id] ? { ...d, labelCt: labels[d.id] } : d, now);
            return { status: 201, body: { spaceId, epoch: 1 } };
        });
    }

    insertDevice(d, now) {
        this.sql.exec("INSERT INTO devices VALUES (?, ?, ?, ?, ?, ?, ?, 0, 0)", d.id, d.type, d.tokenHash, d.pub, JSON.stringify(d.labelCt), now, now);
    }

    /**
     * A new space for a new account (`POST /v1/account` with `space.create`): one device of any type, epoch 1, the account's
     * name, and the space key sealed to the account (`envelope`, the `acct` key envelope of epoch 1). The Worker checked every
     * shape, and that the caller holds the device's token. The Worker makes the account next; if that name turns out to be
     * taken it deletes this space again (dissolve). The same call again (its answer was lost) is answered as the first time:
     * the same account, the same one device.
     */
    createForAccount({ spaceId, device, account, envelope }) {
        const now = this.now();
        return this.tx(() => {
            if (this.meta()) {
                const devices = this.rows("SELECT id, tokenHash FROM devices");
                const same = this.acct()?.name === account && devices.length === 1 && devices[0].id === device.id && sameText(devices[0].tokenHash, device.tokenHash);
                return same ? { status: 201, body: { spaceId, epoch: this.meta().epoch } } : err(409, "exists", "This link id is taken");
            }
            for (const q of SCHEMA) this.sql.exec(q);
            this.sql.exec("INSERT INTO meta VALUES (1, ?, ?, 1, 0, 0, 0, 0, 0)", spaceId, now);
            this.insertDevice(device, now);
            this.attach(account, envelope, 1, now);
            return { status: 201, body: { spaceId, epoch: 1 } };
        });
    }

    /**
     * Writes the account row and the account's key envelope for the current epoch. `pwChangedAt` starts at 0, "not changed
     * since sign-up": every later value comes from the account's own clock (a password change, a sign out everywhere), and a
     * time from this object's clock would read on the devices as a change made a moment after the account's own.
     */
    attach(name, envelope, epoch, now) {
        this.sql.exec(ACCOUNT_TABLE);
        this.sql.exec("INSERT INTO account VALUES (1, ?, 1, ?, ?, 0)", name, now, now);
        this.sql.exec("INSERT OR REPLACE INTO envelopes VALUES (?, ?, ?)", ACCOUNT_KEY_ID, epoch, JSON.stringify(envelope));
    }

    /** Forgets the account: its row and every envelope sealed to it. The space goes on as a plain link. */
    detach() {
        this.sql.exec("DELETE FROM account");
        this.sql.exec("DELETE FROM envelopes WHERE deviceId = ?", ACCOUNT_KEY_ID);
    }

    // ---------------------------------------------------------------- the front door

    /**
     * One authenticated request: `{ op, caller: { deviceId, tokenHash }, params, body, ifMatch, player }`.
     * Checks the space, the device (constant-time), how it came (a browser only through the player), its idleness and its
     * daily caps, then runs the operation.
     */
    async call({ op, caller, params = {}, body, ifMatch, player = false }) {
        const now = this.now();
        const pre = this.tx(() => this.admit(op, caller, now, player));
        if (pre.status) return pre;
        const me = pre.device;
        if (op === "join") return this.join(me, body);
        return this.tx(() => {
            const m = this.meta();
            if (!m) return gone();
            if (SEALED.has(op) && m.rotationDue) return err(409, "rotation_due", "A device was removed: rotate the key first");
            switch (op) {
                case "get": return this.info(m, me, now);
                case "label": return this.setLabel(m, me, body);
                case "removeDevice": return this.removeDeviceOp(m, me, params.target, now);
                // An account's space is deleted with its account (`DELETE /v1/account`, which also wants the password proof).
                case "deleteSpace": return this.acct() ? err(409, "account", "This link belongs to an account: delete the account instead") : { status: 204, body: null, deleteSpace: true };
                case "accountGate": return this.accountGate(m, me);
                case "accountAttach": return this.accountAttach(m, body, now);
                case "accountReset": return this.accountReset(m, me, params);
                case "accountNote": return this.accountNote(params);
                case "key": return this.key(m, me, params.epoch);
                case "rotate": return this.rotate(m, me, body, now);
                case "logAfter": return this.logAfter(m, params.seq);
                case "logAppend": return this.logAppend(m, me, body, now);
                case "snapshotPut": return this.snapshotPut(m, me, params, body, now);
                case "snapshotGet": return this.snapshotGet(params.part);
                case "configGet": return this.slotGet("config", now, false);
                case "configPut": return this.configPut(m, me, body, ifMatch, now);
                case "nowGet": return this.nowGet(now);
                case "nowPut": return this.slotPut(m, me, `now:${me.id}`, body, LIMITS.nowChars, now);
                case "queuePut": return this.slotPut(m, me, `queue:${me.id}`, body, LIMITS.blobChars, now);
                case "queueGet": return this.slotGet(`queue:${params.did}`, now, true);
                case "inboxPut": return this.inboxPut(m, me, params, body, now);
                case "inboxList": return this.inboxList(me, now);
                case "inboxGet": return this.inboxGet(me, params, now);
                case "inboxDelete": return this.inboxDelete(me, params.sendId);
                case "coverList": return this.coverList(now);
                case "coverPut": {
                    const r = this.coverPut(params.cid, body, now);
                    if (r.status !== 201) this.writeWasRead(me, now);
                    return r;
                }
                case "coverGet": return this.coverGet(params.cid);
                case "coverDelete": return this.coverDelete(params.cid);
                default: return notFound("No such route");
            }
        });
    }

    /** `{ device }` when the caller may go on, else a ready error. */
    admit(op, caller, now, player) {
        const m = this.meta();
        if (!m) return gone();
        const d = caller && this.one("SELECT * FROM devices WHERE id = ?", caller.deviceId);
        if (!d || !sameText(caller.tokenHash, d.tokenHash)) return revoked();
        // A browser's token works only through the player, so it can't outlive the player's sign-in by calling here directly.
        if (d.type === "web" && !player) return err(403, "forbidden", "Only through Stash on the web");
        if (now - d.lastSeenAt > IDLE_MS) {
            // Retention may not have run yet: an idle device is cut off exactly at 90 days (tombstones are only kept that long).
            return this.removeDevice(d.id) ? { ...revoked(), deleteSpace: true } : revoked();
        }
        const day = Math.floor(now / DAY_MS);
        const retryAfter = { "Retry-After": String(Math.ceil(((day + 1) * DAY_MS - now) / 1000)) };
        // Per device, so one device can't use up the others' budget; the safety actions are counted but never refused.
        const exempt = EXEMPT.has(op);
        if (WRITES.has(op)) {
            const n = d.day === day ? d.writesToday : 0;
            if (n >= LIMITS.writesPerDay && !exempt) return err(429, "daily_limit", "This device made too many changes today", retryAfter);
            this.sql.exec("UPDATE devices SET writesToday = ?, day = ? WHERE id = ?", n + 1, day, d.id);
        } else {
            let r = this.reads.get(d.id);
            if (!r || r.day !== day) this.reads.set(d.id, (r = { day, n: 0 }));
            if (++r.n > LIMITS.readsPerDay && !exempt) return err(429, "daily_limit", "This device made too many requests today", retryAfter);
        }
        if (now - d.lastSeenAt >= SEEN_WRITE_MS) {
            this.sql.exec("UPDATE devices SET lastSeenAt = ? WHERE id = ?", now, d.id);
            d.lastSeenAt = now;
        }
        // A device of an account's space was seen: the account hears it (at most hourly) and so stays alive.
        const a = this.acct();
        if (a && now - a.toldAt >= SEEN_WRITE_MS) {
            this.sql.exec("UPDATE account SET toldAt = ? WHERE id = 1", now);
            this.tell = { name: a.name, spaceId: m.spaceId };
        }
        return { device: d };
    }

    /**
     * A write that stored nothing (a cover upload refused, `covers_full` / `exists` / bad, or the same one again) gives back the
     * day's write `admit` counted for it and counts as a read instead: a device retrying into a full space can't use up the
     * writes its likes, plays and playlists need, and is still held by the read cap.
     */
    writeWasRead(me, now) {
        const day = Math.floor(now / DAY_MS);
        this.sql.exec("UPDATE devices SET writesToday = writesToday - 1 WHERE id = ? AND day = ? AND writesToday > 0", me.id, day);
        let r = this.reads.get(me.id);
        if (!r || r.day !== day) this.reads.set(me.id, (r = { day, n: 0 }));
        r.n++;
    }

    /**
     * A live socket's hello (src/live.js): the same checks as any member request (`admit`, counted as one read), plus the
     * epoch the socket's frames must be sealed under. `{ device, epoch }` or a ready error (with `deleteSpace` when the idle
     * rule just removed the last device).
     */
    admitLive(caller, player) {
        const now = this.now();
        return this.tx(() => {
            const r = this.admit("live", caller, now, player);
            if (r.status) return r;
            return { device: { id: r.device.id, type: r.device.type }, epoch: this.meta().epoch };
        });
    }

    /** Whether `id` is still a device of this space (a live socket is cut off when it isn't). */
    isMember(id) {
        if (!this.meta()) return false;
        return !!this.one("SELECT id FROM devices WHERE id = ?", id);
    }

    // ---------------------------------------------------------------- devices

    info(m, me, now) {
        const devices = this.rows("SELECT id, type, pub, labelCt, addedAt, lastSeenAt FROM devices ORDER BY addedAt, id")
            .map((d) => ({ id: d.id, type: d.type, pub: d.pub, labelCt: parse(d.labelCt), addedAt: d.addedAt, lastSeenAt: d.lastSeenAt }));
        const s = this.one("SELECT uptoSeq, count, epoch FROM snapshot WHERE staged = 0 LIMIT 1");
        const a = this.acct();
        return ok({
            spaceId: m.spaceId,
            me: me.id,
            epoch: m.epoch,
            rotationDue: m.rotationDue === 1,
            compactDue: m.compactDue === 1,
            head: m.head,
            snapshot: s ? { uptoSeq: s.uptoSeq, parts: s.count, epoch: s.epoch } : null,
            devices,
            serverTime: now,
            // Only an account's space says so: which account, which of its keys the `acct` envelope is sealed to, and when the
            // password last changed (a device that sees it move shows "Password changed").
            ...(a ? { account: { name: a.name, keyEpoch: a.keyEpoch, pwChangedAt: a.pwChangedAt } } : {}),
        });
    }

    // ---------------------------------------------------------------- the account (the Worker's steps of an account route)

    /** Every account route by a member starts here: the caller was admitted like any member call, and the space names its account. */
    accountGate(m, me) {
        const a = this.acct();
        if (!a) return err(404, "no_account", "This link has no account");
        const devices = this.rows("SELECT id, type, pub, labelCt, addedAt, lastSeenAt FROM devices ORDER BY addedAt, id")
            .map((d) => ({ id: d.id, type: d.type, pub: d.pub, labelCt: parse(d.labelCt), addedAt: d.addedAt, lastSeenAt: d.lastSeenAt }));
        return ok({ account: a.name, keyEpoch: a.keyEpoch, epoch: m.epoch, me: { id: me.id, type: me.type }, devices });
    }

    /**
     * A member turns its space into an account's (`POST /v1/account` with `space.id`): `{ name, envelope }`, the name checked
     * by the Worker, the envelope the current key sealed to the account. Set once: a space that has an account keeps it. The
     * same name again is answered as the first time (the Worker's answer was lost, or it is finishing a sign-up that stopped).
     */
    accountAttach(m, body, now) {
        const name = body?.name;
        const envelope = cleanBox(body?.envelope, LIMITS.keyChars, { pub: true, minEpoch: 1 });
        if (!isAccountName(name) || !envelope) return bad("Need the name and the account's key envelope");
        const a = this.acct();
        if (a && a.name !== name) return err(409, "has_account", "This link already belongs to an account");
        if (a) {
            // The same sign-up again. Its hour starts over: the daily check must not take the mark off while this one runs.
            this.sql.exec("UPDATE account SET attachedAt = ? WHERE id = 1", now);
            return ok({ spaceId: m.spaceId, epoch: m.epoch });
        }
        if (envelope.e !== m.epoch) return epochErr();
        this.attach(name, envelope, m.epoch, now);
        return ok({ spaceId: m.spaceId, epoch: m.epoch });
    }

    /**
     * "Sign out everywhere", the space's half, after the account took its new key (`params.keyEpoch`, from the account's own
     * answer, never from the caller): every device but the caller goes, and so does every envelope sealed to the old account
     * key. A rotation is due even when no device was removed: whoever held the old account key could open the current one.
     *
     * `params.envelope` is the current key sealed to the new account key (the Worker checked its shape, and its epoch against
     * the one it read a moment ago). It is kept when it is still the current epoch's, so a sign-in can open the space at once
     * and the account is not lost with the one remaining device should that device die before it rotated. The removed devices
     * know that key too, but they have no token left to read anything with, and the first rotation replaces it.
     */
    accountReset(m, me, { keyEpoch, pwChangedAt, envelope }) {
        const a = this.acct();
        if (!a) return err(404, "no_account", "This link has no account");
        const others = this.rows("SELECT id FROM devices WHERE id <> ?", me.id);
        for (const d of others) this.removeDevice(d.id);
        this.sql.exec("DELETE FROM envelopes WHERE deviceId = ?", ACCOUNT_KEY_ID);
        const sealed = cleanBox(envelope, LIMITS.keyChars, { pub: true, minEpoch: 1 });
        if (sealed && sealed.e === m.epoch) this.sql.exec("INSERT OR REPLACE INTO envelopes VALUES (?, ?, ?)", ACCOUNT_KEY_ID, m.epoch, JSON.stringify(sealed));
        this.sql.exec("UPDATE account SET keyEpoch = ?, pwChangedAt = ? WHERE id = 1", keyEpoch, pwChangedAt);
        this.sql.exec("UPDATE meta SET rotationDue = 1 WHERE id = 1");
        return ok({ keyEpoch, pwChangedAt, removed: others.length });
    }

    /** The password changed: the other devices read when in the space's status. */
    accountNote({ pwChangedAt }) {
        if (!this.acct()) return err(404, "no_account", "This link has no account");
        this.sql.exec("UPDATE account SET pwChangedAt = ? WHERE id = 1", pwChangedAt);
        return { status: 204, body: null };
    }

    /**
     * What a sign-in hands a new device (the Worker asks after the account accepted the proof): the current epoch and the
     * account's key envelope for it. No envelope when the space isn't this account's, or its envelopes are sealed to another
     * account key than `keyEpoch` (a "sign out everywhere" that stopped half way).
     *
     * `older`: the account's envelopes of earlier epochs that still seal stored data (a log or a snapshot waiting to be
     * compacted under the new key). Without them a device that signs in after every other device was lost could neither read
     * that data nor write the snapshot that replaces it, and the space would stay closed to new batches for good.
     */
    accountKey({ name, keyEpoch }) {
        return this.tx(() => {
            const m = this.meta();
            const a = m && this.acct();
            if (!a || a.name !== name) return ok({ epoch: null, envelope: null, older: [] });
            if (a.keyEpoch !== keyEpoch) return ok({ epoch: m.epoch, envelope: null, older: [] });
            const row = this.one("SELECT ct FROM envelopes WHERE deviceId = ? AND epoch = ?", ACCOUNT_KEY_ID, m.epoch);
            const live = this.one("SELECT MIN(e) AS e FROM (SELECT MIN(epoch) AS e FROM log UNION ALL SELECT MIN(epoch) FROM snapshot WHERE staged = 0)").e;
            const older = !row || live === null ? [] : this.rows("SELECT ct FROM envelopes WHERE deviceId = ? AND epoch >= ? AND epoch < ? ORDER BY epoch", ACCOUNT_KEY_ID, live, m.epoch).map((r) => parse(r.ct));
            return ok({ epoch: m.epoch, envelope: row ? parse(row.ct) : null, older });
        });
    }

    /**
     * `POST /v1/spaces/{sid}/join`: a device that signed in to the account adds itself with the ticket its sign-in returned:
     * `{ ticket, labelCt }`, the label sealed under the data key it opened from the account's envelope. The caller is not a
     * member yet: what lets it in is the ticket, which the account's object redeems once, only for the device it names and the
     * token hashed at sign-in. A space with no account, an unknown space and a bad ticket all answer `401 denied`.
     *
     * A full space gives the ticket back (it works again once a device was removed, within its five minutes). A label under
     * an older key does not: the device's key is stale, so it signs in again and gets the new one.
     */
    async joinByTicket({ caller, body, player = false }) {
        const refused = () => err(401, "denied", "Sign in again");
        if (!isKey32(body?.ticket)) return bad("Need the ticket");
        const labelCt = cleanBox(body.labelCt, LIMITS.labelChars, { minEpoch: 1 });
        if (!labelCt) return bad("Need this device's labelCt under the data key");
        const where = this.tx(() => {
            const m = this.meta();
            const a = m && this.acct();
            return a ? { name: a.name, spaceId: m.spaceId } : null;
        });
        if (!where || !caller) return refused();
        if (!this.ticket) return err(503, "unavailable", "Accounts are not set up");
        const ticketHash = await tokenHashOf(body.ticket);
        const r = await this.ticket(where.name, "claim", { ticketHash, spaceId: where.spaceId, deviceId: caller.deviceId, tokenHash: caller.tokenHash });
        if (r.status !== 200) return refused();
        const add = r.body.device;
        const done = this.tx(() => {
            const m = this.meta();
            const a = m && this.acct();
            // Also when "sign out everywhere" came between the ticket and this moment: the account has another key now.
            if (!a || a.name !== where.name || a.keyEpoch !== r.body.keyEpoch) return refused();
            // A browser joins through the player, as it makes every later call.
            if (add.type === "web" && !player) return { ...err(403, "forbidden", "Only through Stash on the web"), release: true };
            if (this.one("SELECT id FROM devices WHERE id = ?", add.id)) return err(409, "member", "That device is already linked");
            if (labelCt.e !== m.epoch) return { status: 409, body: { error: { code: "epoch", message: "The key changed: sign in again" }, epoch: m.epoch } };
            const full = this.capFor(add.type);
            if (full) return { ...full, release: true };
            this.insertDevice({ ...add, labelCt }, this.now());
            return { status: 201, body: { device: add.id, type: add.type, epoch: m.epoch } };
        });
        const { release, ...answer } = done;
        if (release) await this.ticket(where.name, "release", { ticketHash });
        return answer;
    }

    /**
     * The alarm's question for an account's space: the name to ask about, once the account has been attached long enough that
     * a sign-up can't still be running. Null for a space with no account.
     */
    accountToCheck() {
        const now = this.now();
        return this.tx(() => {
            const m = this.meta();
            const a = m && this.acct();
            return a && now - a.attachedAt >= ACCOUNT_CHECK_AFTER_MS ? { name: a.name, spaceId: m.spaceId } : null;
        });
    }

    /**
     * No account names this space any more (a sign-up that stopped half way): the account row goes. True when no device is
     * left either, so the whole space should be deleted.
     */
    dropAccount(name) {
        return this.tx(() => {
            if (!this.meta() || this.acct()?.name !== name) return false;
            this.detach();
            return this.one("SELECT COUNT(*) AS n FROM devices").n === 0;
        });
    }

    /** Whether this space exists and belongs to the account `name` (its object may then delete it). */
    isAccount(name) {
        return this.tx(() => !!this.meta() && this.acct()?.name === name);
    }

    /**
     * A device's own label (a rename), only under the current key (sync-v1 §3.6): every client trusts a label of the current
     * epoch alone and removes a device whose label is older at the next rotation, so a rename sealed just before a rotation
     * landed must not replace the label that rotation carried forward. The device catches up and seals it again.
     */
    setLabel(m, me, body) {
        const labelCt = cleanBox(body?.labelCt, LIMITS.labelChars);
        if (!labelCt) return bad("Not a label");
        if (labelCt.e !== m.epoch) return epochErr();
        this.sql.exec("UPDATE devices SET labelCt = ? WHERE id = ?", JSON.stringify(labelCt), me.id);
        return { status: 204, body: null };
    }

    removeDeviceOp(m, me, did, now) {
        const id = did === "me" ? me.id : did;
        if (!this.one("SELECT id FROM devices WHERE id = ?", id)) return notFound("No such device");
        const last = this.removeDevice(id);
        return { status: 204, body: null, ...(last ? { deleteSpace: true } : {}) };
    }

    /**
     * Cuts a device off at once: its row (so its token stops working), its key envelopes, its slots and its sends go.
     * The others are told to rotate the key (`rotationDue`). True when no device is left (the caller deletes the space).
     * An account's space outlives its last device (never true): the listener signs in again and finds it, and the first device
     * back rotates the key.
     */
    removeDevice(id) {
        this.sql.exec("DELETE FROM devices WHERE id = ?", id);
        this.sql.exec("DELETE FROM envelopes WHERE deviceId = ?", id);
        this.sql.exec("DELETE FROM slots WHERE name = ? OR name = ?", `now:${id}`, `queue:${id}`);
        this.sql.exec("DELETE FROM inbox WHERE toDevice = ? OR fromDevice = ?", id, id);
        const left = this.one("SELECT COUNT(*) AS n FROM devices").n;
        if (left === 0 && !this.acct()) return true;
        this.sql.exec("UPDATE meta SET rotationDue = 1 WHERE id = 1");
        this.recount();
        return false;
    }

    /**
     * Adds the other device of a completed pairing (§5.1 step 5): `{ pairId, epoch, envelope?, labelCt }`. `labelCt` is the
     * newcomer's label re-sealed by the sponsor under the current data key (sync-v1 §3.4); it replaces the pairing-time label. `epoch` is the key epoch
     * the sponsor handed the newcomer in the pairing message. If the space has rotated since, the sponsor must also send the
     * newcomer's key envelope for the current epoch (sealed to its device key: the browser's is in the slot's label, the
     * phone's in its answer); without one the answer is a retryable `409 epoch` with the current epoch, before the code is
     * used. The caller is already a member; the slot is burned by the claim. The caps are checked before the claim (so a
     * full space doesn't waste the code) and again after it. If the key changes while the code is being claimed, the claim
     * is released (the code isn't used up) and the answer is the same retryable `409 epoch`: the newcomer was never sent the
     * new key, and adding it anyway left it stuck, since the next rotation seals its key under one it never had.
     */
    async join(me, body) {
        const pairId = body?.pairId;
        const given = body?.epoch;
        if (!isPairId(pairId) || !Number.isSafeInteger(given) || given < 1) return bad("Need pairId and epoch");
        const labelCt = cleanBox(body.labelCt, LIMITS.labelChars, { minEpoch: 1 });
        if (!labelCt) return bad("Need the newcomer's labelCt under the data key");
        let envelope = null;
        if (body.envelope !== undefined) {
            envelope = cleanBox(body.envelope, LIMITS.keyChars, { pub: true });
            if (!envelope) return bad("Not a key envelope");
        }
        const pre = this.tx(() => {
            const m = this.meta();
            if (!m) return gone();
            if (given !== m.epoch && envelope?.e !== m.epoch) {
                return { status: 409, body: { error: { code: "epoch", message: "The key changed: send the new device its key" }, epoch: m.epoch } };
            }
            if (labelCt.e !== m.epoch) return { status: 409, body: { error: { code: "epoch", message: "Seal the label with the current key" }, epoch: m.epoch } };
            // The newcomer is the other side of the code: a phone sponsors a browser or a desktop, either of those a phone.
            return this.capFor(me.type === "phone" ? "web" : "phone");
        });
        if (pre) return pre;
        if (!this.claimPair) return err(503, "unavailable", "Pairing is not available");
        const r = await this.claimPair(pairId, { deviceId: me.id, tokenHash: me.tokenHash }, "join");
        if (r.status !== 200) return r;
        const add = r.body.add;
        const done = this.tx(() => {
            const m = this.meta();
            if (!m) return gone();
            if (!this.one("SELECT id FROM devices WHERE id = ?", me.id)) return revoked();
            if (this.one("SELECT id FROM devices WHERE id = ?", add.id)) return err(409, "member", "That device is already linked");
            // Rotated during the claim: neither the newcomer's key nor its label is under the current key any more.
            if (labelCt.e !== m.epoch || (given !== m.epoch && envelope?.e !== m.epoch)) return { rotated: m.epoch };
            const full = this.capFor(add.type);
            if (full) return full;
            this.insertDevice({ ...add, labelCt }, this.now());
            if (envelope && envelope.e === m.epoch) this.sql.exec("INSERT OR REPLACE INTO envelopes VALUES (?, ?, ?)", add.id, m.epoch, JSON.stringify(envelope));
            return { status: 201, body: { device: add.id, type: add.type, epoch: m.epoch } };
        });
        if (done.rotated === undefined) return done;
        if (this.releasePair) await this.releasePair(pairId);
        return { status: 409, body: { error: { code: "epoch", message: "The key changed: send the new device its key" }, epoch: done.rotated } };
    }

    /** Room for one more of `type`: one phone; four browsers and computers together. An account's space: 3 phones; 7 of the others. */
    capFor(type) {
        const account = !!this.acct();
        if (type === "phone") {
            const n = this.one("SELECT COUNT(*) AS n FROM devices WHERE type = 'phone'").n;
            if (account) return n >= LIMITS.accountPhones ? err(409, "full", `Your account has ${LIMITS.accountPhones} phones. Remove one first.`) : null;
            return n >= LIMITS.phones ? err(409, "full", "This link already has a phone. Remove it first.") : null;
        }
        const n = this.one("SELECT COUNT(*) AS n FROM devices WHERE type <> 'phone'").n;
        if (account) return n >= LIMITS.accountBrowsers ? err(409, "full", `Your account has ${LIMITS.accountBrowsers} browsers and computers. Remove one first.`) : null;
        return n >= LIMITS.browsers ? err(409, "full", "You've linked 4 browsers and computers. Remove one first.") : null;
    }

    // ---------------------------------------------------------------- keys

    /**
     * The caller's key envelope for one epoch. Envelopes are kept for every epoch the device hasn't fetched (a device several
     * rotations behind walks them in order); fetching one drops that device's older ones, but never one whose epoch still
     * seals data on the server (an old-key log or snapshot waiting for compaction), so fetching out of order loses nothing.
     */
    key(m, me, epoch) {
        const row = this.one("SELECT epoch, ct FROM envelopes WHERE deviceId = ? AND epoch = ?", me.id, epoch);
        if (!row) return err(404, "no_key", "No key for this device");
        const live = this.one(`SELECT MIN(e) AS e FROM (SELECT MIN(epoch) AS e FROM log UNION ALL SELECT MIN(epoch) FROM snapshot WHERE staged = 0)`).e;
        this.sql.exec("DELETE FROM envelopes WHERE deviceId = ? AND epoch < ?", me.id, Math.min(epoch, live ?? m.epoch));
        return ok({ epoch: row.epoch, ct: parse(row.ct) });
    }

    /**
     * Key rotation (§5.2): `{ epoch: current + 1, envelopes: { deviceId: box } for every device, labels?, config?, snapshot? }`.
     * The `now`/`queue` slots and the sends go at once (older key envelopes stay until fetched, see key()); the config comes re-encrypted in the same call.
     * A device set that changed since the rotator read it (a join, a removal, the idle sweep) is a retryable
     * `409 devices_changed` carrying the current devices and epoch.
     * The log and snapshot under the old key are replaced by a snapshot under the new key: inline here when it fits in one
     * request (`snapshot: { uptoSeq: head, parts: [env…] }`). Otherwise `compactDue` is set: new batches are refused
     * (`409 compact`) until any device uploads a snapshot of the whole log under the new key (the usual chunked upload,
     * `uptoSeq = head`), which deletes the old-key log and snapshot. Remaining devices still hold the old key, so they can
     * read what is left meanwhile; a removed device can't (no token). A space nobody opens again expires after 90 days.
     *
     * An account's space: `envelopes` also carries `acct`, the new key sealed to the account's public key (the same key
     * envelope a device gets, at place `key:acct`), and the body says which account key that was (`accountEpoch`, the
     * `account.keyEpoch` of the space's status). Without both the answer is `409 account_envelope` with the current
     * `account.keyEpoch`: a rotation the account can't open would lock every later sign-in out.
     */
    rotate(m, me, body, now) {
        const epoch = body?.epoch;
        if (!Number.isSafeInteger(epoch)) return bad("No epoch");
        if (epoch !== m.epoch + 1) return epochErr();
        const ids = this.rows("SELECT id FROM devices").map((d) => d.id);
        const env = body.envelopes;
        if (!env || typeof env !== "object" || Array.isArray(env)) return bad("No envelopes");
        // An account's space also wants the key sealed to the account (`acct`), which is no device and is checked by itself.
        const acct = this.acct();
        const forAccount = acct !== null && Object.hasOwn(env, ACCOUNT_KEY_ID);
        if (Object.keys(env).length - (forAccount ? 1 : 0) !== ids.length || !ids.every((id) => Object.hasOwn(env, id))) {
            const devices = this.rows("SELECT id, type, pub FROM devices ORDER BY addedAt, id");
            return { status: 409, body: { error: { code: "devices_changed", message: "The devices changed: seal the key for these and try again" }, epoch: m.epoch, devices,
                ...(acct ? { account: { keyEpoch: acct.keyEpoch } } : {}) } };
        }
        if (acct && (!forAccount || body.accountEpoch !== acct.keyEpoch)) {
            // Without it nobody could sign in to the new key. `accountEpoch` says which account key the rotator sealed to: a
            // device that missed "sign out everywhere" would seal to the old one.
            return { status: 409, body: { error: { code: "account_envelope", message: "Seal the key for the account too, to its current key" }, epoch: m.epoch, account: { keyEpoch: acct.keyEpoch } } };
        }
        const envelopes = [...ids, ...(acct ? [ACCOUNT_KEY_ID] : [])].map((id) => [id, cleanBox(env[id], LIMITS.keyChars, { pub: true })]);
        if (envelopes.some(([, b]) => !b || b.e !== epoch)) return bad("Not a key envelope for the new epoch");
        let labels = [];
        if (body.labels !== undefined) {
            if (!body.labels || typeof body.labels !== "object" || Array.isArray(body.labels)) return bad("Not labels");
            labels = Object.entries(body.labels).map(([id, b]) => [id, ids.includes(id) ? cleanBox(b, LIMITS.labelChars) : null]);
            // Under the new key, as a rename's are (setLabel): a label left under an older one gets its device removed next time.
            if (labels.some(([, b]) => !b || b.e !== epoch)) return bad("Not a label under the new key");
        }
        const oldConfig = this.one("SELECT serverAt FROM slots WHERE name = 'config'");
        let config = null;
        if (body.config !== undefined) {
            config = cleanEnv(body.config, LIMITS.configChars);
            if (!config || config.e !== epoch) return bad("Not a config under the new key");
        } else if (oldConfig) return bad("The config must be re-encrypted with the new key");
        let snapshot = null;
        if (body.snapshot !== undefined) {
            const s = body.snapshot;
            const parts = Array.isArray(s?.parts) ? s.parts.map((p) => cleanEnv(p, LIMITS.blobChars)) : [];
            if (s?.uptoSeq !== m.head) return err(409, "stale", "The snapshot must cover the whole log");
            if (parts.length < 1 || parts.length > LIMITS.parts || parts.some((p) => !p || p.e !== epoch)) return bad("Not a snapshot under the new key");
            snapshot = { uptoSeq: s.uptoSeq, parts };
        }

        const oldData = m.head > m.snapUpto || !!this.one("SELECT part FROM snapshot WHERE staged = 0 LIMIT 1");
        this.sql.exec("UPDATE meta SET epoch = ?, rotationDue = 0, compactDue = ? WHERE id = 1", epoch, snapshot || !oldData ? 0 : 1);
        // Older envelopes stay until their device fetches a newer one (or the last KEY_ENVELOPES_KEPT epochs, at most).
        for (const [id, b] of envelopes) this.sql.exec("INSERT OR REPLACE INTO envelopes VALUES (?, ?, ?)", id, epoch, JSON.stringify(b));
        this.sql.exec("DELETE FROM envelopes WHERE epoch <= ?", epoch - KEY_ENVELOPES_KEPT);
        for (const [id, b] of labels) this.sql.exec("UPDATE devices SET labelCt = ? WHERE id = ?", JSON.stringify(b), id);
        this.sql.exec("DELETE FROM slots WHERE name <> 'config'");
        if (config) {
            const at = Math.max(now, (oldConfig?.serverAt ?? 0) + 1);
            this.sql.exec("INSERT OR REPLACE INTO slots VALUES ('config', ?, ?, ?, ?)", me.id, epoch, at, JSON.stringify(config));
        }
        this.sql.exec("DELETE FROM inbox");
        this.sql.exec("DELETE FROM snapshot WHERE staged = 1");
        if (snapshot) {
            this.sql.exec("DELETE FROM snapshot");
            snapshot.parts.forEach((p, i) =>
                this.sql.exec("INSERT INTO snapshot VALUES (0, ?, ?, ?, ?, ?, ?)", i, snapshot.parts.length, snapshot.uptoSeq, epoch, now, JSON.stringify(p)));
            this.sql.exec("DELETE FROM log WHERE seq <= ?", snapshot.uptoSeq);
            this.sql.exec("UPDATE meta SET snapUpto = ? WHERE id = 1", snapshot.uptoSeq);
        }
        this.recount();
        return ok({ epoch });
    }

    // ---------------------------------------------------------------- log

    logAfter(m, seq) {
        if (!Number.isSafeInteger(seq) || seq < 0) return bad("Not a position");
        if (seq < m.snapUpto) return err(409, "snapshot", "Older batches were compacted: read the snapshot first");
        // Sizes first, so a page never loads more than logPageBytes of bodies into memory.
        const sizes = this.rows("SELECT seq, length(body) AS n FROM log WHERE seq > ? ORDER BY seq LIMIT ?", seq, LIMITS.logPage);
        let last = seq;
        let total = 0;
        for (const r of sizes) {
            if (total > 0 && total + r.n > LIMITS.logPageBytes) break;
            total += r.n;
            last = r.seq;
        }
        const entries = last === seq ? [] : this.rows("SELECT seq, deviceId, serverAt, body FROM log WHERE seq > ? AND seq <= ? ORDER BY seq", seq, last)
            .map((r) => ({ seq: r.seq, device: r.deviceId, serverAt: r.serverAt, env: parse(r.body) }));
        return ok({ entries, head: m.head, more: last < m.head });
    }

    logAppend(m, me, body, now) {
        const env = cleanEnv(body?.env, LIMITS.blobChars);
        if (!env) return bad("Not an envelope");
        if (env.e !== m.epoch) return epochErr();
        if (m.compactDue) return err(409, "compact", "The key changed: upload a snapshot under the new key first");
        if (m.head - m.snapUpto >= LIMITS.logBatches) return err(409, "compact", "The log is full: compact it first");
        const text = JSON.stringify(env);
        if (m.bytesUsed + text.length > LIMITS.spaceBytes) return spaceFull();
        const seq = m.head + 1;
        this.sql.exec("INSERT INTO log VALUES (?, ?, ?, ?, ?)", seq, me.id, env.e, now, text);
        this.sql.exec("UPDATE meta SET head = ?, bytesUsed = bytesUsed + ? WHERE id = 1", seq, text.length);
        return { status: 201, body: { seq, serverAt: now } };
    }

    // ---------------------------------------------------------------- snapshot (compaction)

    /**
     * One part of a snapshot covering the log up to `upto`. Parts are staged; when all `count` are in, the staged snapshot
     * replaces the old one and the log rows it covers are deleted. A new upload (another `upto`, `count` or key, or another
     * device) replaces an unfinished one.
     *
     * Another device's parts are never mixed in, even for the same `(upto, count, epoch)`: after a rotation every device
     * compacts the whole log at once, so two uploads of that shape are likely, and A0 + B1 would commit a snapshot whose
     * parts each decrypt but whose joined gzip is corrupt, after deleting the log it covered. The second uploader takes the
     * staging over instead; the first finds it incomplete and uploads again on its next run.
     */
    snapshotPut(m, me, { upto, part, count }, body, now) {
        const env = cleanEnv(body?.env, LIMITS.blobChars);
        if (!env) return bad("Not an envelope");
        if (!(count >= 1 && count <= LIMITS.parts) || !(part >= 0 && part < count)) return bad("Bad part");
        if (env.e !== m.epoch) return epochErr();
        if (upto > m.head) return bad("Past the end of the log");
        if (upto < m.snapUpto) return err(409, "stale", "A newer snapshot exists");
        if (m.compactDue && upto !== m.head) return err(409, "stale", "After a key change the snapshot must cover the whole log");
        this.sql.exec(STAGED_BY_TABLE);
        if (this.one("SELECT deviceId FROM stagedBy WHERE id = 1")?.deviceId !== me.id) {
            this.sql.exec("DELETE FROM snapshot WHERE staged = 1");
            this.sql.exec("INSERT OR REPLACE INTO stagedBy VALUES (1, ?)", me.id);
        }
        this.sql.exec("DELETE FROM snapshot WHERE staged = 1 AND (uptoSeq <> ? OR count <> ? OR epoch <> ?)", upto, count, env.e);
        this.sql.exec("INSERT OR REPLACE INTO snapshot VALUES (1, ?, ?, ?, ?, ?, ?)", part, count, upto, env.e, now, JSON.stringify(env));
        const have = this.one("SELECT COUNT(*) AS n FROM snapshot WHERE staged = 1").n;
        if (have < count) return ok({ complete: false });
        this.sql.exec("DELETE FROM snapshot WHERE staged = 0");
        this.sql.exec("UPDATE snapshot SET staged = 0 WHERE staged = 1");
        this.sql.exec("DELETE FROM log WHERE seq <= ?", upto);
        this.sql.exec("UPDATE meta SET snapUpto = ?, compactDue = 0 WHERE id = 1", upto);
        this.recount();
        return ok({ complete: true });
    }

    snapshotGet(part) {
        const r = this.one("SELECT part, count, uptoSeq, epoch, body FROM snapshot WHERE staged = 0 AND part = ?", part);
        return r ? ok({ uptoSeq: r.uptoSeq, part: r.part, count: r.count, epoch: r.epoch, env: parse(r.body) }) : notFound("No snapshot part");
    }

    // ---------------------------------------------------------------- slots

    /** Writes one of the caller's own slots; `serverAt` strictly increases per slot (it is the config's version too). */
    slotPut(m, me, name, body, maxChars, now) {
        const env = cleanEnv(body?.env, maxChars);
        if (!env) return bad("Not an envelope");
        if (env.e !== m.epoch) return epochErr();
        const text = JSON.stringify(env);
        const old = this.one("SELECT serverAt, length(body) AS n FROM slots WHERE name = ?", name);
        if (m.bytesUsed - (old?.n ?? 0) + text.length > LIMITS.spaceBytes) return spaceFull();
        const at = Math.max(now, (old?.serverAt ?? 0) + 1);
        this.sql.exec("INSERT OR REPLACE INTO slots VALUES (?, ?, ?, ?, ?)", name, me.id, env.e, at, text);
        this.sql.exec("UPDATE meta SET bytesUsed = bytesUsed + ? WHERE id = 1", text.length - (old?.n ?? 0));
        return ok({ serverAt: at });
    }

    slotGet(name, now, expires) {
        const r = this.one("SELECT deviceId, serverAt, body FROM slots WHERE name = ?", name);
        if (!r || (expires && now - r.serverAt > SLOT_MS)) return name === "config" ? { status: 204, body: null } : notFound("Nothing published");
        return ok({ device: r.deviceId, serverAt: r.serverAt, env: parse(r.body) });
    }

    nowGet(now) {
        const slots = this.rows("SELECT deviceId, serverAt, body FROM slots WHERE name LIKE 'now:%' AND serverAt >= ? ORDER BY serverAt DESC", now - SLOT_MS)
            .map((r) => ({ device: r.deviceId, serverAt: r.serverAt, env: parse(r.body) }));
        return ok({ slots, serverTime: now });
    }

    /** The shared mirror config, last writer wins: `If-Match: <serverAt>` of the version the writer read (none or 0 = there was none). */
    configPut(m, me, body, ifMatch, now) {
        const cur = this.one("SELECT serverAt FROM slots WHERE name = 'config'");
        const expect = ifMatch == null ? null : String(ifMatch).trim().replace(/^"(.*)"$/, "$1");
        const matches = cur ? expect === String(cur.serverAt) : expect === null || expect === "0";
        if (!matches) return err(412, "changed", "The config changed: read it and merge", { "X-Stash-Config-At": String(cur?.serverAt ?? 0) });
        return this.slotPut(m, me, "config", body, LIMITS.configChars, now);
    }

    // ---------------------------------------------------------------- one-off sends

    /**
     * Drops the sends that no longer count: an unfinished one with no new part for SEND_STALL_MS, and any past its 7 days
     * (readers already hide those). Run before the receiver's inbox is counted and when it lists, so an abandoned upload holds
     * it at `inbox_full` for an hour, not a week; the alarm sweeps the rest. A sender that comes back under the same `sendId`
     * starts a new send (sync-v1 §5.5). True when something went; the caller recounts.
     */
    dropStaleSends(now) {
        const stale = `SELECT sendId FROM inbox GROUP BY sendId
            HAVING (COUNT(*) < MAX(count) AND MAX(serverAt) < ?) OR MIN(serverAt) < ?`;
        if (!this.one(`${stale} LIMIT 1`, now - SEND_STALL_MS, now - SEND_MS)) return false;
        this.sql.exec(`DELETE FROM inbox WHERE sendId IN (${stale})`, now - SEND_STALL_MS, now - SEND_MS);
        return true;
    }

    inboxPut(m, me, { to, sendId, part, count }, body, now) {
        const env = cleanEnv(body?.env, LIMITS.blobChars);
        if (!env) return bad("Not an envelope");
        if (!(count >= 1 && count <= LIMITS.parts) || !(part >= 0 && part < count)) return bad("Bad part");
        if (to === me.id) return bad("Not to yourself");
        if (!this.one("SELECT id FROM devices WHERE id = ?", to)) return notFound("No such device");
        if (env.e !== m.epoch) return epochErr();
        if (this.dropStaleSends(now)) {
            this.recount();
            m = this.meta();
        }
        const first = this.one("SELECT toDevice, fromDevice, count FROM inbox WHERE sendId = ? LIMIT 1", sendId);
        if (first && (first.toDevice !== to || first.fromDevice !== me.id || first.count !== count)) return err(409, "exists", "Another send has this id");
        if (!first) {
            const pending = this.one("SELECT COUNT(DISTINCT sendId) AS n FROM inbox WHERE toDevice = ?", to).n;
            if (pending >= LIMITS.sendsPerDevice) return err(409, "inbox_full", "That device has too many sends waiting");
        }
        const text = JSON.stringify(env);
        const old = this.one("SELECT length(body) AS n FROM inbox WHERE sendId = ? AND part = ?", sendId, part);
        if (m.bytesUsed - (old?.n ?? 0) + text.length > LIMITS.spaceBytes) return err(413, "space_full", "Too big to send. Save it as a file instead.");
        this.sql.exec("INSERT OR REPLACE INTO inbox VALUES (?, ?, ?, ?, ?, ?, ?, ?)", sendId, to, me.id, part, count, env.e, now, text);
        this.sql.exec("UPDATE meta SET bytesUsed = bytesUsed + ? WHERE id = 1", text.length - (old?.n ?? 0));
        const have = this.one("SELECT COUNT(*) AS n FROM inbox WHERE sendId = ?", sendId).n;
        return ok({ complete: have === count });
    }

    /** Complete sends addressed to the caller, newest first. */
    inboxList(me, now) {
        if (this.dropStaleSends(now)) this.recount();
        const sends = this.rows(
            `SELECT sendId, fromDevice, count, MIN(serverAt) AS serverAt, SUM(length(body)) AS bytes, COUNT(*) AS n FROM inbox
             WHERE toDevice = ? GROUP BY sendId HAVING n = count AND MIN(serverAt) >= ? ORDER BY serverAt DESC`, me.id, now - SEND_MS)
            .map((r) => ({ sendId: r.sendId, from: r.fromDevice, count: r.count, bytes: r.bytes, serverAt: r.serverAt }));
        return ok({ sends });
    }

    inboxGet(me, { sendId, part }, now) {
        const parts = this.rows("SELECT part, count, fromDevice, serverAt, epoch, body FROM inbox WHERE sendId = ? AND toDevice = ? ORDER BY part", sendId, me.id);
        const complete = parts.length > 0 && parts.length === parts[0].count && Math.min(...parts.map((p) => p.serverAt)) >= now - SEND_MS;
        const r = complete && parts.find((p) => p.part === part);
        if (!r) return notFound("No such send");
        return ok({ sendId, part: r.part, count: r.count, from: r.fromDevice, serverAt: r.serverAt, env: parse(r.body) });
    }

    /** The receiver (done with it) or the sender (taking it back). */
    inboxDelete(me, sendId) {
        const r = this.one("SELECT sendId FROM inbox WHERE sendId = ? AND (toDevice = ? OR fromDevice = ?) LIMIT 1", sendId, me.id, me.id);
        if (!r) return notFound("No such send");
        this.sql.exec("DELETE FROM inbox WHERE sendId = ?", sendId);
        this.recount();
        return { status: 204, body: null };
    }

    // ---------------------------------------------------------------- playlist covers (sync-v1 "Playlist covers")

    /**
     * Every stored cover, oldest first, with the totals and the server's time. Clients don't sweep by it today (they delete the
     * covers they learn are dead, sync-v1 §12.6); it is there for a space's totals and a later full sweep.
     */
    coverList(now) {
        this.sql.exec(COVERS_TABLE);
        const covers = this.rows("SELECT cid, size, uploadedAt FROM covers ORDER BY uploadedAt, cid");
        return ok({ covers, count: covers.length, bytes: covers.reduce((n, c) => n + c.size, 0), serverTime: now });
    }

    /**
     * Stores a sealed cover under its id, once: the same envelope again answers as the first time (a retried upload); another
     * one under a taken id is `409 exists` (an uploader that sealed the same picture again under its own id knows it landed;
     * else it mints a new id). Past 300 covers or 24 MiB: `413 covers_full`.
     */
    coverPut(cid, body, now) {
        const env = cleanCover(body?.env);
        if (!env) return bad("Not a sealed cover");
        this.sql.exec(COVERS_TABLE);
        const text = JSON.stringify(env);
        const old = this.one("SELECT size, uploadedAt, body FROM covers WHERE cid = ?", cid);
        if (old) return old.body === text ? ok({ cid, size: old.size, uploadedAt: old.uploadedAt }) : err(409, "exists", "That cover id is taken");
        const t = this.one("SELECT COUNT(*) AS n, IFNULL(SUM(size), 0) AS bytes FROM covers");
        if (t.n >= LIMITS.covers || t.bytes + text.length > LIMITS.coverBytes) return err(413, "covers_full", "This link holds too many covers");
        this.sql.exec("INSERT INTO covers VALUES (?, ?, ?, ?)", cid, text.length, now, text);
        return { status: 201, body: { cid, size: text.length, uploadedAt: now } };
    }

    coverGet(cid) {
        this.sql.exec(COVERS_TABLE);
        const r = this.one("SELECT uploadedAt, body FROM covers WHERE cid = ?", cid);
        return r ? ok({ cid, uploadedAt: r.uploadedAt, env: parse(r.body) }) : notFound("No such cover");
    }

    /** Any member may delete any cover (one a newer record replaced, or whose playlist was deleted); one that isn't there is fine too. */
    coverDelete(cid) {
        this.sql.exec(COVERS_TABLE);
        this.sql.exec("DELETE FROM covers WHERE cid = ?", cid);
        return { status: 204, body: null };
    }

    // ---------------------------------------------------------------- retention (spec §6.5)

    /**
     * The alarm's work: devices idle for 90 days go (the space with them, when none is left), old slots, old or abandoned
     * sends and abandoned snapshot uploads go. True when the whole space should be deleted.
     */
    retain() {
        const now = this.now();
        return this.tx(() => {
            if (!this.meta()) return false;
            for (const d of this.rows("SELECT id FROM devices WHERE lastSeenAt < ?", now - IDLE_MS)) this.removeDevice(d.id);
            // An account's space stays when its last device went idle: its account deletes it, at its own expiry.
            if (this.one("SELECT COUNT(*) AS n FROM devices").n === 0 && !this.acct()) return true;
            this.sql.exec("DELETE FROM slots WHERE name <> 'config' AND serverAt < ?", now - SLOT_MS);
            this.dropStaleSends(now);
            this.sql.exec("DELETE FROM snapshot WHERE staged = 1 AND serverAt < ?", now - STAGING_KEEP_MS);
            this.recount();
            return false;
        });
    }

    /** Recomputes the stored total after deletes (appends and slot writes keep it up to date as they go). */
    recount() {
        const n = this.one(`SELECT
            (SELECT IFNULL(SUM(length(body)), 0) FROM log) +
            (SELECT IFNULL(SUM(length(body)), 0) FROM snapshot WHERE staged = 0) +
            (SELECT IFNULL(SUM(length(body)), 0) FROM slots) +
            (SELECT IFNULL(SUM(length(body)), 0) FROM inbox) AS n`).n;
        this.sql.exec("UPDATE meta SET bytesUsed = ? WHERE id = 1", n);
    }
}
