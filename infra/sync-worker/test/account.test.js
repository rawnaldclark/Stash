/**
 * Accounts through the Worker (plan 2026-11-28 A1): names, sign-up around a new space and around an existing one, sign-in by
 * password and by recovery proof, the guessing limits, the join by ticket, password and recovery changes, "sign out
 * everywhere", deletion and the hold on the name. test/account-space.test.js covers what changes in the space, and
 * test/account-store.test.js what is stored.
 */
import { test } from "node:test";
import assert from "node:assert/strict";
import { ACCOUNT_IDLE_MS, GUESSES, KDF_DEFAULT, NAME_HOLD_MS, OTHERS, TICKET_MS } from "../src/account.js";
import { QUOTAS } from "../src/quota.js";
import { cleanKdf, isAccountName, isSalt, KDF_BOUNDS, LIMITS, RESERVED_NAMES } from "../src/validate.js";
import { box, makeDevice, req, world } from "./fakes.js";
import { linkNew, newSpaceId } from "./link.js";
import {
    accountEnvelope, addDevice, asMember, code, credentials, freshName, join, kdf, key32, newDevice, resetBody, rotation, runAlarm, signIn, signUp, signUpBody, spaceCall, stored, vault,
} from "./account-kit.js";

const DAY = 86_400_000;
const start = (w, name, opts = {}) => w.fetch(req("POST", "/v1/account/start", { body: { name }, ...opts }));
const deviceOf = (d) => ({ id: d.id, type: d.type, pub: d.pub, tokenHash: d.tokenHash });
const sqlOfSpace = (w, spaceId) => w.env.SPACES.ctxs.get(spaceId).sql;

// ---------------------------------------------------------------- names

test("names: 3 to 24 of a-z 0-9 _, already lower case; anything else is refused before any object is touched", async () => {
    for (const good of ["abc", "rawn_clark", "a1_", "x".repeat(24), "__proto__", "constructor", "123"]) assert.equal(isAccountName(good), true, good);
    const bad = ["ab", "x".repeat(25), "Rawn", "RAWN", "rawn clark", "rawn-clark", "ráwn", "rawn.", " rawn", "rawn\n", "", 5, null, undefined, ["rawn"], { name: "rawn" }];
    for (const name of bad) assert.equal(isAccountName(name), false, String(name));

    const w = world();
    const device = await newDevice();
    for (const name of bad) {
        const tries = [
            req("POST", "/v1/account/start", { body: { name } }),
            req("POST", "/v1/account/login", { body: { name, authKey: key32(), device: deviceOf(device) } }),
            req("POST", "/v1/account", { device, body: { ...signUpBody(await credentials("placeholder"), { device, spaceId: newSpaceId() }), name } }),
        ];
        for (const r of tries) {
            const res = await w.fetch(r);
            assert.equal(res.status, 400, `${r.url} ${String(name)}`);
            assert.equal(await code(res), "bad_request");
        }
    }
    assert.equal(w.env.ACCOUNTS.objects.size, 0, "no account object was reached");
    assert.equal(w.env.SPACES.objects.size, 0, "and no space");
    assert.equal(w.env.QUOTAS.objects.size, 0, "and nothing was counted against the day's sign-ups");
});

test("reserved names can't be taken: 409 taken, like a name in use, with no object touched", async () => {
    assert.deepEqual([...RESERVED_NAMES].sort(), ["admin", "help", "me", "mod", "moderator", "null", "official", "root", "security", "staff", "stash", "support", "system", "undefined", "you"]);
    const w = world();
    for (const name of RESERVED_NAMES) {
        if (!isAccountName(name)) continue; // "me" is too short to be a name at all
        const device = await newDevice();
        const res = await w.fetch(req("POST", "/v1/account", { device, body: signUpBody(await credentials(name), { device, spaceId: newSpaceId() }) }));
        assert.equal(res.status, 409, name);
        assert.deepEqual(await res.json(), { error: { code: "taken", message: "That name is taken" } });
    }
    assert.equal(w.env.ACCOUNTS.objects.size + w.env.SPACES.objects.size + w.env.QUOTAS.objects.size, 0);
    // The body of a name really in use is the same.
    const { c } = await signUp(w);
    const device = await newDevice();
    const res = await w.fetch(req("POST", "/v1/account", { device, body: signUpBody(await credentials(c.name), { device, spaceId: newSpaceId() }) }));
    assert.deepEqual([res.status, await res.json()], [409, { error: { code: "taken", message: "That name is taken" } }]);
});

// ---------------------------------------------------------------- start

test("start: a real name answers its parameters; an unknown one the defaults and a salt that is stable per name and comes from the secret", async () => {
    const w = world();
    const { c } = await signUp(w);
    const real = await start(w, c.name);
    assert.equal(real.status, 200);
    assert.deepEqual(await real.json(), { kdf: c.kdf });

    const ghost = freshName("nobody");
    const first = await (await start(w, ghost)).json();
    assert.deepEqual(Object.keys(first.kdf), Object.keys(c.kdf), "the same fields in the same order");
    assert.deepEqual({ ...first.kdf, salt: null }, { ...KDF_DEFAULT, salt: null });
    assert.ok(isSalt(first.kdf.salt), "a salt of the right length and spelling");
    assert.ok(cleanKdf(first.kdf), "which a client can't tell from a real account's");
    assert.deepEqual(await (await start(w, ghost)).json(), first, "asked again: the same salt");
    assert.deepEqual(await (await start(w, ghost, { ip: "198.51.100.9" })).json(), first, "from anywhere");
    assert.notEqual((await (await start(w, freshName("nobody"))).json()).kdf.salt, first.kdf.salt, "another name, another salt");
    assert.equal(stored(w, ghost).a, null);
    assert.equal(w.env.ACCOUNTS.ctxs.get(ghost).kv.size, 0, "asking stores nothing");
    assert.equal(w.env.ACCOUNTS.ctxs.get(ghost).alarm, null);

    // The salt can't be computed without the secret: another Worker's secret gives another salt.
    const other = world();
    other.env.ACCOUNT_SALT_KEY = "another-secret";
    assert.notEqual((await (await start(other, ghost)).json()).kdf.salt, first.kdf.salt);
});

test("without ACCOUNT_SALT_KEY every account route answers 503; wrong methods and unknown paths are refused", async () => {
    const w = world();
    const { device, spaceId } = await signUp(w);
    for (const [method, path, allow] of [["GET", "/v1/account/start", "POST"], ["GET", "/v1/account/login", "POST"], ["PUT", "/v1/account", "POST, GET, DELETE"],
        ["POST", "/v1/account/password", "PUT"], ["POST", "/v1/account/recovery", "PUT"], ["PUT", "/v1/account/reset", "POST"], ["GET", "/v1/account/record", "PUT"]]) {
        const res = await w.fetch(req(method, path));
        assert.equal(res.status, 405, path);
        assert.equal(res.headers.get("allow"), allow);
    }
    assert.equal((await w.fetch(req("GET", `/v1/spaces/${spaceId}/join`, { device }))).status, 405);
    for (const path of ["/v1/account/nothing", "/v1/account/", "/v1/account/start/x", "/v1/accounts"]) assert.equal((await w.fetch(req("POST", path, { body: {} }))).status, 404, path);
    assert.equal((await w.fetch(req("POST", "/v1/account/start?name=abc", { body: { name: "abc" } }))).status, 400, "nothing in a query");

    for (const missing of [undefined, "", "   "]) {
        w.env.ACCOUNT_SALT_KEY = missing;
        for (const r of [req("POST", "/v1/account/start", { body: { name: "abcdef" } }), asMember("GET", "/v1/account", device, spaceId)]) {
            const res = await w.fetch(r);
            assert.equal(res.status, 503);
            assert.equal(await code(res), "unavailable");
        }
    }
});

// ---------------------------------------------------------------- sign-up

test("sign-up around a new space: one device of any type, the account's envelope kept, the account page", async () => {
    const w = world();
    for (const type of ["phone", "desktop", "web"]) {
        const { c, device, spaceId, created } = await signUp(w, { type });
        assert.deepEqual(created, { name: c.name, spaceId, keyEpoch: 1, createdAt: w.clock.t, expiresAt: w.clock.t + ACCOUNT_IDLE_MS, epoch: 1 });
        const info = await (await w.fetch(spaceCall("GET", spaceId, "", device))).json();
        assert.deepEqual(info.devices.map((d) => [d.id, d.type]), [[device.id, type]]);
        assert.deepEqual(info.account, { name: c.name, keyEpoch: 1, pwChangedAt: 0 }, "0: not changed since sign-up");
        assert.equal(info.epoch, 1);
        const page = await (await w.fetch(asMember("GET", "/v1/account", device, spaceId))).json();
        assert.deepEqual({ ...page, devices: page.devices.map((d) => d.id) }, {
            name: c.name, createdAt: w.clock.t, expiresAt: w.clock.t + ACCOUNT_IDLE_MS, record: { on: false, at: w.clock.t, wording: "2026-11-28" }, recovery: true,
            keyEpoch: 1, pwChangedAt: w.clock.t, spaceId, devices: [device.id],
        });
    }
    // A browser's sign-up comes through the player, as all its calls do.
    const c = await credentials();
    const browser = await newDevice("web");
    const direct = await w.fetch(req("POST", "/v1/account", { device: browser, body: signUpBody(c, { device: browser, spaceId: newSpaceId() }) }));
    assert.deepEqual([direct.status, await code(direct)], [403, "forbidden"]);
    assert.equal(stored(w, c.name).a, null);
    // The recovery code can be skipped.
    const bare = await signUp(w, { recovery: false });
    assert.equal((await (await w.fetch(asMember("GET", "/v1/account", bare.device, bare.spaceId))).json()).recovery, false);
    assert.equal((await signIn(w, bare.c)).body.recovery, false, "and a sign-in says there is none");
});

