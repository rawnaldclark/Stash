/**
 * Tries the server on the real Discogs from this computer, as the app does from a phone: `npm run try`, or
 * `npm run try -- --stale`, which also sends a signature again when it is six minutes old. Prints what Discogs answers,
 * never a signature. Ten calls at most, spaced as the app spaces them.
 */
const SERVER = process.env.DISCOGS_SERVER_URL || "https://covers.stashfm.app/discogs";
const HEADERS = { "User-Agent": "Stash/1.0 +https://github.com/rawnaldclark/Stash" };
const wait = (ms) => new Promise((done) => setTimeout(done, ms));

async function sign(path) {
    const res = await fetch(`${SERVER}/sign/${path}`, { headers: HEADERS });
    if (!res.ok) {
        console.log(`${path}: the server said ${res.status} ${await res.text()}`);
        process.exit(1);
    }
    return res.json();
}

async function ask(what, url, authorization) {
    await wait(2_500);
    const res = await fetch(url, { headers: { ...HEADERS, Authorization: authorization } });
    const text = await res.text();
    const limit = ["", "-used", "-remaining"].map((h) => res.headers.get(`x-discogs-ratelimit${h}`)).join("/");
    let body = {};
    try {
        body = JSON.parse(text);
    } catch {}
    const holds = body.images
        ? `${body.images.length} pictures, ${body.images.filter((i) => /^https:\/\/i\.discogs\.com\/./.test(i.uri)).length} with an address on i.discogs.com`
        : body.versions
          ? `${body.versions.length} versions`
          : (body.message ?? text).slice(0, 120);
    console.log(`${what}: ${res.status} | limit/used/left ${limit} | ${holds}`);
    return { status: res.status, body };
}

const first = await sign("releases/249504");
const release = await ask("a release", first.url, first.authorization);
if (release.status !== 200) process.exit(1);

const versions = await sign("masters/96559/versions?format=Vinyl");
await ask("a master's vinyl versions", versions.url, versions.authorization);

const picture = release.body.images?.find((i) => i.uri)?.uri;
if (picture) {
    const res = await fetch(picture, { headers: HEADERS });
    console.log(`a picture, without any key: ${res.status} ${res.headers.get("content-type")}`);
}

for (const id of [1, 2, 3, 4]) {
    const { url, authorization } = await sign(`releases/${id}`);
    await ask(`release ${id}`, url, authorization);
}

await ask("the first signature on another address (should be refused)", "https://api.discogs.com/releases/5", first.authorization);
await ask("the first signature a second time", first.url, first.authorization);
if (process.argv.includes("--stale")) {
    await wait(6 * 60_000);
    await ask("the first signature, six minutes old (should be refused)", first.url, first.authorization);
}
