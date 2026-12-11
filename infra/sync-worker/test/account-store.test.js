/**
 * What the server keeps for an account and its space (plan 2026-11-28 A1): this walks every stored field of an Account object
 * and every column of every row of a space, and each one must be on the list below as a hash, a public key, ciphertext or
 * metadata. A field nobody listed fails the test, so adding one means deciding here what it is. It also checks that nothing a
 * client only ever sends to prove itself (a password proof, a recovery proof, a device token, a join ticket) is kept as sent,
 * and that no network address is.
 */
import { test } from "node:test";
import assert from "node:assert/strict";
import { GUESSES } from "../src/account.js";
import { fromBase64url, tokenHashOf } from "../src/http.js";
import { ACCOUNT_KEY_ID, cleanBox, isAccountName, isDeviceId, isPub, isSalt, isSpaceId } from "../src/validate.js";
import { box, req, world } from "./fakes.js";
import { joinBrowser } from "./link.js";
import { addDevice, asMember, credentials, freshName, key32, rotation, signIn, signUp, spaceCall, stored, vault } from "./account-kit.js";

// ---------------------------------------------------------------- what a stored value may be

const isInt = (v) => Number.isSafeInteger(v) && v >= 0;
/** A time in the test's range: the clock starts in October 2025. */
const isTime = (v) => isInt(v) && v > 1_700_000_000_000 && v < 1_900_000_000_000;
/** base64url(SHA-256(...)): 43 characters that decode to 32 bytes. */
const isHash = (v) => typeof v === "string" && /^[A-Za-z0-9_-]{43}$/.test(v) && fromBase64url(v)?.length === 32;
const exactly = (v, keys) => !!v && typeof v === "object" && !Array.isArray(v) && JSON.stringify(Object.keys(v).sort()) === JSON.stringify([...keys].sort());
/** Sealed on a device: an envelope `{ e, n, c }`, nothing else in it. */
const isSealed = (v) => exactly(v, ["e", "n", "c"]) && !!cleanBox(v, 2 ** 21);
/** A key envelope: sealed, with the sender's ephemeral public key. */
const isKeyEnvelope = (v) => exactly(v, ["e", "n", "c", "p"]) && !!cleanBox(v, 2 ** 21, { pub: true });
/** A vault: `{ n, c }`, sealed under a key the server never has. */
const isVault = (v) => exactly(v, ["n", "c"]) && /^[A-Za-z0-9_-]{16}$/.test(v.n) && /^[A-Za-z0-9_-]{22,1024}$/.test(v.c);
const json = (check) => (v) => typeof v === "string" && check(JSON.parse(v));

/** Each kind with the reason it may be kept. `walk` reports the kind of every leaf, and fails on a leaf with none. */
const KINDS = ["hash", "public key", "ciphertext", "metadata"];
const leaf = (kind, check) => {
    assert.ok(KINDS.includes(kind));
    return { kind, check };
};
const meta = (check) => leaf("metadata", check);

/** Walks `value` against `shape` (a leaf, an object of shapes, or `[shape]` for a list), collecting `path: kind`. */
function walk(value, shape, path, out) {
    if (shape.kind) {
        assert.ok(shape.check(value), `${path} is not ${shape.kind}: ${JSON.stringify(value)}`);
        out.push([path, shape.kind]);
        return;
    }
    if (Array.isArray(shape)) {
        assert.ok(Array.isArray(value), `${path} is a list`);
        value.forEach((v, i) => walk(v, shape[0], `${path}[${i}]`, out));
        return;
    }
    assert.ok(value && typeof value === "object" && !Array.isArray(value), `${path} is an object`);
    for (const key of Object.keys(value)) assert.ok(Object.hasOwn(shape, key), `${path}.${key} is stored but nobody said what it is`);
    for (const [key, sub] of Object.entries(shape)) {
        assert.ok(Object.hasOwn(value, key), `${path}.${key} is missing`);
        walk(value[key], sub, `${path}.${key}`, out);
    }
}

const optional = (shape) => ({ kind: shape.kind, check: (v) => v === null || shape.check(v) });

