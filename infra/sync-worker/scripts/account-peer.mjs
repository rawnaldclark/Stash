#!/usr/bin/env node
/**
 * Accounts, end to end, with the real crypto (plan 2026-11-28 A1, task 6), against a running stash-sync:
 *
 *   wrangler dev --ip 127.0.0.1 --port 8796 --var PLAYER_KEY:dev-key --var ACCOUNT_SALT_KEY:dev-salt-key
 *   PLAYER_KEY=dev-key node scripts/account-peer.mjs                    # http://127.0.0.1:8796
 *   PLAYER_KEY=… node scripts/account-peer.mjs https://sync.example     # another origin
 *   node scripts/account-peer.mjs --vectors                             # writes test/fixtures/account-vectors.json, no server
 *
 * Three devices, each holding only what the real one would:
 *   "phone A" (type `phone`, calls directly, as the app does) creates the account around a new space and writes one
 *     encrypted mirror batch;
 *   "browser B" (type `web`) knows the Stash name and the password, nothing else. A browser reaches this Worker only through
 *     the player's Worker, which adds X-Stash-Player-Key and the browser's address; this script plays that part too, sending
 *     the same two headers on B's calls (and proving first that B without them is refused);
 *   "computer C" (type `desktop`, calls directly) signs in later to check what a sign-in is handed after each change.
 *
 * It prints PASS or FAIL per step and exits 1 on any FAIL. The account is deleted at the end; its name (random per run) stays
 * held for 30 days in that server's storage. The Worker counts 20 account calls a minute and 10 sign-ups a day per network:
 * leave a minute between runs, or start `wrangler dev` with a fresh `--persist-to` folder.
 */
import { createHash } from "node:crypto";
import { writeFileSync } from "node:fs";
import { fileURLToPath } from "node:url";
import {
    accountProof, b64, dataKey, derivePassword, deriveRecovery, KDF_DEFAULT, keyPairFromPkcs8, label, newKeyPair, open, openKey, openVault, random, recoveryCode, rotationProof,
    seal, sealKey, sealVault, stashKey, unb64,
} from "./account-crypto.mjs";
import { makeVectors } from "./account-vectors.mjs";

const args = process.argv.slice(2);
if (args[0] === "--vectors") {
    const path = args[1] ?? fileURLToPath(new URL("../test/fixtures/account-vectors.json", import.meta.url));
    writeFileSync(path, `${JSON.stringify(await makeVectors(), null, 2)}\n`);
    console.log(`wrote ${path}`);
    process.exit(0);
}

const ORIGIN = (args[0] ?? "http://127.0.0.1:8796").replace(/\/$/, "");
const PLAYER_KEY = process.env.PLAYER_KEY;
if (!PLAYER_KEY) {
    console.error("Set PLAYER_KEY (the value the Worker was started with) in the environment: the script forwards browser B's calls as the player does.");
    process.exit(2);
}

// ---------------------------------------------------------------- plumbing

const ALNUM = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
const alnum = (n) => Array.from(random(n), (b) => ALNUM[b % ALNUM.length]).join("");
const same = (a, b) => JSON.stringify(a) === JSON.stringify(b);
const equalBytes = (a, b) => Buffer.from(a).equals(Buffer.from(b));

/** A device as sync-v1 makes one: an id, a 32-byte token (the server gets its hash), a long-term P-256 key. */
async function newDevice(type, name) {
    const token = random(32);
    return { type, name, id: `d_${alnum(16)}`, token: b64(token), tokenHash: createHash("sha256").update(token).digest("base64url"), ...(await newKeyPair()) };
}
const record = (d) => ({ id: d.id, type: d.type, pub: d.pub, tokenHash: d.tokenHash });

/** The address the player would forward for browser B: one of a documentation range, new each run. */
const BROWSER_IP = `198.51.100.${1 + (random(1)[0] % 250)}`;

/** One call. `dev` signs it; a `web` device goes "through the player" (its key and the browser's address) unless `direct`. */
async function call(method, path, { body, dev, space, direct = false, via = dev } = {}) {
    const headers = {};
    if (via?.type === "web" && !direct) {
        headers["X-Stash-Player-Key"] = PLAYER_KEY;
        headers["X-Stash-Client-IP"] = BROWSER_IP;
    }
    if (dev) headers.Authorization = `Stash-Device ${dev.id}:${dev.token}`;
    if (space) headers["X-Stash-Space"] = space;
    if (body !== undefined) headers["content-type"] = "application/json";
    const res = await fetch(ORIGIN + path, { method, headers, body: body === undefined ? undefined : JSON.stringify(body) });
    const text = await res.text();
    return { status: res.status, body: text ? JSON.parse(text) : null };
}

