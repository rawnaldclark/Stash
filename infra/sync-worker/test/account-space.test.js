/**
 * What changes in a space that belongs to an account (plan 2026-11-28 A1): the raised limits, the account's envelope in every
 * rotation, the space outliving its last device, the account hearing that a device was seen, expiry after 122 days, and the
 * daily check that clears up after a sign-up or a deletion that stopped half way. A space with no account is covered by the
 * tests that were here before; a few lines below set the two side by side.
 */
import { test } from "node:test";
import assert from "node:assert/strict";
import { ACCOUNT_IDLE_DAYS, ACCOUNT_IDLE_MS, NAME_HOLD_MS, SEEN_WRITE_MS } from "../src/account.js";
import { EXPIRY_RETRY_MS } from "../src/account-object.js";
import { rpc } from "../src/http.js";
import { CLOSE, LIVE } from "../src/live.js";
import { ACCOUNT_CHECK_AFTER_MS, DEVICE_IDLE_DAYS, KEY_ENVELOPES_KEPT, RETENTION_EVERY_MS } from "../src/space.js";
import { ACCOUNT_KEY_ID, LIMITS } from "../src/validate.js";
import { box, keyBox, makeDevice, req, world } from "./fakes.js";
import { joinBrowser, linkNew, newSpaceId } from "./link.js";
import { accountEnvelope, addDevice, asMember, code, credentials, join, newDevice, resetBody, rotation, runAlarm, signIn, signUp, signUpBody, spaceCall, stored } from "./account-kit.js";

const DAY = 86_400_000;
const info = async (w, spaceId, device) => (await w.fetch(spaceCall("GET", spaceId, "", device))).json();
const sqlOf = (w, spaceId) => w.env.SPACES.ctxs.get(spaceId).sql;
const upgrade = { headers: { Upgrade: "websocket" } };

/**
 * Makes every call of `method` to an object of `ns` fail, as when the object can't be reached; returns how to undo it.
 * `op` narrows it to one operation of a space's `call`.
 */
function cut(ns, method, op) {
    const real = ns.get;
    ns.get = function (id) {
        const stub = real.call(this, id);
        return {
            fetch: (input, init) => {
                const hit = String(input instanceof Request ? input.url : input).endsWith(`/${method}`) && (!op || JSON.parse(init.body).op === op);
                return hit ? Promise.reject(new Error(`${op ?? method} lost`)) : stub.fetch(input, init);
            },
        };
    };
    return () => { ns.get = real; };
}

/** Runs `fn` with console.error collected (the Worker and the objects log what they swallow). */
async function quietly(fn) {
    const errors = [];
    const log = console.error;
    console.error = (e) => errors.push(e);
    try {
        await fn();
    } finally {
        console.error = log;
    }
    return errors;
}

// ---------------------------------------------------------------- limits

test("an account's space holds 3 phones and 7 browsers and computers; a full space gives the ticket back", async () => {
    assert.deepEqual([LIMITS.phones, LIMITS.browsers, LIMITS.accountPhones, LIMITS.accountBrowsers], [1, 4, 3, 7]);
    const w = world();
    const { c, device: first, spaceId } = await signUp(w);
    const phones = [first, await addDevice(w, c, spaceId), await addDevice(w, c, spaceId)];
    const fourth = await signIn(w, c);
    const full = await join(w, spaceId, fourth.device, fourth.body.ticket);
    assert.equal(full.status, 409);
    assert.deepEqual(await full.json(), { error: { code: "full", message: "Your account has 3 phones. Remove one first." } });
    // Once a phone is removed the same ticket still works, within its five minutes.
    assert.equal((await w.fetch(spaceCall("DELETE", spaceId, `/devices/${phones[2].id}`, first))).status, 204);
    assert.equal((await join(w, spaceId, fourth.device, fourth.body.ticket)).status, 201);

    for (let i = 0; i < LIMITS.accountBrowsers; i++) await addDevice(w, c, spaceId, { type: i % 2 ? "web" : "desktop" });
    const eighth = await signIn(w, c, { type: "desktop" });
    const over = await join(w, spaceId, eighth.device, eighth.body.ticket);
    assert.deepEqual([over.status, (await over.json()).error.message], [409, "Your account has 7 browsers and computers. Remove one first."]);
    assert.equal((await info(w, spaceId, first)).devices.length, 10);
});

test("the raised limits also hold for a device added by a pairing code; a space with no account keeps 1 phone and 4 others", async () => {
    const w = world();
    const { device: phone, spaceId } = await signUp(w);
    for (let i = 0; i < LIMITS.accountBrowsers; i++) {
        assert.equal((await joinBrowser(w, spaceId, phone)).res.status, 201, `browser ${i + 1}`);
        w.clock.t += 3 * 60_000; // a player session opens 6 codes per 10 minutes
    }
    const { res } = await joinBrowser(w, spaceId, phone);
    assert.deepEqual([res.status, await code(res)], [409, "full"]);

    const plain = await linkNew(w);
    for (let i = 0; i < LIMITS.browsers - 1; i++) {
        w.clock.t += 3 * 60_000;
        assert.equal((await joinBrowser(w, plain.spaceId, plain.phone)).res.status, 201);
    }
    w.clock.t += 3 * 60_000;
    const fifth = await joinBrowser(w, plain.spaceId, plain.phone);
    assert.match((await fifth.res.json()).error.message, /4 browsers and computers/);
});

