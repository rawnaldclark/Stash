/**
 * Account: one Durable Object per Stash name (`idFromName(name)`, only ever a name src/validate.js accepted), a thin shell
 * around src/account.js as PairSlot is around pair.js. Two storage values: `a`, the account (or the tombstone that holds a
 * deleted name), and `f`, the wrong guesses still counted per network. An object per name gives uniqueness, per-name guessing
 * limits and self-expiry with no table of every account that could be listed or leaked in one piece (design §8).
 *
 * The alarm deletes the account, and its space, 122 days after it was last seen; it also ends a deleted name's 30-day hold
 * (deleting that account's space first, should it still be there), and clears the guesses counted for a name that has no
 * account. The object holds no timers or promises between requests.
 */
import {
    changePassword, changeRecovery, claimTicket, createAccount, expireAccount, holdOver, isLive, loginAccount, nextAlarm, ownsSpace,
    pruneFails, releaseTicket, removeAccount, resetAccount, seenAccount, setRecord, startAccount, viewAccount,
} from "./account.js";
import { rpc, serveRpc } from "./http.js";

/** An expiry that couldn't reach the account's space is tried again this much later. */
export const EXPIRY_RETRY_MS = 3_600_000;

/** What the Worker and a space's object may call (src/http.js rpc). */
const METHODS = ["start", "create", "login", "claim", "release", "password", "recovery", "reset", "record", "view", "remove", "seen", "owns", "wipe"];

export class Account {
    constructor(ctx, env, opts = {}) {
        this.ctx = ctx;
        this.env = env;
        this.now = opts.now ?? (() => Date.now());
    }

    fetch(request) {
        return serveRpc(request, this, METHODS);
    }

    async account() {
        return (await this.ctx.storage.get("a")) ?? null;
    }

    async fails() {
        return (await this.ctx.storage.get("f")) ?? {};
    }

    /**
     * Runs one pure operation on what is stored, stores what it changed (`state`, `fails`), sets the alarm for what is now
     * stored, and answers the rest. Both values are read once and only a changed one is written, the same for every name: a
     * wrong guess reads both, writes the guesses and sets the alarm, whether or not the name has an account.
     */
    async run(op) {
        const a = await this.account();
        const f = await this.fails();
        const r = op(a, f, this.now());
        const { state, fails, ...rest } = r;
        if ("state" in r) await this.ctx.storage.put("a", state);
        if ("fails" in r) await this.ctx.storage.put("f", fails);
        if ("state" in r || "fails" in r) {
            const next = nextAlarm("state" in r ? state : a, "fails" in r ? fails : f, this.now());
            if (next !== null) await this.ctx.storage.setAlarm(next);
        }
        return { ...rest, body: rest.body ?? null };
    }

    start(arg) {
        return this.run((a) => startAccount(a, arg));
    }

    create({ fields }) {
        return this.run((a, _f, now) => createAccount(a, fields, now));
    }

    login(arg) {
        return this.run((a, f, now) => loginAccount(a, f, arg, now));
    }

    claim(arg) {
        return this.run((a, _f, now) => claimTicket(a, arg, now));
    }

    release(arg) {
        return this.run((a, _f, now) => releaseTicket(a, arg, now));
    }

    password(arg) {
        return this.run((a, _f, now) => changePassword(a, arg, now));
    }

    recovery(arg) {
        return this.run((a) => changeRecovery(a, arg));
    }

    reset(arg) {
        return this.run((a, _f, now) => resetAccount(a, arg, now));
    }

    record(arg) {
        return this.run((a, _f, now) => setRecord(a, arg, now));
    }

    view(arg) {
        return this.run((a) => viewAccount(a, arg));
    }

    remove(arg) {
        return this.run((a, f, now) => removeAccount(a, f, arg, now));
    }

    seen(arg) {
        return this.run((a, _f, now) => seenAccount(a, arg, now));
    }

    owns(arg) {
        return this.run((a) => ownsSpace(a, arg));
    }

    /**
     * Admin wipe. A deleted name's tombstone goes freely. A live account only goes with { force: true }: its space (the
     * synced library, every device's token) is dissolved first, and if that can't be reached nothing is deleted.
     */
    async wipe({ force } = {}) {
        const a = await this.account();
        if (isLive(a) && force !== true) return { status: 409, body: null };
        if (a?.spaceId) {
            // Must run before the record goes: `dissolve` only obeys a space that still names this account.
            await rpc(this.env.SPACES.get(this.env.SPACES.idFromName(a.spaceId)), "dissolve", { name: a.name });
        }
        console.log("account wiped", a?.name ?? "(none)", isLive(a) ? "live" : "tombstone");
        await this.ctx.storage.deleteAlarm();
        await this.ctx.storage.deleteAll();
        return { status: 204, body: null };
    }

    /**
     * Expiry, the end of a hold, and old guesses. An expired account's space is deleted first, and so is a deleted one's
     * that is somehow still there when its hold ends: if the space can't be reached
     * nothing is deleted, the account stays whole, and the alarm is set again for an hour later (by hand: the runtime's own
     * retries of a failed alarm end after a few tries, and an account must not outlive its expiry for good).
     */
    async alarm() {
        const now = this.now();
        let a = await this.account();
        const e = expireAccount(a, now);
        if (e.expired) {
            try {
                await rpc(this.env.SPACES.get(this.env.SPACES.idFromName(e.spaceId)), "dissolve", { name: a.name });
            } catch (err) {
                console.error(err);
                await this.ctx.storage.setAlarm(now + EXPIRY_RETRY_MS);
                return;
            }
            a = e.state;
        }
        if (holdOver(a, now)) {
            // The deleted account's space goes before its name is let go. It went at the deletion, or the space's daily check
            // took it ("deleted"); this catches one whose deletion never arrived. Once the name is free that check answers
            // "no" and only takes the mark off, so the other devices would stay in a deleted account's space. `dissolve` obeys
            // only a space that still names this account, and answers the same for one that is gone.
            try {
                await rpc(this.env.SPACES.get(this.env.SPACES.idFromName(a.spaceId)), "dissolve", { name: a.name });
            } catch (err) {
                console.error(err);
                await this.ctx.storage.setAlarm(now + EXPIRY_RETRY_MS);
                return;
            }
            a = null;
        }
        const f = pruneFails(await this.fails(), now);
        const next = nextAlarm(a, f, now);
        if (next === null) {
            await this.ctx.storage.deleteAlarm();
            await this.ctx.storage.deleteAll();
            return;
        }
        if (a) await this.ctx.storage.put("a", a);
        else await this.ctx.storage.delete("a");
        await this.ctx.storage.put("f", f);
        await this.ctx.storage.setAlarm(next);
    }
}