test("sign-up: the caller holds the token it registers, and every field has a shape and a size", async () => {
    const w = world();
    const device = await newDevice();
    const c = await credentials();
    const spaceId = newSpaceId();
    const good = signUpBody(c, { device, spaceId });
    const post = (body, d = device) => w.fetch(req("POST", "/v1/account", { device: d, body }));

    const noAuth = await w.fetch(req("POST", "/v1/account", { body: good }));
    assert.deepEqual([noAuth.status, await code(noAuth)], [401, "unauthorized"]);
    const stranger = await post(good, await newDevice());
    assert.deepEqual([stranger.status, await code(stranger)], [403, "forbidden"], "another device's token");
    const sameId = await makeDevice("p");
    const forged = await post(good, { ...sameId, auth: `Stash-Device ${device.id}:${sameId.token}` });
    assert.equal(forged.status, 403, "the right id with another token");

    const [mLo, mHi] = KDF_BOUNDS.m;
    const dev = good.space.create.device;
    const withDevice = (over) => ({ ...good, space: { create: { id: spaceId, device: { ...dev, ...over } } } });
    const cases = {
        "no kdf": { ...good, kdf: undefined },
        "another algorithm": { ...good, kdf: { ...c.kdf, alg: "pbkdf2" } },
        "too little memory": { ...good, kdf: { ...c.kdf, m: mLo - 1 } },
        "absurd memory": { ...good, kdf: { ...c.kdf, m: mHi + 1 } },
        "memory as text": { ...good, kdf: { ...c.kdf, m: "65536" } },
        "a fraction": { ...good, kdf: { ...c.kdf, m: 65536.5 } },
        "one pass": { ...good, kdf: { ...c.kdf, t: 1 } },
        "absurd passes": { ...good, kdf: { ...c.kdf, t: 11 } },
        "no lanes": { ...good, kdf: { ...c.kdf, p: 0 } },
        "absurd lanes": { ...good, kdf: { ...c.kdf, p: 5 } },
        "a short salt": { ...good, kdf: { ...c.kdf, salt: c.kdf.salt.slice(0, 20) } },
        "a long salt": { ...good, kdf: { ...c.kdf, salt: `${c.kdf.salt}AAAA` } },
        "a salt with stray bits": { ...good, kdf: { ...c.kdf, salt: `${c.kdf.salt.slice(0, 21)}B` } },
        "a short proof": { ...good, authKey: c.authKey.slice(0, 42) },
        "a long proof": { ...good, authKey: `${c.authKey}A` },
        "a proof that isn't base64url": { ...good, authKey: `${c.authKey.slice(0, 42)}+` },
        "no vault": { ...good, vaultPw: undefined },
        "a vault with a bad nonce": { ...good, vaultPw: { ...c.vaultPw, n: "short" } },
        "a vault too big": { ...good, vaultPw: { ...c.vaultPw, c: "A".repeat(LIMITS.vaultChars + 1) } },
        "a vault too small": { ...good, vaultPw: { ...c.vaultPw, c: "A".repeat(21) } },
        "a public key of the wrong shape": { ...good, pub: c.pub.slice(0, 86) },
        "a public key that is no point": { ...good, pub: `A${c.pub.slice(1)}` },
        "a recovery proof with no vault": { ...good, vaultRc: undefined },
        "a recovery vault with no proof": { ...good, recAuth: undefined },
        "the same proof twice": { ...good, recAuth: c.authKey },
        "no envelope": { ...good, envelope: undefined },
        "an envelope with no ephemeral key": { ...good, envelope: box(1) },
        "an envelope of another epoch": { ...good, envelope: accountEnvelope(2, c) },
        "an envelope too big": { ...good, envelope: { ...good.envelope, c: "A".repeat(LIMITS.keyChars + 1) } },
        "a listening choice of the wrong shape": { ...good, record: { on: "yes", wording: "2026-11-28" } },
        "a wording that is free text": { ...good, record: { on: true, wording: "I agree to share my listening" } },
        "no space": { ...good, space: undefined },
        "both kinds of space": { ...good, space: { ...good.space, id: spaceId } },
        "a space id the server can't trust": { ...good, space: { create: { ...good.space.create, id: "s_short" } } },
        "a device of an unknown type": withDevice({ type: "tv" }),
        "a device with no label": withDevice({ labelCt: undefined }),
        "a label of another epoch": withDevice({ labelCt: box(2) }),
        "a device key of the wrong shape": withDevice({ pub: "nope" }),
        "not an object": [good],
    };
    for (const [what, body] of Object.entries(cases)) {
        const res = await post(body);
        assert.deepEqual([res.status, await code(res)], [400, "bad_request"], what);
    }
    const huge = await post({ ...good, extra: "A".repeat(LIMITS.accountBody) });
    assert.deepEqual([huge.status, await code(huge)], [413, "too_large"], "an account body is small");
    assert.equal(w.env.ACCOUNTS.objects.size + w.env.SPACES.objects.size, 0, "nothing was made by any of them");

    // Unknown fields are dropped: what is stored is rebuilt from the known ones.
    const res = await post({ ...good, admin: true, kdf: { ...c.kdf, extra: 1 }, vaultPw: { ...c.vaultPw, plain: "x" } });
    assert.equal(res.status, 201);
    const { a } = stored(w, c.name);
    assert.deepEqual(a.kdf, c.kdf);
    assert.deepEqual(a.vaultPw, c.vaultPw);
    assert.equal("admin" in a, false);
});

test("sign-up around the space a device is already in: nothing moves, the limits rise, and a space keeps the account it has", async () => {
    const w = world();
    const { phone, browser, spaceId } = await linkNew(w);
    const p = { ...phone, type: "phone" };
    await w.fetch(spaceCall("POST", spaceId, "/log", p, { body: { env: box(1) } }));
    const c = await credentials();
    const body = signUpBody(c, { spaceId });

    const stranger = await w.fetch(req("POST", "/v1/account", { device: await newDevice(), body }));
    assert.deepEqual([stranger.status, await code(stranger)], [401, "revoked"], "only a member can give its space an account");
    const direct = await w.fetch(req("POST", "/v1/account", { device: browser, body }));
    assert.equal(direct.status, 403, "a browser member only through the player");
    assert.equal(stored(w, c.name).a, null);

    const res = await w.fetch(req("POST", "/v1/account", { device: phone, body }));
    assert.equal(res.status, 201);
    assert.deepEqual(await res.json(), { name: c.name, spaceId, keyEpoch: 1, createdAt: w.clock.t, expiresAt: w.clock.t + ACCOUNT_IDLE_MS, epoch: 1 });
    const info = await (await w.fetch(spaceCall("GET", spaceId, "", p))).json();
    assert.equal(info.account.name, c.name);
    assert.deepEqual(info.devices.map((d) => d.id).sort(), [phone.id, browser.id].sort(), "both devices are still there");
    assert.equal(info.head, 1, "and so is what they wrote");

    // Set once: another name is refused, by this space and whoever asks.
    const again = await w.fetch(req("POST", "/v1/account", { device: phone, body: signUpBody(await credentials(), { spaceId }) }));
    assert.deepEqual([again.status, await code(again)], [409, "has_account"]);
    // A second phone can now sign in and join: an account's space holds 3.
    await addDevice(w, c, spaceId, { type: "phone" });
});

test("sign-up around an existing space waits for a due rotation and wants the envelope of the current epoch", async () => {
    const w = world();
    const { phone, browser, spaceId } = await linkNew(w);
    const p = { ...phone, type: "phone" };
    const c = await credentials();
    await w.fetch(spaceCall("DELETE", spaceId, `/devices/${browser.id}`, p));
    const due = await w.fetch(req("POST", "/v1/account", { device: phone, body: signUpBody(c, { spaceId }) }));
    assert.deepEqual([due.status, await code(due)], [409, "rotation_due"]);
    assert.equal((await w.fetch(spaceCall("POST", spaceId, "/rotate", p, { body: rotation(2, [p], c, { account: false }) }))).status, 200);
    const stale = await w.fetch(req("POST", "/v1/account", { device: phone, body: signUpBody(c, { spaceId, epoch: 1 }) }));
    assert.deepEqual([stale.status, await code(stale)], [409, "epoch"]);
    assert.equal(stored(w, c.name).a, null, "no account was made for a space that refused it");
    const ok = await w.fetch(req("POST", "/v1/account", { device: phone, body: signUpBody(c, { spaceId, epoch: 2 }) }));
    assert.equal(ok.status, 201);
    assert.equal((await ok.json()).epoch, 2);
    const login = await signIn(w, c);
    assert.equal(login.body.epoch, 2);
    assert.equal(login.body.envelope.e, 2);
});