let failures = 0;
let stepNo = 0;
/** Runs one step: PASS when `fn` returns without throwing. Later steps still run, and fail by themselves if they needed this one. */
async function step(who, what, fn) {
    stepNo++;
    const head = `${String(stepNo).padStart(2)}. [${who}] ${what}`;
    try {
        const note = await fn();
        console.log(`PASS ${head}${note ? `  (${note})` : ""}`);
    } catch (e) {
        failures++;
        console.log(`FAIL ${head}\n       ${e.message}`);
    }
}
function check(condition, message) {
    if (!condition) throw new Error(message);
}
const expectStatus = (r, status) => check(r.status === status, `HTTP ${r.status}, wanted ${status}: ${JSON.stringify(r.body)}${r.status === 429 ? " (rate limited: wait a minute between runs)" : ""}`);

// ---------------------------------------------------------------- what each device does

/** The account's `stash-key` for `epoch`: the key sealed to the account's public key, with the account's proof. */
async function accountEnvelope(spaceId, epoch, k, members, account) {
    const proof = await accountProof({ spaceId, epoch, k: b64(k), members: [...members].sort(), account });
    return sealKey({ spaceId, epoch, id: "acct", pub: account.pub, doc: stashKey(epoch, k, members, proof) });
}

/** Opens what a sign-in returned: the vault (with `wrapKey`), then the account's envelope, checking its proof. `{ account, k }`. */
async function openSignIn(name, body, wrapKey, which) {
    const account = await keyPairFromPkcs8(await openVault(wrapKey, body.vault, name, which));
    check(account.pub === body.pub, "the vault's key is not the account's public key");
    if (!body.envelope) return { account, k: null };
    const doc = await openKey({ spaceId: body.spaceId, id: "acct", privateKey: account.privateKey, pub: account.pub, env: body.envelope });
    check(doc.epoch === body.epoch, "the envelope is of another epoch");
    const proof = await accountProof({ spaceId: body.spaceId, epoch: doc.epoch, k: doc.k, members: doc.members, account });
    check(proof === doc.proof, "the account envelope's proof does not verify");
    return { account, k: unb64(doc.k), members: doc.members };
}

const signIn = (name, proof, dev, by = "authKey", opts = {}) => call("POST", "/v1/account/login", { via: dev, body: { name, [by]: b64(proof), device: record(dev) }, ...opts });

/** A rotation to `epoch` by `me`: the new key sealed to every device and to the account, labels and the snapshot re-sealed. */
async function rotationBody({ spaceId, epoch, previousK, devices, me, account, accountEpoch, snapshot }) {
    const k = random(32);
    const dk = await dataKey(k, spaceId);
    const members = devices.map((d) => d.id);
    const envelopes = {};
    for (const d of devices) {
        const proof = await rotationProof({ spaceId, epoch, id: d.id, k: b64(k), members: [...members].sort(), previousK });
        envelopes[d.id] = await sealKey({ spaceId, epoch, id: d.id, pub: d.pub, doc: stashKey(epoch, k, members, proof) });
    }
    const labels = {};
    for (const d of devices) labels[d.id] = await seal(dk, spaceId, epoch, `label:${d.id}`, label(d, d.name));
    const body = { epoch, envelopes, labels, snapshot: { uptoSeq: snapshot.uptoSeq, parts: [await seal(dk, spaceId, epoch, `snapshot:${snapshot.uptoSeq}:0/1`, snapshot)] } };
    const withAccount = { ...body, envelopes: { ...envelopes, acct: await accountEnvelope(spaceId, epoch, k, members, account) }, accountEpoch };
    return { k, dk, body, withAccount };
}

// ---------------------------------------------------------------- the run

const name = `peer_${Buffer.from(random(6)).toString("hex")}`;
const password = `staple-battery-${alnum(10)}`;
const newPassword = `horse-correct-${alnum(10)}`;
const A = await newDevice("phone", "Phone A");
const B = await newDevice("web", "Browser B");
const C = await newDevice("desktop", "Computer C");
console.log(`stash-sync at ${ORIGIN}; Stash name ${name}\n`);

// What only phone A holds at first.
const a = {};
// What browser B learns, from the server and its two secrets (the password, later the recovery code as its user wrote it down).
const b = {};
let recoveryAsWritten;

