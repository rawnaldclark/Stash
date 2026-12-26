/**
 * A small Discord REST client for the bot, plus the helpers the tools share.
 *
 * Only REST, no gateway: the Worker never holds a connection open, it reads history on demand when a tool is
 * called. That's why it can run on Workers' free plan and costs nothing while nobody is asking.
 */

export const DISCORD_API = "https://discord.com/api/v10";

/** Discord's epoch (2015-01-01T00:00:00Z) in ms; a snowflake's top 42 bits count ms since it. */
const DISCORD_EPOCH = 1420070400000n;

/** Discord asks bots for this exact User-Agent shape: "DiscordBot ($url, $version)". */
const USER_AGENT = "DiscordBot (https://github.com/rawnaldclark/Stash, 1.0)";

/** A problem worth showing to the model as is (bad input, a channel it may not read, Discord said no). */
export class ToolError extends Error {}

/** Discord answered with an error status. `status` is the HTTP status, `code` Discord's own error code if any. */
export class DiscordError extends ToolError {
    constructor(status, message, code) {
        super(message);
        this.status = status;
        this.code = code;
    }
}

export function isSnowflake(value) {
    return typeof value === "string" && /^\d{15,21}$/.test(value);
}

/** The smallest snowflake at or after `iso`, for `after=`/`min_id=` filters. Throws ToolError on a bad date. */
export function snowflakeFromTime(iso) {
    const ms = Date.parse(iso);
    if (Number.isNaN(ms)) throw new ToolError(`"${iso}" isn't a date. Use ISO 8601, like 2026-12-01 or 2026-12-01T18:00:00Z.`);
    const offset = BigInt(ms) - DISCORD_EPOCH;
    return (offset < 0n ? 0n : offset << 22n).toString();
}

export function timeFromSnowflake(id) {
    return new Date(Number((BigInt(id) >> 22n) + DISCORD_EPOCH)).toISOString();
}

/** The link that opens a message (or, with no messageId, a channel or thread) in Discord. */
export function discordLink(guildId, channelId, messageId) {
    return messageId
        ? `https://discord.com/channels/${guildId}/${channelId}/${messageId}`
        : `https://discord.com/channels/${guildId}/${channelId}`;
}

export class DiscordClient {
    /**
     * @param {string} token the bot token (secret DISCORD_BOT_TOKEN)
     * @param {{fetchImpl?: typeof fetch, sleep?: (ms: number) => Promise<void>, maxRequests?: number}} [opts]
     *   maxRequests caps Discord calls per MCP request, under Workers' subrequest limit (50 on the free plan).
     */
    constructor(token, { fetchImpl, sleep, maxRequests = 45 } = {}) {
        this.token = token;
        this.fetchImpl = fetchImpl ?? ((...a) => fetch(...a));
        this.sleep = sleep ?? ((ms) => new Promise((r) => setTimeout(r, ms)));
        this.maxRequests = maxRequests;
        this.requests = 0;
    }

    /** True while another call still fits in this request's budget. */
    hasBudget(n = 1) {
        return this.requests + n <= this.maxRequests;
    }

    get(path, params) {
        return this.request("GET", path, { params });
    }

    post(path, body) {
        return this.request("POST", path, { body });
    }

    /**
     * Returns the parsed JSON body. A 202 (the search index isn't ready) comes back as `{ status: 202, ...body }`.
     * A 429 waits once if Discord asks for 3 s or less, then gives up with a DiscordError.
     */
    async request(method, path, { params, body } = {}) {
        const url = new URL(DISCORD_API + path);
        for (const [k, v] of Object.entries(params ?? {})) {
            if (v === undefined || v === null) continue;
            for (const item of Array.isArray(v) ? v : [v]) url.searchParams.append(k, String(item));
        }
        for (let attempt = 0; attempt < 2; attempt++) {
            if (!this.hasBudget()) {
                throw new ToolError("This request needed too many Discord calls. Ask for fewer channels or messages at once.");
            }
            this.requests++;
            const res = await this.fetchImpl(url.toString(), {
                method,
                headers: {
                    Authorization: `Bot ${this.token}`,
                    "User-Agent": USER_AGENT,
                    ...(body ? { "Content-Type": "application/json" } : {}),
                },
                body: body ? JSON.stringify(body) : undefined,
            });
            const data = await res.json().catch(() => ({}));
            if (res.status === 429) {
                const wait = Number(data.retry_after ?? res.headers.get("Retry-After") ?? 5);
                if (attempt === 0 && wait <= 3) {
                    await this.sleep(Math.ceil(wait * 1000));
                    continue;
                }
                throw new DiscordError(429, `Discord is rate limiting the bot; try again in ${Math.ceil(wait)} s.`);
            }
            if (res.status === 202) return { status: 202, ...data };
            if (!res.ok) throw new DiscordError(res.status, describeError(res.status, data), data.code);
            return data;
        }
        throw new DiscordError(429, "Discord is rate limiting the bot; try again shortly.");
    }
}

function describeError(status, data) {
    if (status === 401) return "Discord rejected the bot token. Check DISCORD_BOT_TOKEN.";
    if (status === 403) return "The bot can't see that channel. Give its role View Channel and Read Message History there.";
    if (status === 404) return "Discord doesn't know that channel or message, or the bot isn't in it.";
    return `Discord answered ${status}${data?.message ? `: ${data.message}` : ""}.`;
}
