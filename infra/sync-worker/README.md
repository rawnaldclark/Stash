# stash-sync

Links Stash for Android with Stash on the web: QR pairing, the mirror log and snapshot, the handoff slots (`now`, `queue`), the shared mirror config and one-off sends. Spec: `docs/superpowers/specs/2026-10-10-link-sync-handoff-design.md` (§5 crypto and pairing, §6 this Worker). Everything a device stores here is end-to-end encrypted; the Worker sees sizes, times and random device ids, and keeps no IP addresses. For a listener who makes an optional Stash account it also holds a name, two hashes and sealed keys, none of which opens anything ("Accounts", below).

- Host: `https://sync.stashfm.app` only (custom domain on the stashfm.app zone, main account; `workers_dev = false`).
- Callers: the phone directly; the browser **only** through the player Worker (`play.stashfm.app/api/sync/*`, `player/worker/sync.ts`), which adds `X-Stash-Player-Key` (secret `PLAYER_KEY`), `X-Stash-Client-IP` and `X-Stash-Session` (a hash of the signed-in session). Routes marked *player* refuse anything else, so a pairing code can only be opened from a signed-in player session.
- Durable Objects (SQLite, migration `v1`): `SyncSpace` (`idFromName(spaceId)`, binding `SPACES`), `PairSlot` (`idFromName(pairId)`, binding `PAIRS`) and `Quota` (`idFromName("s:" + session hash)` or `"ip:" + address`, binding `QUOTAS`: what a ratelimits binding can't count). They are thin shells: the logic is pure, in `src/space.js`, `src/pair.js` and `src/quota.js`, with an injectable clock. Token hashes are compared with `crypto.subtle.timingSafeEqual`; pair ids are 16 bytes from `crypto.getRandomValues` (the Worker mints no other ids). The Worker calls them through their `fetch` handler (`rpc()` in `src/http.js`), not native RPC, so the classes stay plain and `node --test` can load them. Optional accounts add `Account` (`idFromName(Stash name)`, binding `ACCOUNTS`, migration `v2`; logic in `src/account.js`): see "Accounts" below.
- Every answer is `Cache-Control: no-store`, JSON, with `X-Stash-Server-Time` (ms). Every id is in the path; a request with a query string is refused (the zone's cache ignores query strings). No Cache API anywhere.
- Errors: `{ "error": { "code", "message" } }`. Codes: `bad_request` 400 · `unauthorized` 401 (no or malformed device header) · `revoked` 401 (not in this space, whether or not the space exists: delete local sync state) · `forbidden` 403 (also a browser's token without the player) · `not_found` 404 · `no_key` 404 · `expired` 410 · `used` / `pending` / `exists` / `member` / `full` / `epoch` / `no_reply` / `devices_changed` / `rotation_due` / `compact` / `stale` / `snapshot` / `inbox_full` 409 · `changed` 412 · `too_large` / `space_full` 413 · `rate_limited` / `daily_limit` 429 (with `Retry-After`) · `unavailable` 503.

## Wire shapes (what the server checks)

| Thing | Shape |
|---|---|
| Device id, send id | 8–64 base64url characters (`d_8f3k2m9q…`) |
| Space id | `s_` + 16 random bytes in strict base64url, minted by the phone (checked exactly at creation; routes accept 22–64 characters) |
| Pair id | 22 base64url characters, minted by the server |
| Device token | 32 random bytes, base64url (43 characters); sent as `Authorization: Stash-Device <deviceId>:<token>` |
| `tokenHash` | base64url(SHA-256(the token's 32 bytes)), 43 characters (sync-v1); the only thing stored; compared in constant time |
| `pub`, `phonePub` | P-256 public key, uncompressed (65 bytes, 0x04 first), base64url (87 characters) |
| Box (`labelCt`, pairing `ct`) | sync-v1 envelope `{ e, n, c }`: epoch (0 for pairing messages), 12-byte nonce (16 chars), ciphertext+tag (≥ 22 chars), base64url |
| Key envelope (`rotate`) | `{ e, n, c, p }`: `e` = the new epoch, `p` the sender's ephemeral P-256 key |
| Envelope (`env`) | `{ e, n, c }` whose `e` must equal the space's current epoch (else `409 epoch`) |

Unknown fields are dropped; every stored value is rebuilt from the fields above. The formats are `player/docs/sync-v1.md`'s (crypto vectors in `player/src/lib/sync/fixtures/crypto-vectors.json`; the token-hash vector is tested here).

## Routes

`*player*` = only with a valid `X-Stash-Player-Key`. *member* = `Authorization: Stash-Device …` of a device in the space.

| Method and path | Who | Body → answer |
|---|---|---|
| `POST /v1/pair` | player | `{ device: { id, tokenHash, pub, labelCt } }` → 201 `{ pairId, expiresAt }` (3 minutes) |
| `POST /v1/desktop/pair` | anyone (Stash on a computer) | the same, for a device of type `desktop`; codes counted per IP (6 per 10 minutes) and so are the spaces made from them. The desktop then makes the browser's two calls below itself, with its token. |
| `GET /v1/pair/{pairId}` | player + browser's token (a desktop's code: the desktop's token, directly) | long-poll ≤ 25 s: 200 `{ phonePub, ct }`, 204 pending, 410 `expired` |
| `GET /v1/pair/{pairId}/label` | phone | 200 `{ labelCt, expiresAt, browser: { id, pub } }`; 409 `used`; 410 `expired` |
| `POST /v1/pair/{pairId}/answer` | phone | `{ phonePub, ct, device: { id, tokenHash, pub, labelCt } }` → 201; second answer 409 `used` |
| `POST /v1/pair/{pairId}/reply` | player + browser's token (a desktop's code: the desktop's token, directly) | `{ ct }` → 201 (the browser holds the space, §5.1 step 4; sync-v1 sends it after the browser added the phone) |
| `GET /v1/pair/{pairId}/reply` | phone's token | long-poll ≤ 25 s: 200 `{ ct }`, 204 pending |
| `POST /v1/spaces` | the phone that answered, after the browser's reply (`409 no_reply` before it, the code untouched) | `{ pairId, spaceId, labels: { <phoneId>: labelCt, <browserId>: labelCt } }` (exactly those two, sealed under the new data key at epoch 1; they replace the pairing-time labels) → 201 `{ spaceId, epoch: 1 }`; both devices come from the slot; the code is burned only once the space exists (`409 exists`, `429` or an error give it back) |
| `GET /v1/spaces/{sid}` | member | `{ spaceId, me, epoch, rotationDue, compactDue, head, snapshot: { uptoSeq, parts, epoch } \| null, devices: [{ id, type, pub, labelCt, addedAt, lastSeenAt }], serverTime }` |
| `DELETE /v1/spaces/{sid}` | member | unlink everything → 204 (all storage and the alarm deleted) |
| `POST /v1/spaces/{sid}/devices` | member (sponsor; a phone sponsor only after the browser's reply, `409 no_reply` before it) | `{ pairId, epoch, envelope?, labelCt }` (`labelCt`: the newcomer's label under the current data key, replacing its pairing-time one) → 201 `{ device, type, epoch }`; adds the *other* device of that code (the browser if the caller answered it, the phone if the caller is its browser). `epoch` = the key epoch the newcomer was given; if the space rotated since, `envelope` (its key envelope for the current epoch) is required, else `409 epoch` `{ error, epoch }` before the code is used. A rotation during the join releases the code and answers the same `409 epoch` (the newcomer never got the new key, so it isn't added). 1 phone + 4 browsers, checked before the code is burned |
| `PUT /v1/spaces/{sid}/devices/me/label` | member | `{ labelCt }` → 204 |
| `DELETE /v1/spaces/{sid}/devices/{did\|me}` | member | → 204; cut off at once (token row, envelopes, slots, sends); `rotationDue` set; last device out deletes the space |
| `GET /v1/spaces/{sid}/key/{epoch}` | member | `{ epoch, ct }` the caller's key envelope; 404 `no_key`. Envelopes are kept for every epoch the device hasn't fetched (at most the last 32), so a device several rotations behind walks them in order; fetching one drops that device's older ones, except epochs that still seal live data (an old-key log or snapshot not yet compacted) |
| `POST /v1/spaces/{sid}/rotate` | member | `{ epoch: current+1, envelopes: { deviceId: key envelope } (every device, no other), config?: env, labels?: { deviceId: box }, snapshot?: { uptoSeq: head, parts: [env] } }` → `{ epoch }`; another device set → `409 devices_changed` `{ error, epoch, devices: [{ id, type, pub }] }` (retry); without the snapshot inline, `compactDue` until one lands |
| `GET /v1/spaces/{sid}/log/after/{seq}` | member | `{ entries: [{ seq, device, serverAt, env }], head, more }` (≤ 200 entries or 4 MiB); 409 `snapshot` when `seq` is older than the snapshot |
| `POST /v1/spaces/{sid}/log` | member | `{ env }` → 201 `{ seq, serverAt }`; 409 `compact` past 2,000 batches or while `compactDue` |
| `PUT /v1/spaces/{sid}/snapshot/{uptoSeq}/{part}/{count}` | member | `{ env }` → `{ complete }`; the last part swaps snapshots, deletes log rows ≤ `uptoSeq` and clears `compactDue` (while it is set, `uptoSeq` must be the head) |
| `GET /v1/spaces/{sid}/snapshot/{part}` | member | `{ uptoSeq, part, count, epoch, env }` |
| `GET /v1/spaces/{sid}/slots/config` | member | `{ device, serverAt, env }`, 204 when none |
| `PUT /v1/spaces/{sid}/slots/config` | member | `{ env }` + `If-Match: <serverAt read>` (none or `0` = there was none) → `{ serverAt }`; 412 `changed` with `X-Stash-Config-At` |
| `GET /v1/spaces/{sid}/slots/now` | member | `{ slots: [{ device, serverAt, env }] (newest first), serverTime }` |
| `PUT /v1/spaces/{sid}/slots/now` · `…/slots/queue` | member | `{ env }` → `{ serverAt }` (the caller's own slot; `serverAt` strictly increases) |
| `GET /v1/spaces/{sid}/slots/queue/{did}` | member | `{ device, serverAt, env }` |
| `PUT /v1/spaces/{sid}/inbox/{to}/{sendId}/{part}/{count}` | member | `{ env }` → `{ complete }` |
| `GET /v1/spaces/{sid}/inbox` | member | `{ sends: [{ sendId, from, count, bytes, serverAt }] }` (complete sends to the caller) |
| `GET /v1/spaces/{sid}/inbox/{sendId}/{part}` | receiver | `{ sendId, part, count, from, serverAt, env }` |
| `DELETE /v1/spaces/{sid}/inbox/{sendId}` | receiver or sender | → 204 |
| `GET /v1/spaces/{sid}/covers` | member | `{ covers: [{ cid, size, uploadedAt }] (oldest first), count, bytes, serverTime }`: every playlist cover stored (sync-v1 §12 "Playlist covers"); for totals and a later full sweep: clients today delete only the covers they learn are dead (sync-v1 §12.6) |
| `PUT /v1/spaces/{sid}/covers/{cid}` | member | `{ env }` (a sealed cover: epoch **0**, no `p`, ≤ 512 KiB body) → 201 `{ cid, size, uploadedAt }`; the same envelope again → 200, the same answer (a retried upload); another under a taken id → 409 `exists`; past 300 covers or 24 MiB of covers → 413 `covers_full`. `cid` on every cover route: exactly `c_` + 16 bytes in strict base64url (22 characters, the last one of `A Q g w`; sync-v1 §12.1), else 404. A PUT that stores nothing (refused, or the same envelope again) gives back its daily write and counts as a read |
| `GET /v1/spaces/{sid}/covers/{cid}` | member | `{ cid, uploadedAt, env }`; 404 `not_found` |
| `DELETE /v1/spaces/{sid}/covers/{cid}` | member (any) | → 204, also when it wasn't there |
| `GET /v1/spaces/{sid}/ws` | member, by its first frame | WebSocket (`Upgrade: websocket`, else 426) for live control (spec §6.7, sync-v1 §5.7); see "Live control" below. Counts against `API_RL` at the upgrade |

## Live control (spec §6.7)

`GET /v1/spaces/{sid}/ws` opens one WebSocket on the space's object (`src/live.js`, the Hibernation API: idle sockets cost no
duration, and `ping` is answered `pong` by the runtime without waking the object). The phone connects directly; a browser only
through the player (`/api/sync/spaces/{sid}/ws`), whose key marks the socket as the player's. Frames are JSON text; the server reads
only `t` and `to` and checks each `env` like a slot write (shape, ≤ 16 KiB, the current epoch, refused while `rotationDue`). It never
opens or stores an envelope.

| Frame | Direction | |
|---|---|---|
| `{ t: "hello", device, token }` | client → server, first | Checked like a member call (token in constant time, a browser only through the player, the 90-day idle rule, one read). Bad → close `4401 revoked`, `4403 forbidden`, `4429` (daily reads). The first frame must be a well-formed hello within 10 s: anything else (junk, another frame, a late hello) closes `4401` (a socket that never authenticates wakes the object at most once). On a space that doesn't exist, the first frame closes it `4401`, as a revoked device's hello is answered (a socket that never speaks there is closed by the next upgrade's sweep). A second socket of the same device closes the first with `4409 replaced`, and the others hear `peer` on again |
| `{ t: "ready", me, epoch, peers: [{ device, type }] }` | server → client | After a good hello: the devices with a socket open now |
| `{ t: "peer", device, type, on }` | server → others | A device's socket opened (or replaced an older one) or closed |
| `{ t: "state", env }` → `{ t: "state", from, env }` | browser or desktop → the phones' sockets | sync-v1 `stash-remote-state`; from a phone: `bad_request` |
| `{ t: "cmd", to, env }` → `{ t: "cmd", from, env }` | phone → `to`'s socket only (a browser or a desktop) | sync-v1 `stash-remote-cmd`; `{ t: "error", code: "offline", to }` when `to` has no socket; from a browser, or to a phone: `bad_request` |
| `{ t: "epoch", epoch }` | server → all | The key was rotated: fetch your envelope before the next frame |
| `{ t: "error", code, … }` | server → sender | `bad_request`, `epoch` (with the current `epoch`), `rotation_due`, `offline` |

Limits: 10 open sockets per space (one per device, the rest before hello); a new socket on a full space closes the oldest one still
before hello (`4408`), so sockets that never authenticate can't lock members out (`409` only when members' sockets fill it). A socket
with no hello within 10 s, or a bound one with neither a frame nor a ping for 90 s, is closed (`4408`) by the sweep, which runs on every
upgrade and from a frame at most every 10 s; more than 10 frames a second closes the socket (`1008`), a frame over 32 KiB too (`1009`). Removing a device closes its socket at once (`4401`); unlinking everything closes them all. Clients
reconnect with a backoff after a drop, never after `4401`, `4403` or `4409`.

## Limits (spec §6.4)

| Limit | Value |
|---|---|
| Devices per space | 1 phone + 4 browsers and computers (type `web` or `desktop`); an account's space: 3 phones + 7 ("Accounts") |
| Request body | 1 MiB (read as a stream and cut off at the cap) |
| `now` envelope · config · label · pairing message · key envelope | 16 KiB · 64 KiB · 1 KiB · 4 KiB · 1 KiB of ciphertext |
| Snapshot / one send | 16 parts × 1 MiB |
| Space total | 32 MiB (log, snapshot, slots, sends; a snapshot being uploaded doesn't count) → `413 space_full` |
| Playlist covers | apart from the 32 MiB: 300 covers and 24 MiB of sealed covers per space → `413 covers_full`; one upload ≤ 512 KiB (body, read as a stream and cut off) with ≤ 523,264 base64url characters of ciphertext. Kept through key changes and device removals, deleted with the space. Answers are `Cache-Control: private, no-store`. A stored upload and a delete are writes; an upload that stores nothing is a read |
| Log | 2,000 batches → `409 compact` (clients compact at 500 or 4 MiB) |
| Per device per UTC day | 3,000 writes (counted on the device's row), 20,000 reads (counted in memory: a flood brake, not an exact quota, since it starts over when the object is evicted). Per device, so one device can't spend the others' budget. **Never refused**: `GET` the space, `GET key`, removing a device, unlinking everything and rotating (they count, and have `SAFE_RL` / `OPEN_RL` instead), so a flooding device can always be seen and removed |
| Sends waiting per device | 8 (an unfinished send counts until an hour passes with no new part) |
| `PAIR_RL` (2030) | the phone's label/answer/reply calls: 10/min per IP |
| `SAFE_RL` (2031) | removing a device, unlinking everything, rotating: 10/min per presented token |
| `OPEN_RL` (2033) | opening the space and reading a key envelope: 60/min per presented token |

`SAFE_RL` and `OPEN_RL` are keyed on the SHA-256 of the token in the request, never on the device id it claims: ids are known to members, to removed devices and (the browser's) to anyone who saw the QR, so an id key would let a forger fill a real device's bucket. A forged token fills a bucket of its own and is then refused as revoked. Every other key is either the IP (`PAIR_RL`, `API_RL`, the per-IP space quota; the forwarded IP only behind a valid player key) or the player session (only behind a valid player key, hashed by the player from its verified sign-in cookie; the per-session space quota uses the session stored in the slot by that same call).
| `Quota` objects | pairing codes: 6 per player session per 10 minutes; new spaces: 10 per player session, and 20 per phone IPv6 /64 or 100 per phone IPv4 address (often a shared NAT) per day (a binding's period is at most 60 s, so these live in a small Durable Object per session or IP, deleted a day after its last use) |
| `API_RL` (2032) | every space call and the browser's pairing calls: 240/min per IP (IPv6 by /64; the browser's IP as the player forwards it) |

The ratelimit `namespace_id`s are unique in the account (1001 relay, 2001–2009 share, 2020–2021 mailer).

Accepted limits: `PAIR_RL` and `API_RL` key phones by IP, so phones behind one carrier NAT share a bucket (fine at launch volume; the space routes could add the device id later). The read cap is per awake period, as above. The tests' storage is synchronous: they prove the rules (one answer, one claim, caps re-checked after the cross-object await), not the runtime's input gates.

## Retention (spec §6.5)

`src/space.js`: `DEVICE_IDLE_DAYS = 90`, `SLOT_KEEP_DAYS = 7`, `SEND_KEEP_DAYS = 7`, `SEND_STALL_MS` = 1 hour. A daily alarm per space removes devices unseen for 90 days (setting `rotationDue`), deletes the space when no device is left, drops `now`/`queue` slots and sends older than 7 days, and unfinished snapshot uploads older than a day. An unfinished send with no new part for an hour (the sender stopped part-way and never took it back) is dropped on the next inbox write or listing, and by the alarm, so it holds the receiver at `inbox_full` for an hour, not a week; a part arriving later starts the send over. Reads already hide expired slots and sends, and a device past 90 days is refused (and removed) the moment it calls, even before the alarm. Pairing slots delete themselves 2 minutes after their 3-minute life. `lastSeenAt` is written at most hourly.

While `rotationDue` is set (a device was removed), writes sealed under the current key (`log`, `snapshot`, `slots/*`, `inbox`, `devices/me/label`) get `409 rotation_due`; reads, removals, unlink and `rotate` still work.

Rotation (§5.2): the `now`/`queue` slots and sends go at once (key envelopes of earlier epochs stay until fetched, as above); the config must come re-encrypted in the same call. The log and snapshot under the old key are replaced by a snapshot under the new key: inline in `rotate` when it fits in one request, otherwise the space is `compactDue` and refuses new batches (`409 compact`) until any device uploads a whole-log snapshot under the new key in parts, which deletes the old-key data. Meanwhile remaining devices still hold the old key; a removed one has no token. A space nobody opens again is deleted after 90 days.

## Accounts (plan 2026-11-28 A1)

An account is optional: a Stash name and a password that let any device find and open the listener's space, so signing in on a new device brings the library with it. A space with no account behaves exactly as described above, and nothing new is sent or stored for it. Design: `docs/superpowers/specs/2026-11-28-stash-accounts-design.md` (§4, §5.4, §8); build plan: `docs/superpowers/plans/2026-11-28-accounts-a1-server.md`. This phase is the server only: no app or player calls these routes yet, and nothing here is deployed.

**What the server holds for an account: a name, two hashes, sealed keys and ciphertext.** It never receives the password, the keys a device derives from it, the recovery code or the account's private key, and what it does hold opens nothing by itself.

| Stored (`Account`, one Durable Object per name) | What it is |
|---|---|
| `name` | the Stash name, `^[a-z0-9_]{3,24}$`, lower-cased by the client. Used only to sign in |
| `kdf` | `{ alg: "argon2id", m, t, p, salt }`: the Argon2id parameters and the 16-byte salt the device derives with. Public by nature: `start` answers them |
| `authHash`, `recHash` | base64url(SHA-256(…)) of the password proof and of the recovery proof (`recHash` is null when the recovery code was skipped). Compared in constant time, like a device's token hash |
| `vaultPw`, `vaultRc` | `{ n, c }`: the account's private key sealed on the device with AES-256-GCM, once under a key from the password and once under a key from the recovery code. Ciphertext to the server |
| `pub` | the account's P-256 public key (65 bytes, base64url) |
| `keyEpoch` | which account key pair is current: 1, +1 at each "sign out everywhere" |
| `spaceId` | the space this account opens |
| `record`, `listenerId` | the listening choice `{ on, at, wording }` (or null) and a null `listenerId`: stored and returned for phase A3, which acts on them |
| `createdAt`, `lastSeenAt`, `pwChangedAt` | times |
| `tickets` | sign-ins waiting to join, at most 8: the SHA-256 of each ticket, the device it is for (`id`, `type`, `pub`, `tokenHash`), when it ends |
| `f` (beside the account) | wrong guesses still counted: per network `{ n, at, until }`, the network kept as a keyed hash of the name and the address (an IPv4 address or an IPv6 /48), never the address. Dropped 15 minutes after the network's last try or wait |

The space of an account stores what any space stores (all ciphertext, see above), plus one row naming its account and, among its key envelopes, the space key sealed to the account's public key at each of the newest 32 epochs (`acct`). `test/account-store.test.js` walks every stored field of an account and every column of its space and fails on any that is not listed as a hash, a public key, ciphertext or metadata.

What that means if this storage were ever stolen: the thief holds no password and no key, but can guess passwords offline against `authHash`, each guess costing one Argon2id run with the account's parameters (64 MiB by default). A long password is the defence; the vault and the space stay closed without it.

### What a device derives (the Worker stores and compares; it runs none of this)

```
root     = Argon2id(password, salt (16 bytes), m = 65536 KiB, t = 3, p = 1, 32 bytes)
authKey  = HKDF-SHA256(root, salt = "", info = "stash-account v1 auth", 32)      sent at sign-in; the server keeps SHA-256(authKey)
wrapKey  = HKDF-SHA256(root, salt = "", info = "stash-account v1 wrap", 32)      never leaves the device
recRoot  = the recovery code's 15 bytes (24 base32 characters)
recAuth  = HKDF-SHA256(recRoot, salt = the account's salt, info = "stash-account v1 recovery auth", 32)
recWrap  = HKDF-SHA256(recRoot, salt = the account's salt, info = "stash-account v1 recovery wrap", 32)
vault    = { n, c }: AES-256-GCM(wrapKey | recWrap, the private key's PKCS#8, AAD = "stash-account/1|<name>|vault|pw" or "…|vault|rc")
```

Vectors for all of it: `test/fixtures/account-vectors.json`, made by `node scripts/account-peer.mjs --vectors` and derived again with other code by `test/account-vectors.test.js` (which also checks Argon2id against RFC 9106). The server accepts `m` from 32 MiB to 256 MiB, `t` 2 to 10, `p` 1 to 4, a salt of exactly 16 bytes, vaults up to 1 KiB, and bodies up to 16 KiB.

### Routes

*anyone* = no credentials. *a device* = `Authorization: Stash-Device <id>:<token>`. *member* = a device of the account's space, which names that space in the header `X-Stash-Space: <spaceId>`; the space checks the device exactly like any member call (its token in constant time, a browser only through the player, the 90-day idle rule) and says which account it belongs to. A name or a space id in a body is never believed. A device of type `web` reaches every route only through the player (`403 forbidden` otherwise).

| Method and path | Who | Body → answer |
|---|---|---|
| `POST /v1/account/start` | anyone | `{ name }` → `{ kdf }`. A name with no account (never taken, deleted, reserved) gets the default parameters and a salt that is the first 16 bytes of `HMAC-SHA256(ACCOUNT_SALT_KEY, "stash-account v1 salt\|" + name)`: the same shape, the same every time it is asked. Nothing is stored |
| `POST /v1/account` | a device | `{ name, kdf, authKey, vaultPw, pub, recAuth?, vaultRc?, record: { on, wording } \| null, envelope, space }` → 201 `{ name, spaceId, epoch, keyEpoch: 1, createdAt, expiresAt }`. `space` is `{ create: { id, device: { id, type, pub, tokenHash, labelCt } } }` (a new space with this one device, of any type; `id` is `s_` + 16 bytes minted by the device, the label and `envelope` are of epoch 1, and the caller's token must be the one whose hash it registers) or `{ id }` (the caller is a member of that space, which becomes the account's: nothing moves; `409 has_account` when it already has one, `409 rotation_due` / `409 epoch` as for any write sealed under the current key). `envelope`: the space key sealed to `pub` as a key envelope of the current epoch. `409 taken` for a name in use, held or reserved; whatever was made or marked for it is undone. The same request again is answered as the first time. 10 a day per network, taken names included |
| `POST /v1/account/login` | anyone | `{ name, authKey \| recAuth, device: { id, type, pub, tokenHash } }` → `{ vault, envelope, older, epoch, spaceId, pub, keyEpoch, pwChangedAt, ticket, record, recovery }`: the vault that proof opens, which account key pair `pub` is and when the password last changed (so the device can store the account with the space in one step), the account's key envelope for the current epoch, its envelopes of earlier epochs that still seal stored data (`older`, usually empty: a log or snapshot waiting to be compacted under the new key), and a ticket (32 random bytes, single use, 5 minutes, for that device). **It adds no device.** `envelope` and `ticket` are null only while a "sign out everywhere" has reached the account and not yet the space. A wrong proof, a name with no account and a recovery proof for an account with no code all answer `401 denied` after the same hashing, one constant-time compare and the same writes |
| `POST /v1/spaces/{sid}/join` | the ticket's device | `{ ticket, labelCt }` + the device's `Authorization` → 201 `{ device, type, epoch }`. Adds the device named at sign-in, with the token hashed then; `labelCt` is its label under the current data key. `401 denied` for anything else (a used or expired ticket, another device or token, a space with no account, no such space); `409 full` (the ticket is given back), `409 member`, `409 epoch` with the current `epoch` (sign in again) |
| `GET /v1/account` | member | `{ name, createdAt, expiresAt, record, recovery, keyEpoch, pwChangedAt, spaceId, devices }` |
| `PUT /v1/account/password` | member | `{ kdf, authKey, vaultPw }` → `{ pwChangedAt }`. The old proof stops working, and sign-ins waiting to join are dropped. While a recovery code exists `kdf.salt` must stay the account's (`409 salt`): the recovery proof is derived with it |
| `PUT /v1/account/recovery` | member | `{ recAuth, vaultRc }` → 204. The old code stops working |
| `POST /v1/account/reset` | member | sign out everywhere: `{ pub, kdf, authKey, vaultPw, recAuth?, vaultRc?, envelope, keep }` → `{ keyEpoch, pwChangedAt, removed }`. `keep` must be the caller. `envelope`: the current space key sealed to the new `pub`, a key envelope of the current epoch (`409 epoch` with the current `epoch` otherwise, before anything changes). Every other device is removed, every envelope sealed to the old account key is dropped and `envelope` takes their place, `rotationDue` is set. A sign-in can open the space at once, so the account is not lost with the one remaining device. Without `recAuth` the account has no recovery code afterwards |
| `PUT /v1/account/record` | member | `{ on, wording }` → `{ record: { on, at, wording } }` |
| `DELETE /v1/account` | member, with the password proof | `{ authKey }` → 204. The account and its space are deleted; the name is held for 30 days. A wrong proof is a counted guess. The proof stops a mistake or a confused client; it is no wall against whoever holds an unlocked member device, which may set a new password without the old one (design §4.4) and then holds the proof |

New error codes: `denied` 401 · `no_account` 404 (the caller's space has none) · `taken` / `has_account` / `account` (unlink everything on an account's space) / `account_envelope` / `salt` 409 · `wait` 429 (with `Retry-After` and `retryAfter` seconds in the body).

### What changes in an account's space

- `GET /v1/spaces/{sid}` also answers `account: { name, keyEpoch, pwChangedAt }`. A device that sees `pwChangedAt` move shows "Password changed". It is 0 until the password first changes after sign-up, and every value after that is the account's own (a password change, a sign out everywhere), so it can be compared with the `pwChangedAt` of sign-in and `GET /v1/account`.
- `rotate` must carry the new key sealed to the account too, `envelopes.acct` (the same `stash-key` key envelope a device gets, at place `key:acct`), and `accountEpoch` = the `account.keyEpoch` it was sealed for. Without both: `409 account_envelope` `{ error, epoch, account: { keyEpoch } }`. `409 devices_changed` also carries `account`.
- 3 phones and 7 browsers and computers; 12 live sockets.
- It is not deleted when its last device leaves or goes idle: the listener signs in again and finds it, and the first device back rotates the key. `DELETE /v1/spaces/{sid}` answers `409 account`.
- It tells its account that a device was seen (any admitted call or a live hello), at most hourly.
- Once a day (with its retention alarm, an hour or more after the account was attached) it asks its account whether it still exists: a space whose account was deleted is deleted; a space no account names (a sign-up that stopped half way) loses the mark and goes on as a plain link, or is deleted when it has no device.

### Limits

| Limit | Value |
|---|---|
| Guesses per name and network | 5 wrong tries, each within 15 minutes of the one before, then a wait that doubles from 1 minute to 1 hour: `429 wait`. Nothing is compared while a network waits, so being right doesn't skip it. Counted per network (an IPv4 address or an IPv6 /48, as a keyed hash), so guessing at a name doesn't make its owner wait. Counted the same for a name with no account, and dropped 15 minutes after the last try or wait. `DELETE /v1/account` counts too. At most 1,024 networks are counted one by one per name; while that many are, every other network shares one count (forgetting an old count to make room would hand its network five new tries), so during an attack from over a thousand networks a sign-in from a new network can be made to wait. Devices already signed in are not affected |
| `ACCOUNT_RL` (2034) | 20/min, on top of `API_RL`: per network for `start`, `login`, sign-up and the join; per presented token for a member's routes (as `SAFE_RL`), so a neighbour behind the same address can't use up a listener's own account calls |
| `Quota` kind `account` | 10 sign-ups a day per IPv4 address or IPv6 /64, whether or not the name was free |
| `SAFE_RL` (2031) | also "sign out everywhere" and deleting the account |
| Tickets | 5 minutes, single use, one per device, 8 per account |
| Lifetime | an account with no sign-in and no device seen for 122 days (`ACCOUNT_IDLE_DAYS`) is deleted with its space by its alarm; `lastSeenAt` is written at most hourly. A deleted or expired account's name is held for 30 days (`NAME_HOLD_DAYS`) |

### The secret

`ACCOUNT_SALT_KEY`: one random value that only this Worker holds (the player doesn't need it). It makes the salt answered for names that don't exist and hashes the networks of wrong guesses. Without it every account route answers `503 unavailable`. Changing it later changes the salt answered for every name that has no account, which would tell an observer who asked before and after which names are real: set it once.

### Notes against the plan

- `POST /v1/account` also takes `envelope` (the account's first key envelope: without it no sign-in could open the space until the first rotation), and `space.create` also takes `id` (the device seals with the space id before the server hears of it, as in pairing).
- Member routes name the space in `X-Stash-Space`: the plan's paths carry no id, and the space is what checks the device.
- `rotate` takes `accountEpoch`: the server can't see what an envelope is sealed to, so the rotator says which account key it used.
- The account row of a space is its own table (`account`), not a column of `meta`, so spaces made before accounts need no migration.
- A password change keeps the salt while a recovery code exists, and `reset.keep` must be the caller (it alone holds the new account key).
- Tickets, `pwChangedAt` and the hashed networks of wrong guesses are stored besides the plan's fields; wrong guesses are kept beside the account, not in it, so a wrong guess writes the same thing for a name with or without an account.
- Expiry holds the name for 30 days too, like a deletion.
- `POST /v1/account/reset` also takes `envelope` (the current key sealed to the new account key): without it the account could not be opened between the sign-out and the next rotation, and never again if the remaining device were lost first.
- `login` also answers `older`: a device that signs in after every other device was lost needs the earlier keys to read, and compact, what a rotation left under them.
- Guesses are counted per IPv6 /48 (not /64), and past 1,024 networks per name the rest share one count: both keep "five tries per network" from meaning unlimited tries for whoever has many networks. The second can delay a sign-in from a new network during a very large attack, which the plan's "never locks it for every network" does not quite allow: the owner's call.
- `ACCOUNT_RL` counts a member's routes per presented token instead of per network.
- A join is refused when a "sign out everywhere" came between the ticket and the join (the ticket carries the account's key epoch).

## Tests and local runs

```bash
cd infra/sync-worker
npm test                                     # node --test: pure logic on node:sqlite, the Durable Objects, the HTTP edge
npx wrangler dev --port 8795 --var PLAYER_KEY:dev-key --var ACCOUNT_SALT_KEY:dev-salt-key
PLAYER_KEY=dev-key node scripts/smoke.mjs    # links a fake phone and browser, uses every kind of route, unlinks
PLAYER_KEY=dev-key node scripts/account-peer.mjs http://127.0.0.1:8795   # accounts end to end with the real crypto: PASS or FAIL per step
node scripts/account-peer.mjs --vectors      # rewrites test/fixtures/account-vectors.json (it should not change)
```

`scripts/account-peer.mjs` needs Node 24.7 or later (it uses Node's own Argon2id) and no install. It plays three devices: a phone that creates the account and writes a mirror batch, a browser that signs in with only the name and the password, opens the vault and the account's envelope, joins and decrypts that batch, and a computer that signs in after each change (a rotation, a new password by recovery code, sign out everywhere). The browser's calls carry the player's two headers, as the player's Worker adds them. Leave a minute between runs (`ACCOUNT_RL`).

## Deploy (owner)

Order: this Worker first (the player's service binding needs it), then its secret, then the player. Nothing here changes stashfm.app's other routes.

1. Check that the stashfm.app zone has **no** DNS record named `sync` (a custom domain can't take an existing record). Keep Bot Fight Mode, "I'm Under Attack" and any WAF challenge off for `sync.stashfm.app`: the phone can't solve a challenge.
2. Deploy. `custom_domain = true` makes wrangler create the `sync.stashfm.app` DNS record and certificate; the first deploy applies the `v1` migration (`new_sqlite_classes = ["SyncSpace", "PairSlot", "Quota"]`; stash-sync has never been deployed, so v1 lists all three; after this deploy, migrations are one-way: never edit v1, and add or rename classes only under a new tag) and creates the four ratelimit bindings.

   ```powershell
   cd infra/sync-worker
   npm install
   npm test
   npx wrangler deploy
   ```
   Until step 3, the player's routes answer 503 (closed, not open).
3. The player key: one random value, already generated into `%USERPROFILE%\.stash\secrets\stash-sync-player-key.txt`. Put it on **both** Workers, never print it:

   ```powershell
   (Get-Content -Raw $HOME\.stash\secrets\stash-sync-player-key.txt).Trim() | npx wrangler secret put PLAYER_KEY
   cd ..\..\..\stash-web\player
   (Get-Content -Raw $HOME\.stash\secrets\stash-sync-player-key.txt).Trim() | npx wrangler secret put SYNC_PLAYER_KEY --env production
   ```
   (bash: `npx wrangler secret put PLAYER_KEY < ~/.stash/secrets/stash-sync-player-key.txt`; the file has no newline, and both Workers trim the value anyway.) To rotate it later: write a new value into the file and run both commands again; browsers in the middle of pairing just retry.
4. Deploy the player (`npm run deploy` in `stash-web/player`). Its production env declares `services: [{ binding: "SYNC", service: "stash-sync" }]`, which only resolves once `stash-sync` exists in the same account. If the player ever moves to its own account, drop the binding and set the player var `SYNC_API_URL=https://sync.stashfm.app` instead (same header, public fetch).
5. Check:
   - `curl -si https://sync.stashfm.app/v1/spaces/AAAAAAAAAAAAAAAAAAAAAA` → 401 `unauthorized`, `cache-control: no-store`.
   - The migration created three classes (`SyncSpace`, `PairSlot`, `Quota`) and the bindings `PAIR_RL`, `SAFE_RL`, `OPEN_RL`, `API_RL`.
   - `curl -si -X POST https://sync.stashfm.app/v1/pair -H 'content-type: application/json' -d '{}'` → 403 (no player key).
   - `$env:PLAYER_KEY = (Get-Content -Raw $HOME\.stash\secrets\stash-sync-player-key.txt).Trim(); node scripts/smoke.mjs https://sync.stashfm.app` → "all checks passed" (it deletes the space it made).
   - `curl -s https://<player>/api/sync/pair` without a session → 401/302 from the player's gate.

### Accounts (not deployed yet: only on the owner's go)

The next deploy after accounts merge applies migration `v2` (`new_sqlite_classes = ["Account"]`; `v1` is untouched) and creates the `ACCOUNT_RL` binding. Existing spaces need nothing: each gets its empty `account` table the first time it is asked. Until the secret below is set, every account route answers 503 and everything else works as before.

The secret is one random value, made once and never printed. It goes on this Worker only:

```powershell
$b = New-Object byte[] 32; [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($b)
[Convert]::ToBase64String($b) | Set-Content -NoNewline $HOME\.stash\secrets\stash-sync-account-salt-key.txt
(Get-Content -Raw $HOME\.stash\secrets\stash-sync-account-salt-key.txt).Trim() | npx wrangler secret put ACCOUNT_SALT_KEY
```

Keep the file: the value must stay the same for as long as accounts exist ("The secret", above). Check: `curl -s -X POST https://sync.stashfm.app/v1/account/start -H 'content-type: application/json' -d '{"name":"nobody_here"}'` → `{ "kdf": { "alg": "argon2id", "m": 65536, "t": 3, "p": 1, "salt": … } }`, the same salt each time. The player's allow-list (`player/worker/sync.ts`) does not forward the account routes or `X-Stash-Space` yet: that is phase A2.

## Notes against the spec (2026-10-10, updated after review)

- `POST /v1/spaces` takes `{ pairId, spaceId }`: the **phone mints the space id** (sync-v1 §1: it goes into the pairing answer and is the HKDF salt), and the server insists on exactly `s_` + 16 bytes. The two device records come from the slot, never from the client. The code is burned only once the space exists.
- The pairing answer carries the phone's own `device` record (`id`, `tokenHash`, `pub`, `labelCt`); the label read shows the browser's `id` and `pub`, so either sponsor can seal the newcomer a key envelope. `GET …/reply` needs the phone's token and long-polls like the browser's poll; a reply is accepted after the browser has added the phone (sync-v1's order).
- Join carries the newcomer's key `epoch` (and its `envelope` when the space rotated since): retryable `409 epoch` before the code is used.
- `rotate` answers a changed device set with a retryable `409 devices_changed` (current devices and epoch). It can't always carry the snapshot (a request is at most 1 MiB, a snapshot up to 16 MiB): when it doesn't, `compactDue` holds new batches until a whole-log snapshot under the new key lands. `rotate` also re-encrypts the config (required when one exists) and may re-encrypt labels.
- Daily caps are per device, and the safety actions (see the device list, remove, unlink, rotate) are never refused by them; they have `SAFE_RL`.
- "Not in this space" and "no such space" are one answer, `401 revoked` (§12 said `404 gone` for a deleted space).
- A browser's device token works only through the player, so it ends with the player's sign-in.
- Labels set at pairing are encrypted under the pairing secret; the sponsor re-seals them under the data key in the same call that adds the device (`labels` on create, `labelCt` on join), and the rotator re-seals them in `rotate`.
- Blobs are stored as TEXT (the envelope's JSON), the same bytes; `inbox` also records `fromDevice` and the epoch.