test("a taken name: 409, and the space made (or marked) for it a moment ago is undone", async () => {
    const w = world();
    const { c: owner, spaceId: ownersSpace, device: ownersDevice } = await signUp(w);

    // Around a new space: that space is gone again.
    const device = await newDevice();
    const spaceId = newSpaceId();
    const taken = await w.fetch(req("POST", "/v1/account", { device, body: signUpBody(await credentials(owner.name), { device, spaceId }) }));
    assert.deepEqual([taken.status, await taken.json()], [409, { error: { code: "taken", message: "That name is taken" } }]);
    assert.deepEqual(w.env.SPACES.ctxs.get(spaceId).sql.tables(), [], "the new space left nothing behind");
    assert.equal((await w.fetch(spaceCall("GET", spaceId, "", device))).status, 401);

    // Around an existing space: it goes on as the plain link it was.
    const link = await linkNew(w);
    const p = { ...link.phone, type: "phone" };
    const marked = await w.fetch(req("POST", "/v1/account", { device: link.phone, body: signUpBody(await credentials(owner.name), { spaceId: link.spaceId }) }));
    assert.equal(marked.status, 409);
    const info = await (await w.fetch(spaceCall("GET", link.spaceId, "", p))).json();
    assert.equal("account" in info, false);
    assert.equal(info.devices.length, 2);
    assert.equal((await w.fetch(spaceCall("POST", link.spaceId, "/rotate", p, { body: rotation(2, [link.phone, link.browser], owner, { account: false }) }))).status, 200, "it rotates like any plain link");
    // ...and can still take a name that is free.
    assert.equal((await w.fetch(req("POST", "/v1/account", { device: link.phone, body: signUpBody(await credentials(), { spaceId: link.spaceId, epoch: 2 }) }))).status, 201);

    // The owner's account and space never noticed.
    assert.deepEqual(stored(w, owner.name).a.spaceId, ownersSpace);
    assert.equal((await signIn(w, owner)).res.status, 200);
    assert.equal((await w.fetch(spaceCall("GET", ownersSpace, "", ownersDevice))).status, 200);
});

test("the same sign-up sent again (its answer was lost) is answered as the first time; with another password it is refused and nothing is undone", async () => {
    const w = world();
    const c = await credentials();
    const device = await newDevice();
    const spaceId = newSpaceId();
    const body = signUpBody(c, { device, spaceId });
    const first = await w.fetch(req("POST", "/v1/account", { device, body }));
    w.clock.t += 5000;
    const second = await w.fetch(req("POST", "/v1/account", { device, body }));
    assert.equal(second.status, 201);
    assert.deepEqual(await second.json(), await first.json());
    assert.equal((await (await w.fetch(spaceCall("GET", spaceId, "", device))).json()).devices.length, 1);

    // The member itself asks for its own name again with another proof: taken, and its space stays whole.
    const other = await w.fetch(req("POST", "/v1/account", { device, body: { ...body, authKey: key32() } }));
    assert.equal(other.status, 409);
    assert.equal((await w.fetch(spaceCall("GET", spaceId, "", device))).status, 200, "the space was not undone");
    assert.equal((await signIn(w, c)).res.status, 200, "and the password is the first one");
    // Nor can the member use the retry to test a guess: with a vault of its own, even the right proof is "taken".
    const probe = await w.fetch(req("POST", "/v1/account", { device, body: { ...body, vaultPw: vault() } }));
    assert.deepEqual([probe.status, await code(probe)], [409, "taken"], "the right proof with another vault is answered like a wrong one");
    assert.deepEqual([other.status, await other.json()], [probe.status, await probe.json()]);
    // Another device can't ride the retry: the space answers `exists` to anyone but its one device.
    const thief = await newDevice();
    const stolen = await w.fetch(req("POST", "/v1/account", { device: thief, body: signUpBody(c, { device: thief, spaceId }) }));
    assert.deepEqual([stolen.status, await code(stolen)], [409, "exists"]);
    assert.equal((await w.fetch(spaceCall("GET", spaceId, "", device))).status, 200);
});

test("sign-ups are counted per network per day, taken names too; another network has its own count", async () => {
    assert.deepEqual(QUOTAS.account, { n: 10, ms: DAY });
    const w = world();
    const ip = "198.51.100.40";
    const { c: owner } = await signUp(w, { ip: "203.0.113.200" });
    for (let i = 0; i < QUOTAS.account.n - 3; i++) await signUp(w, { ip });
    for (let i = 0; i < 3; i++) {
        const device = await newDevice();
        const res = await w.fetch(req("POST", "/v1/account", { device, ip, body: signUpBody(await credentials(owner.name), { device, spaceId: newSpaceId() }) }));
        assert.equal(res.status, 409, "a taken name is one of the ten");
    }
    const device = await newDevice();
    const c = await credentials();
    const over = await w.fetch(req("POST", "/v1/account", { device, ip, body: signUpBody(c, { device, spaceId: newSpaceId() }) }));
    assert.deepEqual([over.status, await code(over)], [429, "rate_limited"]);
    assert.ok(Number(over.headers.get("retry-after")) > 0);
    assert.equal(stored(w, c.name).a, null);
    await signUp(w, { ip: "198.51.100.41" });
    // An IPv6 network is its /64.
    for (let i = 0; i < QUOTAS.account.n; i++) await signUp(w, { ip: `2001:db8:1:2::${i + 1}` });
    const d6 = await newDevice();
    const v6 = await w.fetch(req("POST", "/v1/account", { device: d6, ip: "2001:db8:1:2:ffff::9", body: signUpBody(await credentials(), { device: d6, spaceId: newSpaceId() }) }));
    assert.equal(v6.status, 429);
    await signUp(w, { ip: "2001:db8:1:3::1" });
    w.clock.t += DAY + 1;
    await signUp(w, { ip });
});

// ---------------------------------------------------------------- sign-in

test("sign-in with the right proof: the vault, the account's envelope, where the space is and a ticket; no device is added", async () => {
    const w = world();
    const { c, device: first, spaceId } = await signUp(w);
    const { device, res, body } = await signIn(w, c);
    assert.equal(res.status, 200);
    assert.deepEqual(Object.keys(body).sort(), ["envelope", "epoch", "keyEpoch", "older", "pub", "pwChangedAt", "record", "recovery", "spaceId", "ticket", "vault"]);
    assert.deepEqual(body.older, [], "nothing is sealed under an earlier key");
    assert.deepEqual(body.vault, c.vaultPw);
    assert.equal(body.envelope.e, 1);
    assert.ok(body.envelope.p, "a key envelope, as a device gets");
    assert.deepEqual([body.epoch, body.spaceId, body.pub, body.recovery], [1, spaceId, c.pub, true]);
    assert.deepEqual(body.record, { on: false, at: w.clock.t, wording: "2026-11-28" });
    assert.match(body.ticket, /^[A-Za-z0-9_-]{43}$/);
    assert.equal(res.headers.get("cache-control"), "no-store");

    // Signing in is not joining: the space still has its one device, and the new device's token opens nothing.
    assert.deepEqual((await (await w.fetch(spaceCall("GET", spaceId, "", first))).json()).devices.map((d) => d.id), [first.id]);
    assert.equal((await w.fetch(spaceCall("GET", spaceId, "", device))).status, 401);

    // By the recovery proof: the other vault.
    const rec = await signIn(w, c, { by: "rc" });
    assert.equal(rec.res.status, 200);
    assert.deepEqual(rec.body.vault, c.vaultRc);
});

test("sign-in shapes: one proof, a whole device, a browser only through the player", async () => {
    const w = world();
    const { c } = await signUp(w);
    const d = await newDevice();
    const good = { name: c.name, authKey: c.authKey, device: deviceOf(d) };
    const cases = {
        "no proof": { ...good, authKey: undefined },
        "both proofs": { ...good, recAuth: c.recAuth },
        "a short proof": { ...good, authKey: c.authKey.slice(1) },
        "a proof as a number": { ...good, authKey: 5 },
        "no device": { ...good, device: undefined },
        "a device with no token hash": { ...good, device: { ...good.device, tokenHash: undefined } },
        "a device of an unknown type": { ...good, device: { ...good.device, type: "tv" } },
        "a device key that is no point": { ...good, device: { ...good.device, pub: "x" } },
        "a short device id": { ...good, device: { ...good.device, id: "acct" } },
    };
    for (const [what, body] of Object.entries(cases)) {
        const res = await w.fetch(req("POST", "/v1/account/login", { body }));
        assert.deepEqual([res.status, await code(res)], [400, "bad_request"], what);
    }
    assert.equal(stored(w, c.name).f, null, "a malformed try is no guess");
    const browser = await newDevice("web");
    const direct = await signIn(w, c, { device: browser, player: false });
    assert.deepEqual([direct.res.status, direct.body.error.code], [403, "forbidden"]);
    assert.equal((await signIn(w, c, { device: browser })).res.status, 200);
    const text = await w.fetch(new Request("https://sync.stashfm.app/v1/account/login", { method: "POST", headers: { "content-type": "text/plain" }, body: JSON.stringify(good) }));
    assert.equal(text.status, 415);
});

