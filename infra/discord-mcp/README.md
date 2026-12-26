# Stash Discord MCP (Cloudflare Worker)

Bug reports and feature requests posted in the Stash Discord often never make it to a GitHub issue. This Worker
lets Claude read the server as a **remote MCP server** (a custom connector), so it can go through the support
channels, group what people report, and draft GitHub issues for you to approve, each linking back to the Discord
message it came from.

The bot only **reads** by default. It never touches GitHub itself: Claude drafts the issue and files it only when
you say so.

```
  Claude (custom connector)
        │  POST /mcp/<MCP_SECRET>   (MCP over Streamable HTTP, JSON answers)
        ▼
  Cloudflare Worker  ──  Discord REST API (bot token, read-only)
        │
  nothing stored: every call reads Discord and forgets
```

No gateway connection, no database, no dependencies: it only runs when Claude calls a tool, so it fits Workers'
free plan.

## Tools

| Tool | What it does |
| --- | --- |
| `list_channels` | Text, announcement and forum channels the bot may read, with category, topic and forum tags |
| `list_threads` | Open threads and forum posts (and a channel's archived ones), newest activity first, with tags |
| `read_messages` | A channel's or thread's messages, oldest first, by count, `since` a date, or paging back |
| `search_messages` | Messages containing every word of a query. Uses Discord's search if the bot has it, otherwise scans the recent messages of each channel and open thread and says what it scanned |
| `get_message` | One message with the message it replies to and, optionally, the thread under it |
| `get_message_link` | The jump link for a message, for the GitHub issue |
| `post_message` | **Off by default.** Exists only with `ALLOW_POSTING = "true"` and channels in `POST_CHANNEL_IDS`; never pings anyone |

Every message comes back with its link, author's display name, time, attachments, reactions and reply/thread info.

## What it can and can't reach

- **One server:** every read is limited to `DISCORD_GUILD_ID`.
- **Only channels the bot's role can see.** The easiest control is Discord's own: give the bot's role View
  Channel only where it should read (step 3). `ALLOWED_CHANNEL_IDS` is a second, optional fence: list channel or
  category ids and anything else is refused, search results included.
- **No posting** unless you turn it on, and then only in the channels you list, with `@everyone`, role and user
  pings all switched off.
- **The connector URL is the key.** Anyone with `/mcp/<MCP_SECRET>` can use the tools, so treat it like a
  password. The Worker refuses to start with a secret shorter than 32 characters. To revoke it, set a new
  `MCP_SECRET` and update the connector. (`wrangler tail` and Workers logs show request URLs, secret included,
  so keep those to yourself too.)

## Setup (about 15 minutes, all yours to do)

### 1. Create the Discord bot

1. Open the [Discord developer portal](https://discord.com/developers/applications) and choose **New Application**
   (for example "Stash Support Bot").
2. Under **Installation**, set Install Link to **None**. Under **Bot**, turn **Public Bot** off, so only you can
   add it to a server.
3. Still under **Bot**, turn on **Message Content Intent** (Privileged Gateway Intents). Without it Discord hands
   the bot empty messages.
4. Choose **Reset Token** and copy the token. You'll paste it in step 4; don't put it anywhere else.

### 2. Invite it to the Stash server

Open this link with your application's id (General Information > Application ID) in place of `APP_ID`:

```
https://discord.com/oauth2/authorize?client_id=APP_ID&scope=bot&permissions=66560
```

`66560` is **View Channels** + **Read Message History** and nothing else. (If you later turn posting on, add
**Send Messages** to the bot's role in the channels where it may post.)

### 3. Choose what it reads

In Server Settings > Roles, the bot has a role of its own. Make sure it can see the support, bug and feature
channels (private ones need it added explicitly) and **can't** see staff or moderator channels. Optionally also
list the allowed channels or categories in `ALLOWED_CHANNEL_IDS` in `wrangler.toml`.

Copy the server's id (User Settings > Advanced > **Developer Mode** on, then right-click the server >
**Copy Server ID**) and paste it into `DISCORD_GUILD_ID` in `wrangler.toml`.

### 4. Deploy the Worker

Same Cloudflare account as the other Stash Workers. Node 22+.

```bash
cd infra/discord-mcp
npm install
npx wrangler deploy
npx wrangler secret put DISCORD_BOT_TOKEN      # paste the token from step 1
openssl rand -hex 32                           # copy what it prints
npx wrangler secret put MCP_SECRET             # paste it
```

`wrangler deploy` prints the Worker's URL, like `https://stash-discord-mcp.<your-subdomain>.workers.dev`.
Until both secrets are set, `/mcp` answers 503.

### 5. Add it to Claude

In Claude: **Settings > Connectors** (Plugins on some apps) > **Add custom connector**.

- **Name:** Stash Discord
- **URL:** `https://stash-discord-mcp.<your-subdomain>.workers.dev/mcp/<MCP_SECRET>`
- Leave the OAuth fields empty.

Then try: *"What bugs were reported in the Stash Discord this week? Group them and draft GitHub issues for the
ones that aren't filed yet."*

## Settings

| Name | Where | Default | Meaning |
| --- | --- | --- | --- |
| `DISCORD_BOT_TOKEN` | secret | | The bot's token |
| `MCP_SECRET` | secret | | 32+ random characters; the last part of the connector URL (or `Authorization: Bearer`) |
| `DISCORD_GUILD_ID` | `wrangler.toml` | | The Stash server's id |
| `ALLOWED_CHANNEL_IDS` | `wrangler.toml` | empty = all the role can see | Channel or category ids, comma-separated |
| `ALLOW_POSTING` | `wrangler.toml` | `"false"` | `"true"` adds `post_message` (with `POST_CHANNEL_IDS`) |
| `POST_CHANNEL_IDS` | `wrangler.toml` | empty | Channels (and their threads) the bot may post in |

## Limits

- **Search.** Discord's message search may not be open to bots. When it isn't, `search_messages` reads about the
  latest 100 messages of each channel and open thread (or everything since a `since` date) and lists what it
  covered. Pass `channel_ids` or `since` to aim it.
- **Calls per request.** One tool call makes at most 45 Discord requests, under the free plan's 50 subrequests.
  A big read stops early and says `has_more`, with `next_before_message_id` to continue.
- **Rate limits.** A Discord 429 asking for 3 seconds or less is waited out once; anything longer comes back as
  "try again in N s".
- **Attachment links** are Discord CDN links that expire after about a day.

## Development

```bash
npm test          # node --test, no install needed: the tests import only local files
npx wrangler dev  # local server; put the secrets in .dev.vars (git-ignored)
```

`src/index.js` routes and checks the secret, `src/mcp.js` speaks MCP (initialize, ping, tools/list, tools/call;
stateless, so GET and DELETE answer 405), `src/tools.js` holds the tools, and `src/discord.js` the REST client.
The tests run against a fake Discord in `test/fake-discord.js`.
