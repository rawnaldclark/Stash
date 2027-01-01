import { test } from "node:test";
import assert from "node:assert/strict";
import { snowflakeFromTime, timeFromSnowflake, DiscordClient } from "../src/discord.js";
import { parseIdList } from "../src/tools.js";
import { call, fakeDiscord, msg, BASE_ENV, GUILD, CATEGORY, BUGS, FORUM, STAFF, ELSEWHERE, THREAD } from "./fake-discord.js";

const ONLY_SUPPORT = { env: { ...BASE_ENV, ALLOWED_CHANNEL_IDS: CATEGORY } };

test("snowflakes round-trip to the millisecond", () => {
    const iso = "2026-12-01T18:30:00.123Z";
    assert.equal(timeFromSnowflake(snowflakeFromTime(iso)), iso);
    assert.throws(() => snowflakeFromTime("last tuesday"));
});

test("parseIdList takes commas or spaces, and empty means no limit", () => {
    assert.deepEqual([...parseIdList("1, 2 3")], ["1", "2", "3"]);
    assert.equal(parseIdList(""), null);
    assert.equal(parseIdList(undefined), null);
});

test("the client sends the bot token and Discord's User-Agent", async () => {
    const discord = fakeDiscord();
    await new DiscordClient("tok", { fetchImpl: discord.fetchImpl }).get(`/guilds/${GUILD}/channels`);
    assert.equal(discord.calls[0].headers.Authorization, "Bot tok");
    assert.match(discord.calls[0].headers["User-Agent"], /^DiscordBot \(https:\/\/\S+, [\d.]+\)$/);
});

test("the client waits out a short 429 once, then gives up", async () => {
    let n = 0;
    const waits = [];
    const fetchImpl = async () => {
        n++;
        return new Response(JSON.stringify({ retry_after: 0.5 }), { status: 429 });
    };
    const client = new DiscordClient("t", { fetchImpl, sleep: async (ms) => void waits.push(ms) });
    await assert.rejects(client.get("/x"), /rate limiting/);
    assert.equal(n, 2);
    assert.deepEqual(waits, [500]);
});

test("the client stops at its call budget", async () => {
    const client = new DiscordClient("t", { fetchImpl: fakeDiscord().fetchImpl, maxRequests: 1 });
    await client.get(`/guilds/${GUILD}/channels`);
    await assert.rejects(client.get(`/guilds/${GUILD}/channels`), /too many Discord calls/);
});

test("list_channels lists text and forum channels in Discord's order, with category and tags", async () => {
    const { data } = await call("list_channels", {});
    // Channels outside a category sit above the categories in Discord, so they come first.
    assert.deepEqual(data.channels.map((c) => c.name), ["staff", "bug-reports", "help"]);
    const help = data.channels.find((c) => c.name === "help");
    assert.equal(help.category, "Support");
    assert.deepEqual(help.tags, ["bug"]);
    assert.equal(help.link, `https://discord.com/channels/${GUILD}/${FORUM}`);
});

test("ALLOWED_CHANNEL_IDS hides channels outside it", async () => {
    const { data } = await call("list_channels", {}, ONLY_SUPPORT);
    assert.deepEqual(data.channels.map((c) => c.name), ["bug-reports", "help"]);
    const read = await call("read_messages", { channel_id: STAFF }, ONLY_SUPPORT);
    assert.equal(read.isError, true);
    assert.match(read.data, /ALLOWED_CHANNEL_IDS/);
});

test("a thread is readable when its forum's category is allowed", async () => {
    const discord = fakeDiscord({ history: { [THREAD]: [msg(THREAD, "2026-12-10T10:00:00Z", "Playback stops")] } });
    const { isError, data } = await call("read_messages", { channel_id: THREAD }, { ...ONLY_SUPPORT, discord });
    assert.equal(isError, false);
    assert.equal(data.messages[0].content, "Playback stops");
    assert.equal(data.channel.parent.name, "help");
});

