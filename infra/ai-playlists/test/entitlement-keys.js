import { generateKeyPairSync, sign, randomBytes } from "node:crypto";

/**
 * Test-only supporter tokens in the tip jar's exact format:
 *   base64url-no-pad(UTF-8 JSON payload) + "." + base64url-no-pad(Ed25519 signature over the ASCII first segment).
 * `publicKey` is what the relays take as ENTITLEMENT_PUBLIC_KEY: standard base64 of the raw 32-byte key.
 * The token format must match the tip jar's (infra/tipjar-worker/src/entitlement.js).
 */
export function keypair() {
    const { publicKey, privateKey } = generateKeyPairSync("ed25519");
    const raw = Buffer.from(publicKey.export({ format: "jwk" }).x, "base64url");
    return { publicKey: raw.toString("base64"), privateKey };
}

export const newTid = () => randomBytes(16).toString("hex");

/**
 * A signed Opus pass (infra/tipjar-worker/src/entitlement.js, mintOpusPass), good for an hour. Its donor handle is
 * its tid, so tidOf gives the subject its use is counted under. `over` replaces payload fields.
 */
export function pass(privateKey, over = {}) {
    const tid = newTid();
    const payload = { tier: "opus", exp: Math.floor(Date.now() / 1000) + 3600, sub: tid, tid, v: 1, ...over };
    const head = Buffer.from(JSON.stringify(payload), "utf8").toString("base64url");
    return `${head}.${sign(null, Buffer.from(head, "ascii"), privateKey).toString("base64url")}`;
}

/** A signed token; `over` replaces payload fields (undefined drops one). */
export function token(privateKey, over = {}) {
    const payload = { tier: "supporter", iat: Math.floor(Date.now() / 1000) - 60, tid: newTid(), v: 1, ...over };
    const head = Buffer.from(JSON.stringify(payload), "utf8").toString("base64url");
    return `${head}.${sign(null, Buffer.from(head, "ascii"), privateKey).toString("base64url")}`;
}

/** The tid inside a token (for revoking it in a test). */
export const tidOf = (t) => JSON.parse(Buffer.from(t.split(".")[0], "base64url").toString("utf8")).tid;
