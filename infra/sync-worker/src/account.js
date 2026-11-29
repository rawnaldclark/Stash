/**
 * One Stash account (plan 2026-11-28 A1; design 2026-11-28 §4): a name and a password that let any device find and open the
 * listener's space. Pure: every function takes the stored account (or null), sometimes the failed guesses, the request and
 * the time, and returns `{ status, body?, state?, fails? }`, where `state` is the account to store when it changed and `fails`
 * the guesses to store when they did. src/account-object.js keeps both in storage and runs the alarm.
 *
 * What the server holds, and all it holds: the name, the Argon2id parameters and salt, the SHA-256 of the password proof and of
 * the recovery proof, the account's private key sealed twice on the device (the two vaults), its public key, the id of its
 * space, the listening choice and a few times. It never sees the password, the keys the device derives from it, the recovery
 * code or the private key, and what it does hold opens nothing by itself.
 *
 * A stored record is either an account or, after it was deleted, a tombstone that only holds the name for 30 days. A name that
 * was never taken has no record: asking about it, or guessing at it, is answered exactly as for a real one.
 */
import { err, ok, sameText } from "./http.js";

const DAY_MS = 86_400_000;

/** An account with no sign-in and no device seen for this long is deleted, with its space (design D10: 4 months). */
export const ACCOUNT_IDLE_DAYS = 122;
export const ACCOUNT_IDLE_MS = ACCOUNT_IDLE_DAYS * DAY_MS;
/** A deleted account's name can't be taken again for this long. */
export const NAME_HOLD_DAYS = 30;
export const NAME_HOLD_MS = NAME_HOLD_DAYS * DAY_MS;
/** A join ticket works once, for the device it names, within this time of the sign-in that made it. */
export const TICKET_MS = 5 * 60_000;
/** Tickets kept per account: one per device that signed in and hasn't joined yet. */
export const TICKETS_KEPT = 8;
/** `lastSeenAt` moves at most this often. */
export const SEEN_WRITE_MS = 3_600_000;

/**
 * Guessing limits, per name and network: `free` wrong tries, each within `windowMs` of the one before, then a wait that
 * doubles from `waitMs` to `maxWaitMs`. A network that stays quiet for `windowMs` after its last try (or its last wait) starts
 * over. Kept per network, so a stranger guessing at a name never makes its owner wait.
 */
export const GUESSES = {
    free: 5,
    windowMs: 15 * 60_000,
    waitMs: 60_000,
    maxWaitMs: 3_600_000,
    /** Networks remembered per name; past this the one quiet the longest is forgotten. */
    networks: 256,
};

/** What a device is told to run for a name that doesn't exist, and what a new account uses (the salt is the account's own). */
export const KDF_DEFAULT = { alg: "argon2id", m: 65536, t: 3, p: 1 };

/** What a proof is compared with when there is no account: the compare runs all the same, and can't succeed. */
const NO_HASH = "A".repeat(43);

const denied = () => err(401, "denied", "That name and password don't match");
const taken = () => err(409, "taken", "That name is taken");
const noAccount = () => err(404, "no_account", "This link has no account");
const badTicket = () => err(401, "denied", "Sign in again");

/** An account, as opposed to nothing or the tombstone of a deleted one. */
export const isLive = (a) => !!a && a.heldUntil === undefined;
/** The account of `spaceId`, as a member device of that space names it. */
const mine = (a, spaceId) => isLive(a) && a.spaceId === spaceId;
const moved = (a, now) => (now - a.lastSeenAt >= SEEN_WRITE_MS ? now : a.lastSeenAt);
const tombstone = (a, now) => ({ v: 1, name: a.name, deletedAt: now, heldUntil: now + NAME_HOLD_MS, spaceId: a.spaceId });
const summary = (a) => ({ name: a.name, spaceId: a.spaceId, keyEpoch: a.keyEpoch, createdAt: a.createdAt, expiresAt: a.lastSeenAt + ACCOUNT_IDLE_MS });

// ---------------------------------------------------------------- guessing limits

/** When a network's count last mattered: its last wrong try, or the end of its wait. */
const quietSince = (f) => Math.max(f.at, f.until);