/** An account: the plan's fields, plus `pwChangedAt` and the sign-ins waiting to join. */
const ACCOUNT = {
    v: meta((v) => v === 1),
    name: meta(isAccountName),
    createdAt: meta(isTime),
    lastSeenAt: meta(isTime),
    kdf: { alg: meta((v) => v === "argon2id"), m: meta(isInt), t: meta(isInt), p: meta(isInt), salt: meta(isSalt) },
    authHash: leaf("hash", isHash),
    recHash: optional(leaf("hash", isHash)),
    vaultPw: leaf("ciphertext", isVault),
    vaultRc: optional(leaf("ciphertext", isVault)),
    pub: leaf("public key", isPub),
    keyEpoch: meta(isInt),
    spaceId: meta(isSpaceId),
    listenerId: meta((v) => v === null),
    record: { on: meta((v) => typeof v === "boolean"), at: meta(isTime), wording: meta((v) => /^[A-Za-z0-9._-]{1,32}$/.test(v)) },
    pwChangedAt: meta(isTime),
    tickets: [{
        h: leaf("hash", isHash),
        device: { id: meta(isDeviceId), type: meta((v) => ["phone", "web", "desktop"].includes(v)), tokenHash: leaf("hash", isHash), pub: leaf("public key", isPub) },
        exp: meta(isTime),
        used: meta((v) => typeof v === "boolean"),
    }],
};
/** What is left of a deleted account for 30 days. */
const TOMBSTONE = { v: meta((v) => v === 1), name: meta(isAccountName), deletedAt: meta(isTime), heldUntil: meta(isTime), spaceId: meta(isSpaceId) };
/** One network's wrong guesses; the network itself is the map's key, a keyed hash. */
const FAIL = { n: meta(isInt), at: meta(isTime), until: meta((v) => v === 0 || isTime(v)) };

const idOrAccount = (v) => isDeviceId(v) || v === ACCOUNT_KEY_ID;
/** Every table of a space and every column of it. */
const SPACE = {
    meta: { id: meta((v) => v === 1), spaceId: meta(isSpaceId), createdAt: meta(isTime), epoch: meta(isInt), rotationDue: meta(isInt), compactDue: meta(isInt), bytesUsed: meta(isInt), head: meta(isInt), snapUpto: meta(isInt) },
    devices: {
        id: meta(isDeviceId), type: meta((v) => ["phone", "web", "desktop"].includes(v)), tokenHash: leaf("hash", isHash), pub: leaf("public key", isPub),
        labelCt: leaf("ciphertext", json(isSealed)), addedAt: meta(isTime), lastSeenAt: meta(isTime), writesToday: meta(isInt), day: meta(isInt),
    },
    envelopes: { deviceId: meta(idOrAccount), epoch: meta(isInt), ct: leaf("ciphertext", json(isKeyEnvelope)) },
    log: { seq: meta(isInt), deviceId: meta(isDeviceId), epoch: meta(isInt), serverAt: meta(isTime), body: leaf("ciphertext", json(isSealed)) },
    snapshot: { staged: meta(isInt), part: meta(isInt), count: meta(isInt), uptoSeq: meta(isInt), epoch: meta(isInt), serverAt: meta(isTime), body: leaf("ciphertext", json(isSealed)) },
    slots: { name: meta((v) => /^(config|(now|queue):[A-Za-z0-9_-]{8,64})$/.test(v)), deviceId: meta(isDeviceId), epoch: meta(isInt), serverAt: meta(isTime), body: leaf("ciphertext", json(isSealed)) },
    inbox: { sendId: meta(isDeviceId), toDevice: meta(isDeviceId), fromDevice: meta(isDeviceId), part: meta(isInt), count: meta(isInt), epoch: meta(isInt), serverAt: meta(isTime), body: leaf("ciphertext", json(isSealed)) },
    stagedBy: { id: meta((v) => v === 1), deviceId: meta(isDeviceId) },
    account: { id: meta((v) => v === 1), name: meta(isAccountName), keyEpoch: meta(isInt), attachedAt: meta(isTime), toldAt: meta(isTime), pwChangedAt: meta((v) => v === 0 || isTime(v)) },
    /** Playlist covers: sealed under keys only the mirror's documents carry (epoch 0), their size and upload time. */
    covers: { cid: meta(isDeviceId), size: meta(isInt), uploadedAt: meta(isTime), body: leaf("ciphertext", json((v) => isSealed(v) && v.e === 0)) },
};