/** Counts the hashing, signing and comparing the Worker and the objects do, and what one account object reads and writes. */
async function measured(w, name, run) {
    const subtle = globalThis.crypto.subtle;
    const work = [];
    const saved = {};
    for (const fn of ["digest", "sign", "importKey"]) {
        saved[fn] = Object.getOwnPropertyDescriptor(subtle, fn);
        const real = subtle[fn].bind(subtle);
        Object.defineProperty(subtle, fn, { configurable: true, value: (...args) => { work.push(fn); return real(...args); } });
    }
    saved.timingSafeEqual = Object.getOwnPropertyDescriptor(subtle, "timingSafeEqual");
    Object.defineProperty(subtle, "timingSafeEqual", { configurable: true, value: (a, b) => { work.push(`compare ${a.byteLength}=${b.byteLength}`); return a.every((x, i) => x === b[i]); } });
    w.env.ACCOUNTS.get(name); // the object exists (empty) before its storage is watched
    const storage = w.env.ACCOUNTS.ctxs.get(name).storage;
    const realStorage = {};
    for (const op of ["get", "put", "delete", "setAlarm", "deleteAll"]) {
        realStorage[op] = storage[op];
        storage[op] = (...args) => { work.push(`${op}${typeof args[0] === "string" ? ` ${args[0]}` : ""}`); return realStorage[op](...args); };
    }
    try {
        const res = await run();
        return { status: res.status, body: await res.json(), headers: [...res.headers].filter(([k]) => k !== "x-stash-server-time").sort(), work };
    } finally {
        Object.assign(storage, realStorage);
        for (const [fn, had] of Object.entries(saved)) {
            if (had) Object.defineProperty(subtle, fn, had);
            else delete subtle[fn];
        }
    }
}

test("a wrong proof and a name that doesn't exist can't be told apart: the same answer after the same work", async () => {
    const w = world();
    const { c } = await signUp(w);
    const ghost = { ...(await credentials(freshName("nobody"))) };
    const tombstone = await signUp(w);
    await w.fetch(asMember("DELETE", "/v1/account", tombstone.device, tombstone.spaceId, { body: { authKey: tombstone.c.authKey } }));
    const noCode = await signUp(w, { recovery: false });

    const wrongPw = await measured(w, c.name, async () => (await signIn(w, c, { proof: key32() })).res);
    const unknown = await measured(w, ghost.name, async () => (await signIn(w, ghost)).res);
    const deleted = await measured(w, tombstone.c.name, async () => (await signIn(w, tombstone.c)).res);
    const wrongRc = await measured(w, c.name, async () => (await signIn(w, c, { by: "rc", proof: key32(), ip: "198.51.100.77" })).res);
    const noRecovery = await measured(w, noCode.c.name, async () => (await signIn(w, { ...noCode.c, recAuth: key32() }, { by: "rc" })).res);

    assert.deepEqual([wrongPw.status, wrongPw.body], [401, { error: { code: "denied", message: "That name and password don't match" } }]);
    for (const [what, other] of Object.entries({ unknown, deleted, wrongRc, noRecovery })) {
        assert.equal(other.status, wrongPw.status, what);
        assert.deepEqual(other.body, wrongPw.body, what);
        assert.deepEqual(other.headers, wrongPw.headers, what);
        assert.deepEqual(other.work, wrongPw.work, `${what}: the same hashing, one constant-time compare, the same reads and writes`);
    }
    assert.equal(wrongPw.work.filter((x) => x.startsWith("compare")).length, 1);
    assert.deepEqual(wrongPw.work.filter((x) => x.startsWith("compare")), ["compare 43=43"], "the proof's hash, in constant time");
    assert.ok(wrongPw.work.includes("put f") && !wrongPw.work.includes("put a"), "a wrong guess writes the count and nothing else");

    // What is kept for the name that doesn't exist has the same shape as for the one that does.
    const real = stored(w, c.name).f;
    const made = stored(w, ghost.name).f;
    assert.equal(stored(w, ghost.name).a, null);
    const shape = (f) => Object.values(f).map((x) => [Object.keys(x).sort(), x.n, x.until]);
    assert.deepEqual(shape(made), [[["at", "n", "until"], 1, 0]]);
    assert.deepEqual(shape(real).slice(0, 1), shape(made));
});

test("guessing limits: five wrong tries, then a wait that doubles from a minute to an hour; being right doesn't skip it", async () => {
    const w = world();
    const { c } = await signUp(w);
    const ghost = await credentials(freshName("nobody"));
    const wrong = (who) => signIn(w, who, { proof: key32() });
    /** One step for the real name and the unknown one: both must answer alike. */
    const both = async (step) => {
        const a = await wrong(c);
        const b = await wrong(ghost);
        assert.deepEqual([b.res.status, b.body, b.res.headers.get("retry-after")], [a.res.status, a.body, a.res.headers.get("retry-after")], `step ${step}: the unknown name answers alike`);
        return a;
    };
    for (let i = 1; i <= GUESSES.free; i++) {
        const r = await both(i);
        assert.deepEqual([r.res.status, r.body.error.code], [401, "denied"], `try ${i}`);
        w.clock.t += 1000;
    }
    const waits = [];
    for (let i = 0; i < 9; i++) {
        const blocked = await both(`wait ${i}`);
        assert.deepEqual([blocked.res.status, blocked.body.error.code], [429, "wait"]);
        assert.equal(Number(blocked.res.headers.get("retry-after")), blocked.body.retryAfter);
        waits.push(blocked.body.retryAfter);
        // The right password is refused too while the wait runs, and trying during it doesn't lengthen it.
        const right = await signIn(w, c);
        assert.equal(right.res.status, 429, "the wait can't be skipped by being right");
        assert.equal(right.body.retryAfter, blocked.body.retryAfter);
        w.clock.t += blocked.body.retryAfter * 1000;
        const next = await both(`after wait ${i}`);
        assert.equal(next.res.status, 401, "the wait is over: one more try is heard");
    }
    // 59 s: the first wait started a second before the clock moved on.
    assert.deepEqual(waits, [59, 120, 240, 480, 960, 1920, 3600, 3600, 3600], "doubling from a minute, an hour at most");
});

test("the count is per network: a stranger's guesses never make the owner wait, and a right sign-in clears only its own", async () => {
    const w = world();
    const { c } = await signUp(w);
    const attacker = "198.51.100.66";
    for (let i = 0; i < GUESSES.free + 3; i++) await signIn(w, c, { proof: key32(), ip: attacker });
    assert.equal((await signIn(w, c, { ip: attacker })).res.status, 429, "the attacker waits, even with the right password");
    const owner = await signIn(w, c, { ip: "203.0.113.50" });
    assert.equal(owner.res.status, 200, "the owner, elsewhere, signs in at once");
    assert.equal((await signIn(w, c, { ip: attacker })).res.status, 429, "which lifts nothing for the attacker");
    // An IPv6 network is its /48: every /64 a site was handed counts together, or each would bring five tries of its own.
    for (let i = 0; i < GUESSES.free; i++) await signIn(w, c, { proof: key32(), ip: `2001:db8:5:${i + 1}::1` });
    assert.equal((await signIn(w, c, { ip: "2001:db8:5:6:aaaa::1" })).res.status, 429, "another host of one of those /64s");
    assert.equal((await signIn(w, c, { ip: "2001:db8:5:ffff::1" })).res.status, 429, "another /64 of the same /48");
    assert.equal((await signIn(w, c, { ip: "2001:db8:6:1::1" })).res.status, 200, "another /48");
    // The object keeps a hash of the network, never the address.
    const dump = JSON.stringify(stored(w, c.name));
    for (const ip of [attacker, "2001:db8:5", "203.0.113.50"]) assert.equal(dump.includes(ip), false, ip);
    for (const net of Object.keys(stored(w, c.name).f)) assert.match(net, /^[A-Za-z0-9_-]{16}$/);
    // The same network means nothing under another name.
    const other = await signUp(w);
    await signIn(w, other.c, { proof: key32(), ip: attacker });
    assert.equal(Object.keys(stored(w, other.c.name).f).some((k) => k in stored(w, c.name).f), false);
});

