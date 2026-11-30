/**
 * Account steps shared by the tests: what a client holds for an account (its proofs and vaults, random bytes shaped like the
 * real ones), a sign-up, a sign-in, a join by ticket, and a member's calls with its space named in the header.
 */
import assert from "node:assert/strict";
import { randomBytes } from "node:crypto";
import { base64url } from "../src/http.js";
import { ACCOUNT_KEY_ID } from "../src/validate.js";
import { box, keyBox, makeDevice, req } from "./fakes.js";
import { newSpaceId } from "./link.js";

const random = (n) => base64url(new Uint8Array(randomBytes(n)));

/** 32 random bytes in base64url: a proof (`authKey`, `recAuth`) as a device derives it. */
export const key32 = () => random(32);
/** A vault: a 12-byte nonce and the sealed PKCS#8 key (138 bytes and a 16-byte tag). */
export const vault = () => ({ n: random(12), c: random(154) });
/** The default parameters with a new 16-byte salt. */
export const kdf = (over = {}) => ({ alg: "argon2id", m: 65536, t: 3, p: 1, salt: random(16), ...over });

let serial = 0;
/** A Stash name nobody used in this test file yet. */
export const freshName = (prefix = "listener") => `${prefix}_${(serial++).toString(36)}${randomBytes(3).toString("hex")}`;

/**
 * Everything a device made at sign-up: the name, the parameters, both proofs, both vaults and the account's key pair (its
 * public key, and something to seal envelopes to). `recovery: false` skips the recovery code.
 */
export async function credentials(name = freshName(), { recovery = true } = {}) {
    const key = await makeDevice("k");
    return { name, kdf: kdf(), authKey: key32(), vaultPw: vault(), pub: key.pub, ...(recovery ? { recAuth: key32(), vaultRc: vault() } : {}) };
}

/** The account's key envelope for `epoch`: a key envelope like a device's (the ephemeral key is any valid point here). */
export const accountEnvelope = (epoch, c) => keyBox(epoch, { pub: c.pub });

/** The body of `POST /v1/account` for `c`, around a new space with `device` or around `spaceId`. */
export function signUpBody(c, { device, spaceId, epoch = 1, record = { on: false, wording: "2026-11-28" } }) {
    const { name, kdf: k, authKey, vaultPw, pub, recAuth, vaultRc } = c;
    const space = device ? { create: { id: spaceId, device: { id: device.id, type: device.type, pub: device.pub, tokenHash: device.tokenHash, labelCt: box(1) } } } : { id: spaceId };
    return { name, kdf: k, authKey, vaultPw, pub, ...(recAuth ? { recAuth, vaultRc } : {}), record, envelope: accountEnvelope(epoch, c), space };
}

/** A device of `type` that hasn't joined anything. */
export async function newDevice(type = "phone") {
    return { ...(await makeDevice(type[0])), type };
}

/** A whole sign-up around a new space: `{ c, device, spaceId }`. A `web` device comes through the player. */
export async function signUp(w, { name, type = "phone", ip, recovery = true } = {}) {
    const c = await credentials(name, { recovery });
    const device = await newDevice(type);
    const spaceId = newSpaceId();
    const res = await w.fetch(req("POST", "/v1/account", { device, ip, player: type === "web", body: signUpBody(c, { device, spaceId }) }));
    assert.equal(res.status, 201, JSON.stringify(await res.clone().json()));
    return { c, device, spaceId, created: await res.json() };
}

/** `POST /v1/account/login` for a new device (or `device`), by password or by recovery proof: `{ device, res, body }`. */
export async function signIn(w, c, { type = "phone", device, ip, by = "pw", proof, player } = {}) {
    const d = device ?? (await newDevice(type));
    const given = proof ?? (by === "pw" ? c.authKey : c.recAuth);
    const res = await w.fetch(req("POST", "/v1/account/login", {
        ip,
        player: player ?? d.type === "web",
        body: { name: c.name, [by === "pw" ? "authKey" : "recAuth"]: given, device: { id: d.id, type: d.type, pub: d.pub, tokenHash: d.tokenHash } },
    }));
    return { device: d, res, body: await res.clone().json() };
}

/** `POST /v1/spaces/{sid}/join` as `device` with `ticket`. */
export function join(w, spaceId, device, ticket, { player, epoch = 1, ip } = {}) {
    return w.fetch(req("POST", `/v1/spaces/${spaceId}/join`, { device, ip, player: player ?? device.type === "web", body: { ticket, labelCt: box(epoch) } }));
}

/** Signs a new device in and joins it: the device, now a member. */
export async function addDevice(w, c, spaceId, { type = "phone", epoch = 1 } = {}) {
    const { device, res, body } = await signIn(w, c, { type });
    assert.equal(res.status, 200, JSON.stringify(body));
    const joined = await join(w, spaceId, device, body.ticket, { epoch });
    assert.equal(joined.status, 201, JSON.stringify(await joined.clone().json()));
    return device;
}

/** A member's account call: its token, and its space in `X-Stash-Space`. */
export function asMember(method, path, device, spaceId, { body, ip, player } = {}) {
    return req(method, path, { device, ip, body, player: player ?? device.type === "web", headers: { "X-Stash-Space": spaceId } });
}

/** A member's space call. */
export function spaceCall(method, spaceId, path, device, { body, player } = {}) {
    return req(method, `/v1/spaces/${spaceId}${path}`, { device, body, player: player ?? device.type === "web" });
}

/** The body of a rotation to `epoch` for `devices`, with the account's envelope unless `account` is false. */
export function rotation(epoch, devices, c, { account = true, accountEpoch = 1 } = {}) {
    const envelopes = Object.fromEntries(devices.map((d) => [d.id, keyBox(epoch, d)]));
    if (account) envelopes[ACCOUNT_KEY_ID] = accountEnvelope(epoch, c);
    return { epoch, envelopes, ...(account ? { accountEpoch } : {}) };
}

/**
 * The body of "sign out everywhere" for the new credentials `next`, kept device `keep`: the new key pair, proofs and vaults,
 * and the current space key (of `epoch`) sealed to the new account key.
 */
export function resetBody(next, keep, { epoch = 1 } = {}) {
    const { pub, kdf: k, authKey, vaultPw, recAuth, vaultRc } = next;
    return { pub, kdf: k, authKey, vaultPw, ...(recAuth ? { recAuth, vaultRc } : {}), envelope: accountEnvelope(epoch, next), keep };
}

/** The stored account (or tombstone) of `name`, and the guesses counted for it, straight from the object's storage. */
export const stored = (w, name) => ({ a: w.env.ACCOUNTS.ctxs.get(name)?.kv.get("a") ?? null, f: w.env.ACCOUNTS.ctxs.get(name)?.kv.get("f") ?? null });

/** Runs the alarm of an account's or a space's object, as the runtime does when its time comes. */
export const runAlarm = (ns, id) => ns.objects.get(id).alarm();

export const code = async (res) => (await res.clone().json()).error?.code;