test("an account's space holds 12 live sockets, a space with none 10", async () => {
    assert.deepEqual([LIVE.maxSockets, LIVE.accountSockets], [10, 12]);
    const w = world();
    const open = async (spaceId) => {
        const res = await w.fetch(req("GET", `/v1/spaces/${spaceId}/ws`, upgrade));
        assert.equal(res.status, 101);
        w.clock.t += 10;
        return res.webSocket.server;
    };
    const { spaceId } = await signUp(w);
    const mine = [];
    for (let i = 0; i < LIVE.accountSockets; i++) mine.push(await open(spaceId));
    assert.equal(mine.filter((ws) => ws.closed).length, 0, "twelve fit");
    await open(spaceId);
    assert.equal(mine[0].closeCode, CLOSE.idle, "the thirteenth takes the place of the oldest one still saying hello");
    assert.equal(mine.filter((ws) => ws.closed).length, 1);

    const plain = await linkNew(w);
    const theirs = [];
    for (let i = 0; i < LIVE.maxSockets; i++) theirs.push(await open(plain.spaceId));
    assert.equal(theirs.filter((ws) => ws.closed).length, 0);
    await open(plain.spaceId);
    assert.equal(theirs.filter((ws) => ws.closed).length, 1, "the eleventh already makes room there");
});

// ---------------------------------------------------------------- rotation

test("rotating an account's space takes the account's envelope too: without it, 409 account_envelope", async () => {
    const w = world();
    const { c, device: phone, spaceId } = await signUp(w);
    const laptop = await addDevice(w, c, spaceId, { type: "desktop" });
    const rotate = (body) => w.fetch(spaceCall("POST", spaceId, "/rotate", phone, { body }));

    const without = await rotate(rotation(2, [phone, laptop], c, { account: false }));
    assert.equal(without.status, 409);
    assert.deepEqual(await without.json(), { error: { code: "account_envelope", message: "Seal the key for the account too, to its current key" }, epoch: 1, account: { keyEpoch: 1 } });
    const noEpoch = await rotate({ ...rotation(2, [phone, laptop], c), accountEpoch: undefined });
    assert.equal(await code(noEpoch), "account_envelope", "which account key it was sealed to must be said");
    const wrongEpoch = await rotate(rotation(2, [phone, laptop], c, { accountEpoch: 2 }));
    assert.equal(await code(wrongEpoch), "account_envelope");
    // The devices are checked first, and the answer says what to seal for, the account included.
    const missing = await rotate(rotation(2, [phone], c));
    assert.equal(missing.status, 409);
    const changed = await missing.json();
    assert.deepEqual([changed.error.code, changed.devices.map((d) => d.id).sort(), changed.account], ["devices_changed", [phone.id, laptop.id].sort(), { keyEpoch: 1 }]);
    // The account's envelope is a key envelope of the new epoch, like a device's.
    for (const bad of [box(2), accountEnvelope(3, c), { ...accountEnvelope(2, c), c: "A".repeat(LIMITS.keyChars + 1) }, "x"]) {
        const body = rotation(2, [phone, laptop], c);
        body.envelopes[ACCOUNT_KEY_ID] = bad;
        assert.equal((await rotate(body)).status, 400);
    }
    assert.equal((await info(w, spaceId, phone)).epoch, 1, "none of those rotated anything");
    assert.equal((await signIn(w, c)).body.envelope.e, 1);

    const body = rotation(2, [phone, laptop], c);
    const ok = await rotate(body);
    assert.equal(ok.status, 200);
    assert.deepEqual(await ok.json(), { epoch: 2 });
    // A sign-in is handed the newest envelope, and each device still reads its own.
    const login = await signIn(w, c);
    assert.deepEqual([login.body.epoch, login.body.envelope], [2, body.envelopes[ACCOUNT_KEY_ID]]);
    assert.deepEqual((await (await w.fetch(spaceCall("GET", spaceId, "/key/2", laptop))).json()).ct, body.envelopes[laptop.id]);
    // The account's envelopes can't be fetched as a device's: `acct` is no device id.
    assert.equal((await w.fetch(spaceCall("DELETE", spaceId, `/devices/${ACCOUNT_KEY_ID}`, phone))).status, 404);
});

