/**
 * stashfm.app: the website's Worker. The site itself is static (Astro, ./dist, Workers Static Assets);
 * this adds the early-access gate in front of it, the sign-in flow and the admin page.
 *
 *   GET  /               the home page, with the goal: its web player section has the sign-in form, or (signed in)
 *                        a button to /player, and only a signed-in visitor gets the footer's Sign out button
 *   GET  /access         the early-access sign-in page (signed in: back to /)
 *   POST /access         email in -> a sign-in code by email, if that email has access (or the window is open,
 *                        open.js). The same answer either way,
 *                        with the stash_signin cookie that ties the code to this browser (session.js).
 *   POST /access/verify  email + code, from the browser that asked -> the stash_access cookie, then back to /
 *   GET  /request        the request-access form;  POST /request  stores the request (same answer either way)
 *   POST /signout        clears the cookie
 *   GET  /player         signed in with early access: a 2-minute ticket and a 302 to the web player (player.js).
 *                        Not signed in: the early-access sign-in page, which comes back to /player after signing in.
 *   GET|POST /admin      requests, the access list and the goal (Cloudflare Access + access-jwt.js)
 *   GET  /wiki, /wiki/*  the wiki, for everyone. A page marked signedIn (src/content.config.ts), and every link to it, is
 *                        there only for a signed-in visitor; for anyone else its address is a 404.
 *   GET  /search?q=...   the wiki's search: public, nothing stored or logged (search.js). The same rule.
 *   GET  /goal.json      this month's goal as data, { raised_cents, goal_cents, month }, for the app's Support card:
 *                        public, CORS *, 10 minutes at the edge (goal-json.js)
 *
 * Anything else goes to the static assets: files, /privacy and the 404 page are public, and any other HTML
 * page needs a session (so a page added later is private until isPublic says otherwise). Which paths
 * reach this Worker at all is `assets.run_worker_first` in wrangler.jsonc; the rest (/_astro/*, images,
 * fonts, robots.txt, the sitemap, /privacy) Cloudflare serves directly.
 *
 * Nothing on these pages reveals who has access: sending a code, a wrong code and requesting access answer
 * the same whether or not the email is on the list, and the KV writes and email behind them (issuing a code,
 * counting a wrong try, storing a request) run after the response, in ctx.waitUntil. What's left before the
 * response is the same for every email: the rate limits, two KV reads (the access list and the open-window
 * sign-ups, open.js) and an HMAC.
 *
 * Without its bindings, SESSION_SECRET and EMAIL_PEPPER (a Preview gets none: wrangler.jsonc "previews"), the
 * gate says signing in isn't working, and /admin refuses everyone; the pages themselves still load.
 */
import { teamDomain } from "./access-jwt.js";
import { adminRoute } from "./admin.js";
import { checkCode, cleanCode, issueCode } from "./codes.js";
import { clock, hashEmail, normalizeEmail, validEmail } from "./crypto.js";
import { codeEmail, sendEmail } from "./email.js";
import { currentGoal, goalTarget, goalView } from "./goal.js";
import { defaultEdgeCache, goalJson } from "./goal-json.js";
import { clientKey, readForm, sameOrigin } from "./http.js";
import { KEYS } from "./keys.js";
import { grantOpenAccess, isOpen, openFills, openSendAllowed } from "./open.js";
import { fetchAsset, fill, gatePage, personal, withSecurityHeaders } from "./pages.js";
import { authUrl, mintTicket, playerNext, playerOrigin, playerPath, playerReturn, playerSub, ticketKey } from "./player.js";
import { searchFills } from "./search.js";
import {
    asSigninId,
    clearedCookie,
    clearedSigninCookie,
    cookieValue,
    currentSession,
    hasAccess,
    isListed,
    newSigninId,
    readSession,
    rememberAccess,
    sessionCookie,
    sessionSecret,
    signinCookie,
    signinId,
    signSession,
} from "./session.js";

/** HTML pages anyone can see. Files (CSS, images, fonts, XML) are always public. */
const PUBLIC_PAGES = new Set(["/privacy", "/link"]);
const REQUEST_TTL_S = 30 * 24 * 3600;
const MAX_NOTE = 500;