await step("A", "asks for the parameters of a name nobody has: the default ones and a salt, like a real account's", async () => {
    const r = await call("POST", "/v1/account/start", { body: { name } });
    expectStatus(r, 200);
    const { salt, ...rest } = r.body.kdf;
    check(same(rest, KDF_DEFAULT) && unb64(salt).length === 16, `not the default shape: ${JSON.stringify(r.body)}`);
    a.fakeSalt = salt;
});

await step("A", "creates the account around a new space (Argon2id 64 MiB, both vaults, the space key sealed to the account)", async () => {
    a.kdf = { ...KDF_DEFAULT, salt: b64(random(16)) };
    const pw = await derivePassword(password, a.kdf);
    a.account = await newKeyPair();
    const code = recoveryCode(random(15));
    recoveryAsWritten = code.toLowerCase().match(/.{4}/g).join("-");
    const rec = await deriveRecovery(code, a.kdf.salt);
    a.spaceId = `s_${b64(random(16))}`;
    a.k = random(32);
    a.dk = await dataKey(a.k, a.spaceId);
    const r = await call("POST", "/v1/account", {
        dev: A,
        body: {
            name,
            kdf: a.kdf,
            authKey: b64(pw.authKey),
            vaultPw: await sealVault(pw.wrapKey, a.account.pkcs8, name, "pw"),
            recAuth: b64(rec.recAuth),
            vaultRc: await sealVault(rec.recWrap, a.account.pkcs8, name, "rc"),
            pub: a.account.pub,
            record: { on: false, wording: "2026-11-28" },
            envelope: await accountEnvelope(a.spaceId, 1, a.k, [A.id], a.account),
            space: { create: { id: a.spaceId, device: { ...record(A), labelCt: await seal(a.dk, a.spaceId, 1, `label:${A.id}`, label(A, A.name)) } } },
        },
    });
    expectStatus(r, 201);
    check(r.body.spaceId === a.spaceId && r.body.epoch === 1 && r.body.keyEpoch === 1, JSON.stringify(r.body));
    return `expires ${new Date(r.body.expiresAt).toISOString().slice(0, 10)}`;
});

await step("A", "writes one encrypted mirror batch to the space's log", async () => {
    a.batch = { kind: "stash-mirror-ops", v: 1, device: A.id, ops: [{ t: "like", s: { title: "Teardrop", artist: "Massive Attack" }, on: true, at: [Date.now(), 0, A.id] }] };
    const r = await call("POST", `/v1/spaces/${a.spaceId}/log`, { dev: A, body: { env: await seal(a.dk, a.spaceId, 1, "log", a.batch) } });
    expectStatus(r, 201);
    check(r.body.seq === 1, JSON.stringify(r.body));
});

await step("B", "asks for the name's parameters: the account's own", async () => {
    const r = await call("POST", "/v1/account/start", { via: B, body: { name } });
    expectStatus(r, 200);
    check(same(r.body.kdf, a.kdf), "not the parameters A stored");
    check(r.body.kdf.salt !== a.fakeSalt, "the salt did not change when the account was made");
    b.kdf = r.body.kdf;
});

await step("B", "a wrong password and a name that doesn't exist are refused alike", async () => {
    const wrong = await derivePassword(`${password}x`, b.kdf);
    const r1 = await signIn(name, wrong.authKey, B);
    const r2 = await signIn(`nobody_${Buffer.from(random(6)).toString("hex")}`, random(32), B);
    expectStatus(r1, 401);
    check(r1.body.error.code === "denied", JSON.stringify(r1.body));
    check(r2.status === r1.status && same(r2.body, r1.body), `the unknown name answered ${r2.status} ${JSON.stringify(r2.body)}`);
});

await step("B", "a browser that calls around the player is refused", async () => {
    const pw = await derivePassword(password, b.kdf);
    b.pw = pw;
    expectStatus(await signIn(name, pw.authKey, B, "authKey", { direct: true }), 403);
});

await step("B", "signs in with the name and the password only", async () => {
    const r = await signIn(name, b.pw.authKey, B);
    expectStatus(r, 200);
    check(r.body.ticket && r.body.envelope && r.body.epoch === 1 && r.body.recovery === true, JSON.stringify(Object.keys(r.body)));
    b.login = r.body;
    b.spaceId = r.body.spaceId;
});