/** The guesses still counted at `now`: `{ [network]: { n, at, until } }`. */
export function pruneFails(fails, now) {
    const kept = {};
    for (const [net, f] of Object.entries(fails ?? {})) {
        if (now - quietSince(f) <= GUESSES.windowMs) kept[net] = f;
    }
    return kept;
}

/** One more wrong try from `net`. The fifth starts the first wait; each one after doubles it, up to an hour. */
function addFail(kept, net, now) {
    const n = (Object.hasOwn(kept, net) ? kept[net].n : 0) + 1;
    const over = n - GUESSES.free;
    const until = over < 0 ? 0 : now + Math.min(GUESSES.maxWaitMs, GUESSES.waitMs * 2 ** Math.min(over, 16));
    const next = { ...kept, [net]: { n, at: now, until } };
    const nets = Object.keys(next);
    if (nets.length > GUESSES.networks) {
        // Never this network's own entry: a flood from many networks can't erase the count of the one being counted.
        const oldest = nets.filter((k) => k !== net).sort((x, y) => quietSince(next[x]) - quietSince(next[y]))[0];
        delete next[oldest];
    }
    return next;
}

/**
 * One try at a proof from `net`: `{ fails? }` when it is right (the guesses to store, when this network had any counted),
 * `{ refused, fails? }` when the network must wait (nothing is
 * compared then, so waiting can't be skipped by being right) or the proof is wrong. `stored` is the hash on record, or null
 * when there is none (no such account, or no recovery code): the same compare runs against a hash nothing matches, so a name
 * that doesn't exist costs the same and answers the same as a wrong password.
 */
function tryProof(fails, net, given, stored, now) {
    const kept = pruneFails(fails, now);
    const f = Object.hasOwn(kept, net) ? kept[net] : null;
    if (f && now < f.until) {
        const s = Math.ceil((f.until - now) / 1000);
        return { refused: { status: 429, body: { error: { code: "wait", message: "Too many tries. Wait, then try again." }, retryAfter: s }, headers: { "Retry-After": String(s) } } };
    }
    const same = sameText(given, stored ?? NO_HASH);
    if (same && stored != null) {
        if (!f) return {};
        const { [net]: _, ...rest } = kept;
        return { fails: rest };
    }
    return { refused: denied(), fails: addFail(kept, net, now) };
}

// ---------------------------------------------------------------- sign-up and sign-in

/**
 * `POST /v1/account/start`: the parameters a device derives its proof with. A name with no account gets the default
 * parameters and `fakeSalt`, which the Worker derives from the name and a secret: the same shape, and the same answer every
 * time it is asked, so the answer doesn't say whether the name exists.
 */
export function startAccount(a, { fakeSalt }) {
    return ok({ kdf: isLive(a) ? a.kdf : { ...KDF_DEFAULT, salt: fakeSalt } });
}

/**
 * A new account around `spaceId`. `f`: `{ name, kdf, authHash, recHash?, vaultPw, vaultRc?, pub, record?, spaceId }`, every
 * value already checked by the Worker (src/validate.js) and every proof already hashed. A name in use, or held after a
 * deletion, is `409 taken`; `sameSpace` then tells the Worker (never the caller) that the account in the way is this space's
 * own, so it leaves the space alone. The same request again (its answer was lost) is answered as the first time.
 */
export function createAccount(a, f, now) {
    if (isLive(a)) {
        const sameSpace = a.spaceId === f.spaceId;
        if (sameSpace && sameText(a.authHash, f.authHash)) return { status: 201, body: summary(a) };
        return { ...taken(), sameSpace };
    }
    if (a && now < a.heldUntil) return { ...taken(), sameSpace: false };
    const state = {
        v: 1,
        name: f.name,
        createdAt: now,
        lastSeenAt: now,
        kdf: f.kdf,
        authHash: f.authHash,
        recHash: f.recHash ?? null,
        vaultPw: f.vaultPw,
        vaultRc: f.vaultRc ?? null,
        pub: f.pub,
        keyEpoch: 1,
        spaceId: f.spaceId,
        listenerId: null,
        record: f.record ? { on: f.record.on, at: now, wording: f.record.wording } : null,
        pwChangedAt: now,
        tickets: [],
    };
    return { status: 201, body: summary(state), state };
}