export default {
    async fetch(request, env, ctx) {
        try {
            // /admin's forms may also go to the Access sign-in page (an expired session redirects there).
            const formAction = new URL(request.url).pathname === "/admin" ? teamDomain(env) : null;
            return withSecurityHeaders(await handle(request, env, ctx), { formAction });
        } catch (err) {
            console.error(err); // `wrangler tail`
            const url = new URL(request.url);
            try {
                return withSecurityHeaders(await problem(env, url, 503, "Something went wrong on our side. Try again in a minute."));
            } catch {
                return withSecurityHeaders(
                    new Response("Something went wrong. Try again in a minute.", { status: 503, headers: { "content-type": "text/plain; charset=utf-8", "Retry-After": "60" } }),
                );
            }
        }
    },
};

export async function handle(request, env, ctx, { fetchImpl, edgeCache = defaultEdgeCache() } = {}) {
    // Work that mustn't delay (or show in the timing of) the answer. Without a ctx (some tests), it's awaited
    // before handle returns instead.
    const pending = [];
    const later = (p) => (ctx ? ctx.waitUntil(p) : pending.push(p));
    const response = await route(request, env, later, fetchImpl, edgeCache);
    await Promise.all(pending);
    return response;
}

async function route(request, env, later, fetchImpl, edgeCache) {
    const url = new URL(request.url);
    const path = url.pathname;
    const method = request.method === "HEAD" ? "GET" : request.method;

    switch (path) {
        case "/":
            if (method !== "GET") return notAllowed("GET");
            return home(env, url, Boolean(await currentSession(request, env)));
        case "/access":
            if (method === "GET") {
                // ?next= is where to go after signing in: only ever /player (with a shared song, mix or Community page), see player.js.
                const back = playerReturn(url.searchParams.get("next"));
                return (await currentSession(request, env)) ? seeOther(back || "/") : front(env, url, back);
            }
            if (method === "POST") return sendCode(request, env, url, later);
            return notAllowed("GET, POST");
        case "/access/verify":
            if (method === "GET") return seeOther("/");
            if (method === "POST") return verify(request, env, url, later);
            return notAllowed("GET, POST");
        case "/request":
            if (method === "GET") return gatePage(env, url, "request");
            if (method === "POST") return requestAccess(request, env, url, later);
            return notAllowed("GET, POST");
        case "/signout":
            if (method === "GET") return seeOther("/");
            if (method === "POST") return signOut(request, env, url);
            return notAllowed("GET, POST");
        case "/admin":
            return adminRoute(request, env, url, method, fetchImpl);
        case "/player":
            if (method !== "GET") return notAllowed("GET");
            return player(request, env, url);
        case "/search":
            if (method !== "GET") return notAllowed("GET");
            return gatePage(env, url, "wiki-search", await searchFills(env, url, url.searchParams.get("q"), await wikiSignedIn(request, env)));
        case "/goal.json":
            return goalJson(request, env, method, later, edgeCache);
    }
    // The gate's own page templates are only ever served through the routes above (however the path is spelled).
    if (/^\/gate(?:[/.]|$)/.test(loosePath(path))) return env.ASSETS.fetch(new Request(new URL("/404-not-a-page", url.origin)));
    if (method === "GET" && /^\/wiki(?:\/|$)/.test(path)) return wiki(request, env, url);
    return staticSite(request, env, url);
}

/** Whether to show the wiki as signed-in visitors see it. If that can't be checked right now, it's the wiki everyone sees. */
async function wikiSignedIn(request, env) {
    try {
        return Boolean(await currentSession(request, env));
    } catch (err) {
        console.error("wiki: session not checked:", err && err.message);
        return false;
    }
}

/**
 * The wiki. Its pages carry links that only signed-in visitors get (data-if), so none is served without coming through
 * here. The pages those links lead to are built in /gate/wiki/, which has no address of its own.
 */