await step("B", "opens the vault with the key from its password, then the account's key envelope: it holds the space key", async () => {
    const opened = await openSignIn(name, b.login, b.pw.wrapKey, "pw");
    b.account = opened.account;
    b.k = opened.k;
    b.dk = await dataKey(b.k, b.spaceId);
    check(equalBytes(b.k, a.k), "B's key is not the one A made (the script compares; a real B can't, and needn't)");
    return `members ${opened.members.length}, proof verified`;
});

await step("B", "joins with the ticket, writing its own label under the data key; the ticket works once", async () => {
    const labelCt = await seal(b.dk, b.spaceId, 1, `label:${B.id}`, label(B, B.name));
    const r = await call("POST", `/v1/spaces/${b.spaceId}/join`, { dev: B, body: { ticket: b.login.ticket, labelCt } });
    expectStatus(r, 201);
    check(r.body.device === B.id && r.body.type === "web", JSON.stringify(r.body));
    expectStatus(await call("POST", `/v1/spaces/${b.spaceId}/join`, { dev: B, body: { ticket: b.login.ticket, labelCt } }), 401);
});

await step("B", "reads the log and decrypts what A wrote", async () => {
    const r = await call("GET", `/v1/spaces/${b.spaceId}/log/after/0`, { dev: B });
    expectStatus(r, 200);
    check(r.body.entries.length === 1 && r.body.entries[0].device === A.id, JSON.stringify(r.body));
    const batch = await open(b.dk, b.spaceId, "log", r.body.entries[0].env);
    check(same(batch, a.batch), `decrypted another document: ${JSON.stringify(batch)}`);
    return `"${batch.ops[0].s.title}" by ${batch.ops[0].s.artist}`;
});

await step("A", "sees B in the space and opens its label: the key in it is the one the server lists", async () => {
    const r = await call("GET", `/v1/spaces/${a.spaceId}`, { dev: A });
    expectStatus(r, 200);
    const row = r.body.devices.find((d) => d.id === B.id);
    check(row && r.body.account.name === name && r.body.account.keyEpoch === 1, JSON.stringify(r.body.account));
    const doc = await open(a.dk, a.spaceId, `label:${B.id}`, row.labelCt);
    check(doc.kind === "stash-label" && doc.deviceId === B.id && doc.pub === B.pub && doc.pub === row.pub, JSON.stringify(doc));
});

await step("A", "rotates the key: refused without the account's envelope, accepted with it", async () => {
    const snapshot = { kind: "stash-mirror-state", v: 1, uptoSeq: 1, likes: a.batch.ops.map(({ s, on, at }) => ({ s, on, at })), plays: [], playlists: [], joined: [] };
    const rot = await rotationBody({ spaceId: a.spaceId, epoch: 2, previousK: a.k, devices: [A, B], me: A, account: a.account, accountEpoch: 1, snapshot });
    const without = await call("POST", `/v1/spaces/${a.spaceId}/rotate`, { dev: A, body: rot.body });
    expectStatus(without, 409);
    check(without.body.error.code === "account_envelope" && without.body.account.keyEpoch === 1, JSON.stringify(without.body));
    expectStatus(await call("POST", `/v1/spaces/${a.spaceId}/rotate`, { dev: A, body: rot.withAccount }), 200);
    a.k1 = a.k;
    a.k = rot.k;
    a.dk = rot.dk;
    a.snapshot = snapshot;
});

await step("B", "reads its own key envelope for epoch 2 (the proof under the old key verifies) and the snapshot under the new key", async () => {
    const r = await call("GET", `/v1/spaces/${b.spaceId}/key/2`, { dev: B });
    expectStatus(r, 200);
    const doc = await openKey({ spaceId: b.spaceId, id: B.id, privateKey: B.privateKey, pub: B.pub, env: r.body.ct });
    const proof = await rotationProof({ spaceId: b.spaceId, epoch: 2, id: B.id, k: doc.k, members: doc.members, previousK: b.k });
    check(proof === doc.proof, "the rotation proof does not verify under the key of epoch 1");
    b.k = unb64(doc.k);
    b.dk = await dataKey(b.k, b.spaceId);
    const snap = await call("GET", `/v1/spaces/${b.spaceId}/snapshot/0`, { dev: B });
    expectStatus(snap, 200);
    const state = await open(b.dk, b.spaceId, "snapshot:1:0/1", snap.body.env);
    check(same(state.likes[0].s, a.batch.ops[0].s), JSON.stringify(state));
});