/** Every row of every table of a space's storage, walked; returns `path: kind` for each column of each row. */
function walkSpace(sql, out) {
    const seen = [];
    for (const table of sql.tables()) {
        assert.ok(Object.hasOwn(SPACE, table), `table ${table} is stored but nobody said what it holds`);
        const columns = sql.db.prepare(`SELECT name FROM pragma_table_info('${table}')`).all().map((r) => r.name);
        assert.deepEqual(columns.sort(), Object.keys(SPACE[table]).sort(), `the columns of ${table}`);
        const rows = sql.exec(`SELECT * FROM "${table}"`).toArray();
        rows.forEach((row, i) => walk(row, SPACE[table], `${table}[${i}]`, out));
        if (rows.length) seen.push(table);
    }
    return seen;
}

test("nothing readable is stored: every field of an account and of its space is a hash, a public key, ciphertext or metadata", async () => {
    const w = world();
    const ip = "203.0.113.77";
    // An account that has done everything: three kinds of device, a password change, a new recovery code, the listening
    // choice, a sign-in waiting to join, wrong guesses, two rotations, and every kind of thing a space stores.
    const { c, device: phone, spaceId } = await signUp(w, { ip });
    const laptop = await addDevice(w, c, spaceId, { type: "desktop" });
    const browser = await addDevice(w, c, spaceId, { type: "web" });
    const paired = (await joinBrowser(w, spaceId, phone)).device;
    const secrets = [c.authKey, c.recAuth, phone.token, laptop.token, browser.token, paired.token];
    const next = { kdf: c.kdf, authKey: key32(), vaultPw: vault() };
    const code2 = { recAuth: key32(), vaultRc: vault() };
    assert.equal((await w.fetch(asMember("PUT", "/v1/account/password", phone, spaceId, { body: next, ip }))).status, 200);
    assert.equal((await w.fetch(asMember("PUT", "/v1/account/recovery", phone, spaceId, { body: code2, ip }))).status, 204);
    assert.equal((await w.fetch(asMember("PUT", "/v1/account/record", phone, spaceId, { body: { on: true, wording: "2026-11-28" }, ip }))).status, 200);
    secrets.push(next.authKey, code2.recAuth);
    const now = { ...c, ...next, ...code2 };
    const all = [phone, laptop, browser, { ...paired, type: "web" }];
    const call = async (method, path, device, body) => {
        const res = await w.fetch(spaceCall(method, spaceId, path, device, { body }));
        assert.ok(res.status < 300, `${method} ${path}: ${res.status}`);
    };
    await call("POST", "/rotate", phone, rotation(2, all, now));
    await call("POST", "/log", phone, { env: box(2) });
    await call("PUT", "/snapshot/1/0/1", phone, { env: box(2) });
    await call("POST", "/log", laptop, { env: box(2) });
    await call("PUT", "/snapshot/2/0/2", laptop, { env: box(2) }); // one part of two: it stays staged
    await call("PUT", "/slots/config", phone, { env: box(2) });
    await call("PUT", "/slots/now", browser, { env: box(2) });
    await call("PUT", "/slots/queue", phone, { env: box(2, 500) });
    await call("PUT", `/inbox/${laptop.id}/send_0001/0/1`, phone, { env: box(2) });
    await call("PUT", "/covers/c_AAECAwQFBgcICQoLDA0ODw", browser, { env: box(0, 2000) });
    await call("PUT", "/devices/me/label", laptop, { labelCt: box(2) });
    await call("POST", "/rotate", laptop, { ...rotation(3, all, now), config: box(3) });
    await call("POST", "/log", phone, { env: box(3) }).catch(() => {}); // refused until a snapshot under the new key: nothing to store
    await call("PUT", "/snapshot/2/0/1", phone, { env: box(3) });
    await call("POST", "/log", phone, { env: box(3) });
    await call("PUT", "/slots/now", browser, { env: box(3) });
    await call("PUT", `/inbox/${phone.id}/send_0002/0/2`, laptop, { env: box(3) });
    const waiting = await signIn(w, now, { type: "phone", ip });
    assert.equal(waiting.res.status, 200);
    secrets.push(waiting.body.ticket, waiting.device.token);
    for (let i = 0; i < GUESSES.free + 1; i++) {
        const guess = key32();
        secrets.push(guess);
        await signIn(w, now, { proof: guess, ip: "198.51.100.200" });
    }

    // ---- the account
    const out = [];
    const { a, f } = stored(w, c.name);
    assert.deepEqual([...w.env.ACCOUNTS.ctxs.get(c.name).kv.keys()].sort(), ["a", "f"], "the object holds the account and the counted guesses, nothing else");
    assert.deepEqual(w.env.ACCOUNTS.ctxs.get(c.name).sql.tables(), []);
    walk(a, ACCOUNT, "account", out);
    assert.equal(a.tickets.length, 1);
    for (const [net, fail] of Object.entries(f)) {
        assert.match(net, /^[A-Za-z0-9_-]{16}$/, "a network is kept as a keyed hash");
        out.push([`fails.${net}`, "hash"]);
        walk(fail, FAIL, `fails.${net}`, out);
    }
    assert.equal(Object.keys(f).length, 1);
    // The hashes are hashes of what the device sent, and what it sent is not there.
    assert.equal(a.authHash, await tokenHashOf(next.authKey));
    assert.equal(a.recHash, await tokenHashOf(code2.recAuth));
    assert.equal(a.tickets[0].h, await tokenHashOf(waiting.body.ticket));
    assert.equal(a.tickets[0].device.tokenHash, await tokenHashOf(waiting.device.token));
    assert.deepEqual([a.vaultPw, a.vaultRc, a.pub], [next.vaultPw, code2.vaultRc, c.pub], "the vaults and the public key are kept as sent");

    // ---- its space
    const sql = w.env.SPACES.ctxs.get(spaceId).sql;
    const tables = walkSpace(sql, out);
    assert.deepEqual(tables.sort(), Object.keys(SPACE).sort(), "the test filled every table, so every column was walked");
    assert.deepEqual([...w.env.SPACES.ctxs.get(spaceId).kv.keys()], [], "a space keeps nothing outside its tables");
    const acct = sql.exec("SELECT epoch FROM envelopes WHERE deviceId = ? ORDER BY epoch", ACCOUNT_KEY_ID).toArray().map((r) => r.epoch);
    assert.deepEqual(acct, [1, 2, 3], "the account's envelopes, one per epoch");

    // ---- every leaf has a kind, and all four kinds are there
    assert.ok(out.length > 100, `${out.length} stored values walked`);
    for (const [path, kind] of out) assert.ok(KINDS.includes(kind), path);
    assert.deepEqual([...new Set(out.map(([, kind]) => kind))].sort(), [...KINDS].sort());

    // ---- nothing sent to prove something is kept as sent, anywhere, and no address
    const dump = [];
    for (const ns of [w.env.ACCOUNTS, w.env.SPACES, w.env.PAIRS, w.env.QUOTAS]) {
        for (const ctx of ns.ctxs.values()) {
            dump.push(JSON.stringify([...ctx.kv.entries()]));
            for (const table of ctx.sql.tables()) dump.push(JSON.stringify(ctx.sql.exec(`SELECT * FROM "${table}"`).toArray()));
        }
    }
    const everything = dump.join("\n");
    assert.ok(everything.includes(a.authHash) && everything.includes(c.pub), "the dump is the real storage");
    for (const s of secrets) {
        assert.match(s, /^[A-Za-z0-9_-]{43}$/);
        assert.equal(everything.includes(s), false, "a proof, a token or a ticket is stored as it was sent");
        assert.equal(everything.includes(Buffer.from(s, "base64url").toString("hex")), false);
        assert.equal(everything.includes(Buffer.from(s, "base64url").toString("base64")), false);
    }
    for (const address of [ip, "198.51.100.200", "203.0.113.7"]) assert.equal(everything.includes(address), false, `the address ${address} is stored`);
});