async function wiki(request, env, url) {
    const signedIn = await wikiSignedIn(request, env);
    // A redirect (/wiki/sync/ to /wiki/sync) is the browser's to follow, so the address it shows is right.
    let res = await env.ASSETS.fetch(new Request(new URL(url.pathname, url.origin), { redirect: "manual" }));
    const page = /^\/wiki\/([a-z0-9-]+)\/?$/.exec(url.pathname)?.[1];
    if (res.status === 404 && signedIn && page) {
        const kept = await fetchAsset(env, url, `/gate/wiki/${page}`);
        if (kept.status === 200) res = kept;
    }
    if (res.status !== 200 || !(res.headers.get("content-type") || "").includes("text/html")) return res;
    return personal(fill(res, { flags: { "signed-in": signedIn, "signed-out": !signedIn } }));
}

/** Files, public pages, redirects and 404s pass through; any other page needs a session. */
async function staticSite(request, env, url) {
    const res = await env.ASSETS.fetch(request);
    const html = (res.headers.get("content-type") || "").includes("text/html");
    if (res.status !== 200 || !html || PUBLIC_PAGES.has(url.pathname)) return res;
    if (await currentSession(request, env)) return personal(res);
    return seeOther("/");
}

/** A path as an asset lookup might read it: percent-decoded, repeated slashes merged, lowercased. */
function loosePath(path) {
    let p = path;
    try {
        p = decodeURIComponent(path);
    } catch {
        // not valid percent-encoding: check it as it is
    }
    return p.replace(/[\\/]+/g, "/").toLowerCase();
}

/** A 303 to [location], setting each of [cookies]. */
function seeOther(location, cookies = []) {
    const headers = new Headers({ Location: location, "Cache-Control": "no-store" });
    for (const cookie of cookies) headers.append("Set-Cookie", cookie);
    return new Response(null, { status: 303, headers });
}
const notAllowed = (allow) => new Response(null, { status: 405, headers: { Allow: allow } });

/** The goal bar's numbers, or null (and no bar) if KV can't be read right now. */
async function goalFor(env) {
    try {
        return goalView(await currentGoal(env), goalTarget(env));
    } catch (err) {
        console.error("goal unavailable:", err && err.message);
        return null;
    }
}

/**
 * The early-access sign-in page (/access). [back] (from playerReturn) goes in the sign-in form, to come back to after
 * signing in. So does a fresh sign-in id (session.js, stash_signin), for a browser that hasn't one yet.
 */
async function front(env, url, back = null) {
    return gatePage(env, url, "front", { goal: await goalFor(env), text: { ...(back ? { next: back } : {}), signin: newSigninId() } });
}

/**
 * The home page, for everyone, with the goal. Its web player section has two versions (data-if): the sign-in
 * form for a visitor who isn't signed in (with a fresh sign-in id, session.js), and a button to /player for one
 * who is; the footer's Sign out button is only for a signed-in visitor.
 */
async function home(env, url, signedIn) {
    const res = await fetchAsset(env, url, "/");
    const open = openFills(env);
    return personal(
        fill(res, {
            goal: await goalFor(env),
            text: { ...open.text, signin: newSigninId() },
            flags: { ...open.flags, "signed-in": signedIn, "signed-out": !signedIn },
        }),
    );
}

function problem(env, url, status, message, title = "Something went wrong") {
    return gatePage(env, url, "problem", { status, text: { title, message } });
}

const slowDown = (env, url) => gatePage(env, url, "slow-down", { status: 429, headers: { "Retry-After": "60" } });

const GATE_BINDINGS = ["ACCESS_KV", "EMAIL", "SEND_IP_RL", "SEND_EMAIL_RL", "CODE_SEND_RL", "VERIFY_IP_RL", "VERIFY_EMAIL_RL", "REQUEST_IP_RL"];

/**
 * Everything sign-in and requests need, or the names of what's missing (a Preview, or a half-finished setup).
 * EMAIL_PEPPER is required: the privacy page promises the access list's hashes are keyed with it.
 */