test("a right sign-in clears the count; fifteen quiet minutes do too; counted guesses for a name with no account delete themselves", async () => {
    const w = world();
    const { c } = await signUp(w);
    for (let i = 0; i < GUESSES.free - 1; i++) await signIn(w, c, { proof: key32() });
    assert.equal((await signIn(w, c)).res.status, 200);
    assert.deepEqual(stored(w, c.name).f, {});
    for (let i = 0; i < GUESSES.free - 1; i++) assert.equal((await signIn(w, c, { proof: key32() })).res.status, 401, "five more are free again");
    w.clock.t += GUESSES.windowMs + 1;
    for (let i = 0; i < GUESSES.free - 1; i++) assert.equal((await signIn(w, c, { proof: key32() })).res.status, 401, "the old ones no longer count");
    assert.equal(Object.values(stored(w, c.name).f)[0].n, GUESSES.free - 1);

    // Within the window they add up, however slowly.
    const slow = await signUp(w);
    for (let i = 0; i < GUESSES.free; i++) {
        assert.equal((await signIn(w, slow.c, { proof: key32() })).res.status, 401);
        w.clock.t += GUESSES.windowMs - 1000;
    }
    assert.equal((await signIn(w, slow.c)).res.status, 200, "the first wait (a minute) was over long before");
    for (let i = 0; i < GUESSES.free; i++) await signIn(w, slow.c, { proof: key32() });
    assert.equal((await signIn(w, slow.c)).res.status, 429);

    // A name nobody has: the guesses are kept while they count, then the object empties itself.
    const ghost = await credentials(freshName("nobody"));
    for (let i = 0; i < GUESSES.free + 1; i++) await signIn(w, ghost, { proof: key32() });
    const ctx = w.env.ACCOUNTS.ctxs.get(ghost.name);
    assert.deepEqual([...ctx.kv.keys()], ["f"]);
    const until = Object.values(ctx.kv.get("f"))[0].until;
    assert.equal(ctx.alarm, until + GUESSES.windowMs + 1);
    w.clock.t = ctx.alarm;
    await runAlarm(w.env.ACCOUNTS, ghost.name);
    assert.equal(ctx.kv.size, 0);
    assert.equal(ctx.alarm, null);
    // An alarm that comes early keeps what still counts.
    for (let i = 0; i < 2; i++) await signIn(w, ghost, { proof: key32() });
    w.clock.t += 1000;
    await runAlarm(w.env.ACCOUNTS, ghost.name);
    assert.equal(Object.values(ctx.kv.get("f"))[0].n, 2);
    assert.ok(ctx.alarm > w.clock.t);
});

test("every account route is rate limited per network", async () => {
    const w = world({ limits: { account: 3 } });
    const ip = "198.51.100.90";
    for (let i = 0; i < 3; i++) assert.equal((await start(w, "abcdef", { ip })).status, 200);
    const over = await start(w, "abcdef", { ip });
    assert.deepEqual([over.status, await code(over), over.headers.get("retry-after")], [429, "rate_limited", "60"]);
    const d = await newDevice();
    assert.equal((await w.fetch(req("POST", "/v1/account/login", { ip, body: { name: "abcdef", authKey: key32(), device: deviceOf(d) } }))).status, 429);
    assert.equal((await w.fetch(req("POST", `/v1/spaces/${newSpaceId()}/join`, { ip, device: d, body: { ticket: key32(), labelCt: box(1) } }))).status, 429);
    assert.equal((await start(w, "abcdef", { ip: "198.51.100.91" })).status, 200, "another network is not held back");
    assert.equal(w.env.ACCOUNT_RL.counts.get(ip), 6);
    // A member's routes are counted per presented token, not per network: a neighbour behind the same address who used up
    // the network's twenty can't keep a listener from its own account.
    const { device, spaceId } = await signUp(w, { ip: "198.51.100.93" });
    for (let i = 0; i < 3; i++) assert.equal((await w.fetch(asMember("GET", "/v1/account", device, spaceId, { ip }))).status, 200, "from the exhausted network");
    const own = await w.fetch(asMember("GET", "/v1/account", device, spaceId, { ip }));
    assert.deepEqual([own.status, await code(own)], [429, "rate_limited"], "its own twenty are its own");
    assert.equal(w.env.ACCOUNT_RL.counts.get(`t:${device.tokenHash}`), 4);
    assert.equal(w.env.ACCOUNT_RL.counts.get(ip), 6, "and cost the network nothing");
    // A token nobody holds fills a bucket nobody uses, and is then refused by the space.
    const forged = await w.fetch(req("GET", "/v1/account", { ip, device: d, headers: { "X-Stash-Space": spaceId } }));
    assert.equal(forged.status, 401);
    // Through the player the network is the browser's, as the player forwards it.
    assert.equal((await start(w, "abcdef", { player: true, headers: { "X-Stash-Client-IP": "198.51.100.92" } })).status, 200);
    assert.equal(w.env.ACCOUNT_RL.counts.get("198.51.100.92"), 1);
});

// ---------------------------------------------------------------- join by ticket

test("join by ticket: once, only for the device the sign-in named, with the token it hashed then", async () => {
    const w = world();
    const { c, device: first, spaceId } = await signUp(w);
    const { device, body } = await signIn(w, c);
    const refused = async (res, what) => assert.deepEqual([res.status, await res.json()], [401, { error: { code: "denied", message: "Sign in again" } }], what);

    await refused(await join(w, spaceId, await newDevice(), body.ticket), "another device with the ticket");
    const impostor = await makeDevice("p");
    await refused(await join(w, spaceId, { ...impostor, type: "phone", auth: `Stash-Device ${device.id}:${impostor.token}` }, body.ticket), "the right id, another token");
    await refused(await join(w, spaceId, { ...device, auth: `Stash-Device ${impostor.id}:${device.token}` }, body.ticket), "the right token under another id");
    await refused(await join(w, spaceId, device, key32()), "the right device, a made-up ticket");
    await refused(await join(w, newSpaceId(), device, body.ticket), "a space that doesn't exist");
    const plain = await linkNew(w);
    await refused(await join(w, plain.spaceId, device, body.ticket), "a space with no account");
    const elsewhere = await signUp(w);
    await refused(await join(w, elsewhere.spaceId, device, body.ticket), "another account's space");
    assert.equal((await w.fetch(req("POST", `/v1/spaces/${spaceId}/join`, { body: { ticket: body.ticket, labelCt: box(1) } }))).status, 401, "no device token at all");
    for (const bad of [{ labelCt: box(1) }, { ticket: "short", labelCt: box(1) }, { ticket: body.ticket }, { ticket: body.ticket, labelCt: box(0) }]) {
        assert.equal((await w.fetch(req("POST", `/v1/spaces/${spaceId}/join`, { device, body: bad }))).status, 400);
    }
    assert.equal((await (await w.fetch(spaceCall("GET", spaceId, "", first))).json()).devices.length, 1, "none of that added anything");

    const label = box(1);
    const ok = await w.fetch(req("POST", `/v1/spaces/${spaceId}/join`, { device, body: { ticket: body.ticket, labelCt: label } }));
    assert.equal(ok.status, 201);
    assert.deepEqual(await ok.json(), { device: device.id, type: "phone", epoch: 1 });
    const info = await (await w.fetch(spaceCall("GET", spaceId, "", device))).json();
    assert.deepEqual(info.devices.find((d) => d.id === device.id), { id: device.id, type: "phone", pub: device.pub, labelCt: label, addedAt: w.clock.t, lastSeenAt: w.clock.t });

    await refused(await join(w, spaceId, device, body.ticket), "the same ticket again");
    // Out of the space, the used ticket still opens nothing.
    await w.fetch(spaceCall("DELETE", spaceId, "/devices/me", device));
    await refused(await join(w, spaceId, device, body.ticket), "a used ticket after the device left");
});

test("a ticket lasts five minutes, and a new sign-in of the same device replaces the one it never used", async () => {
    const w = world();
    const { c, spaceId } = await signUp(w);
    const a = await signIn(w, c);
    w.clock.t += TICKET_MS - 1;
    const b = await signIn(w, c);
    assert.equal((await join(w, spaceId, b.device, b.body.ticket)).status, 201, "in time");
    w.clock.t += 1;
    assert.equal((await join(w, spaceId, a.device, a.body.ticket)).status, 401, "five minutes after its sign-in");
    assert.equal((await (await w.fetch(spaceCall("GET", spaceId, "", b.device))).json()).devices.length, 2);
    // Signing in again gives the device a new ticket; the old one is dead.
    const again = await signIn(w, c, { device: a.device });
    const twice = await signIn(w, c, { device: a.device });
    assert.equal((await join(w, spaceId, a.device, again.body.ticket)).status, 401);
    assert.equal((await join(w, spaceId, a.device, twice.body.ticket)).status, 201);
    assert.equal(stored(w, c.name).a.tickets.every((t) => /^[A-Za-z0-9_-]{43}$/.test(t.h)), true, "tickets are kept as hashes");
});