test("a deleted account leaves the hold on its name and nothing else; a name nobody has leaves only counted guesses", async () => {
    const w = world();
    const { c, device, spaceId } = await signUp(w);
    await addDevice(w, c, spaceId, { type: "desktop" });
    assert.equal((await w.fetch(asMember("DELETE", "/v1/account", device, spaceId, { body: { authKey: c.authKey } }))).status, 204);
    const out = [];
    const ctx = w.env.ACCOUNTS.ctxs.get(c.name);
    assert.deepEqual([...ctx.kv.keys()], ["a"]);
    walk(ctx.kv.get("a"), TOMBSTONE, "tombstone", out);
    const left = JSON.stringify(ctx.kv.get("a"));
    for (const gone of [c.pub, c.vaultPw.c, c.vaultRc.c, c.kdf.salt, await tokenHashOf(c.authKey), await tokenHashOf(c.recAuth)]) assert.equal(left.includes(gone), false);
    assert.deepEqual(w.env.SPACES.ctxs.get(spaceId).sql.tables(), []);
    assert.equal(w.env.SPACES.ctxs.get(spaceId).kv.size, 0);

    const ghost = await credentials(freshName("nobody"));
    await signIn(w, ghost);
    const g = w.env.ACCOUNTS.ctxs.get(ghost.name);
    assert.deepEqual([...g.kv.keys()], ["f"]);
    for (const [net, fail] of Object.entries(g.kv.get("f"))) {
        assert.match(net, /^[A-Za-z0-9_-]{16}$/);
        walk(fail, FAIL, `fails.${net}`, out);
    }
    assert.equal(JSON.stringify([...g.kv.entries()]).includes(await tokenHashOf(ghost.authKey)), false, "not even the hash of a wrong guess is kept");
    assert.equal(out.every(([, kind]) => kind === "metadata"), true);
    await w.fetch(req("POST", "/v1/account/start", { body: { name: ghost.name } }));
});