test("a space with no account rotates as before: an `acct` envelope there is a wrong device list", async () => {
    const w = world();
    const { phone, browser, spaceId } = await linkNew(w);
    const p = { ...phone, type: "phone" };
    const c = await credentials();
    const extra = await w.fetch(spaceCall("POST", spaceId, "/rotate", p, { body: rotation(2, [phone, browser], c) }));
    const body = await extra.json();
    assert.deepEqual([extra.status, body.error.code, "account" in body], [409, "devices_changed", false]);
    assert.equal((await w.fetch(spaceCall("POST", spaceId, "/rotate", p, { body: rotation(2, [phone, browser], c, { account: false }) }))).status, 200);
});

test("the account's envelopes are kept for the newest 32 epochs, as a device's are", async () => {
    const w = world();
    const { c, device, spaceId } = await signUp(w);
    for (let e = 2; e <= KEY_ENVELOPES_KEPT + 5; e++) {
        assert.equal((await w.fetch(spaceCall("POST", spaceId, "/rotate", device, { body: rotation(e, [device], c) }))).status, 200, `epoch ${e}`);
    }
    const kept = sqlOf(w, spaceId).exec("SELECT epoch FROM envelopes WHERE deviceId = ? ORDER BY epoch", ACCOUNT_KEY_ID).toArray().map((r) => r.epoch);
    assert.equal(kept.length, KEY_ENVELOPES_KEPT);
    assert.deepEqual([kept[0], kept.at(-1)], [6, KEY_ENVELOPES_KEPT + 5]);
    assert.equal((await signIn(w, c)).body.envelope.e, KEY_ENVELOPES_KEPT + 5);
});

// ---------------------------------------------------------------- the space outlives its last device

test("an account's space outlives its last device: sign in again and everything is there", async () => {
    const w = world();
    const { c, device, spaceId } = await signUp(w);
    assert.equal((await w.fetch(spaceCall("POST", spaceId, "/log", device, { body: { env: box(1) } }))).status, 201);
    // "Unlink everything" is not for an account's space: its account's deletion is, with the password proof.
    const unlink = await w.fetch(spaceCall("DELETE", spaceId, "", device));
    assert.deepEqual([unlink.status, await code(unlink)], [409, "account"]);
    // The last device signs out.
    assert.equal((await w.fetch(spaceCall("DELETE", spaceId, "/devices/me", device))).status, 204);
    assert.equal((await w.fetch(spaceCall("GET", spaceId, "", device))).status, 401, "it is out");
    assert.ok(sqlOf(w, spaceId).tables().includes("meta"), "but the space is still there");
    assert.notEqual(w.env.SPACES.ctxs.get(spaceId).alarm, null);

    const back = await signIn(w, c);
    assert.deepEqual([back.res.status, back.body.epoch, back.body.envelope.e], [200, 1, 1]);
    assert.equal((await join(w, spaceId, back.device, back.body.ticket)).status, 201);
    const now = await info(w, spaceId, back.device);
    assert.deepEqual([now.devices.map((d) => d.id), now.head, now.rotationDue], [[back.device.id], 1, true], "what was written is there, and the key is due a change");
    assert.equal((await (await w.fetch(spaceCall("GET", spaceId, "/log/after/0", back.device))).json()).entries.length, 1);
    // The device that came back rotates, for itself and the account.
    assert.equal((await w.fetch(spaceCall("POST", spaceId, "/rotate", back.device, { body: rotation(2, [back.device], c) }))).status, 200);

    // A space with no account still goes with its last device.
    const plain = await linkNew(w);
    const p = { ...plain.phone, type: "phone" };
    await w.fetch(spaceCall("DELETE", plain.spaceId, `/devices/${plain.browser.id}`, p));
    await w.fetch(spaceCall("DELETE", plain.spaceId, "/devices/me", p));
    assert.deepEqual(sqlOf(w, plain.spaceId).tables(), []);
});

test("devices unseen for 90 days are removed, but an account's space stays (its account decides when it goes)", async () => {
    const w = world();
    const { c, device, spaceId } = await signUp(w);
    const second = await addDevice(w, c, spaceId, { type: "desktop" });
    const plain = await linkNew(w);
    w.clock.t += DEVICE_IDLE_DAYS * DAY + 1;
    // One device calls after its 90 days, before the alarm: it is refused and removed, the space stays.
    const late = await w.fetch(spaceCall("GET", spaceId, "", second));
    assert.deepEqual([late.status, await code(late)], [401, "revoked"]);
    assert.ok(sqlOf(w, spaceId).tables().includes("meta"));
    // The alarm removes the other, and the space still stays.
    await runAlarm(w.env.SPACES, spaceId);
    assert.equal(sqlOf(w, spaceId).exec("SELECT COUNT(*) AS n FROM devices").toArray()[0].n, 0);
    assert.ok(sqlOf(w, spaceId).tables().includes("meta"));
    assert.equal(w.env.SPACES.ctxs.get(spaceId).alarm, w.clock.t + RETENTION_EVERY_MS, "and keeps running its daily alarm");
    assert.equal((await w.fetch(spaceCall("GET", spaceId, "", device))).status, 401);
    // The account is still inside its 122 days: the listener signs in and joins.
    const back = await signIn(w, c);
    assert.equal(back.res.status, 200);
    assert.equal((await join(w, spaceId, back.device, back.body.ticket)).status, 201);
    // The space with no account is deleted by the same alarm.
    await runAlarm(w.env.SPACES, plain.spaceId);
    assert.deepEqual(sqlOf(w, plain.spaceId).tables(), []);
});

