# stash-discogs

The Worker the Android app asks Discogs through, for the back covers and inside pages the Cover Art Archive doesn't
have. Since December 1, 2026 Discogs refuses every call without a key ("You must authenticate to access this
resource."). Stash's code and app are public, so a key inside them could be read by anyone. It stays here.

| Route | What it answers |
|---|---|
| `GET /discogs/masters/{id}/versions?format=Vinyl` (or `CD`) | which releases an album has, enough to pick one |
| `GET /discogs/releases/{id}` | one release: its pictures' addresses, formats, page and master |

Nothing else gets through, and the answers hold only what the app reads. The pictures load straight from
`i.discogs.com`, which needs no key.

Errors: `401 not_configured` or `key_refused` (the app leaves Discogs alone for six hours and shows the archive's art),
`429 slow_down` (with `Retry-After`; the app tries that album again two minutes later), `404`, `502`.

## The limit

Discogs allows a key 60 calls a minute, for all listeners together, and its terms bar extra keys to get round that. So
one Durable Object (`Shelf`, `src/shelf.js`) makes every call, at most 55 a minute, and shares each answer: a release
for an hour, a master's list for a day. An album takes two calls the first time (three without a vinyl), and one while
its list is kept. A listener whose album comes over the limit sees the archive's part, and the back a few minutes later.

## Discogs' terms

[API Terms of Use](https://support.discogs.com/hc/en-us/articles/360009334593-API-Terms-of-Use), read 2026-12-27:

- Nothing shown may be more than six hours older than Discogs' own: an hour here and five in the app (`DISCOGS_TTL_MS`).
- "Data provided by Discogs", linked to the release's page, beside the pictures (Now Playing), and the notice that Stash
  isn't affiliated with Discogs (Settings > About). Both were in the app before this server.
- Pictures are "Restricted Data": not for commercial purposes, and not to be passed to third parties. That is why the
  routes are only these two.

## What is kept

A lookup's answer under its Discogs number, for the times above, deleted within half an hour of running out. No IP
address, account or listener: the address is used only to limit how much one network asks (120 a minute), and isn't
stored. Nothing is logged.

For the privacy page, the day an app that uses this is out, in place of its Discogs line:

> **Discogs** (`covers.stashfm.app`, `i.discogs.com`): back covers and inside pages the Cover Art Archive doesn't have.
> Lookups go through `covers.stashfm.app`, a Worker the project runs, because Discogs only answers apps with a key. It
> gets the album's Discogs number and nothing else about you, uses your IP address only to limit requests without
> keeping it, and keeps Discogs' answers for up to a day. The pictures come straight from Discogs, which sees your IP
> address. On by default; turn off "Discogs art" in Settings › Appearance to stop it.

## Set up (owner)

1. On Discogs, signed in: Settings, Developers, **Create an application**. Name it Stash and give the GitHub page as its
   address; no callback. That page then shows a **Consumer Key** and a **Consumer Secret**. They are for the app as a
   whole and give no access to your own collection; "Generate new token" further down does, so don't use that one.
2. In this folder: `npm install`, then `npx wrangler secret put DISCOGS_KEY` and `npx wrangler secret put DISCOGS_SECRET`,
   pasting each when it asks. Never in a file, a chat or an issue.
3. `npx wrangler deploy`. It makes the address `covers.stashfm.app`.
4. Try it, twice; the second answer says `X-Stash-Cache: HIT`:
   `curl -i https://covers.stashfm.app/discogs/releases/249504`
5. In `app/build.gradle.kts`, set `discogsServerDefault` to `https://covers.stashfm.app/discogs`, and release the app.

To turn it off again, delete the application on Discogs or the two secrets: apps get a 401 and go back to the archive
alone, with nothing to update.

## Test

`npm test` (Node 22 or later). The tests never call Discogs.
