# stash-playlists

The Worker behind "Made for you": a supporter's Stash app sends a summary of their listening and what they asked
for, and gets a playlist back from the Claude API. The API key stays here.

| Route | What it does |
|---|---|
| `GET /v1/allowance` | `{ allowance: { left, of, resets_at } }` for the supporter token; `{ allowance: null }` while there is no limit for each person |
| `POST /v1/playlist` | makes a playlist, or changes one; answers `{ name, did, songs, allowance }` |

Both need the tip jar's supporter token in `X-Stash-Entitlement`.

`POST /v1/playlist` body (JSON, at most 96 KB):

| Field | |
|---|---|
| `profile` | the listening summary (required, at most 40,000 characters) |
| `ask` | what the listener typed |
| `count` | songs wanted, 10 to 40 (default 20) |
| `lean`, `avoid` | artist names to lean on, or to leave out |
| `prior` | the playlist being changed: `[{ title, artist, from_library }]` |
| `change` | the change asked for |
| `removed` | songs the listener took out by hand |
| `owned` | songs offered as new that the listener already has |
| `missing` | songs that could not be found to play |

Errors: `401 not_supporter`, `429 allowance_used` (this supporter's month), `429 month_full` (everyone's month),
`429 slow_down`, `400 bad_request`, `413 too_large`, `502`/`503 ai_failed`, `503 not_configured`, `503 unavailable`.

## What is kept

Per supporter token and month: what its answers cost and how many there were (`ai_usage` in the `stash-quota`
database, `infra/lossless-quota/migrations/0003_ai_usage.sql`). No request or answer is stored or logged.

For free listeners also how many playlists were started from one network address in a week (`fi:`), under a hash of the
address and the week. A nightly run (`[triggers]` in `wrangler.toml`) deletes these once their week is over.

## Limits

- One supporter: `AI_MONTHLY_MICROS` a month (5,000,000 = $5).
- Everyone together: `AI_GLOBAL_MONTHLY_MICROS` a month (60,000,000 = $60).
- A listener who is not a supporter: `AI_FREE_PLAYLISTS` playlists a week (7), from `AI_FREE_MODEL`. Weeks
  start on Monday, 00:00 UTC. All of them together: `AI_FREE_GLOBAL_MICROS` a month (40,000,000 = $40). Their
  weekly counts are kept in `ai_usage` under a week key (`2026-12-07w`) in the `month` column.
- They can change a playlist too, with the same model. A change is not one of the week's playlists, but everything a
  listener asks for in a week may cost 3 cents for each of those playlists (`FREE_PLAYLIST_MICROS`; 21 cents for 7).
  A playlist takes about 1 cent, so there is room for changes; once it is gone, `left` is 0 until Monday.
- No limit for each person, supporter or not, until `AI_UNLIMITED_UNTIL`. It is meant for good (the date is in 2100), so
  the amounts for one person above only count if that setting is emptied or given an earlier date. Both
  "everyone together" amounts still hold, and so does the burst limit (12 requests a minute each, `PLAYLIST_RL`). The
  app shows no counter meanwhile, because `allowance` is null. When the moment passes the limits above return by
  themselves, with no deploy. What someone made without a limit does not count against them then: it is kept in
  `ai_usage` under a key of its own (`2026-12+` for a supporter, `2026-12-28w+` for a free listener). It does count for
  everyone together. To end it, empty the setting and deploy.
- "N left" counts one playlist as 12.5 cents. Measured 2026-12-08 on Claude Opus 5.5: a first answer about 10 cents,
  a change or a top-up 4 to 5 cents.

## Set up (owner)

1. `npx wrangler d1 migrations apply stash-quota --remote --config ../lossless-quota/wrangler.toml`
2. `npx wrangler secret put ANTHROPIC_API_KEY`
3. `npx wrangler deploy`

## Test

`npm test` (Node 22 or later). The tests never call the AI service.