function missingForGate(env) {
    const missing = GATE_BINDINGS.filter((name) => !env[name]);
    if (!sessionSecret(env)) missing.push("SESSION_SECRET (32+ characters)");
    if (!env.EMAIL_PEPPER) missing.push("EMAIL_PEPPER");
    return missing;
}

/**
 * Checks shared by every visitor form: same origin, the gate set up, a small form body. Returns the form and
 * SESSION_SECRET, or a response.
 */
async function formOf(request, env, url) {
    if (!sameOrigin(request, url)) return { response: await problem(env, url, 403, "That form came from somewhere else, so it was ignored. Go back to stashfm.app and try again.") };
    const missing = missingForGate(env);
    if (missing.length) {
        console.error(`sign-in is off, missing: ${missing.join(", ")}`);
        return { response: await problem(env, url, 503, "Signing in isn't working right now. Try again later.") };
    }
    const form = await readForm(request);
    if (!form) return { response: await problem(env, url, 400, "That form didn't come through. Go back and try again.") };
    return { form, secret: sessionSecret(env) };
}

/**
 * POST /access: sends a code if the email has access; the page says the same thing either way. Every answer that
 * says a code is on its way sets the stash_signin cookie (this browser's id, kept if it has one, so asking again
 * doesn't void the code already sent), listed or not, so the cookie says nothing about who has access either.
 * Without one, the id the form came with (a double click sends it twice), or a new one.
 */
async function sendCode(request, env, url, later) {
    const { form, secret, response } = await formOf(request, env, url);
    if (response) return response;
    const email = normalizeEmail(form.email);
    if (!validEmail(email)) return problem(env, url, 400, "That doesn't look like an email address. Go back and check it.", "Check that email");
    const back = playerReturn(form.next);
    if (!(await env.SEND_IP_RL.limit({ key: clientKey(request) })).success) return slowDown(env, url);
    const h = await hashEmail(email, env.EMAIL_PEPPER);
    // Visible to everyone, listed or not: 3 asks a minute per email.
    if (!(await env.SEND_EMAIL_RL.limit({ key: h })).success) return slowDown(env, url);
    // Silent: at most one code email a minute per address. Counted for every email, so it costs the same either way.
    const mayEmail = (await env.CODE_SEND_RL.limit({ key: h })).success;
    const browser = signinId(request) ?? asSigninId(form.signin) ?? newSigninId();
    // Both lists are read for every email (session.js isListed), so the work before the response is the same for all.
    const listed = await isListed(env, h);
    if ((listed || isOpen(env)) && mayEmail) {
        later(
            (async () => {
                // On neither list: only the open window lets this code out, within its caps (open.js), so a script
                // can't turn the window into a way to mail anyone. Decided after the response: the page is the same.
                if (!listed && !(await openSendAllowed(env))) return;
                const code = await issueCode(env, secret, h, browser);
                if (code) await sendEmail(env, { to: email, ...codeEmail(code) });
            })().catch((err) => console.error("code not sent:", err && err.message)),
        );
    }
    return gatePage(env, url, "sent", { text: back ? { email, next: back } : { email }, headers: { "Set-Cookie": signinCookie(browser) } });
}

/**
 * POST /access/verify: the right code, from the browser that asked for it, signs you in. A browser with no
 * stash_signin cookie is told to use the one that asked (that depends only on this browser, never on the email);
 * anything else gets one answer for every kind of failure.
 */