/**
 * `POST /v1/account/login`: `{ net, kind: "pw" | "rc", proofHash, device, ticketHash }`. A right proof answers the vault that
 * proof opens, where the space is, and stores a ticket for `device` (its hash: the Worker made the ticket and hands it over).
 * Nothing is added to the space here: only the join does that, once, for that device. A wrong proof, a name with no account,
 * a deleted one and a recovery proof for an account with no recovery code all answer `401 denied` after the same compare.
 */
export function loginAccount(a, fails, { net, kind, proofHash, device, ticketHash }, now) {
    const live = isLive(a) ? a : null;
    const stored = live ? (kind === "rc" ? live.recHash : live.authHash) : null;
    const t = tryProof(fails, net, proofHash, stored, now);
    if (t.refused) return { ...t.refused, ...(t.fails ? { fails: t.fails } : {}) };
    // One ticket per device: signing in again replaces the one it never used.
    const tickets = [...live.tickets.filter((k) => now < k.exp && k.device.id !== device.id), { h: ticketHash, device, exp: now + TICKET_MS, used: false }]
        .slice(-TICKETS_KEPT);
    const state = { ...live, lastSeenAt: moved(live, now), tickets };
    const body = {
        vault: kind === "rc" ? live.vaultRc : live.vaultPw,
        spaceId: live.spaceId,
        pub: live.pub,
        keyEpoch: live.keyEpoch,
        record: live.record,
        recovery: live.recHash !== null,
    };
    return { status: 200, body, state, ...(t.fails ? { fails: t.fails } : {}) };
}

/**
 * The space redeems a ticket (`POST /v1/spaces/{sid}/join`): it must be this account's, for this space, unused, in time, and
 * presented by the device it names with the token whose hash came with the sign-in. Answers that device's record and marks
 * the ticket used. Every refusal is the same `401 denied`.
 */
export function claimTicket(a, { ticketHash, spaceId, deviceId, tokenHash }, now) {
    let found = null;
    for (const t of mine(a, spaceId) ? a.tickets : []) {
        if (sameText(t.h, ticketHash)) found = t;
    }
    if (!found || found.used || now >= found.exp || found.device.id !== deviceId || !sameText(found.device.tokenHash, tokenHash)) return badTicket();
    return { status: 200, body: { device: found.device }, state: { ...a, tickets: a.tickets.map((t) => (t === found ? { ...t, used: true } : t)) } };
}

/** Gives a claimed ticket back when the space couldn't add the device for a reason that can pass (it is full), within its time. */
export function releaseTicket(a, { ticketHash }, now) {
    if (!isLive(a) || !a.tickets.some((t) => t.used && now < t.exp && sameText(t.h, ticketHash))) return { status: 204, body: null };
    return { status: 204, body: null, state: { ...a, tickets: a.tickets.map((t) => (sameText(t.h, ticketHash) ? { ...t, used: false } : t)) } };
}

// ---------------------------------------------------------------- by a member device of the account's space

/**
 * `PUT /v1/account/password`: a new proof and a new password vault, from a device that holds the account's key. While a
 * recovery code exists the salt stays: the recovery proof is derived with it, so another salt would quietly break the code.
 * Tickets of sign-ins made with the old password go.
 */
export function changePassword(a, { spaceId, kdf, authHash, vaultPw }, now) {
    if (!mine(a, spaceId)) return noAccount();
    if (a.recHash !== null && kdf.salt !== a.kdf.salt) return err(409, "salt", "Keep the account's salt while it has a recovery code");
    return { status: 200, body: { pwChangedAt: now }, state: { ...a, kdf, authHash, vaultPw, pwChangedAt: now, tickets: [] } };
}

/** `PUT /v1/account/recovery`: a new recovery code replaces the old one, which stops working. */
export function changeRecovery(a, { spaceId, recHash, vaultRc }) {
    if (!mine(a, spaceId)) return noAccount();
    return { status: 204, body: null, state: { ...a, recHash, vaultRc } };
}

/**
 * `POST /v1/account/reset` (sign out everywhere), the account's half: a new key pair, so new vaults and new proofs, and a new
 * `keyEpoch`. The recovery code is replaced, or gone when none is sent (its vault held the old key). The Worker then has the
 * space remove every other device and drop the envelopes sealed to the old key.
 */
