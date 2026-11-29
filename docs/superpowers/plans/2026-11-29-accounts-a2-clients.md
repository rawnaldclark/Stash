# Accounts, phase A2: the phone and the web (build plan)

Spec: `docs/superpowers/specs/2026-11-28-stash-accounts-design.md` (sections 4, 5.1, 5.2, 7; decisions D1 to D15).
Server: phase A1, PR #973 (`feat/accounts-server`, `infra/sync-worker`): its README's "Accounts" section is the
contract, `scripts/account-crypto.mjs` is a working reference of every derivation, and
`test/fixtures/account-vectors.json` holds the vectors. Nothing here is deployed or switched on for listeners without
the owner's go.

The owner picked the look on 2026-11-28 (phone: 4 steps) and 2026-11-29 (web and PC: sign-in takes the whole
window). Mockups and their sources: `~/.stash/design/accounts-2026-11-28/` (phone: `Main.dc.html`, `SignIn.dc.html`,
`Account.dc.html`, `stash-phone.css`; web: `WebFull.dc.html`, `WebAccount.dc.html`, `stash-wide.css`). The mockups
are the UI spec: build what they show, in each app's own components and tokens.

## What A2 delivers

On the Android app and the web player, behind a switch that is off in release builds:

1. **Create an account** from one device: the 4 steps (name, password, the listening choice with nothing
   pre-selected, the recovery code with Save / Copy and a skip that warns first), then "You're in". A device that is
   already linked turns its space into the account's; one that is not makes a new space with itself in it.
2. **Sign in** on another device with the Stash name and the password, or the recovery code (which then requires a
   new password). The device opens the vault, the envelope, joins with the ticket, writes its label, and does the
   first merge by today's rules (likes ask once, "Combine" preselected, only when both sides differ).
3. **Your Stash** (the account page): devices with sign out, add a device (the QR link), the listening switch,
   change password, a new recovery code, sign out everywhere, sign out of this device, delete account, and the
   4-month line.
4. **Everything mirrors by default** for an account's space: likes, playlists and history, both ways, no directions
   to choose. A space with no account keeps today's switches exactly.
5. **"Password changed on another device"** when `pwChangedAt` moves.
6. **The changed wording in the apps**: "No account, no email" and "no password" (Android `strings.xml`, the web's
   Your phone page) become: an account is optional; with none, nothing changes.

## Decisions for this phase

- **The contract is frozen first**: an "Accounts" section in stash-player `docs/sync-v1.md`, taken from the A1
  README, and the vectors file copied into both clients' fixtures (the same bytes as A1's). Both clients must
  reproduce every vector.
- **Argon2id**: the web runs a WebAssembly build (bundled with the player, no CDN) in a Web Worker so the page
  stays alive; the phone runs it off the main thread. The phone's library is chosen by a timing test on the Pixel 5
  (the slowest supported phone): the default `m = 64 MiB, t = 3, p = 1` if it takes about 3 seconds or less there,
  else the spec's fallback (32 MiB, t = 4) for accounts made on such a phone. Parameters travel with the account,
  so any device must accept what `start` answers (the server allows 32 to 256 MiB, t 2 to 10, p 1 to 4). A new
  native library must be 16 KB-page aligned; a pure-JVM one avoids the question.
- **Password rules** (spec 4.2), checked on the device: at least 10 characters, not the Stash name, not on a short
  embedded list of the commonest passwords. No composition rules.
- **Names**: `^[a-z0-9_]{3,24}$`, lower-cased as typed. Reserved and taken names are the server's `409 taken`.
- **The listening choice** is stored with the account (`record: { on, wording }`, a wording version constant) and
  shown as a switch on the account page. Nothing is sent anywhere yet: the service is A3. "Export my listening"
  and "Delete what Stash has" are left out until A3.
- **The account's key**: a rotation in an account's space must carry `envelopes.acct` and `accountEpoch`; every
  member needs the account's public key, read from `GET /v1/spaces/{sid}` → `account` and `GET /v1/account`, and
  pinned on first sight like a device's key. A device that cannot seal to the account must not rotate.
- **The phone's screen lock** is asked before "set a new password" and "sign out everywhere" (spec 4.4).
- **The web**: sign-in takes the whole window (mockup A). The header shows a quiet "Sign in" pill, and once signed
  in the ring of covers with "Your Stash", never the Stash name. The player's Worker forwards the new routes
  (`/api/sync/account/*`, `/api/sync/spaces/{sid}/join`) and the `X-Stash-Space` header, nothing else new.
- **Switches**: web `VITE_STASH_ACCOUNT` (needs the link build); Android a build flag, on in debug, off in release.
  With the switch off, nothing about either app changes.
- **The link stays**: with no account, "Link your phone" works as today.

## Tasks

### Web (stash-player, branch `feat/accounts-web`)
1. `docs/sync-v1.md`: the "Accounts" section. `src/lib/sync/fixtures/account-vectors.json`.
2. `src/lib/sync/account-crypto.ts` (derivation, vaults, recovery code, the account envelope), Argon2id in a
   worker; vectors test.
3. `src/lib/sync/account.ts`: create, sign in (password or recovery), join, change password, new recovery code,
   sign out everywhere, record switch, delete; the account key in rotations; `pwChangedAt`. The fake sync server
   learns accounts for tests.
4. Mirror defaults for an account's space.
5. `worker/sync.ts`: the new routes and header, with tests.
6. UI: the whole-window flow (start, 4 steps, done; sign in, opening, the likes question, welcome back), the
   header pill, Settings › Your Stash (signed in and signed out), per the mockups.
7. Tests: unit, the fake-server end to end (browser A creates, browser B signs in and reads what A wrote), and a
   run against a local `wrangler dev` of `feat/accounts-server`.

### Phone (MP3APK, branch `feat/accounts-phone`)
1. Vectors fixture; `AccountCrypto` (same derivations), Argon2id behind an interface, a timing test for the device.
2. `SyncApi` / `SyncApiClient`: the account routes, `X-Stash-Space`, join by ticket; `FakeSync` learns accounts.
3. Account service: create (new space or the linked one), sign in, join, first merge, change password, recovery,
   sign out everywhere, record switch, delete, sign out of this phone; the account key in rotations.
4. Mirror defaults for an account's space.
5. UI in Compose per the phone mockups: welcome, the 4 steps, done; sign in; the likes question; Your Stash signed
   in and signed out; the screen lock before the two sensitive actions.
6. `strings.xml` wording.
7. Tests: unit (vectors, service against `FakeSync`), then on the owner's devices against a local server.

## Proof of A2
An account made on the debug phone app is signed into from the web player (and the other way round) against a local
`wrangler dev` of the A1 Worker, and a like made on one shows on the other with no switches touched.

## Not in A2
The listening record service and its export and delete (A3); the desktop (A4); settings, Community identity and
supporter status syncing, and service playlists matched by id (A5); the public privacy pages (A3); deploying.