// ---------------------------------------------------------------- seen, and expiry

test("the account hears that a device was seen, at most hourly, and a sign-in counts too: its expiry moves", async () => {
    const w = world();
    const t0 = w.clock.t;
    const { c, device, spaceId } = await signUp(w);
    const account = () => stored(w, c.name).a;
    const ctx = w.env.ACCOUNTS.ctxs.get(c.name);
    assert.deepEqual([account().lastSeenAt, ctx.alarm], [t0, t0 + ACCOUNT_IDLE_MS]);

    w.clock.t = t0 + SEEN_WRITE_MS - 1;
    await info(w, spaceId, device);
    assert.equal(account().lastSeenAt, t0, "within the hour nothing is written");
    w.clock.t = t0 + SEEN_WRITE_MS;
    await info(w, spaceId, device);
    assert.equal(account().lastSeenAt, t0 + SEEN_WRITE_MS, "an hour on, the account hears of it");
    assert.equal(ctx.alarm, t0 + SEEN_WRITE_MS + ACCOUNT_IDLE_MS, "and its alarm moves with it");
    assert.equal((await (await w.fetch(asMember("GET", "/v1/account", device, spaceId))).json()).expiresAt, t0 + SEEN_WRITE_MS + ACCOUNT_IDLE_MS);
    w.clock.t += 60_000;
    await w.fetch(spaceCall("POST", spaceId, "/log", device, { body: { env: box(1) } }));
    assert.equal(account().lastSeenAt, t0 + SEEN_WRITE_MS, "once an hour at most");

    // A live socket's hello is a device seen.
    w.clock.t += SEEN_WRITE_MS;
    const res = await w.fetch(req("GET", `/v1/spaces/${spaceId}/ws`, upgrade));
    await w.env.SPACES.objects.get(spaceId).webSocketMessage(res.webSocket.server, JSON.stringify({ t: "hello", device: device.id, token: device.token }));
    assert.equal(account().lastSeenAt, w.clock.t);
    // A sign-in moves it without any device.
    w.clock.t += 5 * DAY;
    assert.equal((await signIn(w, c)).res.status, 200);
    assert.equal(account().lastSeenAt, w.clock.t);
    // A call the space refuses is nobody seen.
    w.clock.t += 5 * DAY;
    await w.fetch(spaceCall("GET", spaceId, "", await newDevice()));
    assert.equal(account().lastSeenAt, w.clock.t - 5 * DAY);
});

test("a member's call never fails because its account couldn't be told", async () => {
    const w = world();
    const { c, device, spaceId } = await signUp(w);
    w.clock.t += SEEN_WRITE_MS;
    const mend = cut(w.env.ACCOUNTS, "seen");
    let res;
    const errors = await quietly(async () => { res = await w.fetch(spaceCall("GET", spaceId, "", device)); });
    mend();
    assert.equal(res.status, 200);
    assert.equal(errors.length, 1);
    assert.equal(stored(w, c.name).a.lastSeenAt, w.clock.t - SEEN_WRITE_MS);
    // The next hour tells it.
    w.clock.t += SEEN_WRITE_MS;
    await info(w, spaceId, device);
    assert.equal(stored(w, c.name).a.lastSeenAt, w.clock.t);
});

test("an account unused for 122 days is deleted with its space, and not a moment before", async () => {
    assert.equal(ACCOUNT_IDLE_DAYS, 122);
    assert.equal(ACCOUNT_IDLE_MS, 122 * DAY);
    const w = world();
    const t0 = w.clock.t;
    const { c, device, spaceId } = await signUp(w);
    await w.fetch(spaceCall("POST", spaceId, "/log", device, { body: { env: box(1) } }));
    const ctx = w.env.ACCOUNTS.ctxs.get(c.name);
    assert.equal(ctx.alarm, t0 + ACCOUNT_IDLE_MS);

    w.clock.t = t0 + ACCOUNT_IDLE_MS - 1;
    await runAlarm(w.env.ACCOUNTS, c.name);
    assert.equal(stored(w, c.name).a.authHash.length, 43, "a millisecond early: the account is whole");
    assert.equal(ctx.alarm, t0 + ACCOUNT_IDLE_MS, "and the alarm waits for the day");
    assert.ok(sqlOf(w, spaceId).tables().includes("log"));

    w.clock.t = t0 + ACCOUNT_IDLE_MS;
    await runAlarm(w.env.ACCOUNTS, c.name);
    assert.deepEqual(stored(w, c.name).a, { v: 1, name: c.name, deletedAt: w.clock.t, heldUntil: w.clock.t + NAME_HOLD_MS, spaceId }, "the account is gone; its name is held like a deleted one's");
    assert.deepEqual(sqlOf(w, spaceId).tables(), [], "and so is its space, with everything in it");
    assert.equal(w.env.SPACES.ctxs.get(spaceId).alarm, null);
    assert.equal(ctx.alarm, w.clock.t + NAME_HOLD_MS);
    assert.equal((await signIn(w, c)).res.status, 401);
    assert.equal((await w.fetch(spaceCall("GET", spaceId, "", device))).status, 401);
    // The hold ends like any other.
    w.clock.t += NAME_HOLD_MS;
    await runAlarm(w.env.ACCOUNTS, c.name);
    assert.equal(ctx.kv.size, 0);
});

