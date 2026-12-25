import { test } from "node:test";
import assert from "node:assert/strict";
import { existsSync, readFileSync, readdirSync } from "node:fs";
import { handle } from "../index.js";
import { prepare, resultsHtml, search, snippet, stem, termsOf } from "../search.js";
import { env, get, WIKI_INDEX } from "./fakes.js";

const DIST = new URL("../../dist/", import.meta.url);
const built = existsSync(new URL("wiki/search-index.json", DIST));
const skip = !built && "run npm run build first";

const small = prepare(WIKI_INDEX);
const headings = (index, query) => search(index, query).results.map((section) => section.heading);

test("a search finds the question that was asked, whatever form its words are in", () => {
    assert.equal(headings(small, "missing playlists")[0], "A playlist is missing");
    assert.equal(headings(small, "Songs don’t play")[0], "Songs won't play");
    assert.equal(headings(small, "EQUALIZERS")[0], "Use the equalizer");
    assert.equal(headings(small, "beyonce")[0], "Use the equalizer", "accents don't matter");
    assert.equal(headings(small, "crash")[0], "Fix a problem", "a page's extra words count");
    assert.equal(headings(small, "equalizre")[0], "Use the equalizer", "a typo finds the word it's nearest to");
    assert.deepEqual(headings(small, "xylophone"), []);
    assert.deepEqual(headings(small, "?!"), []);
});

test("words that say nothing are left out, unless there are no others", () => {
    assert.deepEqual(termsOf("Where are my playlists?"), ["playlist"]);
    assert.deepEqual(termsOf("how do I"), ["how", "do", "i"]);
    assert.deepEqual(termsOf("a playlist b"), ["playlist"]);
    assert.equal(termsOf("one two three four five six seven eight nine ten eleven twelve").length, 10);
    assert.equal(new Set(["download", "downloads", "downloaded", "downloading"].map(stem)).size, 1);
});

test("the text shown is cut around the word that was asked for, and marks it", () => {
    const long = `${"word ".repeat(60)}battery ${"more ".repeat(60)}`;
    const html = snippet(long, ["battery"]);
    assert.match(html, /^… .*<mark>battery<\/mark>.* …$/);
    assert.ok(html.length < 220);
    assert.equal(snippet("Short.", ["battery"]), "Short.");
});

test("/search answers anyone, keeps nothing, and escapes what was typed and what it found", async () => {
    const res = await handle(get("/search?q=playlist+missing"), env());
    assert.equal(res.status, 200);
    assert.equal(res.headers.get("cache-control"), "no-store");
    assert.equal(res.headers.get("set-cookie"), null);
    const page = await res.text();
    assert.match(page, /value="playlist missing"/);
    assert.match(page, /<a href="\/wiki\/sync#a-playlist-is-missing">A <mark>playlist<\/mark> is <mark>missing<\/mark><\/a><span class="where">Sync<\/span>/);
    assert.match(page, /&lt;<mark>playlists<\/mark>&gt;/);
    assert.doesNotMatch(page, /NOTHING FOR|ASKED MOST/);

    const none = await (await handle(get(`/search?q=${encodeURIComponent('<b onx="1">zzzzzz')}`), env())).text();
    assert.match(none, /NOTHING FOR <span data-fill="q">&lt;b onx="1"&gt;zzzzzz/);
    assert.match(none, /value="<b onx=&quot;1&quot;>zzzzzz"/);
    assert.doesNotMatch(none, />[^<]*<b onx|<ol/);

    for (const path of ["/search", "/search?q=", "/search?q=%20"]) {
        const empty = await (await handle(get(path), env())).text();
        assert.match(empty, /ASKED MOST/, path);
        assert.doesNotMatch(empty, /NOTHING FOR|<ol/, path);
    }
    assert.ok((await (await handle(get(`/search?q=${"a".repeat(5000)}`), env())).text()).length < 2000, "a very long search is cut");
});

test("a result can't bring markup or another address into the page", () => {
    const html = resultsHtml({ results: [{ page: 'a"b', name: "<i>n</i>", group: "g", heading: "<script>", slug: "x y", text: "<img src=x>" }], forms: [] });
    assert.equal(html, '<li><a href="/wiki/a%22b#x%20y">&lt;script&gt;</a><span class="where">&lt;i&gt;n&lt;/i&gt;</span><p>&lt;img src=x&gt;</p></li>');
});

