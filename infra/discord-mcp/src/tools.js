/**
 * The MCP tools: what Claude can do in the Stash Discord server through this Worker.
 *
 * All of them read, except post_message, which only exists when ALLOW_POSTING is "true" and only posts to the
 * channels in POST_CHANNEL_IDS, with every @mention switched off. Every read is limited to DISCORD_GUILD_ID and,
 * when ALLOWED_CHANNEL_IDS is set, to those channels, the channels in those categories and their threads.
 */

import { ToolError, DiscordError, isSnowflake, snowflakeFromTime, timeFromSnowflake, discordLink } from "./discord.js";

const TEXT_TYPES = new Set([0, 5]); // text, announcement
const FORUM_TYPES = new Set([15, 16]); // forum, media: their posts are threads
const THREAD_TYPES = new Set([10, 11, 12]); // announcement thread, public thread, private thread
const TYPE_NAMES = { 0: "text", 5: "announcement", 15: "forum", 16: "media", 10: "thread", 11: "thread", 12: "private thread" };

/** "123, 456 789" → Set of ids; empty or unset → null (no limit). */
export function parseIdList(value) {
    const ids = String(value ?? "")
        .split(/[\s,]+/)
        .filter(Boolean);
    return ids.length ? new Set(ids) : null;
}

export function makeContext(env, discord) {
    return {
        discord,
        guildId: env.DISCORD_GUILD_ID,
        allowed: parseIdList(env.ALLOWED_CHANNEL_IDS),
        posting: env.ALLOW_POSTING === "true",
        postChannels: parseIdList(env.POST_CHANNEL_IDS) ?? new Set(),
        channels: new Map(), // id → Promise<channel>, for this request only
        guildChannelsLoaded: null,
    };
}

// ---------------------------------------------------------------- channels and access

function cacheChannel(ctx, ch) {
    if (ch?.id && !ctx.channels.has(ch.id)) ctx.channels.set(ch.id, Promise.resolve(ch));
}

function getChannel(ctx, id) {
    if (!isSnowflake(id)) return Promise.reject(new ToolError(`"${id}" isn't a Discord channel id.`));
    if (!ctx.channels.has(id)) ctx.channels.set(id, ctx.discord.get(`/channels/${id}`));
    return ctx.channels.get(id);
}

async function guildChannels(ctx) {
    ctx.guildChannelsLoaded ??= ctx.discord.get(`/guilds/${ctx.guildId}/channels`).then((list) => {
        for (const ch of list) cacheChannel(ctx, ch);
        return list;
    });
    return ctx.guildChannelsLoaded;
}

/** Allowed when there's no list, or the channel, its category, or (for a thread) its channel or that channel's category is on it. */
async function isAllowed(ctx, ch) {
    if (!ctx.allowed) return true;
    if (ctx.allowed.has(ch.id) || (ch.parent_id && ctx.allowed.has(ch.parent_id))) return true;
    if (THREAD_TYPES.has(ch.type) && ch.parent_id) {
        const parent = await getChannel(ctx, ch.parent_id);
        return Boolean(parent.parent_id && ctx.allowed.has(parent.parent_id));
    }
    return false;
}

async function readableChannel(ctx, id) {
    const ch = await getChannel(ctx, id);
    if (ch.guild_id !== ctx.guildId) throw new ToolError("That channel isn't in the Stash server.");
    if (!(await isAllowed(ctx, ch))) {
        throw new ToolError("That channel isn't one this bot may read (see ALLOWED_CHANNEL_IDS).");
    }
    return ch;
}

async function channelSummary(ctx, ch) {
    const out = { id: ch.id, name: ch.name, type: TYPE_NAMES[ch.type] ?? `type ${ch.type}`, link: discordLink(ctx.guildId, ch.id) };
    if (THREAD_TYPES.has(ch.type) && ch.parent_id) {
        const parent = await getChannel(ctx, ch.parent_id).catch(() => null);
        out.parent = parent ? { id: parent.id, name: parent.name } : { id: ch.parent_id };
    }
    return out;
}