test("a device seen in time keeps the account: the old alarm finds nothing to do and waits for the new day", async () => {
    const w = world();
    const t0 = w.clock.t;
    const { c, device, spaceId } = await signUp(w);
    w.clock.t = t0 + 60 * DAY;
    await info(w, spaceId, device); // seen on day 60
    const ctx = w.env.ACCOUNTS.ctxs.get(c.name);
    w.clock.t = t0 + ACCOUNT_IDLE_MS;
    await runAlarm(w.env.ACCOUNTS, c.name); // an alarm at the first expiry day, were it still set
    assert.equal(stored(w, c.name).a.authHash.length, 43);
    assert.equal(ctx.alarm, t0 + 60 * DAY + ACCOUNT_IDLE_MS);
    assert.equal((await signIn(w, c)).res.status, 200);
});

test("an expiry whose space can't be reached changes nothing: it is tried again an hour later", async () => {
    const w = world();
    const { c, spaceId } = await signUp(w);
    w.clock.t += ACCOUNT_IDLE_MS;
    const mend = cut(w.env.SPACES, "dissolve");
    const errors = await quietly(() => runAlarm(w.env.ACCOUNTS, c.name));
    mend();
    assert.equal(errors.length, 1);
    assert.equal(stored(w, c.name).a.authHash.length, 43, "the account was not deleted ahead of its space");
    assert.ok(sqlOf(w, spaceId).tables().includes("meta"));
    assert.equal(w.env.ACCOUNTS.ctxs.get(c.name).alarm, w.clock.t + EXPIRY_RETRY_MS, "the alarm is set again, not left to the runtime's few retries");
    w.clock.t += EXPIRY_RETRY_MS;
    await runAlarm(w.env.ACCOUNTS, c.name);
    assert.equal(stored(w, c.name).a.heldUntil, w.clock.t + NAME_HOLD_MS);
    assert.deepEqual(sqlOf(w, spaceId).tables(), []);
});

// ---------------------------------------------------------------- what stopped half way clears itself

test("a sign-up that stopped before the account was made: the space's daily check takes the mark off again", async () => {
    const w = world();
    // Around a new space: the space is made, then the account's object can't be reached.
    const c = await credentials();
    const device = await newDevice();
    const spaceId = newSpaceId();
    const body = signUpBody(c, { device, spaceId });
    let mend = cut(w.env.ACCOUNTS, "create");
    let res;
    await quietly(async () => { res = await w.fetch(req("POST", "/v1/account", { device, body })); });
    mend();
    assert.equal(res.status, 503);
    assert.equal(stored(w, c.name).a, null);
    assert.equal((await info(w, spaceId, device)).account.name, c.name, "the space is marked for an account that doesn't exist");

    // The device asks again: now it goes through, with the same space.
    const retry = await w.fetch(req("POST", "/v1/account", { device, body }));
    assert.equal(retry.status, 201);
    assert.equal(stored(w, c.name).a.spaceId, spaceId);

    // It never asks again: the daily check finds no account behind the mark. With a device, the space goes on as a plain link.
    const lost = await credentials();
    const d2 = await newDevice();
    const s2 = newSpaceId();
    mend = cut(w.env.ACCOUNTS, "create");
    await quietly(() => w.fetch(req("POST", "/v1/account", { device: d2, body: signUpBody(lost, { device: d2, spaceId: s2 }) })));
    mend();
    w.clock.t += ACCOUNT_CHECK_AFTER_MS - 1;
    await runAlarm(w.env.SPACES, s2);
    assert.equal((await info(w, s2, d2)).account.name, lost.name, "not within the hour of the sign-up: it may still be running");
    w.clock.t += RETENTION_EVERY_MS;
    await runAlarm(w.env.SPACES, s2);
    const after = await info(w, s2, d2);
    assert.equal("account" in after, false, "the mark is gone");
    assert.equal(after.devices.length, 1, "the device and its space are not");
    assert.equal(sqlOf(w, s2).exec("SELECT COUNT(*) AS n FROM envelopes WHERE deviceId = ?", ACCOUNT_KEY_ID).toArray()[0].n, 0, "nor is anything sealed to the account that never was");

    // With no device left, the whole space goes.
    const d3 = await newDevice();
    const s3 = newSpaceId();
    mend = cut(w.env.ACCOUNTS, "create");
    const c3 = await credentials();
    await quietly(() => w.fetch(req("POST", "/v1/account", { device: d3, body: signUpBody(c3, { device: d3, spaceId: s3 }) })));
    mend();
    assert.equal((await w.fetch(spaceCall("DELETE", s3, "/devices/me", d3))).status, 204);
    assert.ok(sqlOf(w, s3).tables().includes("meta"), "a marked space outlives its device, until the check");
    w.clock.t += RETENTION_EVERY_MS;
    await runAlarm(w.env.SPACES, s3);
    assert.deepEqual(sqlOf(w, s3).tables(), []);
});

