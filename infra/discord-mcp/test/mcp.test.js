import { test } from "node:test";
import assert from "node:assert/strict";
import worker from "../src/index.js";
import { rpc, BASE_ENV, SECRET, fakeDiscord } from "./fake-discord.js";

async function send(path, init = {}, env = BASE_ENV) {
    return worker.fetch(new Request(`https://bot.example${path}`, init), env, {}, { fetchImpl: fakeDiscord().fetchImpl });
}

test("the root answers ok without any secret, and other paths 404", async () => {
    assert.equal((await send("/")).status, 200);
    assert.equal((await send("/admin")).status, 404);
});

test("refuses to run without a long MCP_SECRET", async () => {
    for (const MCP_SECRET of [undefined, "", "short"]) {
        const res = await send(`/mcp/${MCP_SECRET}`, { method: "POST", body: "{}" }, { ...BASE_ENV, MCP_SECRET });
        assert.equal(res.status, 503);
    }
});

test("a wrong or missing secret gets 401 and never reaches Discord", async () => {
    const discord = fakeDiscord();
    for (const path of ["/mcp", `/mcp/${"x".repeat(40)}`, `/mcp/${SECRET}x`, "/mcp/%E0%A4%A"]) {
        const { status } = await rpc("tools/list", {}, { path, discord });
        assert.equal(status, 401, path);
    }
    const { status } = await rpc("tools/list", {}, { path: "/mcp", headers: { Authorization: "Bearer nope" }, discord });
    assert.equal(status, 401);
    assert.equal(discord.calls.length, 0);
});

test("the secret works in the path or as a bearer token", async () => {
    assert.equal((await rpc("ping", {})).status, 200);
    const { status, body } = await rpc("ping", {}, { path: "/mcp", headers: { Authorization: `Bearer ${SECRET}` } });
    assert.equal(status, 200);
    assert.deepEqual(body.result, {});
});

test("needs the bot token and server id", async () => {
    const { status } = await rpc("ping", {}, { env: { ...BASE_ENV, DISCORD_BOT_TOKEN: "" } });
    assert.equal(status, 503);
});

test("GET (no event stream) and DELETE (no sessions) are 405", async () => {
    for (const method of ["GET", "DELETE"]) {
        const res = await send(`/mcp/${SECRET}`, { method });
        assert.equal(res.status, 405);
        assert.equal(res.headers.get("Allow"), "POST");
    }
});

test("initialize echoes a supported protocol version and offers tools", async () => {
    const { body } = await rpc("initialize", { protocolVersion: "2025-03-26", capabilities: {}, clientInfo: { name: "t", version: "1" } });
    assert.equal(body.result.protocolVersion, "2025-03-26");
    assert.ok(body.result.capabilities.tools);
    assert.equal(body.result.serverInfo.name, "stash-discord");
    const newer = await rpc("initialize", { protocolVersion: "2099-01-01" });
    assert.equal(newer.body.result.protocolVersion, "2025-06-18");
});

test("notifications get 202 with no body", async () => {
    const res = await send(`/mcp/${SECRET}`, {
        method: "POST",
        body: JSON.stringify({ jsonrpc: "2.0", method: "notifications/initialized" }),
    });
    assert.equal(res.status, 202);
    assert.equal(await res.text(), "");
});

test("bad JSON is a parse error, an unknown method is -32601", async () => {
    const res = await send(`/mcp/${SECRET}`, { method: "POST", body: "{nope" });
    assert.equal(res.status, 400);
    assert.equal((await res.json()).error.code, -32700);
    const { body } = await rpc("resources/list", {});
    assert.equal(body.error.code, -32601);
});

test("a batch gets a batch back, without the notifications", async () => {
    const res = await send(`/mcp/${SECRET}`, {
        method: "POST",
        body: JSON.stringify([
            { jsonrpc: "2.0", id: 1, method: "ping" },
            { jsonrpc: "2.0", method: "notifications/initialized" },
            { jsonrpc: "2.0", id: 2, method: "tools/list" },
        ]),
    });
    const body = await res.json();
    assert.deepEqual(body.map((r) => r.id), [1, 2]);
});

test("tools/list is read-only by default", async () => {
    const { body } = await rpc("tools/list", {});
    const names = body.result.tools.map((t) => t.name);
    assert.deepEqual(names, ["list_channels", "list_threads", "read_messages", "search_messages", "get_message", "get_message_link"]);
    for (const t of body.result.tools) {
        assert.equal(t.annotations.readOnlyHint, true, t.name);
        assert.equal(t.inputSchema.type, "object");
    }
});

test("post_message appears only with ALLOW_POSTING and a channel list", async () => {
    const names = async (env) => (await rpc("tools/list", {}, { env: { ...BASE_ENV, ...env } })).body.result.tools.map((t) => t.name);
    assert.ok(!(await names({ ALLOW_POSTING: "true" })).includes("post_message"));
    assert.ok(!(await names({ POST_CHANNEL_IDS: "300000000000000001" })).includes("post_message"));
    assert.ok((await names({ ALLOW_POSTING: "true", POST_CHANNEL_IDS: "300000000000000001" })).includes("post_message"));
});

test("an unknown tool is a tool error, not a protocol error", async () => {
    const { body } = await rpc("tools/call", { name: "delete_server", arguments: {} });
    assert.equal(body.result.isError, true);
});
