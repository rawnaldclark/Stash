/**
 * Has one Discogs account approve Stash, once, and puts what Discogs gives back straight into this Worker's secrets:
 * `npm run approve`, on the owner's computer, with DISCOGS_KEY and DISCOGS_SECRET in the environment.
 *
 * The owner opens the address it prints, signs in to Discogs with the account that is to stand behind the lookups, and
 * presses Authorize. The token is tried on one lookup first, and kept only if that works. No key, token or secret is
 * printed or written to a file, here or by wrangler.
 */
import { spawn } from "node:child_process";
import { createServer } from "node:http";
import { fileURLToPath } from "node:url";
import { authorization } from "./src/oauth.js";

const API = "https://api.discogs.com";
const APPROVE = "https://www.discogs.com/oauth/authorize";
const HERE = "127.0.0.1:8788";
const AGENT = "Stash/1.0 +https://github.com/rawnaldclark/Stash";
/** How long Discogs keeps the request open. */
const WAIT_MS = 15 * 60_000;

const { DISCOGS_KEY: key, DISCOGS_SECRET: secret } = process.env;
if (!key || !secret) stop("DISCOGS_KEY and DISCOGS_SECRET have to be in the environment.");

const request = await token("GET", "/oauth/request_token", { extra: { oauth_callback: `http://${HERE}/approved` } });
const verifier = await approval(request.token);
const access = await token("POST", "/oauth/access_token", { ...request, extra: { oauth_verifier: verifier } });

const me = await ask("/oauth/identity", access);
const name = me.ok ? (await me.json()).username : `an account it wouldn't name (${me.status})`;
const tried = await ask("/releases/249504", access);
const release = tried.ok ? await tried.json() : null;
console.log(`Approved by: ${name}`);
console.log(`A lookup signed with it: ${tried.status} | limit ${tried.headers.get("x-discogs-ratelimit")} | ${release?.images?.filter((i) => i.uri).length ?? 0} pictures with an address`);
if (!release) stop("Discogs doesn't take a lookup signed with it, so nothing was kept.");

await keep({ DISCOGS_TOKEN: access.token, DISCOGS_TOKEN_SECRET: access.tokenSecret });
console.log("The token is in the server's secrets. `npm run try` checks the whole way.");
process.exit(0);

/** One of the two steps that answer with a token and its secret. */
async function token(method, path, signing) {
    const res = await ask(path, signing, method);
    const answer = new URLSearchParams(await res.text());
    const [token, tokenSecret] = [answer.get("oauth_token"), answer.get("oauth_token_secret")];
    if (!res.ok || !token || !tokenSecret) stop(`Discogs answered ${path} with ${res.status}, so nothing was kept.`);
    return { token, tokenSecret };
}

async function ask(path, signing, method = "GET") {
    const url = API + path;
    return fetch(url, {
        method,
        headers: {
            Authorization: await authorization({ method, url, key, secret, ...signing }),
            "Content-Type": "application/x-www-form-urlencoded",
            "User-Agent": AGENT,
        },
        signal: AbortSignal.timeout(20_000),
    });
}

/** Waits for the owner to press Authorize, which sends their browser back here with a code; or for the code typed in. */
function approval(requestToken) {
    return new Promise((done) => {
        const server = createServer((req, res) => {
            const url = new URL(req.url, `http://${HERE}`);
            const page = (text, status = 200) => {
                res.writeHead(status, { "Content-Type": "text/html; charset=utf-8", "Cache-Control": "no-store", "Referrer-Policy": "no-referrer" });
                res.end(`<!doctype html><title>Stash and Discogs</title><body style="font:18px/1.5 system-ui;max-width:32em;margin:4em auto">${text}`);
            };
            if (req.headers.host !== HERE) return page("Not here.", 404);
            if (url.pathname === "/") {
                return page(`<p>If Discogs showed a code instead of coming back here, type it in:</p>
                    <form action="/approved"><input type="hidden" name="oauth_token" value="${encodeURIComponent(requestToken)}">
                    <input name="oauth_verifier" autocomplete="off" autofocus> <button>Done</button></form>`);
            }
            if (url.pathname !== "/approved") return page("Not here.", 404);
            if (url.searchParams.get("denied") === requestToken) {
                page("<p>Discogs says it wasn't approved. Nothing was kept, and you can close this page.</p>");
                return setTimeout(() => stop("It wasn't approved, so nothing was kept."), 200);
            }
            const verifier = url.searchParams.get("oauth_verifier")?.trim();
            if (url.searchParams.get("oauth_token") !== requestToken || !verifier) return page("Not here.", 404);
            page("<p>Thank you. Stash is finishing up on this computer, and you can close this page.</p>");
            server.close();
            done(verifier);
        });
        server.on("error", (e) => stop(`This computer can't listen on ${HERE} (${e.code}).`));
        server.listen(8788, "127.0.0.1", () => {
            console.log(`Open this, signed in to Discogs with the account that is to approve Stash, and press Authorize:`);
            console.log(`${APPROVE}?oauth_token=${encodeURIComponent(requestToken)}`);
            console.log(`If Discogs shows a code instead of coming back, type it in at http://${HERE}/`);
        });
        setTimeout(() => stop("Nobody approved it within 15 minutes, so nothing was kept."), WAIT_MS).unref();
    });
}

/** Both at once, over wrangler's standard input: never an argument, a file or a log. */
function keep(secrets) {
    return new Promise((done) => {
        const wrangler = fileURLToPath(new URL("./node_modules/wrangler/bin/wrangler.js", import.meta.url));
        const { DISCOGS_KEY, DISCOGS_SECRET, ...env } = process.env;
        const put = spawn(process.execPath, [wrangler, "secret", "bulk"], {
            cwd: fileURLToPath(new URL(".", import.meta.url)),
            env: { ...env, WRANGLER_WRITE_LOGS: "false" },
            stdio: ["pipe", "inherit", "inherit"],
        });
        put.on("exit", (code) => (code === 0 ? done() : stop(`wrangler ended with ${code}: the token may not be in place.`)));
        put.stdin.end(JSON.stringify(secrets));
    });
}

function stop(why) {
    console.error(why);
    process.exit(1);
}