test("channels in another server are refused", async () => {
    const { isError, data } = await call("read_messages", { channel_id: ELSEWHERE });
    assert.equal(isError, true);
    assert.match(data, /isn't in the Stash server/);
});

test("read_messages returns oldest first with links, stops at since, and pages", async () => {
    const history = {
        [BUGS]: [
            msg(BUGS, "2026-11-20T10:00:00Z", "old"),
            msg(BUGS, "2026-12-02T10:00:00Z", "one"),
            msg(BUGS, "2026-12-03T10:00:00Z", "two"),
            msg(BUGS, "2026-12-04T10:00:00Z", "three"),
        ],
    };
    const discord = fakeDiscord({ history });
    const { data } = await call("read_messages", { channel_id: BUGS, since: "2026-12-01" }, { discord });
    assert.deepEqual(data.messages.map((m) => m.content), ["one", "two", "three"]);
    assert.equal(data.has_more, false);
    const first = data.messages[0];
    assert.equal(first.link, `https://discord.com/channels/${GUILD}/${BUGS}/${first.id}`);
    assert.equal(first.author, "Listener");

    const two = await call("read_messages", { channel_id: BUGS, limit: 2 }, { discord });
    assert.deepEqual(two.data.messages.map((m) => m.content), ["two", "three"]);
    assert.equal(two.data.has_more, true);
    const back = await call("read_messages", { channel_id: BUGS, before_message_id: two.data.next_before_message_id }, { discord });
    assert.deepEqual(back.data.messages.map((m) => m.content), ["old", "one"]);
});

test("read_messages pages past 100 messages", async () => {
    const list = [];
    for (let i = 0; i < 150; i++) list.push(msg(BUGS, new Date(Date.UTC(2026, 11, 1, 0, i)).toISOString(), `m${i}`));
    const discord = fakeDiscord({ history: { [BUGS]: list } });
    const { data } = await call("read_messages", { channel_id: BUGS, limit: 300 }, { discord });
    assert.equal(data.messages.length, 150);
    assert.equal(data.messages[0].content, "m0");
    assert.equal(data.messages[149].content, "m149");
});

test("read_messages points a forum at list_threads", async () => {
    const { isError, data } = await call("read_messages", { channel_id: FORUM });
    assert.equal(isError, true);
    assert.match(data, /list_threads/);
});

test("empty messages get a hint about the Message Content intent", async () => {
    const history = { [BUGS]: [1, 2, 3].map((d) => msg(BUGS, `2026-12-0${d}T10:00:00Z`, "")) };
    const { data } = await call("read_messages", { channel_id: BUGS }, { discord: fakeDiscord({ history }) });
    assert.match(data.note, /Message Content intent/);
});

test("list_threads names the forum's tags", async () => {
    const { data } = await call("list_threads", { channel_id: FORUM, include_archived: true });
    assert.equal(data.threads.length, 1);
    assert.equal(data.threads[0].name, "Playback stops after 3 songs");
    assert.deepEqual(data.threads[0].tags, ["bug"]);
    assert.equal(data.threads[0].channel.name, "help");
});

test("search_messages uses Discord search when it answers", async () => {
    const hit = { ...msg(BUGS, "2026-12-05T10:00:00Z", "FLAC skips on Pixel"), hit: true };
    const discord = fakeDiscord({ search: () => ({ status: 200, body: { total_results: 1, messages: [[hit]] } }) });
    const { data } = await call("search_messages", { query: "flac" }, { discord });
    assert.equal(data.method, "Discord search");
    assert.equal(data.results[0].content, "FLAC skips on Pixel");
});

test("search_messages scans recent messages when search is closed to the bot", async () => {
    const history = {
        [BUGS]: [msg(BUGS, "2026-12-05T10:00:00Z", "FLAC skips on Pixel"), msg(BUGS, "2026-12-06T10:00:00Z", "love the app")],
        [THREAD]: [msg(THREAD, "2026-12-07T10:00:00Z", "flac playback SKIPS here too")],
        [STAFF]: [msg(STAFF, "2026-12-08T10:00:00Z", "flac skips (staff)")],
    };
    const discord = fakeDiscord({ history });
    const { data } = await call("search_messages", { query: "flac skips" }, { ...ONLY_SUPPORT, discord });
    assert.match(data.method, /scan/);
    assert.deepEqual(data.results.map((m) => m.content), ["flac playback SKIPS here too", "FLAC skips on Pixel"]);
    assert.deepEqual(data.scanned.map((s) => s.name).sort(), ["Playback stops after 3 songs", "bug-reports"]);
});

test("search results from channels outside the allowed list are dropped", async () => {
    const hit = { ...msg(STAFF, "2026-12-05T10:00:00Z", "flac"), hit: true };
    const discord = fakeDiscord({ search: () => ({ status: 200, body: { total_results: 1, messages: [[hit]] } }) });
    const { data } = await call("search_messages", { query: "flac" }, { ...ONLY_SUPPORT, discord });
    assert.deepEqual(data.results, []);
});

test("get_message includes the reply and the thread under it", async () => {
    const parent = msg(BUGS, "2026-12-05T09:00:00Z", "Is FLAC broken?");
    const report = { ...msg(BUGS, "2026-12-05T10:00:00Z", "Yes, it skips"), message_reference: { message_id: parent.id }, referenced_message: parent };
    report.thread = { id: THREAD, name: "Playback stops after 3 songs", guild_id: GUILD, parent_id: FORUM, type: 11 };
    const history = { [BUGS]: [parent, report], [THREAD]: [msg(THREAD, "2026-12-05T11:00:00Z", "same here")] };
    const { data } = await call("get_message", { channel_id: BUGS, message_id: report.id, include_thread: true }, { discord: fakeDiscord({ history }) });
    assert.equal(data.message.reply_to, parent.id);
    assert.equal(data.replied_to.content, "Is FLAC broken?");
    assert.equal(data.thread.messages[0].content, "same here");
});

test("get_message_link builds the jump link", async () => {
    const { data } = await call("get_message_link", { channel_id: BUGS, message_id: "700000000000000001" });
    assert.equal(data.link, `https://discord.com/channels/${GUILD}/${BUGS}/700000000000000001`);
});

test("bad ids are tool errors", async () => {
    const { isError, data } = await call("read_messages", { channel_id: "general" });
    assert.equal(isError, true);
    assert.match(data, /Discord id/);
});

const POSTING = { env: { ...BASE_ENV, ALLOW_POSTING: "true", POST_CHANNEL_IDS: BUGS } };

test("post_message is unavailable while posting is off", async () => {
    const discord = fakeDiscord();
    const { isError } = await call("post_message", { channel_id: BUGS, content: "hi" }, { discord });
    assert.equal(isError, true);
    assert.equal(discord.posts.length, 0);
});

test("post_message posts only to listed channels, with mentions off", async () => {
    const discord = fakeDiscord();
    const ok = await call("post_message", { channel_id: BUGS, content: "Tracked in #12 @everyone", reply_to_message_id: "700000000000000001" }, { ...POSTING, discord });
    assert.equal(ok.isError, false);
    assert.deepEqual(discord.posts[0].body.allowed_mentions, { parse: [], replied_user: false });
    assert.equal(discord.posts[0].body.message_reference.message_id, "700000000000000001");

    const refused = await call("post_message", { channel_id: STAFF, content: "hi" }, { ...POSTING, discord });
    assert.equal(refused.isError, true);
    assert.equal(discord.posts.length, 1);
});
