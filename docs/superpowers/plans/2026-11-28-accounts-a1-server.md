# Accounts, phase A1: the account on the server (build plan)

Spec: `docs/superpowers/specs/2026-11-28-stash-accounts-design.md` (sections 4, 5.4 and 8). This phase is the sync
Worker only (`infra/sync-worker`): nothing a listener can see, nothing deployed without the owner's go. Phones and
browsers come in A2.

The owner picked the look and the 4-step flow on 2026-11-28 (mockups: `~/.stash/design/accounts-2026-11-28/`).

## What A1 delivers

A device can, against a local `wrangler dev`:
1. create an account (a Stash name, password proof, both vaults, the account's public key) around a space it makes or
   already belongs to;
2. sign in from a second device with only the name and the password proof, receive the vault and the account's key
   envelope, and join the space with a ticket;
3. sign in with the recovery proof instead, and set a new password;
4. change the password from a signed-in device; make a new recovery code; sign out everywhere; delete the account;
5. see the account expire after 4 months unused, and a space survive its last device while its account lives.

## The contract (to be frozen in `stash-player/docs/sync-v1.md` as an "Accounts" section when A2 starts)

### Names
`^[a-z0-9_]{3,24}$`, lower-cased by the client and checked by the server. Reserved: `stash`, `admin`, `support`,
`official`, `staff`, `help`, `moderator`, `mod`, `root`, `system`, `security`, `null`, `undefined`, `me`, `you`.

### What the client derives (A2 implements it; A1 only stores and compares)
```
root      = Argon2id(password, salt(16 bytes), m = 65536 KiB, t = 3, p = 1, 32 bytes)
authKey   = HKDF-SHA256(root, salt = "", info = "stash-account v1 auth", 32)
wrapKey   = HKDF-SHA256(root, salt = "", info = "stash-account v1 wrap", 32)
recRoot   = the recovery code's 15 bytes (24 base32 characters)
recAuth   = HKDF-SHA256(recRoot, salt = accountSalt, info = "stash-account v1 recovery auth", 32)
recWrap   = HKDF-SHA256(recRoot, salt = accountSalt, info = "stash-account v1 recovery wrap", 32)
vault     = { n, c }: AES-256-GCM(wrapKey | recWrap, the account's P-256 private key (PKCS#8),
            AAD = "stash-account/1|<name>|vault|pw" or "…|vault|rc")
```
The server never sees `root`, `wrapKey`, `recWrap`, the recovery code or the private key. It stores
`SHA-256(authKey)` and `SHA-256(recAuth)`.

### The Account object (a Durable Object per folded name, class `Account`, binding `ACCOUNTS`, migration tag `v2`)
```
{ v: 1, name, createdAt, lastSeenAt,
  kdf: { alg: "argon2id", m, t, p, salt },         // salt base64url
  authHash, recHash | null,                        // base64url SHA-256
  vaultPw: { n, c }, vaultRc: { n, c } | null,     // ciphertext only
  pub,                                             // the account's P-256 public key (as device keys are stored)
  keyEpoch,                                        // bumped by "sign out everywhere"
  spaceId,
  listenerId | null, record: null | { on, at, wording },   // A3 fills these; A1 stores and returns them
  fails: { [network]: { n, until } } }             // per-network backoff, pruned
```
An alarm deletes the account, and its space, 4 months (`ACCOUNT_IDLE_MS = 122 days`) after `lastSeenAt`. `lastSeenAt`
moves, at most hourly, on a sign-in and whenever one of the space's devices is seen (the space tells the account).

### Routes (all JSON; a browser reaches them through the player's `/api/sync/*`, added to its allow-list in A2)

| Route | Who | Does |
|---|---|---|
| `POST /v1/account/start {name}` | anyone | `{kdf}`. An unknown name gets a salt from `HMAC(ACCOUNT_SALT_KEY, name)` and the default parameters: the same shape and the same work. |
| `POST /v1/account {name, kdf, authKey, vaultPw, pub, recAuth?, vaultRc?, record, space}` | a device | Creates the account. `space` is either `{create: {device}}` (a new space with this one device, any type) or `{id}` with the caller's device token (its existing space becomes the account's; refused if that space already has an account). `409 taken` for a name in use or reserved. Quota per network per day. |
| `POST /v1/account/login {name, authKey | recAuth, device: {id, type, pub, tokenHash}}` | anyone | `{vault, envelope, epoch, spaceId, pub, ticket, record, recovery: bool}`. The envelope is the newest `stash-key` sealed to the account. The ticket is single-use, 5 minutes, names the device. Wrong proof and unknown name both answer `401 denied` after the same work. |
| `POST /v1/spaces/{sid}/join {ticket, labelCt}` | the ticket's device | Adds the device (limits apply), stores its label. The device's token is the one hashed at login. |
| `PUT /v1/account/password {kdf, authKey, vaultPw}` | a member device of the account's space | Replaces the proof and the vault. Other devices are told on their next call (`pwChangedAt` in the space's status). |
| `PUT /v1/account/recovery {recAuth, vaultRc}` | a member device | A new recovery code replaces the old one. |
| `POST /v1/account/reset {pub, vaultPw, vaultRc?, authKey, recAuth?, kdf, keep: deviceId}` | a member device | Sign out everywhere: every other device removed, the account's key replaced, a rotation due. |
| `PUT /v1/account/record {on, wording}` | a member device | The listening choice (A3 acts on it). |
| `GET /v1/account` | a member device | `{name, createdAt, expiresAt, record, recovery: bool, devices…}` for the account page. |
| `DELETE /v1/account` | a member device, with `authKey` | Deletes the account and its space. The name is held for 30 days. |