// ---------------------------------------------------------------- messages

export function formatMessage(m, guildId) {
    const out = {
        id: m.id,
        link: discordLink(guildId, m.channel_id, m.id),
        channel_id: m.channel_id,
        author: m.author?.global_name || m.author?.username || "unknown",
        author_username: m.author?.username,
        author_id: m.author?.id,
        time: m.timestamp ?? timeFromSnowflake(m.id),
        content: m.content ?? "",
    };
    if (m.author?.bot) out.bot = true;
    if (m.edited_timestamp) out.edited = m.edited_timestamp;
    if (m.attachments?.length) {
        out.attachments = m.attachments.map((a) => ({ name: a.filename, type: a.content_type, url: a.url }));
    }
    if (m.embeds?.length) {
        out.embeds = m.embeds.map((e) => [e.title, e.description].filter(Boolean).join(": ")).filter(Boolean);
    }
    if (m.message_reference?.message_id) out.reply_to = m.message_reference.message_id;
    if (m.thread) out.thread = { id: m.thread.id, name: m.thread.name, message_count: m.thread.message_count };
    if (m.reactions?.length) out.reactions = m.reactions.map((r) => `${r.emoji?.name ?? "?"} ${r.count}`);
    return out;
}

/** A hint when Discord hands back messages with no text, which is what happens with the Message Content intent off. */
function contentNote(messages) {
    if (messages.length >= 3 && messages.every((m) => !m.content && !m.attachments?.length && !m.embeds?.length)) {
        return "Every message came back empty. Turn on the Message Content intent for the bot in Discord's developer portal (Bot > Privileged Gateway Intents).";
    }
    return undefined;
}

/** Up to `limit` messages before `before` (newest first from Discord), stopping at `sinceId`. Returns oldest first. */
async function fetchHistory(ctx, channelId, { limit, before, sinceId }) {
    const collected = [];
    let cursor = before;
    let hasMore = false;
    while (collected.length < limit) {
        const page = await ctx.discord.get(`/channels/${channelId}/messages`, { limit: 100, before: cursor });
        let reachedSince = false;
        for (const m of page) {
            if (sinceId && BigInt(m.id) < BigInt(sinceId)) {
                reachedSince = true;
                break;
            }
            if (collected.length >= limit) {
                hasMore = true;
                break;
            }
            collected.push(m);
        }
        if (reachedSince || page.length < 100) break;
        if (collected.length >= limit) {
            hasMore = true;
            break;
        }
        cursor = page[page.length - 1].id;
        if (!ctx.discord.hasBudget(2)) {
            hasMore = true;
            break;
        }
    }
    return { messages: collected.reverse(), hasMore };
}

function clampInt(value, def, min, max, name) {
    if (value === undefined || value === null) return def;
    const n = Number(value);
    if (!Number.isInteger(n)) throw new ToolError(`${name} must be a whole number.`);
    return Math.min(max, Math.max(min, n));
}

function requireString(args, name) {
    const v = args?.[name];
    if (typeof v !== "string" || !v.trim()) throw new ToolError(`${name} is required.`);
    return v.trim();
}

function requireSnowflake(args, name) {
    const v = requireString(args, name);
    if (!isSnowflake(v)) throw new ToolError(`${name} must be a Discord id (a long number, as a string).`);
    return v;
}

// ---------------------------------------------------------------- the tools

const READ_ONLY = { readOnlyHint: true, destructiveHint: false, idempotentHint: true, openWorldHint: false };

