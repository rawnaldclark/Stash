/**
 * SyncSpace: one SQLite Durable Object per sync space (`idFromName(spaceId)`), a thin shell around src/space.js
 * (as ListenRoom is around room.js). It holds no timers, promises or fetches between requests, so an idle space
 * hibernates and costs nothing (spec §6.6); retention runs on the alarm. The Worker calls it through rpc() (src/http.js).
 *
 * Live control (spec §6.7, src/live.js) uses the WebSocket Hibernation API: sockets are accepted with
 * `ctx.acceptWebSocket`, `ping` is answered by the runtime without waking the object, and an object holding only idle
 * sockets is evicted from memory like any other (it costs no duration).
 *
 * A space that belongs to an account (plan 2026-11-28 A1) talks to that account's object (src/account-object.js): it tells it,
 * at most hourly, that a device was seen; it has it redeem a sign-in's join ticket; and once a day it asks whether the account
 * still exists. The account's object deletes the space when the account expires (`dissolve`).
 */
import { RETENTION_EVERY_MS, Space } from "./space.js";
import { rpc, serveRpc } from "./http.js";
import { isAccountName } from "./validate.js";
import { CLOSE, Live } from "./live.js";

export class SyncSpace {
    /**
     * @param {object} ctx  the Durable Object state
     * @param {object} env  the Worker's bindings
     * @param {{ now?: () => number, pair?: () => [object, object], upgraded?: (client: object) => Response }} opts
     *        test seams: the clock, and how a WebSocket pair and the 101 answer are made (Node has neither).
     */
    constructor(ctx, env, opts = {}) {
        this.ctx = ctx;
        this.env = env;
        this.now = opts.now ?? (() => Date.now());
        this.space = new Space({
            sql: ctx.storage.sql,
            transaction: (fn) => ctx.storage.transactionSync(fn),
            now: this.now,
            claimPair: (pairId, caller, mode) => rpc(env.PAIRS.get(env.PAIRS.idFromName(pairId)), "claim", { caller, mode }),
            releasePair: (pairId) => rpc(env.PAIRS.get(env.PAIRS.idFromName(pairId)), "release"),
            ticket: env.ACCOUNTS ? (name, method, arg) => rpc(this.account(name), method, arg) : undefined,
        });
        this.live = new Live({
            ctx,
            space: this.space,
            now: this.now,
            pair: opts.pair ?? (() => Object.values(new WebSocketPair())),
            upgraded: opts.upgraded ?? ((client) => new Response(null, { status: 101, webSocket: client })),
            wipe: () => this.wipe(),
        });
        // Keep-alive pings are answered at the edge without waking the object (and without billing a message).
        if (typeof WebSocketRequestResponsePair === "function") ctx.setWebSocketAutoResponse?.(new WebSocketRequestResponsePair("ping", "pong"));
    }

    /** The object of the account `name`. The name is this space's own stored one; it is checked again all the same. */
    account(name) {
        if (!isAccountName(name)) throw new Error("not an account name");
        return this.env.ACCOUNTS.get(this.env.ACCOUNTS.idFromName(name));
    }

    /** The Worker's calls (src/http.js rpc), the account object's `dissolve`, and the live socket's upgrade. */
    fetch(request) {
        if (new URL(request.url).pathname === "/ws") return this.live.accept(request);
        return serveRpc(request, this, ["create", "call", "createForAccount", "joinByTicket", "accountKey", "dissolve", "detach"]);
    }

    /** A new space from a claimed pairing; arms the retention alarm. */
    async create(args) {
        const r = this.space.create(args);
        if (r.status === 201) await this.ctx.storage.setAlarm(this.now() + RETENTION_EVERY_MS);
        return r;
    }

    /** A new space for a new account (see Space.createForAccount); arms the retention alarm. */
    async createForAccount(args) {
        const r = this.space.createForAccount(args);
        if (r.status === 201) await this.ctx.storage.setAlarm(this.now() + RETENTION_EVERY_MS);
        return r;
    }

    /** A signed-in device adds itself with its ticket (see Space.joinByTicket). */
    joinByTicket(args) {
        return this.space.joinByTicket(args);
    }