test("join: a browser only through the player, a device once, a label under the current key", async () => {
    const w = world();
    const { c, device: first, spaceId } = await signUp(w);
    const web = await signIn(w, c, { type: "web" });
    const direct = await join(w, spaceId, web.device, web.body.ticket, { player: false });
    assert.deepEqual([direct.status, await code(direct)], [403, "forbidden"]);
    assert.equal((await join(w, spaceId, web.device, web.body.ticket)).status, 201, "refusing it didn't use the ticket up");
    // A member that signs in again is already linked.
    const member = await signIn(w, c, { device: web.device });
    const twice = await join(w, spaceId, web.device, member.body.ticket);
    assert.deepEqual([twice.status, await code(twice)], [409, "member"]);
    // The key changed between the sign-in and the join: the device's key is stale, it signs in again.
    const late = await signIn(w, c);
    assert.equal((await w.fetch(spaceCall("POST", spaceId, "/rotate", first, { body: rotation(2, [first, web.device], c) }))).status, 200);
    const stale = await join(w, spaceId, late.device, late.body.ticket, { epoch: 1 });
    assert.equal(stale.status, 409);
    assert.deepEqual(await stale.json(), { error: { code: "epoch", message: "The key changed: sign in again" }, epoch: 2 });
    const fresh = await signIn(w, c, { device: late.device });
    assert.equal(fresh.body.epoch, 2);
    assert.equal((await join(w, spaceId, late.device, fresh.body.ticket, { epoch: 2 })).status, 201);
});

// ---------------------------------------------------------------- password, recovery, the listening choice

test("a member device sets a new password: the old proof stops working, the others read when in the space's status", async () => {
    const w = world();
    const { c, device, spaceId } = await signUp(w);
    const second = await addDevice(w, c, spaceId, { type: "web" });
    const pending = await signIn(w, c);
    const next = { kdf: c.kdf, authKey: key32(), vaultPw: vault() };
    w.clock.t += 5000;
    const res = await w.fetch(asMember("PUT", "/v1/account/password", second, spaceId, { body: next }));
    assert.equal(res.status, 200);
    assert.deepEqual(await res.json(), { pwChangedAt: w.clock.t });
    assert.equal((await (await w.fetch(spaceCall("GET", spaceId, "", device))).json()).account.pwChangedAt, w.clock.t);
    assert.equal((await signIn(w, c)).res.status, 401, "the old password");
    const now = await signIn(w, { ...c, authKey: next.authKey });
    assert.equal(now.res.status, 200);
    assert.deepEqual(now.body.vault, next.vaultPw);
    assert.equal((await join(w, spaceId, pending.device, pending.body.ticket)).status, 401, "a sign-in made with the old password can't join any more");
    assert.equal((await signIn(w, c, { by: "rc" })).res.status, 200, "the recovery code still works");

    // Shapes.
    for (const body of [{ ...next, kdf: undefined }, { ...next, authKey: "x" }, { ...next, vaultPw: { n: "x", c: "y" } }, { ...next, kdf: { ...c.kdf, m: 1 } }]) {
        assert.equal((await w.fetch(asMember("PUT", "/v1/account/password", device, spaceId, { body }))).status, 400);
    }
});

test("the salt stays while a recovery code exists (another salt would break the code); without one it may change", async () => {
    const w = world();
    const { c, device, spaceId } = await signUp(w);
    const moved = { kdf: kdf(), authKey: key32(), vaultPw: vault() };
    const res = await w.fetch(asMember("PUT", "/v1/account/password", device, spaceId, { body: moved }));
    assert.deepEqual([res.status, await code(res)], [409, "salt"]);
    assert.equal((await signIn(w, c)).res.status, 200, "nothing changed");
    // Stronger parameters with the same salt are fine.
    assert.equal((await w.fetch(asMember("PUT", "/v1/account/password", device, spaceId, { body: { ...moved, kdf: { ...c.kdf, m: 131072, t: 4 } } }))).status, 200);
    assert.deepEqual((await (await start(w, c.name)).json()).kdf, { ...c.kdf, m: 131072, t: 4 });

    const bare = await signUp(w, { recovery: false });
    assert.equal((await w.fetch(asMember("PUT", "/v1/account/password", bare.device, bare.spaceId, { body: moved }))).status, 200);
    assert.deepEqual((await (await start(w, bare.c.name)).json()).kdf, moved.kdf);
});

test("recovery: sign in with the code, set a new password; a new code replaces the old one", async () => {
    const w = world();
    const { c, spaceId } = await signUp(w);
    // No device left but the code: sign in with it, join, set a new password.
    const { device, body } = await signIn(w, c, { by: "rc" });
    assert.deepEqual(body.vault, c.vaultRc);
    assert.equal((await join(w, spaceId, device, body.ticket)).status, 201);
    const next = { kdf: c.kdf, authKey: key32(), vaultPw: vault() };
    assert.equal((await w.fetch(asMember("PUT", "/v1/account/password", device, spaceId, { body: next }))).status, 200);
    assert.equal((await signIn(w, c)).res.status, 401);
    assert.equal((await signIn(w, { ...c, authKey: next.authKey })).res.status, 200);

    // A new code: the old one stops working.
    const code2 = { recAuth: key32(), vaultRc: vault() };
    assert.equal((await w.fetch(asMember("PUT", "/v1/account/recovery", device, spaceId, { body: code2 }))).status, 204);
    assert.equal((await signIn(w, c, { by: "rc", ip: "198.51.100.3" })).res.status, 401, "the old code");
    const rec = await signIn(w, { ...c, ...code2 }, { by: "rc" });
    assert.equal(rec.res.status, 200);
    assert.deepEqual(rec.body.vault, code2.vaultRc);
    for (const bad of [{ recAuth: code2.recAuth }, { vaultRc: code2.vaultRc }, { recAuth: "x", vaultRc: code2.vaultRc }]) {
        assert.equal((await w.fetch(asMember("PUT", "/v1/account/recovery", device, spaceId, { body: bad }))).status, 400);
    }
    // An account made without a code gets its first one the same way.
    const bare = await signUp(w, { recovery: false });
    assert.equal((await signIn(w, { ...bare.c, ...code2 }, { by: "rc" })).res.status, 401);
    assert.equal((await w.fetch(asMember("PUT", "/v1/account/recovery", bare.device, bare.spaceId, { body: code2 }))).status, 204);
    assert.equal((await signIn(w, { ...bare.c, ...code2 }, { by: "rc", ip: "198.51.100.4" })).res.status, 200);
});

test("the listening choice is stored with its time and wording, and returned", async () => {
    const w = world();
    const { c, device, spaceId } = await signUp(w);
    w.clock.t += 1000;
    const res = await w.fetch(asMember("PUT", "/v1/account/record", device, spaceId, { body: { on: true, wording: "2026-12-01.b" } }));
    assert.equal(res.status, 200);
    const record = { on: true, at: w.clock.t, wording: "2026-12-01.b" };
    assert.deepEqual(await res.json(), { record });
    assert.deepEqual((await (await w.fetch(asMember("GET", "/v1/account", device, spaceId))).json()).record, record);
    assert.deepEqual((await signIn(w, c)).body.record, record);
    for (const bad of [{}, { on: 1, wording: "v1" }, { on: true }, { on: true, wording: "" }, { on: true, wording: "x".repeat(33) }, { on: true, wording: "a b" }]) {
        assert.equal((await w.fetch(asMember("PUT", "/v1/account/record", device, spaceId, { body: bad }))).status, 400, JSON.stringify(bad));
    }
    // An account may be made before the choice exists (phase A3 asks for it): null until then.
    const d = await newDevice();
    const c2 = await credentials();
    await w.fetch(req("POST", "/v1/account", { device: d, body: signUpBody(c2, { device: d, spaceId: newSpaceId(), record: null }) }));
    assert.equal((await signIn(w, c2)).body.record, null);
});

// ---------------------------------------------------------------- who may call a member route

test("a member route believes the space, never the caller: no token, a stranger, a member of another account, a plain link", async () => {
    const w = world();
    const mine = await signUp(w);
    const theirs = await signUp(w);
    const plain = await linkNew(w);
    const body = { kdf: theirs.c.kdf, authKey: key32(), vaultPw: vault() };
    const put = (device, spaceId, extra = {}) => w.fetch(asMember("PUT", "/v1/account/password", device, spaceId, { body, ...extra }));

    const noToken = await w.fetch(req("PUT", "/v1/account/password", { body, headers: { "X-Stash-Space": theirs.spaceId } }));
    assert.deepEqual([noToken.status, await code(noToken)], [401, "unauthorized"]);
    const noSpace = await w.fetch(req("PUT", "/v1/account/password", { device: mine.device, body }));
    assert.deepEqual([noSpace.status, await code(noSpace)], [400, "bad_request"], "the space must be named");
    // My device names their space: their space doesn't know it.
    const cross = await put(mine.device, theirs.spaceId);
    assert.deepEqual([cross.status, await code(cross)], [401, "revoked"]);
    const stranger = await put(await newDevice(), theirs.spaceId);
    assert.deepEqual([stranger.status, await code(stranger)], [401, "revoked"]);
    const ghost = await put(mine.device, newSpaceId());
    assert.deepEqual([ghost.status, await ghost.json()], [401, await cross.json()], "a space that doesn't exist answers like one the caller isn't in");
    // A name in the body changes nothing: the account is the space's own.
    const named = await w.fetch(asMember("PUT", "/v1/account/password", mine.device, mine.spaceId, { body: { ...body, kdf: mine.c.kdf, name: theirs.c.name, spaceId: theirs.spaceId } }));
    assert.equal(named.status, 200);
    assert.equal((await signIn(w, theirs.c)).res.status, 200, "their password is untouched");
    assert.equal((await signIn(w, mine.c)).res.status, 401, "mine changed");
    // A linked space with no account has no account routes.
    const none = await put({ ...plain.phone, type: "phone" }, plain.spaceId);
    assert.deepEqual([none.status, await code(none)], [404, "no_account"]);
    // A browser member only through the player.
    const web = await addDevice(w, theirs.c, theirs.spaceId, { type: "web" });
    assert.equal((await put(web, theirs.spaceId, { player: false })).status, 403);
    assert.equal((await w.fetch(asMember("GET", "/v1/account", web, theirs.spaceId))).status, 200);
    // A removed device is no member any more.
    await w.fetch(spaceCall("DELETE", theirs.spaceId, `/devices/${web.id}`, theirs.device));
    assert.equal((await w.fetch(asMember("GET", "/v1/account", web, theirs.spaceId))).status, 401);
    for (const [method, path, b] of [["GET", "/v1/account"], ["DELETE", "/v1/account", { authKey: theirs.c.authKey }], ["PUT", "/v1/account/recovery", { recAuth: key32(), vaultRc: vault() }],
        ["PUT", "/v1/account/record", { on: true, wording: "v1" }], ["POST", "/v1/account/reset", { ...signUpBody(theirs.c, { spaceId: "x" }), keep: mine.device.id }]]) {
        const res = await w.fetch(asMember(method, path, mine.device, theirs.spaceId, { body: b }));
        assert.deepEqual([res.status, await code(res)], [401, "revoked"], `${method} ${path}`);
    }
    assert.equal((await signIn(w, theirs.c, { ip: "198.51.100.8" })).res.status, 200, "and their account is as it was");
});