await step("C", "signs in after the rotation: the account's envelope is the new key's", async () => {
    const start = await call("POST", "/v1/account/start", { body: { name } });
    const pw = await derivePassword(password, start.body.kdf);
    const r = await signIn(name, pw.authKey, C);
    expectStatus(r, 200);
    check(r.body.epoch === 2 && r.body.envelope.e === 2 && r.body.older.length === 0, JSON.stringify({ epoch: r.body.epoch, older: r.body.older }));
    const opened = await openSignIn(name, r.body, pw.wrapKey, "pw");
    check(equalBytes(opened.k, b.k), "not the key the devices rotated to");
});

await step("B", "signs in again with the recovery code as its user wrote it down, and opens the recovery vault", async () => {
    const start = await call("POST", "/v1/account/start", { via: B, body: { name } });
    const rec = await deriveRecovery(recoveryAsWritten, start.body.kdf.salt);
    const r = await signIn(name, rec.recAuth, B, "recAuth");
    expectStatus(r, 200);
    const opened = await openSignIn(name, r.body, rec.recWrap, "rc");
    check(opened.account.pub === a.account.pub && equalBytes(opened.k, b.k), "the recovery vault opened to another key");
    b.account = opened.account;
    b.kdf = start.body.kdf;
    return recoveryAsWritten;
});

await step("B", "sets a new password; the old one stops working and the new one opens the new vault", async () => {
    const pw = await derivePassword(newPassword, b.kdf);
    const pkcs8 = await openVault(b.pw.wrapKey, b.login.vault, name, "pw");
    const r = await call("PUT", "/v1/account/password", { dev: B, space: b.spaceId, body: { kdf: b.kdf, authKey: b64(pw.authKey), vaultPw: await sealVault(pw.wrapKey, pkcs8, name, "pw") } });
    expectStatus(r, 200);
    expectStatus(await signIn(name, b.pw.authKey, C), 401);
    const again = await signIn(name, pw.authKey, C);
    expectStatus(again, 200);
    const opened = await openSignIn(name, again.body, pw.wrapKey, "pw");
    check(opened.account.pub === a.account.pub, "the new vault holds another key");
    const info = await call("GET", `/v1/spaces/${a.spaceId}`, { dev: A });
    check(info.body.account.pwChangedAt === r.body.pwChangedAt, "A is not told that the password changed");
    b.pw = pw;
});

await step("B", "signs out everywhere: a new account key, new vaults, every other device removed", async () => {
    const account = await newKeyPair();
    const kdf = { ...KDF_DEFAULT, salt: b64(random(16)) };
    const pw = await derivePassword(newPassword, kdf);
    const code = recoveryCode(random(15));
    const rec = await deriveRecovery(code, kdf.salt);
    const r = await call("POST", "/v1/account/reset", {
        dev: B,
        space: b.spaceId,
        body: {
            pub: account.pub, kdf, authKey: b64(pw.authKey), vaultPw: await sealVault(pw.wrapKey, account.pkcs8, name, "pw"),
            recAuth: b64(rec.recAuth), vaultRc: await sealVault(rec.recWrap, account.pkcs8, name, "rc"), keep: B.id,
            // The current key, sealed to the new account key: the account can be opened again before B has rotated.
            envelope: await accountEnvelope(b.spaceId, 2, b.k, [B.id], account),
        },
    });
    expectStatus(r, 200);
    check(r.body.keyEpoch === 2 && r.body.removed === 1, JSON.stringify(r.body));
    expectStatus(await call("GET", `/v1/spaces/${a.spaceId}`, { dev: A }), 401);
    b.oldAccount = b.account;
    b.account = account;
    b.pw = pw;
    b.kdf = kdf;
});

await step("C", "signs in before B rotated: the envelope that came with the sign-out opens with the new account key, not with the old", async () => {
    const start = await call("POST", "/v1/account/start", { body: { name } });
    check(same(start.body.kdf, b.kdf), "start does not answer the new parameters");
    const r = await signIn(name, b.pw.authKey, C);
    expectStatus(r, 200);
    check(r.body.pub === b.account.pub && r.body.epoch === 2 && r.body.ticket, JSON.stringify({ epoch: r.body.epoch, ticket: !!r.body.ticket }));
    const opened = await openSignIn(name, r.body, b.pw.wrapKey, "pw");
    check(equalBytes(opened.k, b.k), "not the space's current key");
    let openedWithOld = true;
    try {
        await openKey({ spaceId: r.body.spaceId, id: "acct", privateKey: b.oldAccount.privateKey, pub: b.oldAccount.pub, env: r.body.envelope });
    } catch {
        openedWithOld = false;
    }
    check(!openedWithOld, "the old account key still opens the envelope");
    const status = await call("GET", `/v1/spaces/${b.spaceId}`, { dev: B });
    check(status.body.rotationDue === true && status.body.account.keyEpoch === 2, JSON.stringify(status.body.account));
});

