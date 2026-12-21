// A stand-in for Discord's REST API: a small server with a category, a text channel, a forum with one thread, a
// channel outside the support category and one channel in another server. Records every call.

import { snowflakeFromTime } from "../src/discord.js";
import worker from "../src/index.js";

export const GUILD = "100000000000000001";
export const OTHER_GUILD = "100000000000000002";
export const CATEGORY = "200000000000000001";
export const BUGS = "300000000000000001";
export const FORUM = "300000000000000002";
export const STAFF = "300000000000000003";
export const ELSEWHERE = "300000000000000099";
export const THREAD = "400000000000000001";
export const SECRET = "s".repeat(40);

export const CHANNELS = [
    { id: CATEGORY, guild_id: GUILD, type: 4, name: "Support", position: 0 },
    { id: BUGS, guild_id: GUILD, type: 0, name: "bug-reports", parent_id: CATEGORY, position: 0, topic: "Post bugs here" },
    {
        id: FORUM,
        guild_id: GUILD,
        type: 15,
        name: "help",
        parent_id: CATEGORY,
        position: 1,
        available_tags: [{ id: "900000000000000001", name: "bug" }],
    },
    { id: STAFF, guild_id: GUILD, type: 0, name: "staff", position: 5 },
];
export const THREADS = [
    {
        id: THREAD,
        guild_id: GUILD,
        type: 11,
        name: "Playback stops after 3 songs",
        parent_id: FORUM,
        message_count: 2,
        applied_tags: ["900000000000000001"],
        thread_metadata: { archived: false, create_timestamp: "2026-12-10T10:00:00.000Z" },
    },
];

/** A message in `channel` at ISO time `at`; ids follow the time, as Discord's do. */
export function msg(channel, at, content, extra = {}) {
    const id = (BigInt(snowflakeFromTime(at)) + 1n).toString();
    return { id, channel_id: channel, timestamp: at, content, author: { id: "500000000000000001", username: "listener", global_name: "Listener" }, ...extra };
}

/**
 * @param {{history?: Record<string, object[]>, search?: (url: URL) => {status: number, body: object}}} [opts]
 *   history: per channel, messages in any order (served newest first, like Discord).
 */
export function fakeDiscord({ history = {}, search } = {}) {
    const calls = [];
    const posts = [];
    const all = [...CHANNELS, ...THREADS, { id: ELSEWHERE, guild_id: OTHER_GUILD, type: 0, name: "other" }];
    const reply = (body, status = 200) => new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });

    async function fetchImpl(urlString, init = {}) {
        const url = new URL(urlString);
        const path = url.pathname.replace(/^\/api\/v10/, "");
        calls.push({ method: init.method ?? "GET", path, query: url.searchParams, headers: init.headers });
        let m;
        if (path === `/guilds/${GUILD}/channels`) return reply(CHANNELS);
        if (path === `/guilds/${GUILD}/threads/active`) return reply({ threads: THREADS, members: [] });
        if (path === `/guilds/${GUILD}/messages/search`) {
            const r = search ? search(url) : { status: 403, body: { message: "Missing Access", code: 50001 } };
            return reply(r.body, r.status);
        }
        if ((m = path.match(/^\/channels\/(\d+)\/threads\/archived\/public$/))) return reply({ threads: [], has_more: false });
        if ((m = path.match(/^\/channels\/(\d+)\/messages$/))) {
            if (init.method === "POST") {
                const body = JSON.parse(init.body);
                posts.push({ channel: m[1], body });
                return reply({ id: "600000000000000001", channel_id: m[1] });
            }
            const list = (history[m[1]] ?? []).slice().sort((a, b) => (BigInt(b.id) > BigInt(a.id) ? 1 : -1));
            const before = url.searchParams.get("before");
            const limit = Number(url.searchParams.get("limit") ?? 50);
            return reply(list.filter((x) => !before || BigInt(x.id) < BigInt(before)).slice(0, limit));
        }
        if ((m = path.match(/^\/channels\/(\d+)\/messages\/(\d+)$/))) {
            const found = (history[m[1]] ?? []).find((x) => x.id === m[2]);
            return found ? reply(found) : reply({ message: "Unknown Message", code: 10008 }, 404);
        }
        if ((m = path.match(/^\/channels\/(\d+)$/))) {
            const ch = all.find((c) => c.id === m[1]);
            return ch ? reply(ch) : reply({ message: "Unknown Channel", code: 10003 }, 404);
        }
        return reply({ message: "404: Not Found" }, 404);
    }
    return { fetchImpl, calls, posts };
}

export const BASE_ENV = {
    MCP_SECRET: SECRET,
    DISCORD_BOT_TOKEN: "bot-token",
    DISCORD_GUILD_ID: GUILD,
    ALLOWED_CHANNEL_IDS: "",
    ALLOW_POSTING: "false",
    POST_CHANNEL_IDS: "",
};

let nextId = 1;

/** POSTs one JSON-RPC message to the Worker and returns { status, body }. */
export async function rpc(method, params, { env = BASE_ENV, discord = fakeDiscord(), path = `/mcp/${SECRET}`, headers = {} } = {}) {
    const res = await worker.fetch(
        new Request(`https://bot.example${path}`, {
            method: "POST",
            headers: { "Content-Type": "application/json", Accept: "application/json, text/event-stream", ...headers },
            body: JSON.stringify({ jsonrpc: "2.0", id: nextId++, method, params }),
        }),
        env,
        {},
        { fetchImpl: discord.fetchImpl, sleep: async () => {} },
    );
    const text = await res.text();
    const isJson = res.headers.get("Content-Type")?.startsWith("application/json");
    return { status: res.status, body: isJson ? JSON.parse(text) : text || null };
}

/** Calls a tool and returns { isError, data } with the tool's JSON parsed (or its error text). */
export async function call(name, args, opts) {
    const { body } = await rpc("tools/call", { name, arguments: args }, opts);
    const r = body.result;
    const text = r.content[0].text;
    return { isError: Boolean(r.isError), data: r.isError ? text : JSON.parse(text) };
}