const listChannels = {
    name: "list_channels",
    description:
        "List the Stash Discord server's text, announcement and forum channels this bot may read, with their category, topic and (for forums) post tags. Start here to find the support and bug-report channels.",
    inputSchema: { type: "object", properties: {}, additionalProperties: false },
    annotations: { title: "List channels", ...READ_ONLY },
    async run(ctx) {
        const all = await guildChannels(ctx);
        const categories = new Map(all.filter((c) => c.type === 4).map((c) => [c.id, c.name]));
        const channels = [];
        for (const ch of all.filter((c) => TEXT_TYPES.has(c.type) || FORUM_TYPES.has(c.type))) {
            if (!(await isAllowed(ctx, ch))) continue;
            const item = {
                id: ch.id,
                name: ch.name,
                type: TYPE_NAMES[ch.type],
                category: categories.get(ch.parent_id),
                topic: ch.topic || undefined,
                link: discordLink(ctx.guildId, ch.id),
                position: ch.position ?? 0,
                categoryPosition: all.find((c) => c.id === ch.parent_id)?.position ?? -1,
            };
            if (ch.available_tags?.length) item.tags = ch.available_tags.map((t) => t.name);
            channels.push(item);
        }
        channels.sort((a, b) => a.categoryPosition - b.categoryPosition || a.position - b.position);
        for (const c of channels) {
            delete c.position;
            delete c.categoryPosition;
        }
        return {
            channels,
            note: "Forum channels hold their posts as threads: use list_threads with the forum's id, then read_messages on a thread.",
        };
    },
};

const listThreads = {
    name: "list_threads",
    description:
        "List threads and forum posts, newest activity first. With no channel_id, lists every open thread in the server. With a channel_id (a forum or text channel), lists that channel's threads; include_archived also lists its closed ones.",
    inputSchema: {
        type: "object",
        properties: {
            channel_id: { type: "string", description: "Only threads in this channel or forum." },
            include_archived: { type: "boolean", description: "Also list archived (closed) threads. Needs channel_id." },
            limit: { type: "integer", minimum: 1, maximum: 100, description: "At most this many threads (default 50)." },
        },
        additionalProperties: false,
    },
    annotations: { title: "List threads", ...READ_ONLY },
    async run(ctx, args) {
        const limit = clampInt(args.limit, 50, 1, 100, "limit");
        const channelId = args.channel_id ? requireSnowflake(args, "channel_id") : null;
        await guildChannels(ctx);
        let parent = null;
        if (channelId) parent = await readableChannel(ctx, channelId);

        const active = await ctx.discord.get(`/guilds/${ctx.guildId}/threads/active`);
        let threads = (active.threads ?? []).filter((t) => !channelId || t.parent_id === channelId);
        let archivedMore = false;
        if (args.include_archived) {
            if (!channelId) throw new ToolError("include_archived needs a channel_id.");
            const archived = await ctx.discord.get(`/channels/${channelId}/threads/archived/public`, { limit: Math.min(limit, 100) });
            const seen = new Set(threads.map((t) => t.id));
            threads = threads.concat((archived.threads ?? []).filter((t) => !seen.has(t.id)));
            archivedMore = Boolean(archived.has_more);
        }

        const out = [];
        for (const t of threads) {
            cacheChannel(ctx, t);
            if (!(await isAllowed(ctx, t))) continue;
            const p = parent ?? (await getChannel(ctx, t.parent_id).catch(() => null));
            const tagNames = new Map((p?.available_tags ?? []).map((tag) => [tag.id, tag.name]));
            out.push({
                id: t.id,
                name: t.name,
                channel: p ? { id: p.id, name: p.name } : { id: t.parent_id },
                created: t.thread_metadata?.create_timestamp ?? timeFromSnowflake(t.id),
                last_activity: timeFromSnowflake(t.last_message_id ?? t.id),
                archived: Boolean(t.thread_metadata?.archived),
                locked: Boolean(t.thread_metadata?.locked) || undefined,
                messages: t.message_count,
                tags: t.applied_tags?.length ? t.applied_tags.map((id) => tagNames.get(id) ?? id) : undefined,
                link: discordLink(ctx.guildId, t.id),
                _sort: BigInt(t.last_message_id ?? t.id),
            });
        }
        out.sort((a, b) => (a._sort < b._sort ? 1 : a._sort > b._sort ? -1 : 0));
        const result = out.slice(0, limit).map(({ _sort, ...t }) => t);
        return { threads: result, has_more: out.length > limit || archivedMore };
    },
};

