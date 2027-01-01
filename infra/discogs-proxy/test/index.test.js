import { test, beforeEach, afterEach } from "node:test";
import assert from "node:assert/strict";
import { createHmac } from "node:crypto";
import worker, { limitKey, lookup } from "../src/index.js";
import { authorization, signature } from "../src/oauth.js";

const SECRETS = {
    DISCOGS_KEY: "theConsumerKey",
    DISCOGS_SECRET: "theConsumerSecret",
    DISCOGS_TOKEN: "theToken",
    DISCOGS_TOKEN_SECRET: "theTokenSecret",
};

let realFetch;
beforeEach(() => {
    realFetch = globalThis.fetch;
    globalThis.fetch = async () => assert.fail("the server asked somebody itself");
});
afterEach(() => {
    globalThis.fetch = realFetch;
});

const get = (path, env = SECRETS, init = {}) =>
    worker.fetch(new Request(`https://covers.stashfm.app${path}`, { headers: { "CF-Connecting-IP": "203.0.113.7" }, ...init }), env);

/** An Authorization header's parts, decoded. */
const parts = (header) => Object.fromEntries([...header.matchAll(/(\w+)="([^"]*)"/g)].map(([, name, value]) => [name, decodeURIComponent(value)]));

test("a release is signed for its own address at Discogs", async () => {
    const res = await get("/discogs/sign/releases/249504");
    assert.equal(res.status, 200);
    assert.equal(res.headers.get("Cache-Control"), "no-store");
    const body = await res.json();
    assert.deepEqual(Object.keys(body), ["url", "authorization"]);
    assert.equal(body.url, "https://api.discogs.com/releases/249504");
    const oauth = parts(body.authorization);
    assert.equal(oauth.oauth_consumer_key, "theConsumerKey");
    assert.equal(oauth.oauth_signature_method, "HMAC-SHA1");
    assert.ok(Math.abs(Number(oauth.oauth_timestamp) - Date.now() / 1000) < 5);
    assert.equal(oauth.oauth_token, "theToken");
});

test("a master's versions are signed with their format and a hundred to a page", async () => {
    const { url } = await (await get("/discogs/sign/masters/38722/versions?format=Vinyl&page=9&sort=x")).json();
    assert.equal(url, "https://api.discogs.com/masters/38722/versions?format=Vinyl&per_page=100");
});

test("the signature is the one OAuth's own example gives", async () => {
    // OAuth Core 1.0, appendix A.5.
    const oauth = {
        oauth_consumer_key: "dpf43f3p2l4k3l03",
        oauth_token: "nnch734d00sl2jdk",
        oauth_signature_method: "HMAC-SHA1",
        oauth_timestamp: "1191242096",
        oauth_nonce: "kllo9940pd9333jh",
        oauth_version: "1.0",
    };
    const made = await signature("GET", "http://photos.example.net/photos?file=vacation.jpg&size=original", oauth, "kd94hf93k423kf44&pfkkdhi9sl3r4s00");
    assert.equal(made, "tR3+Ty81lMeYAr/Fid0kMTYa/WM=");
});

test("the header's signature covers the address, its query, the time and the nonce", async () => {
    const url = "https://api.discogs.com/masters/38722/versions?format=CD&per_page=100";
    const oauth = parts(await authorization({ url, key: "K", secret: "S", token: "T", tokenSecret: "TS" }, 1_798_400_000_999, "abc"));
    const params =
        "format=CD&oauth_consumer_key=K&oauth_nonce=abc&oauth_signature_method=HMAC-SHA1&oauth_timestamp=1798400000&oauth_token=T&oauth_version=1.0&per_page=100";
    const base = `GET&${encodeURIComponent("https://api.discogs.com/masters/38722/versions")}&${encodeURIComponent(params)}`;
    assert.equal(oauth.oauth_signature, createHmac("sha1", "S&TS").update(base).digest("base64"));
});

test("the approval's first step is signed before there is a token", async () => {
    const url = "https://api.discogs.com/oauth/request_token";
    const extra = { oauth_callback: "http://127.0.0.1:8788/approved" };
    const oauth = parts(await authorization({ url, key: "K", secret: "S", extra }, 1_798_400_000_999, "abc"));
    assert.ok(!("oauth_token" in oauth));
    const params =
        "oauth_callback=http%3A%2F%2F127.0.0.1%3A8788%2Fapproved&oauth_consumer_key=K&oauth_nonce=abc&oauth_signature_method=HMAC-SHA1&oauth_timestamp=1798400000&oauth_version=1.0";
    const base = `GET&${encodeURIComponent(url)}&${encodeURIComponent(params)}`;
    assert.equal(oauth.oauth_signature, createHmac("sha1", "S&").update(base).digest("base64"));
});

test("no two signatures are alike, and none holds a secret", async () => {
    const one = await (await get("/discogs/sign/releases/249504")).text();
    const two = await (await get("/discogs/sign/releases/249504")).text();
    assert.notEqual(one, two);
    for (const answer of [one, two]) {
        assert.ok(!answer.includes(SECRETS.DISCOGS_SECRET));
        assert.ok(!answer.includes(SECRETS.DISCOGS_TOKEN_SECRET));
    }
});

test("an album is searched for by its artist and title, and nothing else", async () => {
    const asked = "/discogs/sign/search?artist=Earth%2C%20Wind%20%26%20Fire&title=I%20Am%20(%27Live%27)&q=x&per_page=1&type=user&page=3";
    const { url, authorization: header } = await (await get(asked)).json();
    assert.equal(url, "https://api.discogs.com/database/search?artist=Earth%2C%20Wind%20%26%20Fire&release_title=I%20Am%20%28%27Live%27%29&per_page=50");
    // Discogs works the signature out again from the address it was sent: every parameter is in it.
    const oauth = parts(header);
    const { oauth_signature: made, ...rest } = oauth;
    assert.equal(made, await signature("GET", url, rest, `${SECRETS.DISCOGS_SECRET}&${SECRETS.DISCOGS_TOKEN_SECRET}`));
});

test("nothing but the three lookups is signed", async () => {
    for (const path of [
        "/",
        "/discogs/releases/249504",
        "/discogs/sign/database/search?q=x",
        "/discogs/sign/search",
        "/discogs/sign/search?artist=Nirvana",
        "/discogs/sign/search?artist=Nirvana&title=%20%20",
        "/discogs/sign/search/?artist=Nirvana&title=Nevermind",
        `/discogs/sign/search?artist=Nirvana&title=${"x".repeat(201)}`,
        "/discogs/sign/oauth/identity",
        "/discogs/sign/oauth/request_token",
        "/discogs/sign/releases/0",
        "/discogs/sign/releases/1/rating",
        "/discogs/sign/releases/1/",
        "/discogs/sign/releases/..%2Foauth%2Fidentity",
        "/discogs/sign/releases/12345678901",
        "/discogs/sign/masters/1",
        "/discogs/sign/masters/1/versions",
        "/discogs/sign/masters/1/versions?format=Cassette",
        "/discogs/sign/users/rawn/collection/folders",
    ]) {
        assert.equal((await get(path)).status, 404, path);
    }
    assert.equal((await get("/discogs/sign/releases/1", SECRETS, { method: "POST" })).status, 405);
    assert.equal(lookup(new URL("https://x/discogs/sign/releases/7?curr_abbr=USD")), "/releases/7");
});

test("without the key or an account's approval nothing is signed", async () => {
    for (const missing of Object.keys(SECRETS)) {
        const res = await get("/discogs/sign/releases/1", { ...SECRETS, [missing]: undefined });
        assert.equal(res.status, 401, missing);
        assert.deepEqual(await res.json(), { error: "not_configured" });
    }
});

test("one network asks only so often", async () => {
    const keys = [];
    const SIGN_RL = { limit: async ({ key }) => (keys.push(key), { success: keys.length < 2 }) };
    assert.equal((await get("/discogs/sign/releases/1", { ...SECRETS, SIGN_RL })).status, 200);
    const res = await get("/discogs/sign/releases/1", { ...SECRETS, SIGN_RL });
    assert.equal(res.status, 429);
    assert.equal(res.headers.get("Retry-After"), "60");
    assert.deepEqual(keys, ["203.0.113.7", "203.0.113.7"]);
    assert.equal(limitKey("2001:db8:aa:1::1"), limitKey("2001:db8:aa:2:3:4:5:6"));
    assert.notEqual(limitKey("2001:db8:aa::1"), limitKey("2001:db8:ab::1"));
    assert.equal(limitKey("::ffff:203.0.113.7"), "::ffff:203.0.113.7");
});