    /** What a sign-in hands a new device (see Space.accountKey). */
    accountKey(args) {
        return this.space.accountKey(args);
    }

    /**
     * The account `name` is gone (deleted by its owner, expired, or never made because the name was taken): its space goes
     * with it. Only the space of that account obeys, so a wrong name deletes nothing.
     */
    async dissolve({ name }) {
        if (this.space.isAccount(name)) await this.wipe();
        return { status: 204, body: null };
    }

    /** The account `name` was never made (the name was taken): a space that existed before goes on without one. */
    async detach({ name }) {
        if (this.space.dropAccount(name)) await this.wipe();
        return { status: 204, body: null };
    }

    /** Every member request (see Space.call). */
    async call(req) {
        const r = await this.space.call(req);
        if (r.deleteSpace) {
            await this.wipe();
            const { deleteSpace: _, ...rest } = r;
            return rest;
        }
        await this.tellAccount();
        // A removed device's live socket goes with its token; a new key is announced to the sockets still open.
        if ((req.op === "removeDevice" && r.status === 204) || (req.op === "accountReset" && r.status === 200)) this.live.sweepMembers();
        if (req.op === "rotate" && r.status === 200) this.live.epochChanged(r.body.epoch);
        // The log grew: the other devices' open sockets are told, so their mirrors run now.
        if (req.op === "logAppend" && r.status === 201) this.live.changed(req.caller?.deviceId, r.body.seq);
        // Self-heal: a space whose alarm was lost gets it back when a device opens it.
        if (req.op === "get" && r.status === 200 && (await this.ctx.storage.getAlarm()) === null) {
            await this.ctx.storage.setAlarm(this.now() + RETENTION_EVERY_MS);
        }
        return r;
    }

    /**
     * Tells the account that a device was seen, when the last call found that due (at most hourly). The member's own request
     * never fails for it: an account that can't be reached now hears it within the hour, and has 122 days to.
     */
    async tellAccount() {
        const tell = this.space.takeTell();
        if (!tell || !this.env.ACCOUNTS) return;
        try {
            await rpc(this.account(tell.name), "seen", { spaceId: tell.spaceId });
        } catch (e) {
            console.error(e);
        }
    }

    async alarm() {
        if (this.space.retain()) return this.wipe();
        if (await this.orphaned()) return this.wipe();
        this.live.sweepMembers(); // a device the idle rule removed
        if (this.space.meta()) await this.ctx.storage.setAlarm(this.now() + RETENTION_EVERY_MS);
    }

    /**
     * An account's space asks its account, once a day, whether it still exists. True when the space should be deleted: the
     * account was deleted or expired and the space's own deletion never arrived, or no account names this space (a sign-up
     * that stopped half way) and no device is left. A space with devices and no account behind it goes on as a plain link.
     * An account that can't be asked changes nothing: tomorrow asks again.
     */
    async orphaned() {
        const ask = this.space.accountToCheck();
        if (!ask || !this.env.ACCOUNTS) return false;
        let owns;
        try {
            owns = (await rpc(this.account(ask.name), "owns", { spaceId: ask.spaceId })).body?.owns;
        } catch (e) {
            console.error(e);
            return false;
        }
        if (owns === "deleted") return true;
        return owns === "no" ? this.space.dropAccount(ask.name) : false;
    }

    /** Unlink everything: every table and the alarm go, and every live socket is closed. */
    async wipe() {
        this.live.closeAll(CLOSE.revoked, "revoked");
        await this.ctx.storage.deleteAlarm();
        await this.ctx.storage.deleteAll();
    }

    // ---------------------------------------------------------------- the Hibernation API's handlers

    async webSocketMessage(ws, data) {
        await this.live.message(ws, data);
        await this.tellAccount(); // a hello is a device seen
    }

    webSocketClose(ws, code, reason) {
        this.live.closed(ws, code === 1005 || code === 1006 ? 1000 : code, reason);
    }

    webSocketError(ws) {
        this.live.closed(ws, 1011, "error");
    }
}
