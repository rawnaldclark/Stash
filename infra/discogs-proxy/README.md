# stash-discogs

The Worker that signs the Android app's Discogs lookups, for the back covers and inside pages the Cover Art Archive
doesn't have. Since December 1, 2026 Discogs refuses every call without a key ("You must authenticate to access this
resource."). Stash's code and app are public, so a key's secret inside them could be read by anyone. It stays here.

| Route | What it signs |
|---|---|
| `GET /discogs/sign/masters/{id}/versions?format=Vinyl` (or `CD`) | which releases an album has |
| `GET /discogs/sign/releases/{id}` | one release: its pictures' addresses, formats, page and master |

The answer is `{ "url", "authorization" }`: the address at Discogs and the header to send with it. The app then asks
Discogs itself. The pictures load straight from `i.discogs.com`, which needs no key.

Errors: `401 not_configured` (a secret is missing; the app leaves Discogs alone for six hours and shows the archive's art), `429 slow_down`
(with `Retry-After`; the app tries that album again two minutes later), `404`.

## Why it only signs

The first version asked Discogs itself and shared the answers. Discogs counts calls by the address they come from, 60 a
minute, and Cloudflare's Workers share theirs with everybody else's: of its first four calls, two got a 429. Asked from
the phone, each listener has their own 60 a minute.

## What a signature is good for

OAuth 1.0a with HMAC-SHA1. (Discogs suggests PLAINTEXT, which would send the secrets themselves. Never use that here.)
Discogs takes a signature only with an account behind it: signed with the consumer key alone, a lookup got a 401
(2026-12-27). So one Discogs account has approved Stash, once, and every lookup is signed with the token that gave.

The app sees the consumer key and the token, which do nothing without their secrets. A signature covers one address with
its query, and only the two lookups above are signed, 60 a minute for one network: what Discogs takes from one address.

It doesn't run out. Discogs still took one six minutes old, and one sent twice (2026-12-28); its documentation has a time
limit only for the approval's own steps. Nothing here can add one, since Discogs checks the signature, not this server.
It matters little: an old signature gets the same public page that anyone can have signed afresh, counted against the
address it is sent from.

What a list of versions may give away is the account behind it: Discogs' documentation shows it with `stats.user`, whether
that account has or wants each version. So the account should have no collection or wantlist it wouldn't show to anyone.

Whoever held both secrets as well could act on Discogs as that account: its collection, wantlist, messages and listings.
That is why it is best an account with nothing in it. The token doesn't run out. To withdraw it, take Stash's access away
in that account's settings on Discogs, which ends every signature made with it. Deleting `DISCOGS_TOKEN` and
`DISCOGS_TOKEN_SECRET` here (`npx wrangler secret delete <NAME>`) only stops new ones.

## Discogs' terms

[API Terms of Use](https://support.discogs.com/hc/en-us/articles/360009334593-API-Terms-of-Use), read 2026-12-27:

- Nothing shown may be more than six hours older than Discogs' own (`DISCOGS_TTL_MS` in the app).
- "Data provided by Discogs", linked to the release's page, beside the pictures (Now Playing), and the notice that Stash
  isn't affiliated with Discogs (Settings > About). Both were in the app before this server.
- Pictures are "Restricted Data": not for commercial purposes, and not to be passed to third parties. That is why only
  these two lookups are signed.
- No extra keys to get round the limit.

## What is kept

Nothing. The server uses the IP address only to limit how much one network asks, and doesn't store or log anything.

For the privacy page, the day an app that uses this is out, in place of its Discogs line:

> **Discogs** (`api.discogs.com`, `i.discogs.com`): back covers and inside pages the Cover Art Archive doesn't have. It's
> asked by album number, with a signature that is the same Discogs account for everyone, never yours, and gets nothing else
> about you. Like any server, it sees your IP address. The signature comes from `covers.stashfm.app`, a Worker the project
> runs, because Discogs only answers apps with a key. That one gets the same album number, uses your IP address only to limit requests, and keeps nothing. On by default; turn off "Discogs
> art" in Settings › Appearance to stop it.

## Set up (owner)

1. On Discogs, signed in: Settings, Developers, **Create an application**. Name it Stash and give the GitHub page as its
   address; no callback. That page then shows a **Consumer Key** and a **Consumer Secret**. They are for the app as a
   whole; "Generate new token" further down is for your own account, so don't use that one.
2. In this folder: `npm ci`, then `npx wrangler deploy`. It makes the address `covers.stashfm.app`.
3. `npx wrangler secret put DISCOGS_KEY` and `npx wrangler secret put DISCOGS_SECRET`, pasting each when it asks. Never
   in a file, a chat or an issue.
4. `npm run approve`, with the same two values in the environment. It prints an address at Discogs: open it signed in with
   the account that is to stand behind the lookups, and press Authorize. The token is tried on one lookup, and goes straight
   into the Worker's secrets if that works. It is never shown.
5. `npm run try` has a few lookups signed and asks Discogs with them, from your computer.
6. In `app/build.gradle.kts`, set `discogsServerDefault` to `https://covers.stashfm.app/discogs`, and release the app.

To turn it off again, delete the application on Discogs or any of the four secrets: apps get a 401 and go back to the archive
alone, with nothing to update.

## Test

`npm test` (Node 22 or later). The tests never call Discogs.