export function resetAccount(a, { spaceId, pub, kdf, authHash, vaultPw, recHash, vaultRc }, now) {
    if (!mine(a, spaceId)) return noAccount();
    const state = { ...a, pub, kdf, authHash, vaultPw, recHash: recHash ?? null, vaultRc: vaultRc ?? null, keyEpoch: a.keyEpoch + 1, pwChangedAt: now, lastSeenAt: moved(a, now), tickets: [] };
    return { status: 200, body: { keyEpoch: state.keyEpoch, pwChangedAt: now }, state };
}

/** `PUT /v1/account/record`: the listening choice, when it was made and which wording was shown (phase A3 acts on it). */
export function setRecord(a, { spaceId, record }, now) {
    if (!mine(a, spaceId)) return noAccount();
    const next = { on: record.on, at: now, wording: record.wording };
    return { status: 200, body: { record: next }, state: { ...a, record: next } };
}

/** `GET /v1/account`: what the account page shows (the Worker adds the space's devices). */
export function viewAccount(a, { spaceId }) {
    if (!mine(a, spaceId)) return noAccount();
    return ok({ name: a.name, createdAt: a.createdAt, expiresAt: a.lastSeenAt + ACCOUNT_IDLE_MS, record: a.record, recovery: a.recHash !== null, keyEpoch: a.keyEpoch, pwChangedAt: a.pwChangedAt });
}

/**
 * `DELETE /v1/account`: a member device of the space and the password proof, tried under the same guessing limits as a
 * sign-in. The record becomes a tombstone that holds the name for 30 days; the Worker then deletes the space. Asked again for
 * a space whose account is already deleted, it answers 204 so the Worker can finish a deletion that stopped half way.
 */
export function removeAccount(a, fails, { spaceId, net, authHash }, now) {
    if (a && !isLive(a) && a.spaceId === spaceId) return { status: 204, body: null };
    if (!mine(a, spaceId)) return noAccount();
    const t = tryProof(fails, net, authHash, a.authHash, now);
    if (t.refused) return { ...t.refused, ...(t.fails ? { fails: t.fails } : {}) };
    return { status: 204, body: null, state: tombstone(a, now), ...(t.fails ? { fails: t.fails } : {}) };
}

// ---------------------------------------------------------------- lifetime

/** The space says one of its devices was seen: the account lives on (written at most hourly). */
export function seenAccount(a, { spaceId }, now) {
    if (!mine(a, spaceId) || moved(a, now) === a.lastSeenAt) return { status: 204, body: null };
    return { status: 204, body: null, state: { ...a, lastSeenAt: now } };
}

/**
 * The space asks, once a day, whether it still belongs here: `mine`, `deleted` (this account was deleted or expired: the
 * space goes too) or `no` (no account names this space: a sign-up that stopped half way).
 */
export function ownsSpace(a, { spaceId }) {
    if (mine(a, spaceId)) return ok({ owns: "mine" });
    return ok({ owns: a && !isLive(a) && a.spaceId === spaceId ? "deleted" : "no" });
}

/** The alarm's question: `{ expired: true, spaceId, state }` (the tombstone to store) once the account sat unused for 4 months. */
export function expireAccount(a, now) {
    if (!isLive(a) || now - a.lastSeenAt < ACCOUNT_IDLE_MS) return { expired: false };
    return { expired: true, spaceId: a.spaceId, state: tombstone(a, now) };
}

/** A tombstone whose hold is over: the name is free again. */
export const holdOver = (a, now) => !!a && !isLive(a) && now >= a.heldUntil;

/**
 * When the object must wake next: an account at its expiry, a tombstone at the end of its hold, counted guesses for a name
 * with no record once they no longer count. Null: nothing is stored that needs keeping, so everything can go.
 */
export function nextAlarm(a, fails, now) {
    if (isLive(a)) return a.lastSeenAt + ACCOUNT_IDLE_MS;
    if (a && now < a.heldUntil) return a.heldUntil;
    const quiet = Object.values(pruneFails(fails, now)).map(quietSince);
    return quiet.length ? Math.max(...quiet) + GUESSES.windowMs + 1 : null;
}