// ---------------------------------------------------------------- sign out everywhere

test("sign out everywhere: every other device is cut off, the account has a new key and new vaults, and a rotation is due", async () => {
    const w = world();
    const { c, device: phone, spaceId } = await signUp(w);
    const laptop = await addDevice(w, c, spaceId, { type: "desktop" });
    const browser = await addDevice(w, c, spaceId, { type: "web" });
    const pending = await signIn(w, c);
    const next = await credentials(c.name);
    const body = resetBody(next, laptop.id);

    const notMe = await w.fetch(asMember("POST", "/v1/account/reset", phone, spaceId, { body }));
    assert.deepEqual([notMe.status, await code(notMe)], [400, "bad_request"], "the device that asks is the one that stays");
    assert.equal((await w.fetch(asMember("POST", "/v1/account/reset", laptop, spaceId, { body: { ...body, pub: undefined } }))).status, 400);
    assert.equal((await w.fetch(asMember("POST", "/v1/account/reset", laptop, spaceId, { body: { ...body, envelope: undefined } }))).status, 400, "the current key sealed to the new account key comes with it");
    const stale = await w.fetch(asMember("POST", "/v1/account/reset", laptop, spaceId, { body: resetBody(next, laptop.id, { epoch: 2 }) }));
    assert.deepEqual([stale.status, await stale.json()], [409, { error: { code: "epoch", message: "The key changed: fetch your key and try again" }, epoch: 1 }]);
    assert.equal(stored(w, c.name).a.keyEpoch, 1, "an envelope of another epoch is refused before anything changes");
    assert.equal((await w.fetch(spaceCall("GET", spaceId, "", phone))).status, 200, "nothing happened yet");

    w.clock.t += 2000;
    const res = await w.fetch(asMember("POST", "/v1/account/reset", laptop, spaceId, { body }));
    assert.equal(res.status, 200);
    { const { pwChangedAt, ...rest } = await res.json(); assert.deepEqual(rest, { keyEpoch: 2, removed: 2 }); assert.equal(typeof pwChangedAt, "number"); }
    for (const d of [phone, browser]) {
        const cut = await w.fetch(spaceCall("GET", spaceId, "", d));
        assert.deepEqual([cut.status, await code(cut)], [401, "revoked"]);
    }
    const info = await (await w.fetch(spaceCall("GET", spaceId, "", laptop))).json();
    assert.deepEqual(info.devices.map((d) => d.id), [laptop.id]);
    assert.deepEqual([info.rotationDue, info.account.keyEpoch, info.account.pwChangedAt], [true, 2, w.clock.t]);
    assert.equal((await join(w, spaceId, pending.device, pending.body.ticket)).status, 401, "a ticket from before is dead");

    assert.equal((await signIn(w, c)).res.status, 401, "the old password");
    assert.equal((await signIn(w, c, { by: "rc", ip: "198.51.100.5" })).res.status, 401, "the old recovery code");
    // The envelopes sealed to the old account key are gone; the one that came with the reset is what a sign-in gets, so the
    // account can be opened at once (and is not lost with the laptop, should it die before it rotated).
    assert.deepEqual(sqlOfSpace(w, spaceId).exec("SELECT epoch, ct FROM envelopes WHERE deviceId = 'acct'").toArray(), [{ epoch: 1, ct: JSON.stringify(body.envelope) }]);
    const early = await signIn(w, next);
    assert.equal(early.res.status, 200);
    assert.deepEqual([early.body.vault, early.body.pub, early.body.envelope, early.body.epoch], [next.vaultPw, next.pub, body.envelope, 1]);
    assert.equal((await join(w, spaceId, early.device, early.body.ticket)).status, 201);

    // The key is still due a change, sealed to the new account key (which the rotator says: accountEpoch 2).
    const old = await w.fetch(spaceCall("POST", spaceId, "/rotate", laptop, { body: rotation(2, [laptop, early.device], next, { accountEpoch: 1 }) }));
    assert.deepEqual([old.status, (await old.json()).account], [409, { keyEpoch: 2 }]);
    assert.equal((await w.fetch(spaceCall("POST", spaceId, "/rotate", laptop, { body: rotation(2, [laptop, early.device], next, { accountEpoch: 2 }) }))).status, 200);
    const back = await signIn(w, next);
    assert.deepEqual([back.body.epoch, back.body.envelope.e], [2, 2]);
    assert.equal((await join(w, spaceId, back.device, back.body.ticket, { epoch: 2 })).status, 201);

    // Without a new recovery code the old one is simply gone.
    const bare = await credentials(c.name, { recovery: false });
    const again = await w.fetch(asMember("POST", "/v1/account/reset", laptop, spaceId, { body: resetBody(bare, laptop.id, { epoch: 2 }) }));
    { const { pwChangedAt, ...rest } = await again.json(); assert.deepEqual(rest, { keyEpoch: 3, removed: 2 }); assert.equal(typeof pwChangedAt, "number"); }
    assert.equal((await signIn(w, next, { by: "rc", ip: "198.51.100.6" })).res.status, 401);
    assert.equal((await (await w.fetch(asMember("GET", "/v1/account", laptop, spaceId))).json()).recovery, false);
});

test("sign out everywhere on the only device still makes a rotation due: the old account key could open the current one", async () => {
    const w = world();
    const { c, device, spaceId } = await signUp(w);
    const next = await credentials(c.name);
    const res = await w.fetch(asMember("POST", "/v1/account/reset", device, spaceId, { body: resetBody(next, device.id) }));
    { const { pwChangedAt, ...rest } = await res.json(); assert.deepEqual(rest, { keyEpoch: 2, removed: 0 }); assert.equal(typeof pwChangedAt, "number"); }
    const info = await (await w.fetch(spaceCall("GET", spaceId, "", device))).json();
    assert.equal(info.rotationDue, true);
    const blocked = await w.fetch(spaceCall("POST", spaceId, "/log", device, { body: { env: box(1) } }));
    assert.equal(await code(blocked), "rotation_due");
});

test("sign out everywhere and deletion have the safety actions' own limit, per presented token", async () => {
    const w = world({ limits: { safe: 1 } });
    const { c, device, spaceId } = await signUp(w);
    const next = await credentials(c.name);
    const body = resetBody(next, device.id);
    assert.equal((await w.fetch(asMember("POST", "/v1/account/reset", device, spaceId, { body }))).status, 200);
    const over = await w.fetch(asMember("POST", "/v1/account/reset", device, spaceId, { body }));
    assert.deepEqual([over.status, await code(over)], [429, "rate_limited"]);
    assert.equal((await w.fetch(asMember("DELETE", "/v1/account", device, spaceId, { body: { authKey: next.authKey } }))).status, 429);
    assert.equal(w.env.SAFE_RL.counts.get(`t:${device.tokenHash}`), 3);
});

// ---------------------------------------------------------------- deletion and the hold on the name