await step("B", "rotates the key, sealing it to the new account key", async () => {
    const snapshot = { ...a.snapshot };
    const rot = await rotationBody({ spaceId: b.spaceId, epoch: 3, previousK: b.k, devices: [B], me: B, account: b.account, accountEpoch: 2, snapshot });
    const stale = await call("POST", `/v1/spaces/${b.spaceId}/rotate`, { dev: B, body: { ...rot.withAccount, accountEpoch: 1 } });
    expectStatus(stale, 409);
    expectStatus(await call("POST", `/v1/spaces/${b.spaceId}/rotate`, { dev: B, body: rot.withAccount }), 200);
    b.k = rot.k;
    b.dk = rot.dk;
});

await step("C", "signs in, opens the new vault and the new envelope, joins, and reads the library A started", async () => {
    const pw = await derivePassword(newPassword, b.kdf);
    const r = await signIn(name, pw.authKey, C);
    expectStatus(r, 200);
    const opened = await openSignIn(name, r.body, pw.wrapKey, "pw");
    check(opened.account.pub === b.account.pub && r.body.epoch === 3 && equalBytes(opened.k, b.k), "not the key B rotated to");
    const dk = await dataKey(opened.k, r.body.spaceId);
    const joined = await call("POST", `/v1/spaces/${r.body.spaceId}/join`, { dev: C, body: { ticket: r.body.ticket, labelCt: await seal(dk, r.body.spaceId, 3, `label:${C.id}`, label(C, C.name)) } });
    expectStatus(joined, 201);
    const snap = await call("GET", `/v1/spaces/${r.body.spaceId}/snapshot/0`, { dev: C });
    expectStatus(snap, 200);
    const state = await open(dk, r.body.spaceId, "snapshot:1:0/1", snap.body.env);
    check(same(state.likes[0].s, a.batch.ops[0].s), JSON.stringify(state));
    // The old account key opens nothing that is stored now.
    let openedWithOld = true;
    try {
        await openKey({ spaceId: r.body.spaceId, id: "acct", privateKey: b.oldAccount.privateKey, pub: b.oldAccount.pub, env: r.body.envelope });
    } catch {
        openedWithOld = false;
    }
    check(!openedWithOld, "the old account key still opens the envelope");
    return `"${state.likes[0].s.title}" is there`;
});

await step("B", "the account page lists both devices; then the account is deleted with the password proof, and its name stays held", async () => {
    const page = await call("GET", "/v1/account", { dev: B, space: b.spaceId });
    expectStatus(page, 200);
    check(page.body.name === name && page.body.devices.length === 2 && page.body.recovery === true, JSON.stringify(page.body));
    expectStatus(await call("DELETE", "/v1/account", { dev: B, space: b.spaceId, body: { authKey: b64(random(32)) } }), 401);
    expectStatus(await call("DELETE", "/v1/account", { dev: B, space: b.spaceId, body: { authKey: b64(b.pw.authKey) } }), 204);
    expectStatus(await call("GET", `/v1/spaces/${b.spaceId}`, { dev: B }), 401);
    const start = await call("POST", "/v1/account/start", { via: B, body: { name } });
    check(start.body.kdf.salt === a.fakeSalt, "a deleted name is not answered like one nobody has");
    expectStatus(await signIn(name, b.pw.authKey, C), 401);
    const D = await newDevice("phone", "Phone D");
    const k = random(32);
    const spaceId = `s_${b64(random(16))}`;
    const again = await call("POST", "/v1/account", {
        dev: D,
        body: {
            name, kdf: b.kdf, authKey: b64(random(32)), vaultPw: await sealVault(random(32), b.account.pkcs8, name, "pw"), pub: b.account.pub, record: null,
            envelope: await accountEnvelope(spaceId, 1, k, [D.id], b.account),
            space: { create: { id: spaceId, device: { ...record(D), labelCt: await seal(await dataKey(k, spaceId), spaceId, 1, `label:${D.id}`, label(D, D.name)) } } },
        },
    });
    expectStatus(again, 409);
    check(again.body.error.code === "taken", JSON.stringify(again.body));
});

console.log(failures ? `\n${failures} step(s) FAILED` : `\nall ${stepNo} steps passed`);
process.exit(failures ? 1 : 0);