const readMessages = {
    name: "read_messages",
    description:
        "Read recent messages in a channel or thread, oldest first, each with a link back to it. Use since to read everything after a date, or before_message_id to page further back.",
    inputSchema: {
        type: "object",
        properties: {
            channel_id: { type: "string", description: "A text channel or thread id." },
            limit: { type: "integer", minimum: 1, maximum: 300, description: "At most this many messages (default 50)." },
            since: { type: "string", description: "Only messages at or after this time (ISO 8601, e.g. 2026-12-01)." },
            before_message_id: { type: "string", description: "Only messages older than this one, to page back." },
        },
        required: ["channel_id"],
        additionalProperties: false,
    },
    annotations: { title: "Read messages", ...READ_ONLY },
    async run(ctx, args) {
        const channelId = requireSnowflake(args, "channel_id");
        const limit = clampInt(args.limit, 50, 1, 300, "limit");
        const before = args.before_message_id ? requireSnowflake(args, "before_message_id") : undefined;
        const sinceId = args.since ? snowflakeFromTime(args.since) : undefined;
        const ch = await readableChannel(ctx, channelId);
        if (FORUM_TYPES.has(ch.type)) {
            throw new ToolError("That's a forum: its posts are threads. Use list_threads with this channel_id, then read_messages on a thread.");
        }
        const { messages, hasMore } = await fetchHistory(ctx, channelId, { limit, before, sinceId });
        const formatted = messages.map((m) => formatMessage(m, ctx.guildId));
        return {
            channel: await channelSummary(ctx, ch),
            messages: formatted,
            has_more: hasMore,
            next_before_message_id: hasMore && messages.length ? messages[0].id : undefined,
            note: contentNote(formatted),
        };
    },
};

function matcher(query) {
    const terms = query.toLowerCase().split(/\s+/).filter(Boolean);
    return (m) => {
        const text = [m.content, ...(m.embeds ?? []).flatMap((e) => [e.title, e.description]), ...(m.attachments ?? []).map((a) => a.filename)]
            .filter(Boolean)
            .join("\n")
            .toLowerCase();
        return terms.every((t) => text.includes(t));
    };
}

async function searchIndex(ctx, query, channelIds, minId, limit) {
    const res = await ctx.discord.get(`/guilds/${ctx.guildId}/messages/search`, {
        content: query,
        channel_id: channelIds?.length ? channelIds : undefined,
        min_id: minId,
        limit: Math.min(limit, 25),
        sort_by: "timestamp",
        sort_order: "desc",
    });
    if (res.status === 202) return null; // Discord is still indexing the server
    for (const t of res.threads ?? []) cacheChannel(ctx, t);
    const hits = [];
    for (const group of res.messages ?? []) {
        const list = Array.isArray(group) ? group : [group];
        const hit = list.find((m) => m.hit) ?? list[0];
        if (!hit) continue;
        const ch = await getChannel(ctx, hit.channel_id).catch(() => null);
        if (!ch || ch.guild_id !== ctx.guildId || !(await isAllowed(ctx, ch))) continue;
        hits.push(hit);
    }
    return { hits, total: res.total_results };
}

async function scanTargets(ctx, channelIds) {
    const all = await guildChannels(ctx);
    let active = null;
    const activeThreads = async () => {
        active ??= (await ctx.discord.get(`/guilds/${ctx.guildId}/threads/active`)).threads ?? [];
        return active;
    };
    const targets = [];
    if (channelIds?.length) {
        for (const id of channelIds) {
            const ch = await readableChannel(ctx, id);
            if (FORUM_TYPES.has(ch.type)) {
                for (const t of await activeThreads()) if (t.parent_id === id) targets.push(t);
            } else {
                targets.push(ch);
            }
        }
        return targets;
    }
    const texts = all.filter((c) => TEXT_TYPES.has(c.type)).sort((a, b) => (a.position ?? 0) - (b.position ?? 0));
    for (const ch of texts) if (await isAllowed(ctx, ch)) targets.push(ch);
    const threads = (await activeThreads()).slice().sort((a, b) => (BigInt(b.last_message_id ?? b.id) > BigInt(a.last_message_id ?? a.id) ? 1 : -1));
    for (const t of threads) {
        cacheChannel(ctx, t);
        if (await isAllowed(ctx, t)) targets.push(t);
    }
    return targets;
}

