# Accounts, phase A4: the desktop (build plan)

Spec: `docs/superpowers/specs/2026-11-28-stash-accounts-design.md` (D1 to D20, §4, §5.1 to §5.3, §9). Contract: stash-player
`docs/sync-v1.md` §1 to §11 (accounts are §11, from :836) and the `stash-sync` README's "Accounts" section (MP3APK
`infra/sync-worker/README.md`, from :119). Models: the web player (stash-player `5016069`, the closest: the desktop window is a
port of its UI) and the phone (MP3APK master `8a1880f1`, PR #976). Desktop references are to stash-desktop `origin/main`
`126d2d4`. Nothing here is built, merged, deployed or switched on for listeners without the owner's go. PC and Android ship in
one release (the Android release build turns accounts on in the same release as this).

The look is decided (D15, picked 2026-11-29): `~/.stash/design/accounts-2026-11-28/PcFull.dc.html` (sign-in takes the whole
window: covers on the left, the steps on the right, "Not now" to go back) and `PcAccount.dc.html` (Your Stash in Settings, signed
in and signed out). No new mockups. The web build of those two (`AccountFlow.svelte`, `YourStash.svelte`) is the code to port.

## What A4 delivers

On the desktop app, behind a build switch that stays off until the joint release:

1. **Create your Stash** from this computer: the 4 steps (name, password, the listening choice with nothing pre-selected, the
   recovery code with Save / Copy / Print and a skip that warns first), then "You're in". Not linked: a new space with only this
   computer in it. Linked the old way: its space becomes the account's, nothing moves (spec §4.5).
2. **Sign in** with the Stash name and the password, or the recovery code (which then requires a new password). Linked the old way
   to a phone: a confirm first, and the old link ends after the sign-in is stored (D17). Then the first merge, with the likes
   question only when both sides hold likes the other lacks ("This computer has likes too", Combine preselected).
3. **Your Stash** (Settings, the first category): the devices (sign out another device; Rename this computer; "Add a device: sign
   in there"), the listening switch, change password, recovery code, sign out everywhere, sign out of this computer, delete
   account, the 4-month line. The header shows a "Sign in" pill, or the ring of covers with "Your Stash", never the name.
4. **Likes, playlists and history mirror both ways**, with no switches, between this computer and every device of the account,
   by the mirror engine in the Rust core, also while the window is closed to the tray.
5. **The computer rotates the space key** (today it leaves rotations to the phone, `crates/stashd/src/link.rs:568`), sealed to
   the account too, so an account with no phone in it never stays stuck.
6. The phone remote keeps working in an account's space (up to 3 phones), and nothing about a plain QR link changes.

## 1. Where each piece lives

**Rule: the window draws screens and calls the core; every key, every network call to the sync service and every merge is in the
core.** The library is stashd's SQLite file and must mirror with the window closed, so nothing of the account or the mirror may
live in the page (the web keeps it in the page only because the web has no core).

| Piece | Where | Notes |
|---|---|---|
| Account crypto: Argon2id, HKDF, recovery code, vaults, the account key and its envelope, password rules | `stash-core/src/link/account.rs`, `link/passwords.rs` (new) | Pure, no network. Built on `link/crypto.rs` (HKDF :63, AES-GCM, `seal`/`open` :250/:266) and `link/keys.rs` (`KeyPair`, `key_info` :212). Crates: `argon2` 0.5 (RustCrypto, pure Rust, Argon2id v0x13), `p256` gains `pkcs8`, `zeroize`. Base32 for the code by hand (15 bytes ↔ 24 characters). |
| Key-envelope writer and the rotation document | `stash-core/src/link/keys.rs` | Today it only opens envelopes (`open_key_envelope` :228). Adds `seal_key_envelope` and the rotation proof writer, with a test-only fixed ephemeral key. |
| Sync identity (§2.2) | `stash-core/src/identity.rs` | One identity for the library and the mirror: `fold` fixed to pass `identity-vectors.json`, plus `text_key`, `descriptor_key`, `key_of`, `isrc_of`, `same_song`, the index lookup and `match_occurrences`. |
| Mirror rules: HLC and clock offset, the three documents, the view, likes / plays / playlists merges, hashes, first-merge counts, names and wait | `stash-core/src/link/mirror/` (new: `clock.rs`, `song.rs`, `wire.rs`, `view.rs`, `merge.rs`, `first.rs`) | Pure; each passes its vector file. Ports of the web's `clock.ts`, `mirror-wire.ts`, `mirror-view.ts`, `merge.ts`, `hash.ts`, `first-merge.ts`. |
| The mirror engine (one run: pull, apply, join, diff, push, compact) | `stash-core/src/link/mirror/engine.rs` | Over three traits, so it is tested without a network: `Transport` (one sync call), `MirrorLibrary` (the phone's interface, `core/data/.../weblink/mirror/MirrorLibrary.kt`, as Rust), `MirrorStore` (the mirror's own state). |
| `MirrorLibrary` over the desktop library, and the mirror's state | `stash-core/src/link/mirror/library.rs`, `store.rs`; schema `V29` in `db.rs` | In the library file, in tables of their own (see §2.6). New file so A4 does not edit `lists.rs` and `import/mod.rs`, which the open stack rewrites (§6). |
| The device, its space and the account at rest | `stashd/src/link.rs` (`Kept` :121 gains `account`) + `stashd/src/secrets.rs` (new) | One file, sealed with DPAPI (§3.8). |
| The account service and its local routes | `stashd/src/account.rs` (new) | `/api/account/*`. Port of the web's `AccountService` (`src/lib/sync/account.ts`). |
| Rotation, sign out another device, rename | `stashd/src/link.rs` | Port of the web's `rotateOnce` (`src/lib/sync/link.ts:452`), `remove`, `rename`. |
| The sync client | `stashd/src/link.rs` `call` (:309) | Gains request headers (`X-Stash-Space`), `Retry-After` / `retryAfter`, and the server-time samples for the clock offset (§4 of sync-v1). Wrapped as the `Transport` trait. |
| The mirror's thread and routes | `stashd/src/mirror.rs` (new) | `crate::mirror::run(state, stop)` spawned beside `crate::remote::run` (`serve.rs:1692`); `/api/mirror/*`. |
| Screens | `apps/desktop/ui` | Port of the web's account screens (§4). The window gets views and answers, never a key. |

**What never reaches the window**: the device token and key, the space keys, the account's private key (and a pending one),
`authKey`, `wrapKey`, `recAuth`, `recWrap`. **What crosses once and is never kept by the window**: the password (window → core, one
action at a time, over the local API; the core wipes it after deriving) and a new recovery code (core → window, to be shown; the
core keeps it in memory only until "I've saved it", Skip, or the flow closes). The Stash name is sent to the window for the account
page only. The core logs no account request body.

## 2. The mirror engine in Rust

### 2.1 When it runs

Only in a space that has an account (`GET /v1/spaces/{sid}` answers `account`), whether this computer signed in or was added by a
code (a member without the account key mirrors too, as the phone's `Member` state syncs: `AccountRepository.kt:54`). In a plain QR
link the desktop stays remote-only, as today: §11.6 keeps a no-account space's switches exactly, and their direction table has no
row for a computer.

A run: 5 s after a change to likes or playlists (the `edits` counter, `serve.rs:1128`, `State::edited` :1194; the mirror's own
writes are told apart so they don't schedule another run; new plays go with the next run), when the window comes to the front (at
most every 30 s), right after sign-in or create, when the core goes back online, and every 5 minutes. One run at a time, on the mirror's thread. Not in local
mode, not while the core is offline (§3.9). The mirror's own library writes call `State::edited` so the window rereads its lists
(`apps/desktop/ui/src/lib/app.ts` follows `edits`).

### 2.2 The rules (unchanged from the web and the phone)

- **A run** (sync-v1 §7, the web's `mirror.ts` header): read the space (a key change due or missed goes to the link first: walk the
  envelopes, or rotate, §2.5); read the settings (`slots/config`, never an older `at`: no rollback); pull (`log/after/{seen}`, or
  the snapshot when behind it); apply what this computer receives; join a kind turned on (first merge); diff the library against
  the base and push one batch (the diff is the outbox: an offline change goes with the next run that reaches the service); compact.
  Save the state after the pull, after joining, and as soon as a batch is in (§5.4 "Saving a run").
- **Likes** (§7.1): last writer wins per song by HLC, tombstones kept; one like per op in the library (the base record's own song);
  this run's unsent edits win over remote ops read in the same run. The desktop has no service likes, so nothing is "external".
- **Plays** (§7.2): grow-only, identity `textKey|playedAt`; a remote play more than 10 minutes past its row's `serverAt` is
  skipped; a first merge sends only the newest 5,000 own plays; `clearPlays` from another device drops that device's plays before
  `before`, and with `all` also this computer's own from the floor on. The desktop has no "Clear history", so it never sends one.
- **Playlists** (§7.3): three-way merge with the last 4 bases kept per playlist (step 4, concurrent edits), deletes only by an
  explicit choice (`items: null`, stamped when chosen, kept until a batch carries it), a playlist gone any other way is let go, a
  deleted id never let go, read-only (`ro`) ops taken only when the phone wrote them.
- **Account-space settings** (§11.6, the web's `accountDefaults`, `mirror.ts:784`): after its pull, if any kind isn't `both`,
  `newOnes` isn't true, or one of this computer's own playlists isn't in `playlists.ids`, the computer writes them so (a kind turned
  on gets `since` = the head it pulled to, `by` = itself; with no settings at all `since` is 0). Settings it can't open are left
  alone.
- **The first merge** (§7.4 with §11.6's one rule): wait for `by`'s `joined` mark before the first merge of likes, unless this
  computer is `by`, or `by` is unknown or no longer a member (until the roster is read, the members named in the envelope it opened
  count). Likes ask once, only when both sides hold likes the other lacks; nothing there: Combine without asking; nothing here: Use
  theirs without asking. The answer applies only to the counts the question showed (asked again with new counts if they moved).
  Plays and playlists never ask. Combine keeps two playlists with one name as two; this computer's copy is renamed
  `<name> (computer)`, then `(computer 2)`… by the web's `combinedName` rule with the desktop's word.
- **Snapshots** (§5.4): at 500 batches or 4 MiB of log read, on `compactDue` or `409 compact`; tombstones never left out; what is at
  or before a kind's `since` left out; only a computer with **no gaps** (every entry and snapshot in the range read) writes one;
  parts of at most 768,000 gzip bytes, 16 parts (`link/crypto.rs` reads parts today; writing them is added).

### 2.3 Which vectors exist, and which the desktop runs

| File | Canonical | Desktop today | A4 |
|---|---|---|---|
| `crypto-vectors.json` | stash-player | runs it (`crates/stash-core/tests/sync_vectors.rs`, same SHA-256 `b1a8f7a5…`) | keeps it; adds the key-envelope **writer** test (seal with the fixture's ephemeral key and nonce, open with the fixture's key) |
| `identity-vectors.json` | stash-player | no | runs `fold` (63), `keys`, `sameSong`, `songIndex` |
| `clock-vectors.json` | stash-player | no | runs `compare`, `tick`, `recv`, `offset`, `skew`, `future` (not `extrapolate` / `offer`: the desktop has no handoff) |
| `merge-vectors.json` | stash-player | no | runs all (likes, plays, playlists with `baseHash` / `ancestor`, hashes, queue ids, first-merge counts and names) |
| `mirror-vectors.json` | stash-player | no | runs all (config, ops, state read and written back, the wait table, `applyBatch`, `sinceFilter`) |
| `account-vectors.json` | the Worker (`infra/sync-worker/test/fixtures/`, SHA-256 `51406d66…`) | no | runs all three cases, plus RFC 9106's Argon2id vector |
| `account-envelope-vectors.json` | the phone (`core/data/src/test/resources/sync/`, made by the Worker's reference `account-crypto.mjs`, SHA-256 `8180259b…`) | no | runs both cases: opens them, checks `members`, and computes the same `proof` byte for byte |
| `remote-vectors.json` | stash-player | no | not run: it is the browser's remote; the computer's remote has its own format (`link/remote.rs`), unchanged |

Copies are byte-identical, pinned by SHA-256 in the desktop's tests, with `.gitattributes` keeping their bytes (sync-v1 §9's copy
rule). A vector changes only in every repo at once.

**Identity differs today, by reading the code** (not run): `fold` skips whitespace after the bracket with Rust's
`char::is_whitespace` (`identity.rs:52`), which matches U+0085 and not U+FEFF, the opposite of JavaScript's `\s`; the two
`fold[]` cases for exactly these fail. Step 1 fixes `fold` to the vectors and adds the §2.2 helpers the desktop lacks. Text from
outside goes through `clean_text` (`identity.rs:88`), which already turns both characters into spaces, so no stored `words_key`
should change; V29 recomputes them anyway (cheap, and blocked songs' keys with them), after a safety copy on the owner's library.

### 2.4 Mapping to the desktop's tables and ids

| Mirror | Desktop | Rule |
|---|---|---|
| A Song (§2.1) | a `tracks` row (`db.rs:109`) | Read with the library file's rules (the desktop already reads them: `import/web_library.rs:138`); found by `import::same_song` (ISRC, else words with agreeing ISRCs: `import/mod.rs:152`), else added as a described row by `adopt_songs` (:400), as an import does. Written from a row as `Library::export` writes songs (`lists.rs:1820`): words, ISRC, refs, https art; never a path, a download state or a stream address. The view and the base hold Songs, never row ids, so a row removed and added again breaks nothing. `phoneOnly` songs are kept in playlists as described rows (the desktop plays a described song through its add-ons by its words, as it does a song the phone sent). |
| A like | `tracks.liked_at_ms` (`db.rs:134`) | `set_liked` (`lists.rs:1002`). An unlike clears the row the base record names. |
| This computer's own plays | `plays` (`db.rs:178`) and `heard` (`db.rs:450`, plays of songs not in the library) | Both are this computer's history, so both are sent. |
| A play from another device | new `mirror_plays` (V29): the Song, `playedAt`, the device id; linked to a row only when the library has the song | Shown in History with "on ‹device›" (`library.rs:1205` `history_at` and the `heard` page merge it) and in the library file's export (§5.3), never in `plays`: so statistics, mixes, smart playlists, autoplay, play counts and scrobbles (all of which read `plays`) never see them, by construction. Never sent back. |
| A playlist | `playlists` (`db.rs:161`) + new `playlists.mirror_id` (V29, unique where set) | The mirror id (`m_` + 16 of `A–Z a–z 0–9`) lives on the playlist, so it survives with it and dies with it. Mirrored: plain playlists and followed shared mixes (`follow_id`, as `follow`). **Not** mirrored in A4: smart playlists (`rules`, `db.rs:279`: rules, not songs) and lists that follow a source's list (`source_list`, `db.rs:467`: service playlists, matched by the service's id in A5). Playlist folders stay this computer's own. A remote playlist new here is made with the next position, in no folder. |
| A playlist deleted everywhere | the delete intent, in the mirror's state | Every path that removes a mirrored playlist in an account's space goes through the mirror: the window's delete (`serve.rs:3184`), Unfollow of a shared mix, and a Subsonic client's delete (`subsonic.rs:868`). The window says "… on every device signed in to your Stash" first; a playlist this computer can't yet send a delete for says it is still catching up and removes nothing (the web's `ui/playlist-removal.ts` rule). |
| A device | its id in the sealed `Kept` (§3.8) | unchanged |

### 2.5 Rotation with the account's envelope

The desktop gains rotation (sync-v1 §3.5), a port of the web's `rotateOnce` (`link.ts:452`):

- Due when the space says `rotationDue` (after a removal, a sign-out, "sign out everywhere", the 90-day sweep), in any space it is a
  member of (in a plain link it finishes what the phone would; `409 epoch` settles a race).
- First remove every listed device it can't seal to (no label it can open, a changed key); then a new `K` for epoch + 1, sealed to
  each member's **pinned** key with the proof under the current key; every label and the config re-sealed (a config it can't open:
  the default, every kind off, fresh stamp); no inline snapshot (the space becomes `compactDue`, and this computer, which still
  holds the old key, writes the snapshot on its next run before any batch).
- In an account's space: only when this computer holds the account key of the space's current `account.keyEpoch` (the web's
  `holds`); it adds `envelopes.acct` (the new key sealed to the account, with the account's proof, `account-crypto.ts:257`) and
  `accountEpoch`. `409 account_envelope` and `409 devices_changed` read the space again. A member without that key never rotates
  (D20) and says "Sign in to your Stash on this computer to finish".
- Keys: today it keeps only this epoch and the one before (`link.rs:583`). It keeps every epoch whose data is still unread (the
  `older` envelopes of a sign-in, a log or snapshot not yet compacted), at most 32, and drops them once a snapshot under a newer
  epoch is read. The mirror's gaps (§5.4) are positions sealed under a key it never held.

### 2.6 The mirror's state

In the library file, in tables of its own (V29): the small fields (`seen`, `snapUpto`, `logBytes`, the newest config and its
`serverAt`, the HLC, the `since` joined per kind, the pending `joined` marks, the likes wait, the question and the answer with its
counts, gaps, the delete intents, the mirror ids this computer minted) as one keyed row each, and the view and the base (likes,
plays, playlists with their last 4 bases) as rows, one per record, all written in one transaction per save point. Never in the
library file's export.

Why in the library and not beside it (the web and the phone keep it apart): the owner restores library copies
(`library.before-*.db`). With the base beside the library, an older library under a newer base would diff as "every like made
since is gone" and send unlikes everywhere; inside it, a restored copy brings its own base back and only re-sends what it had
not sent. The state names its space id: a different space (a restored copy from another account, a new sign-in) starts over with a
first merge. Sign out (or a "signed out on another device") deletes the state and clears `mirror_id`, as the phone's
`MirrorLibrary.forget()` does; signing in again is a first merge like any device's (playlists with one name then stay two, the
contract's rule).

## 3. Accounts behaviour

Port of the web's `AccountService` (`src/lib/sync/account.ts`) with the phone's fixes; the server's answers are the README's.

### 3.1 Create (4 steps)

Name (`^[a-z0-9_]{3,24}$`, lower-cased as typed; reserved names answered `taken` before asking) → password (10 characters or more,
not the name, not on the common list; the list and rules are the web's `password-rules.ts`, checked in the core and hinted in the
window, both copies pinned to the same SHA-256) → the listening choice (two equal buttons, nothing selected, the web's wording and
its `RECORD_WORDING = '2026-11-28'`, since the text is the same) → the account is created now (`POST /v1/account`, the choice in
`record`, no recovery code) → the recovery code (made in the core; Save as a file through the core's save dialog, `rfd`, as other
saves do; Copy and Print in the window as the web's `recovery-out.ts` does; "I've saved it" registers it with
`PUT /v1/account/recovery`; Skip warns first and registers none) → "You're in".

- Not linked: mint `s_` + 16 bytes and `K` at epoch 1, seal this computer's label and the account's envelope, `space.create` with
  `device.type = "desktop"`. Linked: `space: { id }` with the current key sealed to the account (settle a due rotation or a missed
  epoch first); `409 has_account`: "This computer is linked to devices that already have an account. Sign in to it instead."
- **A taken name** (D19) goes back to the name step, "That name is taken. Try another.", keeping the password, its Argon2id result
  and the choice (the web's `draft`, `account.ts:532`).
- **A lost answer** (no answer, a 5xx): the same request goes again and is answered as the first time; `taken` right after a lost
  try says "That name is taken. If you just made this account, sign in with it." with a way to sign in (`TAKEN_MAYBE_MINE`).
- Leaving the flow wipes the draft (password, keys, the new private key).

### 3.2 Sign in

`start` → derive (Argon2id with whatever parameters the account has, inside the server's bounds; anything outside refused) →
`login` with `device: { id, type: "desktop", pub, tokenHash }` → open the vault (`pw`, or `rc` with the code) → its public half
must equal the answered `pub` → open the envelope and check its proof (refused otherwise) → open each of `older` → join with the
ticket and this computer's label → **store the space and the account together in one write** (with `keyEpoch`, `pwChangedAt`,
`record`, `recovery`, and `mustSetPassword` after a code sign-in) → only then leave the old link → the first merge.

- `envelope` / `ticket` null: "Your Stash is being signed out on another device. Try again in a minute."
- `409 epoch` at the join: sign in again (at most 3 tries, one Argon2id run). `409 member`: already in that space (added by a code
  before): take the account key, no join.
- **A lost join answer** makes no ghost device: the device is stored before any request names it, so the retry is `member` and
  adopted.
- **D17**: when this computer is linked the old way to a space with no account, the flow first shows "This computer is linked.
  Signing in moves this computer to your account's devices. Its link with ‹phone› ends. Nothing is deleted from this computer."
  (the phone's wording, `feature/settings/src/main/res/values/strings.xml:1637-1638`). The old link is left (`DELETE /spaces/{old}/devices/me`) only after the new
  space and account are stored, as `join` does today (`link.rs:548`). A computer added by a code into an account's space is not
  "linked the old way": no confirm.
- **Recovery code**: then "Make a new password" is required before anything else, and that requirement is stored with the sign-in.
- Errors: one message for a wrong name or password ("That name and password don't match."); `429 wait` says how long; `409 full`
  says "Your account already has 7 browsers and computers. Sign one out first, then sign in here." (D12).

### 3.3 Your Stash, signed in

The PC mockup, as the web built it (`YourStash.svelte`), in the desktop's words:

- **Who**: the ring of covers, the Stash name (the one place it shows), "N devices · all in sync" from the mirror, and "Sign out of
  this computer".
- **Devices** (the link's device view with `lastSeenAt`): each other device with "Sign out" (remove, then rotate if this computer
  holds the account key; otherwise "Another device finishes signing it out"); this computer's row with "This computer" and
  **Rename** (its label re-sealed, `PUT /spaces/{sid}/devices/me/label`; the default name stays "Stash on ‹COMPUTERNAME›",
  `link.rs:207`); "Add a device: Sign in there with your Stash name and password. Up to 3 phones and 7 browsers or computers." **No
  "Show a code"**, though the mockup draws one: a signed-in computer that showed a code would leave its account's space for
  whatever phone scanned it (D16, and the web's same deviation in its NOTES.md).
- **Your listening**: "Share my listening", `PUT /v1/account/record` (stored only; the service is A3). "Export my listening" and
  "Delete what Stash has" are left out until A3, as on the web.
- **Signing in**: Change password (no old one needed: this computer holds the account key; the same salt; `m` and `t` the account's
  or today's defaults, whichever is larger); Recovery code ("New code": shown, registered only on "I've saved it"); Sign out
  everywhere (asks for a new password; a new key pair, new salt, new password vault, `POST /v1/account/reset` without a recovery
  code, then the rotation; afterwards the account has no code and a new one is offered as at sign-up).
- **Delete account** (the password's proof): the account and its online copy go; this computer's library stays.
- The line: "Signing out never deletes anything from this computer. An account nobody opens for 4 months is deleted. Yours is kept
  until ‹expiresAt› at least, and every visit moves that on."
- **"Password changed on another device"** once, when the space's or the account's `pwChangedAt` moves past the stored one, never
  for this computer's own change. `pwChangedAt` 0 means never changed.

Signed out: the invitation ("Your music. Every device." with Create your Stash / I have an account, "Optional. Stash works the same
without one.") and, under "Without an account", today's Link your phone card.

### 3.4 The fixes found the hard way on the web and the phone (each gets a test)

1. **A lost "sign out everywhere" answer**: the new key pair is stored with the account (pending) **before** the reset is sent;
   every retry sends that same pair; it becomes the account's key on the answer, or when the **space** names `keyEpoch` + 1 (the
   web's `reconciled`, `account.ts:246`, and `settlePending` :960: unsure / drop / keep). The account's own `keyEpoch` is not
   enough (a half-done reset leaves the account ahead of the space).
2. **A stale record seals nothing**: before sealing a vault (new password, new code), ask `GET /v1/account` which key the account is
   on, in the same step of the lock as the seal and the request (`current`, `account.ts:428`); on another key with no pending one
   the record is stale and Your Stash offers "Sign in"; with a pending one: "Your last 'Sign out everywhere' didn't finish. Do it
   again first."
3. `pwChangedAt` starts at 0, never changed; this computer's own change (or a reset whose answer named no time) is adopted without
   the note.
4. **This computer's own sign-out, delete and sign out everywhere never say "Signed out on another device"** (the phone's
   `endingOwnLink`). A `401 revoked` it did not cause says it once and clears the account.
5. A taken name returns to the name step with the password and the choice kept (D19).
6. A lost join answer: no ghost device (above). A lost create answer: the same request (above).
7. Once the server said yes, the core finishes storing whatever the window does (the request runs to its end in the core).
8. Deletes in an account's space say "every device" and go through the mirror (§2.4).

### 3.5 An existing old-style link (D17)

Linked to a phone with no account: Create keeps the link and makes its space the account's (spec §4.5; the phone is then a member
without the account key until it signs in, D20); Sign in ends the link after the confirm (§3.2). Signed in: Settings › Your phone
shows no QR code; it lists the account's phones that can play here and says "To use a phone as the remote, sign in to your Stash
on it." Added by a phone's code into an account's space (not signed in here): it mirrors, can't change the password or rotate, and
Your Stash offers "Sign in to your Stash on this computer to finish", the name filled in from the space's `account.name` (as the
web fills it in for a stale record).

### 3.6 Limits

3 phones and 7 browsers or computers (`409 full` at the join, the message above). The guessing limits are the server's
(`429 wait` with `retryAfter`, `429 rate_limited`), said as the web says them (`account.ts:126` `mapped`).

### 3.7 The live features in an account's space

- **The remote** (`stashd/src/remote.rs`) is the space's live socket, account or not: it reconnects when the space changes (the
  link's `changed` counter), takes commands from every phone its roster verified (`open_cmd` :315; command numbers are already per
  phone, :330), and walks keys on `epoch` frames (:301). Nothing to change beyond a rotation it can now see the computer make.
- **Handoff**: the desktop publishes no handoff slots today and A4 adds none.
- **Phone sends**: the desktop's are USB transfers (`phone_transfer.rs`), not the space's inbox: unaffected.
- **Sessions** are their own service: unaffected.

### 3.8 At rest on Windows

Today `phone-link.json` beside the library holds the device token, its P-256 secret and the space keys in plain JSON
(`link.rs:42`, `:121`, `:224`). With an account it would also hold the account's private key, which can set a new password and
sign every other device out. So: the whole `Kept` (device, space, account, a pending key) is one JSON document sealed with DPAPI
(`CryptProtectData`, current user, with Stash's own entropy; the `windows` crate stash-core already uses, plus its feature
`Win32_Security_Cryptography`, so `secrets.rs` may sit in stash-core beside `link/`) into
`stash-sync.dat` beside the library, written as today (`.part`, then rename), so "the space and the account together" is one
write. On the first start of an A4 build, an existing `phone-link.json` is read once, sealed into the new file, and deleted only
after the sealed write succeeded. A sealed file Windows can't open (another user, a copied disk, an administrator's password reset)
means "not linked, not signed in": the library is untouched and signing in again brings everything back. Other systems: the same
file unsealed, readable by its owner only.

DPAPI keeps the keys from other Windows users and from a copied disk, not from a program running as the listener, which can call the
core's local API as the window does (`serve.rs` checks the Host and a page's origin, not the caller). That is the web's position
too (a script on the page can do what the page can).

### 3.9 Switches and modes

- **Build switch** `STASH_ACCOUNTS=1`, read with `option_env!` at build (as `STASH_HOME_RELAY`, `away.rs:87`), or from the
  environment at run (tests, local runs). Off: no `/api/account` route answers but `GET /api/account` with `{ available: false }`,
  the window shows no Your Stash and no pill, no mirror thread starts, and a space with an account is treated as today (remote only).
- **Local mode** (`ui.local`, core offline): Your Stash and the pill are hidden as Your phone is (`settings/+page.svelte:50`), the
  mirror doesn't run; the account stays stored and resumes in "everything" mode.
- **Offline**: account actions answer "Stash is set to work offline. Signing in needs the internet."

## 4. The UI port

No new mockups; Stash's design system (the desktop's tokens in `apps/desktop/ui/src/lib/styles/`).

| Web (stash-player `5016069`) | Desktop | What changes |
|---|---|---|
| `src/lib/account/AccountFlow.svelte` | `src/lib/account/AccountFlow.svelte` | Calls a thin `account-client.ts` (the core's routes) with the web service's method names (`create`, `signIn`, `makeRecoveryCode`, `saveRecovery`, `setPassword`, `discardDraft`, `view`), so the steps change little. `firstSync` asks the core (`POST /api/mirror/sync`, then `GET /api/mirror` for the question); the likes answer goes to `POST /api/mirror/answer`. Words: "this computer" for "this browser", the PC mockup's copy (`PcFull.dc.html`). The D17 confirm before sign-in. Narrow windows keep the web's phone-width layout. |
| `src/lib/account/AccountPill.svelte` | same, in `src/lib/ui/Header.svelte` (beside the search, `:37`) | Opens the flow or Settings › Your Stash. |
| `src/lib/account/covers.ts` | same | Reads the desktop's `L.likes`, `L.history`, `L.playlists` (`src/lib/ui/state.svelte.ts:39-42`, the same shapes). |
| `src/lib/account/recovery-out.ts` | same, minus the file | Copy and Print as on the web; Save asks the core (`POST /api/account/recovery/file`, a save dialog). |
| `src/routes/settings/YourStash.svelte` | `src/routes/settings/YourStash.svelte` | Reads `GET /api/account` and the link's view; Rename this computer; no "Show a code"; no "Between your devices" group (the remote needs no switch on the PC). |
| `src/routes/settings/+page.svelte` (Your Stash first) | `src/routes/settings/+page.svelte` (`CATS` :31) | A `stash` category first (the ring when signed in, `person` when not), shown only when accounts are available and not in local mode. |
| `src/lib/sync/account-crypto.ts` :43-150 (names, the code's groups and reading) and `password-rules.ts` | `src/lib/account/names.ts`, `password-rules.ts` | Pure text helpers for the fields' hints; no crypto in the window. |
| `src/routes/settings/YourPhone.svelte` | `src/lib/desktop/YourPhone.svelte` | Signed in: no code, the account's phones, "sign in on your phone". |
| `ui/playlist-removal.ts` wording | the desktop's playlist delete and Unfollow | "… on every device signed in to your Stash" in an account's space; "still catching up". |
| History rows | `src/lib/desktop` history list | A play from another device says "on ‹device›". |

The window calls (all on the core's local API; JSON errors `{ code, message, retryAfter?, maybeMine? }` with the web's messages):
`GET /api/account`; `POST /api/account/create {name, password, share}`; `POST /api/account/discard`;
`POST /api/account/recovery/new` → `{code}`; `POST /api/account/recovery/save`; `POST /api/account/recovery/file`;
`POST /api/account/signin {name, password} | {name, code}`; `POST /api/account/password {password}`;
`POST /api/account/record {on}`; `POST /api/account/everywhere {password}` → `{hadCode}`; `POST /api/account/delete {password}`;
`POST /api/account/signout`; `POST /api/account/refresh`; `POST /api/account/password-changed/seen`;
`POST /api/link/rename {name}`; `POST /api/link/remove {id}`; `GET /api/mirror`; `POST /api/mirror/sync`;
`POST /api/mirror/answer {choice, since, here, there, both}`; `GET /api/mirror/removal/{playlist}`.

## 5. Tests and proof

**Rust, in CI** (`cargo test`):
- `stash-core/tests/`: the vector files of §2.3, each pinned by SHA-256; Argon2id against RFC 9106 §5.3; the account key's PKCS#8
  from the vectors' scalar equals the vectors' `pkcs8` byte for byte (WebCrypto's shape: the public key in, no parameters), so
  other clients read the desktop's vaults; forged envelopes refused (wrong proof, unsorted members, wrong epoch); the password
  list's SHA-256 equals the window's copy.
- The library adapter on a scratch library: V29 on a copy of a real-shaped library, a like / unlike / play / playlist edit / delete
  intent round-trip, mirrored plays in History and out of statistics, smart playlists and `source_list` playlists never offered.
- `stashd/tests/account.rs` and `mirror.rs` against a **stand-in sync service in Rust** (as `tests/sessions.rs` uses a stand-in
  share service), ported from the web's `fake-sync-server.ts` (583 lines: every space and account route, the guessing limit, `acct`
  in `rotate`, a lost answer, a half-done reset): every flow of §3 and every fix of §3.4; two cores mirroring likes, plays and
  playlists through it; a rotation by the computer and the snapshot after it; gaps; the first-merge question and its three answers.
- Argon2id needs `opt-level = 3` for `argon2` and `blake2` in the dev profile (as `rquickjs-sys` has, `Cargo.toml:13`), or the
  debug tests take minutes.

**Against the real Worker, locally** (MP3APK `infra/sync-worker`, never the deployed one):
`npx wrangler dev --ip 127.0.0.1 --port 8796 --var PLAYER_KEY:dev-key --var ACCOUNT_SALT_KEY:dev-salt-key --persist-to <scratch>`.
`ACCOUNT_RL` allows 20 account calls a minute and 10 sign-ups a day per network: a fresh `--persist-to` per session.
- A **test core**, never the owner's: `STASH_ACCOUNTS=1 STASH_SYNC_URL=http://127.0.0.1:8796 STASH_NO_PHONE=1 stashd serve --db
  <scratch>/library.db --port <free> --ui apps/desktop/ui/build`, its library a scratch one (or a copy with add-on, cloud and
  scrobble rows deleted) whose `downloads.folder` setting points at a scratch folder **before** the first start (the default is
  the listener's Music folder, `saving.rs:315`), so mirrored likes can never fetch into the owner's folders and no phone's songs are
  taken. Its sealed file and mirror state live beside the scratch library, apart from the owner's.
- `PLAYER_KEY=dev-key node scripts/account-peer.mjs http://127.0.0.1:8796` first (the server is sound), then an e2e script in the
  desktop repo modelled on the web's `e2e/accounts-reference.e2e.mjs` (`REF=<…/sync-worker/scripts/account-crypto.mjs>`): the
  reference creates an account and writes a batch, the test core signs in and holds it; the test core creates one and writes a
  like, the reference signs in, opens the desktop's vault and envelope and reads the batch. Both ways prove the crypto and the wire
  against the reference.
- Screens: every state captured at 1280×800 and at the narrow width (as the web's `tests/ui/capture-accounts.mjs`), looked at
  before the owner sees them.

**The three-way proof** (A4's proof): against that local Worker, the test core, the web player (`VITE_STASH_LINK=1
VITE_STASH_ACCOUNT=1 SYNC_API_URL=http://127.0.0.1:8796 SYNC_PLAYER_KEY=dev-key SYNC_ACCOUNTS=1 npx vite dev`, NOTES.md
"Run it locally") and the Android debug app on the **Pixel 5 test rig** (192.168.137.230:5555, always `adb -s`, never locked;
built from origin/master (never a lower Room version over the rig's data) with `STASH_SYNC_BASE_URL=http://127.0.0.1:8796`,
`assembleDebug` + `adb -s … install`, never `installDebug`;
`adb -s … reverse tcp:8796 tcp:8796`; never the owner's phone). Shown: an account made on the computer is signed into from the web
and the phone; one made on the phone is signed into from the computer (with likes on both sides: the question, Combine); a like
on each device reaches the other two, an unlike too; a playlist made on the computer is edited on the phone and the edit comes
back; a playlist deleted on the web goes from the computer; a play on the computer shows in the others' history and not in their
statistics; the computer signs out the web, rotates, and the phone still reads; "sign out everywhere" on the computer, the others
signed out, a new sign-in works; delete account. Plus: the phone remote still controls the test core in the account's space.

The owner's own PC is touched only on their go, after this proof, with a safety copy of the library first.

## 6. Order of work

Branch `feat/accounts-desktop` on stash-desktop, cut from main **after** the open stack lands (question 1). Each step is one
reviewable commit series, pushed as it goes (WIP to `wip/<branch>` while CI runs).

| # | Step | What it proves |
|---|---|---|
| 1 | Copy the vector files (§2.3) with their pins; run identity and clock vectors; fix `fold`; add the §2.2 helpers; V29's `words_key` recompute | the desktop keys songs exactly as the web and the phone |
| 2 | `link/account.rs`, `link/passwords.rs`: Argon2id, HKDF, the code, vaults, PKCS#8, the account proof, account envelopes | every account and account-envelope vector byte for byte; RFC 9106 |
| 3 | The Rust stand-in sync service (the space routes first); `seal_key_envelope` + rotation in `stashd/src/link.rs` (remove the unsealable, labels, config, `acct` + `accountEpoch`), keys per epoch, sign out another device, rename; `call` with headers, `retryAfter` and clock samples as the `Transport` trait | the crypto vectors' writer case; on the stand-in, every member opens the computer's rotation and a removed one can't; the remote survives a rotation |
| 4 | `secrets.rs` (DPAPI), `Kept` with the account, the one-time move of `phone-link.json` | an existing link survives the move; an unreadable file is "signed out", library intact |
| 5 | The stand-in learns the account routes; `stashd/src/account.rs` and `/api/account/*` | every §3 flow and §3.4 fix against the stand-in; the reference e2e both ways on the local Worker for the account itself (sign-up, sign-in, vaults, the account's envelope, labels, a rotation with `acct`); its mirror half waits for step 8 |
| 6 | `link/mirror/` rules: clock, song, wire, view, merge, first | merge, mirror and clock vectors |
| 7 | V29 (`mirror_plays`, `playlists.mirror_id`, the state tables), `MirrorLibrary` over `Library`, History | the adapter tests; nothing outside the mirror sees a mirrored play |
| 8 | `engine.rs`, `stashd/src/mirror.rs` (thread, schedule, `/api/mirror/*`), account-space settings, the delete paths (window, Unfollow, Subsonic) | two cores mirror through the stand-in; the computer mirrors with the reference and with the web player on the local Worker |
| 9 | The UI port (§4) | the captured screens; every flow by hand in the window on the test core |
| 10 | The three-way proof (§5); an independent review of the crypto, the rotation and the mirror (as A2 had, its findings fixed with tests); the README's line "nothing of the web player's accounts, sync or sharing is here" (`README.md:47`) rewritten; the release switch documented | A4's proof |

Steps 2, 6 and 7 are independent of each other once step 1 is in (and can go to separate builders); 5 needs 2 to 4; 8 needs 5 to 7;
9 can start against step 5's routes, with the mirror's routes stubbed until 8.

**The open desktop stack** (`#19` fix/phone-no-pauses → `#20` feat/phone-choose → `#21` feat/bring-in, unmerged, +6,695/-341 in
the crates). Where A4 meets it: `import/mod.rs` (`same_song`, `adopt_songs`: the mirror's song finding, which #21 changes: "a song
is found as its file here before a file gone missing"), `lists.rs` and `library.rs` (#20 adds `busy()` and writers that wait for
another writer: the mirror's writes should use them), `import/web_library.rs` (the Song reader the mirror reuses),
`stashd/src/serve.rs` (`State`, the spawn list, the route list), `apps/desktop/ui/src/routes/+layout.svelte` (where the flow is
mounted), `stash-core/src/lib.rs`, `Cargo.lock`. No schema change in the stack (still 28), so V29 is free. A4 keeps its own code in
new files to keep the overlap to a few lines.

## 7. Risks

- **The mirror engine is the largest piece** (the web's is about 2,300 lines across six files, the phone's engine alone 1,383), and
  its subtle rules (gaps, `since`, tombstones, past bases, lost answers) are where both earlier clients needed review rounds.
  Mitigation: the rules as pure ports under the vector files, the engine over traits, the stand-in service, an independent review.
- **The owner's real library** (3,400 likes): the first sign-in there sends everything to the account (Combine), and a mistake in
  the diff could send unlikes. Only after the three-way proof, on their go, with a safety copy; the state-in-the-library choice
  (§2.6) is there so a restored copy can't do this.
- **Described rows**: a phone's likes and playlists arrive as described songs (a few thousand rows on a first sign-in), as an
  import makes them today; the adapter writes them in batches inside one transaction per apply.
- **The computer now rotates.** A wrong envelope locks a device out of the space (it must link or sign in again). Pinned by the
  crypto vectors' writer case and proven on the local Worker with a phone and a browser present before anything else depends on it.
- **DPAPI**: a sealed file that Windows can no longer open signs the computer out (recoverable by signing in; the library stays). A
  program running as the listener can still do what the window does (§3.8).
- **Identity**: any drift between the three clients duplicates songs and likes across devices; the vectors are the guard, and
  `clean_text` must clean a wire Song exactly as the web's reader does before anything is keyed.
- **The play rule** still differs on the desktop (240 s when the length is unknown, wall-clock time, repeat-one counted once; spec
  §6.4): its plays mirror as it counts them until A3 brings one rule to all three.
- **Server limits in tests**: `ACCOUNT_RL` and the 10 sign-ups a day (a fresh `--persist-to`); 3,000 writes a day per device (a run
  pushes at most one batch, so a 5-minute schedule is far under it).
- **The open stack** conflicts (§6) if A4 starts before it lands.

## 8. Questions for the owner

**Answered 2026-11-29**, each as recommended: (1) merge the stack first: done, stash-desktop main `0dbf6a4` (#19), `658bb48`
(#20), `f7bc010` (#21), so `feat/accounts-desktop` is cut from `f7bc010` or later; (2) no Windows Hello prompt in A4; (3) smart
playlists and followed YouTube lists stay on the computer in A4.

1. **Should the open desktop stack (#19 → #20 → #21, "Bring in your music") be merged before A4 starts**, so A4 is cut from a main
   that has it? Recommendation: yes. It is what your PC app runs, and A4 builds on the same song-finding and library code it
   changes; starting first means rebasing the mirror's library code over it.
2. **Should the PC ask for Windows Hello (or your Windows password) before "Set a new password" and "Sign out everywhere"**, as the
   phone asks for its screen lock? Recommendation: not in A4. The web doesn't, and any program running as you can reach the core's
   local API anyway, so it would guard only the window. Worth doing later together with a key for the local API.
3. **Smart playlists and the YouTube lists the computer follows stay on this computer** (they are rules or a service's list, not
   songs you placed). Should smart playlists later appear on your other devices as fixed lists? Recommendation: keep them local in
   A4. The sync format has no way to say "only the computer edits this one", so an edit on the phone would be undone by the rules;
   followed YouTube lists come with A5 (service playlists matched by their id).

## Not in A4

The listening record service, its outboxes, export and delete, and one play rule on all three (A3); settings, the Community key
and supporter status syncing, and service playlists matched by id (A5); handoff on the desktop; a phone added by a code from a
signed-in computer (D16); deploying anything; rebuilding the owner's PC app.