test("the walk itself refuses what it should: an unlisted field, a secret in a hash's place, plaintext in a sealed one's", () => {
    const good = {
        v: 1, name: "listener", createdAt: 1_760_000_000_000, lastSeenAt: 1_760_000_000_000,
        kdf: { alg: "argon2id", m: 65536, t: 3, p: 1, salt: "AAAAAAAAAAAAAAAAAAAAAA" },
        authHash: "A".repeat(43), recHash: null, vaultPw: { n: "A".repeat(16), c: "A".repeat(40) }, vaultRc: null,
        pub: `B${"A".repeat(86)}`, keyEpoch: 1, spaceId: `s_${"A".repeat(22)}`, listenerId: null,
        record: { on: true, at: 1_760_000_000_000, wording: "v1" }, pwChangedAt: 1_760_000_000_000, tickets: [],
    };
    walk(good, ACCOUNT, "account", []);
    const refused = (change, what) => assert.throws(() => walk({ ...good, ...change }, ACCOUNT, "account", []), what);
    refused({ password: "hunter2hunter2" }, /nobody said what it is/);
    refused({ privateKey: "MIGH" }, /nobody said what it is/);
    refused({ authHash: "hunter2hunter2" }, /not hash/);
    refused({ authHash: undefined }, /not hash/);
    refused({ vaultPw: { n: "A".repeat(16), c: "A".repeat(40), key: "x" } }, /not ciphertext/);
    refused({ vaultPw: "the private key" }, /not ciphertext/);
    refused({ pub: "not a point" }, /not public key/);
    refused({ kdf: { ...good.kdf, password: "x" } }, /nobody said what it is/);
    assert.throws(() => walk({ ...SPACE_ROW, body: JSON.stringify({ kind: "stash-mirror-ops", ops: [] }) }, SPACE.log, "log[0]", []), /not ciphertext/);
    assert.throws(() => walk({ ...SPACE_ROW, note: "x" }, SPACE.log, "log[0]", []), /nobody said what it is/);
    walk(SPACE_ROW, SPACE.log, "log[0]", []);
});
const SPACE_ROW = { seq: 1, deviceId: "d_12345678", epoch: 1, serverAt: 1_760_000_000_000, body: JSON.stringify({ e: 1, n: "A".repeat(16), c: "A".repeat(40) }) };