test("the questions people ask most lead to their answers in the real wiki", { skip }, () => {
    const index = prepare(JSON.parse(readFileSync(new URL("wiki/search-index.json", DIST), "utf8")));
    const top = (query, count = 3) => search(index, query).results.slice(0, count).map(({ page, slug }) => (slug ? `${page}#${slug}` : page));
    for (const [query, answer] of [
        ["playlist missing", "sync#a-playlist-is-missing"],
        ["where are my downloads", "storage#where-are-my-downloaded-songs"],
        ["songs dont play", "fix#songs-wont-play"],
        ["will i get banned", "accounts#can-my-account-get-banned-for-using-stash"],
        ["how do i move to a new phone", "backup#move-to-a-new-phone"],
        ["sd card", "storage#save-to-a-folder-or-an-sd-card"],
        ["android auto", "play-on#use-stash-in-the-car-with-android-auto"],
        ["battery", "fix#stash-uses-a-lot-of-battery"],
        ["equaliser", "sound#use-the-equalizer"],
        ["wrong song", "player#the-wrong-song-or-version-plays"],
        ["iphone", "iphone"],
        ["apple music", "accounts#can-i-connect-apple-music-deezer-or-another-service"],
        ["delete my account", "stash-account#delete-my-account"],
    ]) assert.ok(top(query).includes(answer), `"${query}" gives ${top(query).join(", ")}`);
});

/*
 * The wiki's pages link to each other's questions, and a heading's address changes with its words. Nothing else would
 * say that a link had stopped working, so this follows every one of them through the build.
 */
test("every link inside the wiki, and every link to it, goes somewhere", { skip }, () => {
    const files = [...readdirSync(DIST).filter((name) => name.endsWith(".html")), ...["wiki", "gate", "gate/wiki"].flatMap((folder) => readdirSync(new URL(`${folder}/`, DIST)).filter((name) => name.endsWith(".html")).map((name) => `${folder}/${name}`))];
    const pages = new Map(files.map((name) => [`/${name.replace(/(^index)?\.html$/, "").replace(/^gate\/wiki\//, "wiki/")}`, readFileSync(new URL(name, DIST), "utf8")]));
    const ids = new Map([...pages].map(([path, html]) => [path, new Set([...html.matchAll(/\sid="([^"]+)"/g)].map((m) => m[1]))]));
    const served = new Set(["/access", "/request", "/player", "/admin", "/search", "/signout"]);
    const problems = [];
    let followed = 0;
    for (const [path, html] of pages) {
        const wiki = path.startsWith("/wiki") || path === "/gate/wiki-search";
        for (const [, href] of html.matchAll(/<a\s[^>]*?href="((?:\/(?!\/)|#)[^"]*)"/g)) {
            if (!wiki && !href.startsWith("/wiki")) continue;
            followed++;
            const [target, slug] = href.replace(/&amp;/g, "&").split("#");
            const to = target || path;
            if (served.has(to) || existsSync(new URL(`.${to}`, DIST)) && !pages.has(to) && to.includes(".")) continue;
            if (!pages.has(to)) problems.push(`${path}: no page ${href}`);
            else if (slug && !ids.get(to).has(decodeURIComponent(slug))) problems.push(`${path}: no such question ${href}`);
        }
        if (wiki) {
            const all = [...html.matchAll(/\sid="([^"]+)"/g)].map((m) => m[1]);
            if (new Set(all).size !== all.length) problems.push(`${path}: an id twice`);
            if (/<script(?![^>]*ld\+json)/i.test(html)) problems.push(`${path}: a script`);
        }
    }
    assert.deepEqual(problems, []);
    assert.ok(followed > 1000, `only ${followed} links found`);
});

test("a wiki page only suggests pages that exist", () => {
    const folder = new URL("../../src/content/wiki/", import.meta.url);
    const ids = new Set(readdirSync(folder).map((name) => name.replace(/\.md$/, "")));
    const front = [...ids].map((id) => [id, readFileSync(new URL(`${id}.md`, folder), "utf8").split("---")[1]]);
    for (const [id, yaml] of front) {
        const related = /^related: \[(.*)\]$/m.exec(yaml)?.[1].split(",").map((s) => s.trim()).filter(Boolean) ?? [];
        for (const other of related) assert.ok(ids.has(other) && other !== id, `${id} suggests ${other}`);
    }
    // The Worker takes links to a signed-in visitors' page out of the lists, not out of a sentence.
    const kept = front.filter(([, yaml]) => /^signedIn: true$/m.test(yaml)).map(([id]) => id);
    for (const [id] of front) {
        if (kept.includes(id)) continue;
        for (const other of kept) assert.ok(!readFileSync(new URL(`${id}.md`, folder), "utf8").includes(`/wiki/${other}`), `${id} links to ${other}, which is for signed-in visitors only`);
    }
    const places = front.map(([, yaml]) => `${/^group: (.*)$/m.exec(yaml)[1]} ${/^order: (.*)$/m.exec(yaml)[1]}`);
    assert.equal(new Set(places).size, places.length, "two pages in the same place in the menu");
});