const searchMessages = {
    name: "search_messages",
    description:
        "Find messages that contain every word of a query (for example a song, an error or a feature name), newest first, each with a link. Uses Discord's search when the bot has it, and otherwise reads the recent messages of each channel and open thread, saying which it scanned.",
    inputSchema: {
        type: "object",
        properties: {
            query: { type: "string", description: "Words that must all appear in the message." },
            channel_ids: { type: "array", items: { type: "string" }, description: "Only search these channels, forums or threads." },
            since: { type: "string", description: "Only messages at or after this time (ISO 8601)." },
            limit: { type: "integer", minimum: 1, maximum: 50, description: "At most this many results (default 25)." },
        },
        required: ["query"],
        additionalProperties: false,
    },
    annotations: { title: "Search messages", ...READ_ONLY },
    async run(ctx, args) {
        const query = requireString(args, "query");
        const limit = clampInt(args.limit, 25, 1, 50, "limit");
        const sinceId = args.since ? snowflakeFromTime(args.since) : undefined;
        const channelIds = args.channel_ids ?? [];
        if (!Array.isArray(channelIds) || !channelIds.every(isSnowflake)) throw new ToolError("channel_ids must be a list of Discord ids.");
        for (const id of channelIds) await readableChannel(ctx, id);

        try {
            const found = await searchIndex(ctx, query, channelIds, sinceId, limit);
            if (found) {
                return {
                    method: "Discord search",
                    query,
                    total_matches: found.total,
                    results: found.hits.slice(0, limit).map((m) => formatMessage(m, ctx.guildId)),
                };
            }
        } catch (e) {
            if (e instanceof DiscordError && e.status === 401) throw e;
            if (!(e instanceof DiscordError)) throw e;
            // Otherwise Discord's search isn't open to this bot (or failed): fall back to scanning.
        }

        const matches = matcher(query);
        const targets = await scanTargets(ctx, channelIds);
        const results = [];
        const scanned = [];
        const skipped = [];
        for (const t of targets) {
            if (!ctx.discord.hasBudget(2)) {
                skipped.push({ id: t.id, name: t.name, reason: "out of Discord calls for one request" });
                continue;
            }
            try {
                const { messages } = await fetchHistory(ctx, t.id, { limit: sinceId ? 200 : 100, sinceId });
                scanned.push({ id: t.id, name: t.name, messages: messages.length });
                for (const m of messages) if (matches(m)) results.push(m);
            } catch (e) {
                if (!(e instanceof DiscordError) || e.status === 401) throw e;
                skipped.push({ id: t.id, name: t.name, reason: e.message });
            }
        }
        results.sort((a, b) => (BigInt(b.id) > BigInt(a.id) ? 1 : -1));
        return {
            method: "scan of recent messages (Discord search wasn't available to the bot)",
            query,
            results: results.slice(0, limit).map((m) => formatMessage(m, ctx.guildId)),
            scanned,
            skipped: skipped.length ? skipped : undefined,
            note: "Only the latest messages of each channel were scanned (about 100, or since the given date). Use since or channel_ids to go deeper.",
        };
    },
};

