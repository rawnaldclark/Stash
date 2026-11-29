# Stash accounts and the listening record: design

Status: design, nothing built. Written 2026-11-28 from the owner's decisions of 11-27 and 11-28 and three read-only
passes over the code (the sync Worker and linking; listening data on the three clients; public privacy wording and the
servers). File and line references are to master `71678068`, stash-player `abca3dbd`, stash-desktop `126d2d44`.

## 1. What the owner asked for, and decided

Brief (11-27): "enable users to create accounts entirely optionally so there's no manual syncing required. whatever
they save to their online account is what they get when they login like spotify web/mobile/desktop."

Decisions (11-28; D15 to D20 on 11-29):

| # | Decision |
|---|---|
| D1 | An account is optional. With none, Stash works as it does today and sends nothing new. |
| D2 | Sign-in is a **Stash name + password**. No email. |
| D3 | The private library stays **end-to-end encrypted**: likes, playlists, settings, and the copy of the history that syncs between devices. Stash cannot read it. |
| D4 | A separate, **server-readable listening record** feeds Stash's own scrobbling API and its own recommendations API. |
| D5 | The record is a choice at sign-up shown as two equal buttons, **nothing pre-selected**. It can be changed later. |
| D6 | The record holds plays, skips and likes. Playlists do not go in it. |
| D7 | Scrobble profiles are private to the listener for now. |
| D8 | Someone who says yes is offered to upload the listening history already on the device. |
| D9 | What syncs once signed in: likes, playlists, listening history, followed stations, supporter status, the settings worth sharing. Never service logins. Files stay per device. |
| D10 | An account with no sign-in and no device seen for **4 months** is deleted, with its space and its listening record. |
| D11 | Past listening offered at sign-up is Stash's own plays only. Histories imported from other services (a Spotify export, Last.fm) are left out for now. |
| D12 | 3 phones and 7 browsers or computers per account. |
| D13 | The recovery code can be skipped at sign-up, with a warning. |
| D14 | The Stash name is private, for signing in only. The display name others see stays separate. |
| D15 | The look (11-28, 11-29): the listener's own covers, borderless fields, one white button. Phone: 4 steps. Web and PC: sign-in takes the whole window (covers on the left, the steps on the right, "Not now" to go back); Your Stash is a page in Settings. The header shows the ring of covers, never the Stash name. |
| D16 | (11-29) A signed-in browser does not add a phone by code: the phone signs in with the name and password. Maybe later (it needs the pairing to hand over the account's key). |
| D17 | (11-29) Signing in on a phone that is linked the old way (no account) ends that link, after a confirm. |
| D18 | (11-29) Your Stash on the web keeps "Between your devices" (handoff, remote, sends), and this browser's row in Devices has Rename. |
| D19 | (11-29, the owner left it to Claude) No "is this name free" check while typing. Stash names are private sign-in names, and a cheap answer to "does this name exist" would let anyone list them, which helps guessing passwords; today a name is only tested by a real sign-up (10 a day per network). A taken name sends the listener back to the name step ("That name is taken. Try another."), keeping the password and the listening choice. |
| D20 | (11-29) A device added by QR code without signing in stays a member that can't change the password or rotate until it signs in (as built; the owner did not ask for a change). |

This changes two earlier decisions: D21 of 2026-11-01 (recovery by passkey, "no password") and the link spec's goal "No
account, no email, no password" (`2026-10-10-link-sync-handoff-design.md:13`). "No email" stands.

## 2. What exists today (the parts this builds on)

- **The link is already an account in all but name.** A sync space on `stash-sync` holds the mirror log and snapshot,
  handoff slots, a config slot and one-off sends, all sealed with a space key `K` that only the devices hold
  (`infra/sync-worker/src/space.js:43-57`; stash-player `docs/sync-v1.md:90-133`).
- **Likes, plays and playlists already mirror** between a phone and the web player: likes last-writer-wins with
  tombstones, plays a grow-only set, playlists a three-way merge (`sync-v1.md:623-712`). Mirroring is off by default and
  set per kind with a direction (`sync-v1.md:371-373`).
- **The desktop app does not mirror.** It pairs, holds the live socket and keeps its own queue; it calls no log,
  snapshot, slot or inbox route.
- **A space can only be born from a phone answering a code** shown by a signed-in web player or a desktop
  (`infra/sync-worker/src/index.js:233-278`). It holds 1 phone and 4 browsers or computers
  (`src/validate.js:97-98`), 32 MiB, and deletes itself when its last device leaves; a device unseen for 90 days is
  removed (`src/space.js:14-17`, `:618-630`).
- **`K` changes whenever a device is removed.** The rotator seals the new key to each remaining member's pinned P-256
  public key (`sync-v1.md:222-232`). The server keeps the last 32 epochs of envelopes.
- **There is no user table, user name or password anywhere**, and no rule for names (no uniqueness, reserved names or
  filter). The only stable per-person id is the web player's email-derived `sub`.
- **Each client records plays differently.** All use the same threshold (half the song, clamped 30 s to 4 min), but:
  the desktop needs 240 s when the length is unknown (30 s elsewhere), counts wall-clock time (song time elsewhere),
  appears to count a repeat-one loop once, and records no skips; the web stores no time listened; no client stores the
  context of a play (album, playlist, radio, session).
- **Public wording says "no Stash account" in at least 20 places** (README, PRIVACY.md, SECURITY.md, the site's privacy
  page and five home-page components, and the app's Your Stash screen). The privacy pages are also already behind the
  code: no mention of Sessions, the player's cookies or the mail Worker.

## 3. The shape

Three parts, each optional on top of the one before:

1. **The account**: a Stash name and a password that let any device find and open the listener's space.
2. **The private library**: the existing encrypted space, switched on by default for an account, for every kind, on
   every device, with no directions to choose.
3. **The listening record**: a separate service that stores plays, skips and likes in readable form, only for
   accounts that said yes.

Someone with an account who said no to the record gets parts 1 and 2 and nothing of theirs is readable by Stash.
Someone with no account is exactly where they are today, including the QR link.

## 4. The account

### 4.1 Stash name

- 3 to 24 characters from `a-z 0-9 _`, compared case-blind (stored lower-case). No spaces, no Unicode: a name that
  cannot be confused with another.
- Unique. A short reserved list (stash, admin, support, official, staff, help, moderator and the like).
- **Used only to sign in.** It is not shown to anyone. The name people see in Community and Sessions stays the free
  display name it is today (D14).
- A name cannot be changed in v1. Deleting the account frees it after 30 days.

### 4.2 Password and keys

The password never leaves the device. It makes two things: a proof for the server and a key the server never sees.

```
root     = Argon2id(password, salt, m = 64 MiB, t = 3, p = 1)      32 bytes; parameters stored per account
authKey  = HKDF-SHA256(root, info = "stash-account v1 auth")         sent to the server at sign-in
wrapKey  = HKDF-SHA256(root, info = "stash-account v1 wrap")         stays on the device
```

- **The account key** is a P-256 key pair made at sign-up. Its private half is sealed with AES-256-GCM under `wrapKey`
  (the *password vault*) and again under a key from the recovery code (the *recovery vault*). The server stores both
  vaults and the public key.
- **The account is a member of its space.** `K` rotates on every device removal, so no fixed wrapped copy of `K` would
  stay valid. Instead every rotation also seals the new `K` to the account's public key, with the same envelope format
  devices get. Whoever opens a vault can open the newest envelope and so the space.
- **The server keeps `SHA-256(authKey)`**, compared in constant time, as it does device tokens.
- The salt is random per account. For a name that does not exist the server answers with a salt derived from a server
  secret and the name, so asking for a salt does not reveal which names exist.
- Password rules: at least 10 characters, not the Stash name, not on a short embedded list of the commonest
  passwords. No composition rules.

Why Argon2id and not PBKDF2 (which every platform has built in): if the server's data were ever stolen, each stolen
account can be attacked by guessing passwords offline. A memory-hard function is the only thing that makes those
guesses expensive. It needs a WebAssembly build on the web, a native library on Android and a crate in the desktop
core, and shared test vectors like the sync crypto has. The parameters are stored per account so they can be raised.

Considered and not chosen: OPAQUE (the server never sees anything password-equivalent). Stronger, but a large protocol
to implement three times; revisit if accounts grow.

### 4.3 Recovery code

- 24 characters of base32 (120 bits), made on the device, shown once at sign-up and offered as a file or a print.
- It can be skipped, with a plain warning (D13). A signed-in device can make a new one at any time; the old one stops
  working.
- Signing in with name + recovery code opens the space and then requires a new password.

### 4.4 What "forgot my password" means

- **A device still signed in** can set a new password without the old one (it holds the account key). On a phone this
  asks for the screen lock first. Every other device shows "Password changed on <device>".
- **No device, but the recovery code**: sign in with it, set a new password.
- **Neither**: the online copy cannot be opened by anyone. Each device still has its own library. The UI says this
  plainly at sign-up, in one sentence.

A stolen, unlocked device could change the password. That is the same power any linked device has today (any member
can remove any other). The answer is the same too: "Sign out everywhere" from another device.

### 4.5 Sign up, sign in, sign out

**Sign up** (from any one device: a phone alone, a browser alone, a computer alone):
1. Pick a name and a password. The record choice (section 6.2). The recovery code.
2. The device makes the account key, the vaults and, if it is not already linked, a new space with itself as the only
   device. A device that is already linked turns its existing space into the account's: nothing moves.

**Sign in** on another device:
1. `POST /v1/account/start {name}` → `{salt, kdf}` (the same shape for an unknown name).
2. The device derives `authKey` and `wrapKey`.
3. `POST /v1/account/login {name, authKey, device: {id, type, pub, tokenHash}}` → the password vault, the account's
   newest key envelope, the space id and a short-lived join ticket. A wrong password and an unknown name answer alike.
4. The device opens the vault, then the envelope, has `K`, and joins with the ticket, writing its own encrypted label
   (a device with no valid label is removed at the next rotation, as today).
5. First merge, by today's rules: plays and playlists combine without asking; likes ask once only when both sides
   have different likes ("Combine" preselected).

**Sign out**: the device removes itself (today's device removal; a rotation becomes due).

**Sign out everywhere**: a new account key pair, every other device removed, `K` rotated, both vaults re-made. This is
also the answer to "someone knows my password".

**Delete account**: the space, the vaults, the name and the listening record are deleted. Devices keep their
libraries.

The QR link stays as the quick way to add a device without typing.

### 4.6 Guessing limits

- Per name and network: 5 wrong tries in 15 minutes, then a wait that doubles. Per network alone: a wider limit.
- Throttling by name alone is a delay, never a lock: nobody can shut a listener out by guessing at their name.
- Sign-up: per network per day, like space creation today (`infra/sync-worker/src/quota.js:11-24`).

### 4.7 Lifetime

An account's space is not deleted when its last device goes idle (it would defeat signing in after losing a phone).
Instead the **account** is deleted after **4 months** with no sign-in and no device seen (D10), with its space and
its listening record. The account page shows the date. With no email there is no way to warn anyone, so the app says
it up front, at sign-up and on the account page.

What 4 months means in practice: a device that opens Stash at all keeps the account alive, so it only bites someone
with no working device for 4 months (a lost phone and nothing else signed in). Their name and password then no longer
open anything; the libraries still on their devices are untouched. A device unseen for 90 days is already dropped
from a space today, so the two rules sit close together: the space outlives its last device by about a month.

### 4.8 Limits

3 phones and 7 browsers or computers per account (D12). Raising the phone limit touches more than a number:
pairing roles, the mirror's "to the phone / to the web" directions and its first-merge wait table are written for one
phone. For an account the directions go away (everything syncs both ways, every device equal), which removes most of
that. Two phones that each sync the same service playlists need those playlists matched by the service's own id, or
they will appear twice: this is the main open point of the playlists work (section 5.2).

### 4.9 On the web

- During early access the email-code gate stays in front of the player, and the account sign-in lives inside it.
- At full release the email gate goes (already decided: D5.4 of 11-01) and the Stash name is the only sign-in.
- The web's standing limit stays true and should be said: whoever serves the player serves its code, so end-to-end
  encryption in a browser is as good as the page that was loaded (`sync-v1.md:246-248`).

## 5. The private library

### 5.1 What syncs

| Kind | How | State |
|---|---|---|
| Likes | last writer wins, with tombstones | exists (phone, web) |
| Playlists | three-way merge | exists (phone, web); see 5.2 |
| Listening history | grow-only set, newest 5,000 on a first merge | exists (phone, web) |
| Settings worth sharing | a short allow-list, last writer wins per key | new |
| Community identity | one Community key for the account, so follows, votes and a station are the same person on every device | new |
| Supporter status | the entitlement token | new |

Never: service logins and cookies, sources and add-ons, download state, files and file paths. That part of the link
spec's non-goals stands (`2026-10-10-link-sync-handoff-design.md:22`). Settings, the Community key and the supporter
token leave that list, on the owner's D9.

- **Settings**: only ones that mean the same on every device (display name, accent, the listening record switch,
  scrobbling targets on or off). Not EQ, output, storage or anything about one device's hardware. The exact list is
  set when the kind is built.
- **Community identity**: the device that creates the account gives the account its key. A device signing in adopts
  it and follows again, under the account's key, the stations it followed. Votes cast under a device's old key stay
  where they are.
- **Supporter token**: any device that has one puts it in; the relays still check the token itself, so the daily
  limit per token is unchanged.

### 5.2 Playlists

Today a playlist mirrors only once someone switches it on, and gets its sync id then. For an account:
- playlists made in Stash sync by default;
- a playlist that comes from a service (Spotify, YouTube Music) is matched across devices by the service's playlist
  id, not copied, so two phones syncing the same Spotify account do not double everything;
- Android's `app-<rowid>` playlist ids change on reinstall and must not be used as identity.

### 5.3 The desktop joins

The desktop needs the mirror engine in its Rust core: the merge rules, the first merge and the shared vector files
(it does not run the identity vectors today, and its `identity.rs` differs in small ways from the other two). This is
the largest single piece of client work and is its own phase.

### 5.4 Server changes to the space

- An account-backed space: not deleted with its last device; `rotate` must include the account's envelope; the raised
  limits; joining with a login ticket instead of a pairing slot.
- Everything else (log, snapshot, slots, sends, sockets) is unchanged, and stays ciphertext.

## 6. The listening record

### 6.1 What it is

A service of its own (`stash-listens`, its own D1 database) that stores, for listeners who said yes:

- **a play**: the song, when it started, how long it was listened to, whether it reached the play mark, the context
  (album, playlist, radio, session, search, library, mix), the kind of device (phone, web, desktop);
- **a skip**: the song, when, how far in, the context;
- **a like**: the song, on or off, when, and whether it was made in Stash or came in with a service's library
  (without saying which service).

**Never in the record**: which source, add-on or provider played the song; any source's ids for it; file paths,
formats or download state; device ids or names; IP addresses. The rule the sync and library-file formats already
state ("never a stream address, a file path, a download id or a source's private token") is tightened here to: what
was heard, never where it came from.

The song is its words and, when known, its ISRC and MusicBrainz id. The server keeps one row per song (keyed as the
clients already agree: ISRC, else folded title and artist) and plays point at it.

### 6.2 The choice

- At sign-up, one screen, two equal buttons, nothing selected: **Share my listening** / **Keep it private**. One
  sentence each on what it does. The account cannot be finished without picking one.
- Stored with the account: the answer, when, and the version of the wording that was shown.
- Settings has the same switch. Off stops sending from every device at once. A second button, **Delete what Stash
  has**, removes the stored record. Cloudflare's database recovery keeps deleted rows for up to 30 days; the privacy
  page says so.
- **Export my listening**: the listener's own record as a file.

### 6.3 Who the record belongs to

The record is filed under a random listener id, not the Stash name. The account holds the link between the two. The
listening service never sees a name: a device presents a short-lived signed listener ticket it got at sign-in. A
leak of the listening database alone has no names in it, and deleting the link makes a record anonymous.

### 6.4 One rule for a play, on every device

| | Rule | Who changes |
|---|---|---|
| Play mark | half the song, clamped 30 s to 4 min; 30 s when the length is unknown | desktop (240 s today) |
| Time counted | song time while really playing | desktop (wall clock today) |
| Repeat-one | each loop is a play | desktop |
| Skip | the listener moved on by hand before the play mark | Android (any early change today), desktop (none today) |
| Time listened | recorded with the play | web, desktop |
| Context | recorded with the play | all three (none store it today) |

Who reports a play stays as it is: the device that owns the queue (a phone driving a browser counts it; a computer
with the phone as its remote counts it). A session's listener counts their plays, with the context "session".
Previews and recap audio never count. A paused history sends nothing. A play mirrored from another device is never
sent again: each device sends only its own. Plays the desktop takes from a Subsonic client are left out of v1 (they
skip the play mark).

### 6.5 Sending

- Batches of at most 100 events to `POST /v1/listens`, each with an id made on the device, so a retry never doubles.
- An outbox on each client, kept until sent, modelled on what each already has for scrobbling (Android
  `listen_submissions`, the web's `stash-lastfm` queue, the desktop's `scrobbles` table).
- A browser goes through the player's Worker, like every other Stash service.

### 6.6 Past listening (D8)

On yes, the device offers to send the plays it already has that are its own (not ones mirrored from another device),
marked as past listening, with whatever each client knows (the web and desktop have no time listened for old plays).
Histories imported from other services (a Spotify export, Last.fm) are not sent for now (D11).

### 6.7 The two APIs

**Scrobbling** (the listener's own record; first-party clients only in v1):
submit plays, skips and likes; now playing (not stored); read history by page; top songs, artists and albums over a
range; delete one play, a range or everything; export.

Later: a ListenBrainz-compatible submit endpoint with a per-listener token, so other players and scrobblers can send
to Stash. The desktop already speaks that format to custom servers and Android has a ListenBrainz client.

**Recommendations** (what the record is for):
- First algorithm: songs and artists heard together, weighted by plays that reached the play mark, with skips
  counting against. A daily batch job builds a table of each song's nearest songs.
- **A pair only counts once enough different listeners (proposed 5) share it**, so no single listener's history can
  be read back out of "similar songs".
- "Similar songs" and "similar artists" can serve everyone, including listeners who shared nothing.
- Personal recommendations can be worked out **on the device** from its own private history against that table, so
  even "Keep it private" listeners get them without sharing.
- Over time this replaces the dependence on Last.fm's similar data.

The algorithms are their own project; this design fixes what is collected so that project has clean data.

### 6.8 Limits against bad data

Per listener: no more plays than real time allows, a daily cap, nothing dated in the future, nothing older than the
account unless marked as past listening. Together with the 5-listener rule this keeps one account from steering what
is recommended.

### 6.9 Size and cost

About 70 bytes a play. 1,000 sharing listeners at 50 plays a day is about 18 million rows a year, under 2 GB. D1
allows 10 GB a database, so one database lasts years at that scale; at ten times that, a database per year. Workers
Paid includes the first 5 GB and 50 million rows written a month.

## 7. What changes in what Stash says

- Every "no Stash account" line becomes: an account is optional; with none, nothing changes. The list: README
  `:25`, `:207`; PRIVACY.md `:3`, `:7`, `:25`; SECURITY.md `:41-45`; the site's `privacy.md` `:31-34`, `:40`, `:212`,
  `privacy.astro` `:23`, `:33`, and `Trust`, `Faq`, `Together`, `FinalCta`; the app's Your Stash strings
  (`strings.xml:1109`, `:1121`: "No account, no email", "no password").
- "None of them ever receives a credential" needs a line for the Stash password: it never leaves the device; the
  server receives a proof derived from it.
- Two new sections on the privacy pages: **Your Stash account** (what the server holds: a name, proofs, sealed keys,
  the encrypted space) and **The listening record** (what is in it, that it is a choice, how to stop, delete and
  export).
- "No analytics" stays true of the app's code, but will be read against the record: the record section should say in
  its first line that it exists only for accounts that chose it.
- Fix what is already stale in the same pass: Sessions' server data, the player's cookies, the mail Worker, and that
  each new shared mix or link writes a salted network hash.
- Before launch, a real legal check of: consent wording and its record (EU), who the data controller is and how to
  reach them, deletion and export, a minimum age, and short terms of use (there are none today). This document is not
  that check.

## 8. Server pieces

| Piece | Where | Holds |
|---|---|---|
| Account | a Durable Object per Stash name, in `stash-sync` (a new class: a new migration tag) | salt and KDF parameters, the proof's hash, both vaults, the account public key, the space id, the listener id, the record choice, last-seen; an alarm for expiry |
| Space | `SyncSpace`, extended (5.4) | as today, all ciphertext |
| Listening record | new Worker `stash-listens` + D1 | listeners, songs, plays, skips, likes, the similarity table |
| Listener ticket | signed by `stash-sync`, checked by `stash-listens` | listener id and an expiry |

A Durable Object per name gives uniqueness, per-name throttling and self-expiry without a table of every account
that could be listed or leaked in one piece; it matches how the sync Worker already works (no KV, no D1).

## 9. Phases

Mockups come before any of the UI (sign up, sign in, the record choice, the recovery code, the account page):
several interactive ones, in Stash's design system, for the owner to pick from.

| Phase | What | Size |
|---|---|---|
| A1 | The account on the server: names, vaults, sign-in, account-backed spaces, joining by ticket, limits | L |
| A2 | Phone and web: sign up, sign in, sign out, change password, recovery code; everything mirrors by default for an account; the changed wording | L |
| A3 | The listening record: the choice, the service, outboxes on phone and web, one play rule, context, past listening, delete and export; the privacy pages | L |
| A4 | Desktop: sign-in, the mirror engine in the core, the record | L |
| A5 | Sync extras: settings, Community identity, supporter status; service playlists matched by id | M |
| A6 | The scrobbling API's reading side in the apps (Your record across devices); the ListenBrainz-compatible endpoint | M |
| A7 | Recommendations: the batch job, the API, on-device personal recommendations | L, its own design |

A1 and A2 give the owner's brief: sign in anywhere and it is all there. A3 starts the data. A4 completes the three
platforms.

## 10. Open questions for the owner

None open. O1 to O5 were answered on 2026-11-28 and are D10 to D14 in section 1.

## 11. Risks

- **Argon2id on three platforms**, with the same answers: needs shared vectors and a timing check on the slowest
  phone before the parameters are fixed.
- **A stolen server database** allows offline guessing against weak passwords. The length rule, the common-password
  list and Argon2id are the whole defence.
- **The web's encryption is only as good as the served page.** Unchanged, but more rests on it now.
- **Promises change.** People chose Stash partly because it had no account and held nothing. The optional framing and
  the no-default choice have to be visibly true.
- **Two phones** is new ground for the mirror.
- **The record makes Stash a keeper of personal data** for the first time: deletion, export, breach response and the
  legal check are real work, not paperwork.
