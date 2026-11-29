/**
 * Account: one Durable Object per Stash name (`idFromName(name)`, only ever a name src/validate.js accepted), a thin shell
 * around src/account.js as PairSlot is around pair.js. Two storage values: `a`, the account (or the tombstone that holds a
 * deleted name), and `f`, the wrong guesses still counted per network. An object per name gives uniqueness, per-name guessing
 * limits and self-expiry with no table of every account that could be listed or leaked in one piece (design §8).
 *
 * The alarm deletes the account, and its space, 122 days after it was last seen; it also ends a deleted name's 30-day hold,
 * and clears the guesses counted for a name that has no account. The object holds no timers or promises between requests.
 */
import {
    changePassword, changeRecovery, claimTicket, createAccount, expireAccount, holdOver, loginAccount, nextAlarm, ownsSpace,
    pruneFails, releaseTicket, removeAccount, resetAccount, seenAccount, setRecord, startAccount, viewAccount,
} from "./account.js";
import { rpc, serveRpc } from "./http.js";

/** What the Worker and a space's object may call (src/http.js rpc). */
const METHODS = ["start", "create", "login", "claim", "release", "password", "recovery", "reset", "record", "view", "remove", "seen", "owns"];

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
     * Stores what a result changed (`state`, `fails`), sets the alarm for what is now stored, and answers the rest. Only the
     * changed value is written: a wrong guess writes the guesses and nothing else, whether or not the name has an account.
     */
    async commit(r, cur = {}) {
        const { state, fails, ...rest } = r;
        if ("state" in r) await this.ctx.storage.put("a", state);
        if ("fails" in r) await this.ctx.storage.put("f", fails);
        if ("state" in r || "fails" in r) {
            const next = nextAlarm("state" in r ? state : cur.a ?? (await this.account()), "fails" in r ? fails : cur.f ?? (await this.fails()), this.now());
            if (next !== null) await this.ctx.storage.setAlarm(next);
        }
        return { ...rest, body: rest.body ?? null };
    }

    async start(arg) {
        return this.commit(startAccount(await this.account(), arg));
    }

    async create({ fields }) {
        return this.commit(createAccount(await this.account(), fields, this.now()));
    }

    async login(arg) {
        const a = await this.account();
        const f = await this.fails();
        return this.commit(loginAccount(a, f, arg, this.now()), { a, f });
    }

    async claim(arg) {
        return this.commit(claimTicket(await this.account(), arg, this.now()));
    }

    async release(arg) {
        return this.commit(releaseTicket(await this.account(), arg, this.now()));
    }

    async password(arg) {
        return this.commit(changePassword(await this.account(), arg, this.now()));
    }

    async recovery(arg) {
        return this.commit(changeRecovery(await this.account(), arg));
    }

    async reset(arg) {
        return this.commit(resetAccount(await this.account(), arg, this.now()));
    }

    async record(arg) {
        return this.commit(setRecord(await this.account(), arg, this.now()));
    }

    async view(arg) {
        return this.commit(viewAccount(await this.account(), arg));
    }

    async remove(arg) {
        const a = await this.account();
        const f = await this.fails();
        return this.commit(removeAccount(a, f, arg, this.now()), { a, f });
    }

    async seen(arg) {
        return this.commit(seenAccount(await this.account(), arg, this.now()));
    }

    async owns(arg) {
        return this.commit(ownsSpace(await this.account(), arg));
    }

    /**
     * Expiry, the end of a hold, and old guesses. An expired account's space is deleted first: if the space can't be reached
     * this throws, the account stays whole and the runtime runs the alarm again.
     */
    async alarm() {
        const now = this.now();
        let a = await this.account();
        const e = expireAccount(a, now);
        if (e.expired) {
            await rpc(this.env.SPACES.get(this.env.SPACES.idFromName(e.spaceId)), "dissolve", { name: a.name });
            a = e.state;
        }
        if (holdOver(a, now)) a = null;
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