async function verify(request, env, url, later) {
    const { form, secret, response } = await formOf(request, env, url);
    if (response) return response;
    if (!(await env.VERIFY_IP_RL.limit({ key: clientKey(request) })).success) return slowDown(env, url);
    const email = normalizeEmail(form.email);
    const code = cleanCode(form.code);
    const back = playerReturn(form.next);
    // The pages below have a "Send a new code" form: it gets a fresh sign-in id too, for a browser without one.
    const text = { email, ...(back ? { next: back } : {}), signin: newSigninId() };
    const failed = () => gatePage(env, url, "code-failed", { status: 400, text });
    if (!validEmail(email)) return failed();
    const browser = signinId(request);
    if (!browser) return gatePage(env, url, "other-browser", { status: 400, text });
    const h = await hashEmail(email, env.EMAIL_PEPPER);
    // Every email, listed or not, before its code is looked up: 5 tries a minute per email and browser, however many
    // IP addresses they come from. Keyed by the browser too, so someone guessing at your email from their own
    // browser can't slow down your tries in yours.
    if (!(await env.VERIFY_EMAIL_RL.limit({ key: `${h}:${browser}` })).success) return slowDown(env, url);
    if (!code) return failed();
    if (!(await checkCode(env, secret, h, browser, code, later))) return failed();
    rememberAccess(h, undefined);
    if (!(await hasAccess(env, h))) {
        // Not on the list: removed while the code was on its way, or someone the open window let in (open.js).
        if (!isOpen(env)) return failed();
        await grantOpenAccess(env, h);
        rememberAccess(h, true);
    }
    return seeOther(back || "/", [sessionCookie(await signSession(secret, h)), clearedSigninCookie]);
}

/** POST /request: keeps {email, note} until someone handles it (or 30 days). The same answer whoever asks. */
async function requestAccess(request, env, url, later) {
    const { form, response } = await formOf(request, env, url);
    if (response) return response;
    const email = normalizeEmail(form.email);
    if (!validEmail(email)) return problem(env, url, 400, "That doesn't look like an email address. Go back and check it.", "Check that email");
    if (!(await env.REQUEST_IP_RL.limit({ key: clientKey(request) })).success) return slowDown(env, url);
    const note = String(form.note ?? "").replace(/\r\n?/g, "\n").trim().slice(0, MAX_NOTE);
    later(
        (async () => {
            const h = await hashEmail(email, env.EMAIL_PEPPER);
            if (await isListed(env, h)) return; // already in: nothing to ask for
            const at = new Date(clock.now()).toISOString();
            // The time in metadata too, so the admin page can sort every request without reading each one.
            await env.ACCESS_KV.put(KEYS.request(h), JSON.stringify({ email, note, at }), { expirationTtl: REQUEST_TTL_S, metadata: { at } });
        })().catch((err) => console.error("request not stored:", err && err.message)),
    );
    return gatePage(env, url, "requested");
}

async function signOut(request, env, url) {
    if (!sameOrigin(request, url)) return problem(env, url, 403, "That form came from somewhere else, so it was ignored.");
    return gatePage(env, url, "signed-out", { headers: { "Set-Cookie": clearedCookie } });
}

/**
 * GET /player: a ticket to the web player for a signed-in visitor with early access (player.js). Signed out,
 * the early-access sign-in page, back here afterwards; signed in but no longer on the list, the home page as a
 * signed-out visitor sees it. Without a working PLAYER_URL and PLAYER_TICKET_PRIVATE_KEY, a 503 that names neither.
 */
async function player(request, env, url) {
    const origin = playerOrigin(env.PLAYER_URL);
    const key = await ticketKey(env.PLAYER_TICKET_PRIVATE_KEY);
    if (!origin || !key) {
        const missing = [!origin && "PLAYER_URL (an https origin)", !key && "PLAYER_TICKET_PRIVATE_KEY (a private Ed25519 JWK)"].filter(Boolean);
        console.error(`/player is off, missing or invalid: ${missing.join(", ")}`);
        return problem(env, url, 503, "The web player isn't available right now. Try again later.", "The player isn't available");
    }
    const next = playerNext(url.searchParams.get("next"));
    const secret = sessionSecret(env);
    const session = await readSession(secret, cookieValue(request));
    if (!session) return seeOther(`/access?next=${encodeURIComponent(playerPath(next))}`);
    rememberAccess(session.h, undefined); // read the list fresh: one ticket starts a player session, so the cache must not outlive a removal
    if (!(await hasAccess(env, session.h))) return seeOther("/");
    const ticket = await mintTicket(key, await playerSub(secret, session.h), Math.floor(clock.now() / 1000));
    return new Response(null, {
        status: 302,
        headers: { Location: authUrl(origin, ticket, next), "Cache-Control": "no-store", Vary: "Cookie", "Referrer-Policy": "no-referrer" },
    });
}