test("deleting the account takes a member device and the password proof; the space goes with it", async () => {
    const w = world();
    const { c, device, spaceId } = await signUp(w);
    const other = await signUp(w);
    await w.fetch(spaceCall("POST", spaceId, "/log", device, { body: { env: box(1) } }));
    const del = (d, sid, authKey, extra) => w.fetch(asMember("DELETE", "/v1/account", d, sid, { body: { authKey }, ...extra }));

    const noProof = await w.fetch(asMember("DELETE", "/v1/account", device, spaceId, { body: {} }));
    assert.deepEqual([noProof.status, await code(noProof)], [400, "bad_request"], "a member device alone is not enough");
    const wrong = await del(device, spaceId, key32());
    assert.deepEqual([wrong.status, await code(wrong)], [401, "denied"], "nor with a wrong proof");
    const notMember = await del(other.device, spaceId, c.authKey);
    assert.deepEqual([notMember.status, await code(notMember)], [401, "revoked"], "the proof alone is not enough either");
    const wrongAccount = await del(other.device, other.spaceId, c.authKey);
    assert.deepEqual([wrongAccount.status, await code(wrongAccount)], [401, "denied"], "another account's proof deletes nothing");
    assert.equal((await signIn(w, c, { ip: "198.51.100.10" })).res.status, 200);
    assert.equal((await signIn(w, other.c, { ip: "198.51.100.10" })).res.status, 200);

    // Wrong proofs here are guesses like any other: five, then a wait.
    for (let i = 0; i < GUESSES.free - 1; i++) assert.equal((await del(device, spaceId, key32())).status, 401);
    const wait = await del(device, spaceId, c.authKey);
    assert.deepEqual([wait.status, await code(wait)], [429, "wait"]);
    w.clock.t += GUESSES.waitMs;

    const done = await del(device, spaceId, c.authKey);
    assert.equal(done.status, 204);
    assert.deepEqual(w.env.SPACES.ctxs.get(spaceId).sql.tables(), [], "the space and everything in it is gone");
    assert.equal(w.env.SPACES.ctxs.get(spaceId).alarm, null);
    assert.equal((await w.fetch(spaceCall("GET", spaceId, "", device))).status, 401);
    assert.deepEqual(stored(w, c.name).a, { v: 1, name: c.name, deletedAt: w.clock.t, heldUntil: w.clock.t + NAME_HOLD_MS, spaceId }, "only the hold on the name is left");
    assert.equal((await signIn(w, c, { ip: "198.51.100.11" })).res.status, 401);
    assert.equal(isSalt((await (await start(w, c.name)).json()).kdf.salt), true);
    assert.notEqual((await (await start(w, c.name)).json()).kdf.salt, c.kdf.salt, "its salt is no longer answered");
});

test("a deleted account's name is held for 30 days, then free", async () => {
    const w = world();
    const { c, device, spaceId } = await signUp(w);
    assert.equal((await w.fetch(asMember("DELETE", "/v1/account", device, spaceId, { body: { authKey: c.authKey } }))).status, 204);
    const t0 = w.clock.t;
    const ctx = w.env.ACCOUNTS.ctxs.get(c.name);
    assert.equal(ctx.alarm, t0 + NAME_HOLD_MS);
    const tryName = async (ip) => {
        const d = await newDevice();
        const res = await w.fetch(req("POST", "/v1/account", { device: d, ip, body: signUpBody(await credentials(c.name), { device: d, spaceId: newSpaceId() }) }));
        return res.status;
    };
    assert.equal(await tryName("198.51.100.20"), 409, "at once");
    w.clock.t = t0 + NAME_HOLD_MS - 1;
    assert.equal(await tryName("198.51.100.21"), 409, "a millisecond before the 30 days are over");
    await runAlarm(w.env.ACCOUNTS, c.name);
    assert.ok(ctx.kv.has("a"), "an early alarm deletes nothing");
    w.clock.t = t0 + NAME_HOLD_MS;
    await runAlarm(w.env.ACCOUNTS, c.name);
    assert.equal(ctx.kv.size, 0, "the object is empty again");
    assert.equal(await tryName("198.51.100.22"), 201, "the name is free");
    // Even if the alarm never ran, the hold ends on time.
    const late = await signUp(w);
    await w.fetch(asMember("DELETE", "/v1/account", late.device, late.spaceId, { body: { authKey: late.c.authKey } }));
    w.clock.t += NAME_HOLD_MS;
    const d = await newDevice();
    assert.equal((await w.fetch(req("POST", "/v1/account", { device: d, ip: "198.51.100.23", body: signUpBody(await credentials(late.c.name), { device: d, spaceId: newSpaceId() }) }))).status, 201);
});

test("a deletion that stopped half way is finished by asking again, and only by a member of that space", async () => {
    const w = world();
    const { c, device, spaceId } = await signUp(w);
    // The account is deleted but the space's deletion never arrives.
    const spaces = w.env.SPACES;
    const realGet = spaces.get.bind(spaces);
    spaces.get = (id) => {
        const stub = realGet(id);
        return { fetch: (input, init) => (String(input instanceof Request ? input.url : input).endsWith("/dissolve") ? Promise.reject(new Error("lost")) : stub.fetch(input, init)) };
    };
    const errors = [];
    const log = console.error;
    console.error = (e) => errors.push(e);
    try {
        assert.equal((await w.fetch(asMember("DELETE", "/v1/account", device, spaceId, { body: { authKey: c.authKey } }))).status, 503);
    } finally {
        console.error = log;
        spaces.get = realGet;
    }
    assert.equal(errors.length, 1);
    assert.equal(stored(w, c.name).a.heldUntil > 0, true);
    assert.equal((await w.fetch(spaceCall("GET", spaceId, "", device))).status, 200, "the space is still there");
    const again = await w.fetch(asMember("DELETE", "/v1/account", device, spaceId, { body: { authKey: c.authKey } }));
    assert.equal(again.status, 204);
    assert.deepEqual(w.env.SPACES.ctxs.get(spaceId).sql.tables(), []);
});

// ---------------------------------------------------------------- more networks than are counted one by one

test("a name under attack from more networks than are counted one by one: the rest share one count, and no old count is forgotten", async () => {
    const cap = GUESSES.networks;
    assert.equal(cap, 1024);
    GUESSES.networks = 3;
    try {
        const w = world();
        const { c } = await signUp(w);
        const ip = (i) => `198.51.100.${i}`;
        // Three networks use four of their five tries each: the name now counts three networks.
        for (let i = 1; i <= 3; i++) for (let k = 0; k < GUESSES.free - 1; k++) assert.equal((await signIn(w, c, { proof: key32(), ip: ip(i) })).res.status, 401);
        // Every further network is counted together: five wrong tries between them, then they all wait.
        for (let i = 10; i < 12; i++) assert.equal((await signIn(w, c, { proof: key32(), ip: ip(i) })).res.status, 401, `network ${i}`);
        // A right sign-in from one of "the rest" is let in, and leaves their shared count as it is: it is not its to clear.
        assert.equal((await signIn(w, c, { ip: ip(20) })).res.status, 200);
        assert.equal(stored(w, c.name).f[OTHERS].n, 2);
        for (let i = 12; i < 10 + GUESSES.free; i++) assert.equal((await signIn(w, c, { proof: key32(), ip: ip(i) })).res.status, 401, `network ${i}`);
        const f = stored(w, c.name).f;
        assert.deepEqual(Object.keys(f).filter((k) => k !== OTHERS).length, 3);
        assert.equal(f[OTHERS].n, GUESSES.free);
        const fresh = await signIn(w, c, { proof: key32(), ip: ip(50) });
        assert.deepEqual([fresh.res.status, fresh.body.error.code], [429, "wait"], "a network never seen before waits with the rest");
        assert.equal((await signIn(w, c, { ip: ip(51) })).res.status, 429, "also with the right password: this is the price, a delay for new networks while the attack lasts");
        // The first three kept their counts: one more wrong try each and they wait too. Nothing was forgotten to make room.
        assert.equal((await signIn(w, c, { proof: key32(), ip: ip(1) })).res.status, 401);
        assert.equal((await signIn(w, c, { proof: key32(), ip: ip(1) })).res.status, 429);
        // A network with its own count is not held by the shared one: the right password works from it.
        assert.equal((await signIn(w, c, { ip: ip(2) })).res.status, 200);
        assert.equal(OTHERS in stored(w, c.name).f, true, "and its success doesn't clear the count of the others");
        // Once the attack is quiet for 15 minutes everything is forgotten.
        w.clock.t += GUESSES.maxWaitMs + GUESSES.windowMs + 1;
        assert.equal((await signIn(w, c, { ip: ip(60) })).res.status, 200);
    } finally {
        GUESSES.networks = cap;
    }
});

test("counted guesses on a real account are dropped 15 minutes after they stop counting, by the alarm", async () => {
    const w = world();
    const t0 = w.clock.t;
    const { c } = await signUp(w);
    const ctx = w.env.ACCOUNTS.ctxs.get(c.name);
    await signIn(w, c, { proof: key32() });
    assert.equal(Object.keys(stored(w, c.name).f).length, 1);
    assert.equal(ctx.alarm, t0 + GUESSES.windowMs + 1, "the alarm comes for the guesses first");
    w.clock.t = ctx.alarm;
    await runAlarm(w.env.ACCOUNTS, c.name);
    assert.deepEqual(stored(w, c.name).f, {}, "no hashed network is kept longer than that");
    assert.equal(ctx.alarm, t0 + ACCOUNT_IDLE_MS, "and then waits for the account's expiry again");
    assert.equal((await signIn(w, c)).res.status, 200);
});