### Changes to the space (`SyncSpace`)
- `meta.account`: the folded name, or null. Set once.
- `rotate` for an account's space must carry an envelope for the account (`deviceId` `acct`), sealed to `account.pub`
  at the current `keyEpoch`; a rotation without it is refused `409 account_envelope`. The newest 32 epochs are kept,
  as for devices.
- A space with an account is not deleted when its last device leaves or goes idle.
- Limits for an account's space: 3 phones, 7 browsers or computers; 12 live sockets. A space with no account keeps
  1 and 4.
- The idle-device rule (90 days) stays.

### Guessing limits
- Per name and network: 5 failures in 15 minutes, then a wait doubling from 1 minute to 1 hour (`429 wait`, with
  `retryAfter`). Kept in the Account object.
- Per network: a rate-limit binding on `/v1/account/*` (new `namespace_id` 2034, 20 a minute) and a Quota kind
  `account` (10 creations a day per IPv4 address or IPv6 /64).
- A name's own counter never locks it for every network: nobody can shut a listener out.

## Tasks

1. `src/account.js`: the pure part (validate, create, login, password, recovery, reset, record, expiry), as
   `space.js` is to `sync-space.js`; `src/account-object.js`: the Durable Object shell and its alarm.
2. `wrangler.toml`: class `Account`, binding `ACCOUNTS`, migration tag `v2`, rate limit 2034; secret
   `ACCOUNT_SALT_KEY` (named in the README; set by the owner at deploy).
3. `src/space.js` + `src/sync-space.js`: `meta.account`, the account envelope in `rotate`, the survival rule, the
   raised limits, `join` by ticket, telling the account it was seen.
4. `src/index.js`: the routes; `src/validate.js`: the shapes and limits; `src/quota.js`: the `account` kind.
5. Tests (`node --test`, as the Worker's others): names and reserved names; create (new space, existing space, taken,
   a space that has an account); login (right, wrong, unknown: same answer and timing path; backoff per network;
   another network unaffected); join by ticket (once, right device, expired, limits); rotation with and without the
   account's envelope; the space surviving its last device; expiry at 4 months and not before; password change;
   recovery sign-in then a new password; sign out everywhere; delete and the 30-day hold; nothing readable stored
   (every stored field is a hash, a public key, ciphertext or metadata).
6. A scripted client (`scripts/account-peer.mjs`, like `session-peer.mjs`) that does the real crypto (Argon2id from
   npm for the script only, WebCrypto for the rest) end to end against `wrangler dev`: create on "phone A", sign in on
   "browser B", read a log entry A wrote. This is A1's proof.
7. README: an "Accounts" section (routes, what is stored, the limits, the secret), and the privacy note that the
   server holds a name, two hashes, sealed keys and ciphertext.
8. Cross-client vectors for the derivation (`account-vectors.json`: password, salt, parameters, authKey, wrapKey,
   recovery code, recAuth, recWrap, a sealed vault), produced by the script, to be pinned in all three clients in A2.

## Not in A1
Any client UI; the listening record service (A3); the desktop (A4); changing the privacy pages (A2/A3); deploying.

## Open at the start of A1
- Argon2id at 64 MiB on the slowest supported phone: time it on the Pixel 5 before the default parameters are frozen
  (fallback: 32 MiB, t = 4). The parameters travel with each account, so they can be raised later.
- Whether `join` by ticket needs the pairing code's check (it does not: the device proved the password; the space's
  members still pin its public key from its label, as for any device).