test("the daily check: a space whose account was deleted goes; one whose account is alive, or can't be asked, stays", async () => {
    const w = world();
    // Deleted, and the space's own deletion never arrived.
    const gone = await signUp(w);
    const mend = cut(w.env.SPACES, "dissolve");
    await quietly(() => w.fetch(asMember("DELETE", "/v1/account", gone.device, gone.spaceId, { body: { authKey: gone.c.authKey } })));
    mend();
    assert.ok(sqlOf(w, gone.spaceId).tables().includes("meta"));
    const alive = await signUp(w);
    const unreachable = await signUp(w);

    w.clock.t += RETENTION_EVERY_MS;
    await runAlarm(w.env.SPACES, gone.spaceId);
    assert.deepEqual(sqlOf(w, gone.spaceId).tables(), [], "the deleted account's space is deleted");
    await runAlarm(w.env.SPACES, alive.spaceId);
    assert.equal((await info(w, alive.spaceId, alive.device)).account.name, alive.c.name);
    const mend2 = cut(w.env.ACCOUNTS, "owns");
    const errors = await quietly(() => runAlarm(w.env.SPACES, unreachable.spaceId));
    mend2();
    assert.equal(errors.length, 1);
    assert.equal((await info(w, unreachable.spaceId, unreachable.device)).account.name, unreachable.c.name, "no answer changes nothing");
    assert.equal(w.env.SPACES.ctxs.get(unreachable.spaceId).alarm, w.clock.t + RETENTION_EVERY_MS);
});

test("a deleted account's space never outlives its name's hold: the hold's end deletes it first, or waits an hour when it can't", async () => {
    const w = world();
    const gone = await signUp(w);
    const laptop = await addDevice(w, gone.c, gone.spaceId, { type: "desktop" });
    // The account is deleted, the space's own deletion never arrives, and its daily check never reaches the account.
    let mend = cut(w.env.SPACES, "dissolve");
    await quietly(() => w.fetch(asMember("DELETE", "/v1/account", gone.device, gone.spaceId, { body: { authKey: gone.c.authKey } })));
    mend();
    assert.ok(sqlOf(w, gone.spaceId).tables().includes("meta"));
    // Once the name was let go, a second Delete would answer no_account and the daily check would only take the mark off,
    // leaving the laptop in the deleted account's space as a plain link.
    w.clock.t += NAME_HOLD_MS;
    mend = cut(w.env.SPACES, "dissolve");
    const errors = await quietly(() => runAlarm(w.env.ACCOUNTS, gone.c.name));
    mend();
    assert.equal(errors.length, 1, "the hold's end deletes the space first");
    assert.ok(stored(w, gone.c.name).a.heldUntil > 0, "the name stays held while its space is still there");
    assert.equal(w.env.ACCOUNTS.ctxs.get(gone.c.name).alarm, w.clock.t + EXPIRY_RETRY_MS);
    assert.equal((await info(w, gone.spaceId, laptop)).account.name, gone.c.name);
    w.clock.t += EXPIRY_RETRY_MS;
    await runAlarm(w.env.ACCOUNTS, gone.c.name);
    assert.equal(stored(w, gone.c.name).a, null, "now the name is free");
    assert.deepEqual(sqlOf(w, gone.spaceId).tables(), []);
    assert.equal((await w.fetch(spaceCall("GET", gone.spaceId, "", laptop))).status, 401);
    // A space that went at the deletion, as it should, is not made again by the hold's end.
    const done = await signUp(w);
    assert.equal((await w.fetch(asMember("DELETE", "/v1/account", done.device, done.spaceId, { body: { authKey: done.c.authKey } }))).status, 204);
    w.clock.t += NAME_HOLD_MS;
    await runAlarm(w.env.ACCOUNTS, done.c.name);
    assert.equal(stored(w, done.c.name).a, null);
    assert.deepEqual(sqlOf(w, done.spaceId).tables(), []);
});

