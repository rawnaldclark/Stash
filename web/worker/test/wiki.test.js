import { beforeEach, test } from "node:test";
import assert from "node:assert/strict";
import { existsSync, readFileSync, readdirSync } from "node:fs";
import { handle } from "../index.js";
import { forgetAllAccess, signSession } from "../session.js";
import { env, fakeAssets, fakeKV, get, hashFor, PAGES, SECRET } from "./fakes.js";

/*
 * The wiki is for everyone, but a page can be for signed-in visitors only (signedIn in its front matter). Nobody else may
 * open it, find it, or see a link to it.
 */
beforeEach(forgetAllAccess);

async function signedIn(over = {}) {
    const h = await hashFor("supporter@example.com");
    return { e: env({ ACCESS_KV: fakeKV({ [`access:${h}`]: { source: "kofi" } }), ...over }), headers: { Cookie: `stash_access=${await signSession(SECRET, h)}` } };
}

test("the wiki is for everyone, with the links a signed-in visitors' page has only for them", async () => {
    const e = env();
    for (const path of ["/wiki", "/wiki/sync"]) {
        const res = await handle(get(path), e);
        assert.equal(res.status, 200, path);
        assert.equal(res.headers.get("cache-control"), "no-store", "it depends on who's asking");
        const page = await res.text();
        assert.match(page, /WIKI/);
        assert.doesNotMatch(page, /KEPT|\/wiki\/kept/, path);
    }
    assert.match(await (await handle(get("/wiki/sync"), e)).text(), /FIX/);
    const slash = await handle(get("/wiki/sync/"), e);
    assert.deepEqual([slash.status, slash.headers.get("location")], [307, "/wiki/sync"]);
    const { e: theirs, headers } = await signedIn();
    for (const path of ["/wiki", "/wiki/sync"]) assert.match(await (await handle(get(path, headers), theirs)).text(), /<a href="\/wiki\/kept"/, path);
    assert.doesNotMatch(await (await handle(get("/wiki/sync", headers), theirs)).text(), /FIX/);
});

test("a signed-in visitors' page opens for them, and is a 404 like any other for everyone else", async () => {
    const { e, headers } = await signedIn();
    const res = await handle(get("/wiki/kept", headers), e);
    assert.equal(res.status, 200);
    assert.equal(res.headers.get("cache-control"), "no-store");
    assert.match(await res.text(), /WIKI KEPT PAGE/);

    const [kept, missing] = await Promise.all(["/wiki/kept", "/wiki/no-such-page"].map((path) => handle(get(path), env())));
    assert.equal(kept.status, 404);
    assert.deepEqual([kept.status, [...kept.headers], await kept.text()], [missing.status, [...missing.headers], await missing.text()], "nothing says that it exists");
    assert.equal((await handle(get("/wiki/no-such-page", headers), e)).status, 404);
    // Its template has no address of its own, signed in or not.
    for (const path of ["/gate/wiki/kept", "/gate/wiki-index.json", "/wiki/../gate/wiki/kept", "/wiki/%2e%2e%2fgate%2fwiki%2fkept", "/wiki/wiki-search"]) {
        assert.equal((await handle(get(path, headers), e)).status, 404, path);
    }
    // Someone taken off the list is a visitor like any other.
    forgetAllAccess();
    assert.equal((await handle(get("/wiki/kept", headers), env())).status, 404);
});

test("the search looks through a signed-in visitors' page only for them", async () => {
    assert.match(await (await handle(get("/search?q=xylophone"), env())).text(), /NOTHING FOR/);
    assert.doesNotMatch(await (await handle(get("/search?q=kept+playlist"), env())).text(), /\/wiki\/kept/);
    const { e, headers } = await signedIn();
    const page = await (await handle(get("/search?q=xylophone", headers), e)).text();
    assert.match(page, /<a href="\/wiki\/kept">/);
    assert.match(await (await handle(get("/search?q=equalizer", headers), e)).text(), /\/wiki\/sound/, "along with everyone's pages");
    // The same Worker instance, straight after: still nothing for anyone else.
    assert.match(await (await handle(get("/search?q=xylophone"), e)).text(), /NOTHING FOR/);
});

test("when a session can't be checked, the wiki is still there, as everyone sees it", async () => {
    const { e, headers } = await signedIn();
    e.ACCESS_KV.get = e.ACCESS_KV.getWithMetadata = async () => {
        throw new Error("KV is down");
    };
    const res = await handle(get("/wiki", headers), e);
    assert.equal(res.status, 200);
    assert.doesNotMatch(await res.text(), /KEPT/);
});

const DIST = new URL("../../dist/", import.meta.url);
const skip = !existsSync(new URL("wiki/search-index.json", DIST)) && "run npm run build first";

test("in the real wiki, a signed-out visitor sees no word of a page that isn't for them", { skip }, async () => {
    const read = (name) => readFileSync(new URL(name, DIST), "utf8");
    const names = readdirSync(new URL("wiki/", DIST)).filter((name) => name.endsWith(".html"));
    const kept = readdirSync(new URL("gate/wiki/", DIST)).map((name) => name.replace(/\.html$/, ""));
    assert.deepEqual(kept, ["lossless"], "a new page here needs its words added below");
    const secret = /lossless/i;

    const built = {
        ...PAGES,
        "/wiki": read("wiki.html"),
        ...Object.fromEntries(names.map((name) => [`/wiki/${name.replace(/\.html$/, "")}`, read(`wiki/${name}`)])),
        ...Object.fromEntries(kept.map((id) => [`/gate/wiki/${id}`, read(`gate/wiki/${id}.html`)])),
    };
    const paths = Object.keys(built).filter((path) => path.startsWith("/wiki"));
    assert.ok(paths.length > 35, `only ${paths.length} pages`);
    const e = env({ ASSETS: fakeAssets(built) });
    for (const path of paths) {
        const res = await handle(get(path), e);
        assert.equal(res.status, 200, path);
        assert.ok(!secret.test(await res.text()), `${path} mentions it`);
    }
    for (const file of ["wiki/search-index.json", ...readdirSync(DIST).filter((name) => /^sitemap.*\.xml$/.test(name))]) assert.ok(!secret.test(read(file)), `${file} mentions it`);

    const theirs = await signedIn({ ASSETS: fakeAssets(built) });
    for (const path of ["/wiki", "/wiki/all", "/wiki/sound", "/wiki/sync"]) assert.match(await (await handle(get(path, theirs.headers), theirs.e)).text(), /href="\/wiki\/lossless/, path);
    const page = await (await handle(get("/wiki/lossless", theirs.headers), theirs.e)).text();
    assert.match(page, /Only for signed-in visitors/);
    assert.match(page, /<meta name="robots" content="noindex/);
    assert.match(page, /og:url" content="https:\/\/stashfm\.app\/wiki\/lossless"/, "its address is the public one");
});
