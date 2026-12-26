/**
 * Stash Discord MCP — Cloudflare Worker
 *
 * Lets Claude read the Stash Discord server as a remote MCP server (a "custom connector"), so bug reports and
 * feature requests posted there can be grouped and turned into GitHub issues instead of getting lost.
 *
 * Endpoint:
 *   POST /mcp/<MCP_SECRET>                         the URL to paste into Claude's custom connector
 *   POST /mcp  with "Authorization: Bearer <MCP_SECRET>"   for clients that can send a header
 *   GET  /                                          a plain "ok", for uptime checks
 *
 * Secrets (wrangler secret put): DISCORD_BOT_TOKEN, MCP_SECRET (32+ random characters).
 * Vars (wrangler.toml): DISCORD_GUILD_ID, ALLOWED_CHANNEL_IDS, ALLOW_POSTING, POST_CHANNEL_IDS.
 * Setup: README.md.
 */

import { DiscordClient } from "./discord.js";
import { handleMcpPost } from "./mcp.js";
import { makeContext } from "./tools.js";

/** Compares two strings in time that doesn't depend on where they differ (both are hashed first). */
export async function sameSecret(a, b) {
    const enc = new TextEncoder();
    const [ha, hb] = await Promise.all([
        crypto.subtle.digest("SHA-256", enc.encode(a)),
        crypto.subtle.digest("SHA-256", enc.encode(b)),
    ]);
    const x = new Uint8Array(ha);
    const y = new Uint8Array(hb);
    let diff = 0;
    for (let i = 0; i < x.length; i++) diff |= x[i] ^ y[i];
    return diff === 0;
}

function plain(text, status, headers = {}) {
    return new Response(text + "\n", { status, headers: { "Content-Type": "text/plain; charset=utf-8", ...headers } });
}

export default {
    async fetch(request, env, _ctx, deps = {}) {
        const url = new URL(request.url);
        if (url.pathname === "/") return plain("ok", 200);

        const route = url.pathname.match(/^\/mcp(?:\/([^/]+))?\/?$/);
        if (!route) return plain("Not found", 404);

        // Refuse to run open: without a long secret anyone who finds the URL could read the server.
        if (!env.MCP_SECRET || env.MCP_SECRET.length < 32) return plain("MCP_SECRET isn't set (32+ characters).", 503);
        const bearer = request.headers.get("Authorization")?.match(/^Bearer\s+(.+)$/i)?.[1];
        let supplied = bearer;
        try {
            if (route[1]) supplied = decodeURIComponent(route[1]);
        } catch {
            supplied = undefined;
        }
        if (!supplied || !(await sameSecret(supplied, env.MCP_SECRET))) return plain("Unauthorized", 401);

        if (!env.DISCORD_BOT_TOKEN || !env.DISCORD_GUILD_ID) {
            return plain("DISCORD_BOT_TOKEN and DISCORD_GUILD_ID must be set.", 503);
        }
        // Stateless: no server-sent event stream to open and no session to end.
        if (request.method !== "POST") return plain("Method not allowed", 405, { Allow: "POST" });

        return handleMcpPost(request, () =>
            makeContext(env, new DiscordClient(env.DISCORD_BOT_TOKEN, { fetchImpl: deps.fetchImpl, sleep: deps.sleep })),
        );
    },
};