test("sign out everywhere that stopped after the account took its new key: no sign-in is handed the old envelopes, and asking again finishes it", async () => {
    const w = world();
    const { c, device: phone, spaceId } = await signUp(w);
    const laptop = await addDevice(w, c, spaceId, { type: "desktop" });
    const next = await credentials(c.name);
    const body = resetBody(next, phone.id);
    const mend = cut(w.env.SPACES, "call", "accountReset");
    let res;
    await quietly(async () => { res = await w.fetch(asMember("POST", "/v1/account/reset", phone, spaceId, { body })); });
    mend();
    assert.equal(res.status, 503);
    // The account has its new key; the space still holds both devices and the envelope sealed to the old one.
    assert.equal(stored(w, c.name).a.keyEpoch, 2);
    assert.equal((await info(w, spaceId, laptop)).devices.length, 2);
    assert.equal(sqlOf(w, spaceId).exec("SELECT COUNT(*) AS n FROM envelopes WHERE deviceId = ?", ACCOUNT_KEY_ID).toArray()[0].n, 1);
    const early = await signIn(w, next);
    assert.deepEqual([early.res.status, early.body.envelope, early.body.ticket, early.body.epoch], [200, null, null, 1], "an envelope sealed to another account key is not handed out");
    // A rotation sealed to the new account key is refused too, until the space has heard of it.
    const rot = await w.fetch(spaceCall("POST", spaceId, "/rotate", phone, { body: rotation(2, [phone, laptop], next, { accountEpoch: 2 }) }));
    assert.equal(await code(rot), "account_envelope");
    // The device asks again: now the other device goes.
    const again = await w.fetch(asMember("POST", "/v1/account/reset", phone, spaceId, { body }));
    { const { pwChangedAt, ...rest } = await again.json(); assert.deepEqual(rest, { keyEpoch: 3, removed: 1 }); assert.equal(typeof pwChangedAt, "number"); }
    assert.equal((await w.fetch(spaceCall("GET", spaceId, "", laptop))).status, 401);
    assert.equal((await w.fetch(spaceCall("POST", spaceId, "/rotate", phone, { body: rotation(2, [phone], next, { accountEpoch: 3 }) }))).status, 200);
    assert.equal((await signIn(w, next)).body.envelope.e, 2);
});

test("only the account's own space obeys its deletion: a wrong name deletes nothing", async () => {
    const w = world();
    const a = await signUp(w);
    const plain = await linkNew(w);
    for (const [spaceId, name] of [[a.spaceId, "someone_else"], [plain.spaceId, a.c.name], [newSpaceId(), a.c.name]]) {
        assert.deepEqual(await rpc(w.env.SPACES.get(spaceId), "dissolve", { name }), { status: 204, body: null });
        assert.deepEqual(await rpc(w.env.SPACES.get(spaceId), "detach", { name }), { status: 204, body: null });
    }
    assert.equal((await info(w, a.spaceId, a.device)).account.name, a.c.name);
    assert.equal((await info(w, plain.spaceId, { ...plain.phone, type: "phone" })).devices.length, 2);
    // Nor does a space hand its account's envelope to another name.
    assert.deepEqual((await rpc(w.env.SPACES.get(a.spaceId), "accountKey", { name: "someone_else", keyEpoch: 1 })).body, { epoch: null, envelope: null, older: [] });
    assert.equal((await rpc(w.env.SPACES.get(a.spaceId), "accountKey", { name: a.c.name, keyEpoch: 1 })).body.envelope.e, 1);
    // A sign-in to an account whose space is gone (it can't happen by the routes) is answered with no envelope and no ticket.
    await rpc(w.env.SPACES.get(a.spaceId), "dissolve", { name: a.c.name });
    const login = await signIn(w, a.c);
    assert.deepEqual([login.res.status, login.body.envelope, login.body.epoch, login.body.ticket], [200, null, null, null]);
});

test("a space made before accounts existed (no account table) works as before and can take an account", async () => {
    const w = world();
    const { phone, browser, spaceId } = await linkNew(w);
    const p = { ...phone, type: "phone" };
    sqlOf(w, spaceId).db.exec("DROP TABLE account");
    assert.equal((await info(w, spaceId, p)).devices.length, 2);
    assert.ok(sqlOf(w, spaceId).tables().includes("account"), "the empty table comes back on the first ask");
    sqlOf(w, spaceId).db.exec("DROP TABLE account");
    assert.equal((await w.fetch(spaceCall("POST", spaceId, "/rotate", p, { body: { epoch: 2, envelopes: { [phone.id]: keyBox(2, phone), [browser.id]: keyBox(2, browser) } } }))).status, 200);
    sqlOf(w, spaceId).db.exec("DROP TABLE account");
    const c = await credentials();
    assert.equal((await w.fetch(req("POST", "/v1/account", { device: phone, body: signUpBody(c, { spaceId, epoch: 2 }) }))).status, 201);
    assert.equal((await info(w, spaceId, p)).account.name, c.name);
    // A space id nobody made still leaves nothing behind when it is probed.
    const ghost = newSpaceId();
    await w.fetch(spaceCall("GET", ghost, "", p));
    await join(w, ghost, await newDevice(), "A".repeat(43));
    await w.fetch(req("GET", `/v1/spaces/${ghost}/ws`, upgrade));
    assert.deepEqual(sqlOf(w, ghost).tables(), []);
    await makeDevice("x");
});