const getMessage = {
    name: "get_message",
    description:
        "Get one message with its link, the message it replies to, and optionally the thread started from it. Use it to read a report in full before drafting a GitHub issue.",
    inputSchema: {
        type: "object",
        properties: {
            channel_id: { type: "string" },
            message_id: { type: "string" },
            include_thread: { type: "boolean", description: "Also read up to 100 messages of the thread started from this message." },
        },
        required: ["channel_id", "message_id"],
        additionalProperties: false,
    },
    annotations: { title: "Get message", ...READ_ONLY },
    async run(ctx, args) {
        const channelId = requireSnowflake(args, "channel_id");
        const messageId = requireSnowflake(args, "message_id");
        const ch = await readableChannel(ctx, channelId);
        const m = await ctx.discord.get(`/channels/${channelId}/messages/${messageId}`);
        const out = { channel: await channelSummary(ctx, ch), message: formatMessage(m, ctx.guildId) };
        if (m.referenced_message) out.replied_to = formatMessage(m.referenced_message, ctx.guildId);
        if (args.include_thread && m.thread) {
            cacheChannel(ctx, { ...m.thread, guild_id: m.thread.guild_id ?? ctx.guildId });
            const thread = await readableChannel(ctx, m.thread.id);
            const { messages, hasMore } = await fetchHistory(ctx, thread.id, { limit: 100 });
            out.thread = { id: thread.id, name: thread.name, messages: messages.map((x) => formatMessage(x, ctx.guildId)), has_more: hasMore };
        }
        return out;
    },
};

const getMessageLink = {
    name: "get_message_link",
    description: "The Discord link that opens a message, for linking a GitHub issue back to the report.",
    inputSchema: {
        type: "object",
        properties: { channel_id: { type: "string" }, message_id: { type: "string" } },
        required: ["channel_id", "message_id"],
        additionalProperties: false,
    },
    annotations: { title: "Get message link", ...READ_ONLY },
    async run(ctx, args) {
        return { link: discordLink(ctx.guildId, requireSnowflake(args, "channel_id"), requireSnowflake(args, "message_id")) };
    },
};

const postMessage = {
    name: "post_message",
    description:
        "Post a message as the bot in one of the channels it is allowed to post in, for example to tell a reporter their bug is now a GitHub issue. Mentions never ping anyone. Only post what the server owner approved.",
    inputSchema: {
        type: "object",
        properties: {
            channel_id: { type: "string", description: "A channel or thread listed in POST_CHANNEL_IDS (or a thread in one)." },
            content: { type: "string", maxLength: 2000 },
            reply_to_message_id: { type: "string", description: "Post as a reply to this message." },
        },
        required: ["channel_id", "content"],
        additionalProperties: false,
    },
    annotations: { title: "Post message", readOnlyHint: false, destructiveHint: false, idempotentHint: false, openWorldHint: true },
    async run(ctx, args) {
        if (!ctx.posting) throw new ToolError("Posting is off for this bot.");
        const channelId = requireSnowflake(args, "channel_id");
        const content = requireString(args, "content");
        if (content.length > 2000) throw new ToolError("Discord messages can be at most 2,000 characters.");
        const ch = await getChannel(ctx, channelId);
        if (ch.guild_id !== ctx.guildId) throw new ToolError("That channel isn't in the Stash server.");
        if (!ctx.postChannels.has(ch.id) && !(THREAD_TYPES.has(ch.type) && ctx.postChannels.has(ch.parent_id))) {
            throw new ToolError("The bot may not post in that channel (see POST_CHANNEL_IDS).");
        }
        const body = { content, allowed_mentions: { parse: [] } };
        if (args.reply_to_message_id) {
            body.message_reference = { message_id: requireSnowflake(args, "reply_to_message_id"), fail_if_not_exists: false };
            body.allowed_mentions.replied_user = false;
        }
        const m = await ctx.discord.post(`/channels/${channelId}/messages`, body);
        return { posted: true, link: discordLink(ctx.guildId, m.channel_id ?? channelId, m.id) };
    },
};

const READ_TOOLS = [listChannels, listThreads, readMessages, searchMessages, getMessage, getMessageLink];

/** The tools this deployment offers: post_message only with ALLOW_POSTING="true" and at least one POST_CHANNEL_IDS entry. */
export function availableTools(ctx) {
    return ctx.posting && ctx.postChannels.size ? [...READ_TOOLS, postMessage] : READ_TOOLS;
}