// ---------------------------------------------------------------- found by review

test("a join that crosses a sign out everywhere is refused: the ticket was made under the old account key", async () => {
    const w = world();
    const { c, device: phone, spaceId } = await signUp(w);
    const late = await signIn(w, c); // signed in with the old password, not joined yet
    const next = await credentials(c.name);
    // The space asks the account to redeem the ticket; before the answer is back, the whole sign out everywhere happens.
    const accounts = w.env.ACCOUNTS;
    const realGet = accounts.get;
    let crossed = false;
    accounts.get = function (id) {
        const stub = realGet.call(this, id);
        return {
            fetch: async (input, init) => {
                const res = await stub.fetch(input, init);
                if (String(input).endsWith("/claim") && !crossed) {
                    crossed = true;
                    const reset = await w.fetch(asMember("POST", "/v1/account/reset", phone, spaceId, { body: resetBody(next, phone.id) }));
                    assert.equal(reset.status, 200);
                }
                return res;
            },
        };
    };
    const joined = await join(w, spaceId, late.device, late.body.ticket);
    accounts.get = realGet;
    assert.equal(crossed, true);
    assert.deepEqual([joined.status, await code(joined)], [401, "denied"]);
    assert.deepEqual((await info(w, spaceId, phone)).devices.map((d) => d.id), [phone.id], "the device that knew the old password is not in the space");
});

test("a sign-up around an existing link that is tried again starts its hour again: the daily check doesn't take the mark off under it", async () => {
    const w = world();
    const { phone, spaceId } = await linkNew(w);
    const p = { ...phone, type: "phone" };
    const c = await credentials();
    const body = signUpBody(c, { spaceId });
    let mend = cut(w.env.ACCOUNTS, "create");
    await quietly(() => w.fetch(req("POST", "/v1/account", { device: phone, body })));
    mend();
    // Hours later the device tries again, and again only the first half lands...
    w.clock.t += 5 * ACCOUNT_CHECK_AFTER_MS;
    mend = cut(w.env.ACCOUNTS, "create");
    await quietly(() => w.fetch(req("POST", "/v1/account", { device: phone, body })));
    mend();
    // ...and the space's alarm runs before the account is made.
    await runAlarm(w.env.SPACES, spaceId);
    assert.equal((await info(w, spaceId, p)).account.name, c.name, "the mark is still there");
    assert.equal((await w.fetch(req("POST", "/v1/account", { device: phone, body }))).status, 201);
    assert.equal((await signIn(w, c)).body.envelope.e, 1);
});

test("a sign-in is also handed the account's envelopes of older epochs that still seal stored data", async () => {
    const w = world();
    const { c, device, spaceId } = await signUp(w);
    assert.equal((await w.fetch(spaceCall("POST", spaceId, "/log", device, { body: { env: box(1) } }))).status, 201);
    // A rotation with no snapshot: the batch stays sealed under the key of epoch 1 until someone compacts.
    const first = (await signIn(w, c)).body.envelope;
    assert.equal((await w.fetch(spaceCall("POST", spaceId, "/rotate", device, { body: rotation(2, [device], c) }))).status, 200);
    assert.equal((await info(w, spaceId, device)).compactDue, true);
    // Every device is lost. The one that signs in needs the old key to read that batch and write the snapshot.
    await w.fetch(spaceCall("DELETE", spaceId, "/devices/me", device));
    const back = await signIn(w, c);
    assert.deepEqual([back.body.epoch, back.body.envelope.e, back.body.older], [2, 2, [first]]);
    assert.equal((await join(w, spaceId, back.device, back.body.ticket, { epoch: 2 })).status, 201);
    assert.equal((await w.fetch(spaceCall("POST", spaceId, "/rotate", back.device, { body: rotation(3, [back.device], c) }))).status, 200);
    assert.deepEqual((await signIn(w, c)).body.older.map((e) => e.e), [1, 2], "still two older keys seal data: the batch of epoch 1 was never compacted");
    // The snapshot under the newest key replaces it: nothing older is needed any more.
    assert.equal((await w.fetch(spaceCall("PUT", spaceId, "/snapshot/1/0/1", back.device, { body: { env: box(3) } }))).status, 200);
    assert.deepEqual((await signIn(w, c)).body.older, []);
});
