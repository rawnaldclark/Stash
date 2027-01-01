---
# The /privacy page. Built from the README's "What Stash talks to" and "Privacy"
# sections, plus SECURITY.md's "Handling Your Credentials". When the README's
# list of hosts changes, change it here too, in the same words where you can.
#
# Figures that come straight from code. Check them when that code changes:
#   Tidal relay counts, 7 days + today   USAGE_KEEP_DAYS, the Tidal relay's src/quota.js
#   linked device removed after 90 days  DEVICE_IDLE_DAYS, infra/sync-worker/src/space.js
#   what's playing kept 7 days           SLOT_KEEP_DAYS, infra/sync-worker/src/space.js
#   a send kept 7 days                   SEND_KEEP_DAYS, infra/sync-worker/src/space.js
#   idle account deleted after 4 months  ACCOUNT_IDLE_DAYS (122), infra/sync-worker/src/account.js
#   a deleted account's name, 30 days    NAME_HOLD_DAYS, same file
#   wrong sign-ins kept 15 minutes       GUESSES.windowMs, same file
#   what an account stores               "Accounts" in infra/sync-worker/README.md; test/account-store.test.js checks it
#   every saved login is encrypted       SavedLoginsAreSealedTest.kt, app/src/test (since v0.9.128)
#   "Share my listening" sends nothing   setSharing in AccountRepository.kt: true until something acts on the answer
#   Last.fm proxy answers kept 14 days   CACHE_TTL_SECONDS, infra/lastfm-proxy/src/index.js
#   Qobuz login retried once a minute    DEAD_COOLDOWN_MS, data/download/.../qbdlx/QbdlxCredentialStore.kt
#   early-access emails hashed with a     EMAIL_PEPPER, required: the site's sign-in refuses to run without
#   secret ("pepper")                     it (missingForGate in web/worker/index.js), and the import too
#   sign-in codes: 8 digits, 10 minutes   eightDigitCode, web/worker/crypto.js; CODE_TTL_S, web/worker/codes.js
#   on the list once donations reach $5   ENTRY_USD_CENTS, infra/tipjar-worker/src/access.js
#   stash_signin lasts 30 minutes         SIGNIN_SECONDS, web/worker/session.js
#   Stash Bot's summary, what's in it     ListeningSummary.kt, core/data; the request, PlaylistRequest in MadeForYouClient.kt
#   its last 6 playlists, 50 songs of one RECENT_PLAYLISTS in SavedPlaylists.kt; AROUND_SONGS in MadeForYouViewModel.kt
#   what its server counts, by the week   meterFor and addressKey, infra/ai-playlists/src/index.js (nothing deletes ai_usage)
#   AI requests deleted within 30 days    Anthropic's own terms for its API, read on 2026-12-24: check them again on a change
#   a supporter's 6-digit code, 10 min    infra/tipjar-worker/README.md, "Supporter claim"
#   cloud check twice a day (app)         CloudScanWorker 12 h, data/cloud/.../scan/CloudScanWorker.kt
#   cloud check at most every 3 h (web)   scanIfDue, the web player's src/lib/cloud/service.ts
#
# The cloud storage section keeps the anchor "cloud-storage" (the empty div before
# its heading; the heading's own slug is the long one), because
# Google's OAuth verification links to /privacy#cloud-storage. Don't rename it.
#
# Shown as "Last updated" on the page. Change it whenever this file changes.
updated: 2027-01-01
---

## The short version

- You don't need a Stash account. There are no analytics and no third-party crash reporters.
- If you make an account, it's a name and a password, with no email. What your devices share, with an account or linked without one, is end-to-end encrypted, so the project can't read it.
- Your credentials live on your phone. Every login Stash saves (cookies, tokens and session keys, including Qobuz, Last.fm and ListenBrainz) is encrypted with AES-256-GCM via Google's [Tink](https://developers.google.com/tink), keyed per install in Android's hardware-backed Keystore. When yt-dlp runs, Stash gives it a temporary copy of your YouTube cookie in a private file only Stash can read, and deletes it as soon as yt-dlp is done.
- Each credential is only ever sent to the service it belongs to, over TLS 1.2 or higher. A handful of hosts the project runs are contacted too, and none of them ever receives one of these.
- Your cloud storage (Dropbox, OneDrive, Google Drive), if you connect it, is read-only and goes straight between the provider and your phone or browser. The one exception is a choice you make in the app: saving your downloads to a Stash folder in your Google Drive. No Stash server ever sees your files or your sign-in. See [Your cloud storage](#cloud-storage).
- Stash is free software under the GNU General Public License, version 3 or later, and every line of code is open source, so anything on this page can be checked in the [source code](https://github.com/rawnaldclark/Stash).

## What Stash talks to

Stash isn't a two-service app. This is everything the official release APK can reach, and what for. A build you make yourself from a plain checkout reaches strictly less: it has no Last.fm keys or proxy and no Tidal relay config.

### Spotify and YouTube

- **Spotify** (`accounts.`, `open.`, `api-partner.`, `api.spotify.com`, `www.spotify.com`, `clienttoken.spotify.com`): sign-in and library sync. Two optional features, both off by default, also write to your account: mirroring your likes, and auto-saving songs you play often to your Liked Songs.
- **YouTube and YouTube Music** (`music.youtube.com`, `www.youtube.com`, and Google's OAuth endpoints if you use the Google sign-in): library sync, search, artist and album pages, artist photos, and the audio itself via yt-dlp. Two optional features, both off by default, also write to your account: mirroring your likes, and sending your plays to your YouTube Music history. Each play is reported to the tracking address that comes back in YouTube's player response.
- **`m.youtube.com`**: the YouTube sign-in window.
- **`*.googlevideo.com`**: YouTube's audio CDN. The URL comes back in the player response, so no hostname for it ships in the app.
- **Google OAuth** (`oauth2.googleapis.com`): only if you use the YouTube device-code sign-in.
- **What the sign-in windows load**: the Spotify, YouTube, SoundCloud and Discord sign-in windows show those services' own web pages, and the pages load what they need from other hosts, such as Spotify's `accounts.scdn.co`, Google reCAPTCHA (`www.google.com`, `www.gstatic.com`), Google's sign-in pages, and Discord's image CDN and CAPTCHA. Stash itself never calls those hosts; the pages do.

### SoundCloud

Only once you connect SoundCloud in Settings › Accounts, open a SoundCloud link in Stash, or play or download a song that came from there.

- **SoundCloud** (`api-v2.`, `api-auth.` and `secure.soundcloud.com`, `soundcloud.com`, and `on.soundcloud.com` for short links): sign-in, and reading your likes, your playlists and the mixes SoundCloud makes for you at each sync. It's also asked for the songs behind a link, and for a song's audio when you play or download it, so SoundCloud learns which of its songs you play. Stash only reads: it never likes, follows or posts anything there.
- **With or without signing in**: if you sign in, Stash keeps SoundCloud's login, encrypted like the others, and sends it only to SoundCloud, also through yt-dlp when a song downloads. If you use a public profile instead, there's no login; Stash keeps the profile's id, name and picture address. Links work without either. Before its first request, Stash loads SoundCloud's home page to read the key its own web player uses.
- **SoundCloud's audio and image hosts** (`*.sndcdn.com`, `playback.media-streaming.soundcloud.cloud`): the audio itself, and covers. They see your IP address and which file you're getting.

### Lossless and fallback audio

Qobuz catalog requests go straight from your phone to `www.qobuz.com`, with no account, under Qobuz's public web-player app id. Stash also contacts Qobuz's web player, `open.qobuz.com`, when that id needs refreshing and when you connect an account. That host is sent nothing about you.

- **Qobuz on Home** (`www.qobuz.com`): the New Releases, Top Albums and Qobuz Playlists rows. No account needed and **on by default**. Turning off "Qobuz discovery on Home" in Settings › Library & Storage, or hiding those rows in Home layout, stops these requests.
- **Qobuz on artist pages** (`www.qobuz.com`): Qobuz is sent the artist's name, to fill in albums YouTube is missing, and an album's id when you open one of those albums. This runs whatever the Home setting is, and no setting turns it off.
- **Qobuz lossless lookups** (`www.qobuz.com`): only with your own Qobuz account connected. While Lossless is on, which is the default, every song about to stream (including the next one up) or about to download is looked up here first, by its ISRC or by artist and title. This happens even when the song then plays from somewhere else, so Qobuz learns what you play. Without an account, Qobuz isn't asked for lossless at all. Turning Lossless off in Settings › Audio & Quality stops these lookups, except when you ask for FLAC yourself with "Find in FLAC" in Now Playing or "Upgrade to FLAC" in Library.
- **Your own Qobuz account** (`www.qobuz.com`): only if you connect one in Settings › Audio & Quality. Connecting sends your Qobuz email and password to Qobuz once, to get a token; Stash keeps the token and your email, not the password. Each FLAC link is then requested with that token. While Lossless is on and your account is working, songs you scroll past in search results and on artist and album pages are also looked up ahead of time, so they start faster.
- **The project's Tidal relay**: used only by the official release build, which gets its address from the signed config below; the hostname isn't in the APK. With no Qobuz account of your own, Stash asks it for every lossless link. With your own account connected, Stash asks your account first. It uses the Tidal relay for a song when the request on your account fails, and for every song while Qobuz is rejecting your login. Your login is retried once a minute, so a login Qobuz no longer accepts keeps going to Tidal until you sign in again or disconnect it. With your own Tidal server set (Custom Tidal server, under Advanced in Settings › Audio & Quality › Lossless sources), Stash asks yours instead of the project's relay, and what it keeps is up to whoever runs it.
- **What the Tidal relay is sent and keeps**: the song's artist and title, to find it on Tidal (and again as hints with the stream request); the Tidal track id; whether you want AAC; the app's build number; a random id for your install, sent with a signature that proves it; and your supporter code, if you claimed one. Nothing else about you, and never a credential, so this host learns what an anonymous install listens to. It hands back a short-lived link, and the audio comes from Tidal's CDN; only the first small setup piece of some streams (the part that describes the file) passes through the relay so your phone can play it. Like any server, it sees your IP address, and it uses it for per-connection rate limits. It keeps daily counts for your install id and for a scrambled form of your connection's address (a salted hash). These counts are kept for the current day and the 7 before it, then deleted, and stay restorable by the owner from Cloudflare's database backups for up to 30 days. Its log line for each stream shows the Tidal track id, how it was served and the format, not your install id.
- **The retired Qobuz relay**: earlier builds also used a Qobuz relay the project ran. It no longer answers. Its database (daily counts for install ids and for salted hashes of connection addresses) is kept for up to about 30 days after it was shut down, then deleted.
- **Qobuz's audio CDN** (today `streaming-qobuz-std.akamaized.net`): where the FLAC itself comes from when it comes from your Qobuz account. The address comes back with each link, so it can change. It sees your IP address and which file you're getting. Share diagnostics, when you use it, also checks that this CDN, the project's Tidal relay and its config host answer.
- **`stash-tipjar.rawnaldclark.workers.dev/lossless.json`**: the signed config for the project's Tidal relay, and its `.sig`, fetched at every cold start and every 6 hours after by the official release build. This URL *is* in the APK; it is fetched with nothing of yours connected, like the tip jar list on the same host. A plain checkout has no config URL and skips it.
- **JioSaavn** (`www.jiosaavn.com`, `aac.saavncdn.com`): the AAC 320 fallback when nothing lossless matched.

### Live radio

- **Radio Browser** (`*.api.radio-browser.info`): the directory Live radio's stations come from. Stash asks one of its servers for the popular stations when you open the Live radio page, for the genres, countries or languages when you pick one of those, and for what you type in the search there. A station's link you paste isn't sent to it, and neither are your favourite stations: they stay on your phone. Nothing about you is sent, and like any server it sees your IP address. Home's Live radio card asks it nothing, and nothing is asked in Offline mode.
- **The live station you pick**: when you listen to one, the audio comes straight from the servers that station uses, and like any server they see your IP address and which app is asking. If you tap **Find song** there, the song title the station sent, with any change you make to it, goes to YouTube Music's search. No audio is recorded or sent.

### Lyrics

- **LRCLIB** (`lrclib.net`): synced lyrics.
- **iTunes Search** (`itunes.apple.com`): the first step of word-synced Apple Music lyrics. It is sent the song's title and artist, to find its Apple Music song id. Spicy Lyrics below can use that id too.
- **paxsenix's lyrics API** (`lyrics.paxsenix.org`): the second step. It is sent that Apple song id, and nothing else about you, to get the word-synced lyrics (its cache first, then a live lookup).
- **Spicy Lyrics** (through `proxy.paraliyzed.net`): word- and line-synced lyrics. It is sent the song's Spotify id, or for a song without one its ISRC, or else the Apple Music song id iTunes Search found for it, and nothing else about you. The proxy is run by a Stash contributor; it adds the Spicy Lyrics key and caches answers by track id. Like any server, it sees your IP address.
- **Unison** (`unison.betterlyrics.org`): word- and line-synced lyrics from a community database. It is sent one thing about the song at a time, until one finds lyrics: its Spotify id, the Apple Music song id iTunes Search found for it, its Tidal id when Stash has one, its ISRC, its YouTube id, or else its title, main artist and length. Nothing else about you.
- **AMLL TTML DB** (`api.amll.dev`): word-synced lyrics from a community database. It is sent the song's Spotify id, the Apple Music song id iTunes Search found for it, or its ISRC, one at a time. When none of those finds lyrics, it is sent the song's title and main artist to search, and the entry whose title and artist match exactly is then fetched by its id. Nothing else about you.
- **KuGou** (`mobileservice.kugou.com`, `lyrics.kugou.com`): synced lyrics when the sources before it have none. It is sent the song's title and artist, and for some lookups its length. It sees an ordinary desktop-browser User-Agent, not Stash's.
- **YouTube Music** (`music.youtube.com`): plain-text lyrics, the last of the regular sources, only for songs that have a YouTube id.
- **lrc.red** (`lrc.red`): word-synced lyrics, asked after every source above. It is sent the song's ISRC (the code that identifies a recording) to fetch its lyrics file. For a song with no ISRC, it is first sent the song's title and artist, to find one; Binimum below uses the ISRC found here too, and so do Spicy Lyrics, Unison and AMLL TTML DB in the later word-sync passes. Nothing else about you.
- **Binimum** (`lyrics-storage.binimum.org`): word-synced lyrics, asked last, when lrc.red has none. It is sent only the song's ISRC, and nothing else about you.
- **Cloudflare DNS-over-HTTPS** (`cloudflare-dns.com`, reached at `1.1.1.1` and `1.0.0.1`): looks up the addresses of iTunes Search, paxsenix, the Spicy Lyrics proxy, lrc.red, Binimum, Unison and AMLL TTML DB. Some networks answer wrongly for paxsenix, so these lyrics hosts all look up their addresses this way. It sees those host names and, like any server, your IP address, never the songs. When it can't be reached, your phone's own DNS is used.
- **Mozilla's translation models** (`storage.googleapis.com`): only if you turn on "Translate lyrics" and tap Download for a language. Your phone gets Mozilla's translation model for that language, the one Firefox uses, once: 14 to 38 MB, or two of those between two languages that aren't English. Mozilla keeps these files on Google's servers, which see your IP address and which language's file it is, with no id, account or `Stash` User-Agent. The translating happens on your phone: no lyrics, song titles or translations are ever sent. "Remove" in Settings › Playback deletes the model.

LRCLIB, iTunes Search, paxsenix, the Spicy Lyrics proxy, Unison, AMLL TTML DB, lrc.red and Binimum see a `Stash/<version>` User-Agent. iTunes Search and paxsenix are asked whenever lyrics are looked up or fetched for a download while Apple Music is the preferred lyrics source, which is the default. They're also asked by "Fetch lyrics" in Library Health, which also tries to make lyrics you already have word-synced, and by "Re-check library" in Settings › Playback, for songs they haven't already checked. Spicy Lyrics, Unison, AMLL TTML DB, LRCLIB, KuGou, YouTube Music, lrc.red and Binimum come next, in that order, each only when the ones before it come back empty or fail: from Now Playing, after a download, and by "Fetch lyrics". Spicy Lyrics is skipped for a song without a Spotify id, an ISRC or an Apple Music id from iTunes Search; only the later word-sync passes below look one up for it by title and artist, on iTunes Search and then lrc.red, so these searches never hold up LRCLIB. Spicy Lyrics, Unison, AMLL TTML DB, lrc.red and Binimum are also asked when you ask Now Playing for word-synced lyrics, by "Re-check library" (on Wi-Fi), and once more in the background when the lyrics a song just got from Now Playing or a download have no word timing. Nothing goes through your library for lyrics on its own: "Fetch lyrics" and "Re-check library" run only when you tap them. Setting the lyrics source to LRC only in Settings › Playback stops iTunes Search, paxsenix, Spicy Lyrics, Unison, AMLL TTML DB, lrc.red and Binimum. LRCLIB, KuGou and YouTube Music keep working.

### Scrobbling and artist info

- **Last.fm** (`ws.audioscrobbler.com`, and `www.last.fm` for its sign-in page): scrobbling, only if you connect your account, and loved tracks if you also turn on mirroring likes to Last.fm. Official release builds also look things up on Last.fm without needing an account: artist bios on artist pages, missing album art, genre tags for your downloads, and the similar artists, songs and genres behind radios and Stash Mixes (see [What runs without being asked](#what-runs-without-being-asked)). Those lookups go through `stash-lastfm-proxy.rawnaldclark.workers.dev`, a caching Worker the project runs. It sees the artist or song being looked up, never your account, and keeps only Last.fm's answers, for up to 14 days. If the proxy fails, Stash asks Last.fm directly. With your account connected and Stash Mixes on, Stash also reads your top artists and songs, and looks up your downloaded songs under your username, straight from Last.fm.
- **ListenBrainz** (`api.listenbrainz.org`): optional scrobbling, only if you connect it. While it's connected, Settings › Accounts also reads the Weekly Jams and Weekly Exploration playlists ListenBrainz made for you, and opening a ListenBrainz playlist link reads its songs.
- **Deezer** (`api.deezer.com`, and `link.deezer.com` for the short links Deezer's app shares): only when you open a Deezer playlist, album or song link. It's asked for that playlist, album or song by its id, with no account or key. Nothing about your library is sent.
- **Cover Art Archive** (`coverartarchive.org`, which hands over to `archive.org`): covers of the songs in a ListenBrainz playlist you open or add, and the back cover and inside pages of the album that's playing.
- **MusicBrainz** (`musicbrainz.org`): artist details, and finding the album that's playing, by its artist and title or the song's ISRC, so its back cover can be looked up.
- **Discogs** (`api.discogs.com`, `i.discogs.com`): back covers and inside pages the Cover Art Archive doesn't have. It's asked by the album's number there and, like any server, sees your IP address; it gets nothing else about you. Discogs only answers apps with a key, so a Worker the project runs (`covers.stashfm.app`) signs each lookup, with one Discogs account that is the same for everyone and never yours. The Worker is sent only that number, uses your IP address to limit requests, and keeps neither. On by default; turn off "Discogs art" in Settings › Appearance to stop both. Versions up to 0.9.129 ask Discogs without the Worker.

### Discord

- **Discord** (`discord.com`, `cdn.discordapp.com`): optional Rich Presence, only if you connect your account. While a song plays, Stash sends Discord its title, artist, album, a link to its cover and how far into the song you are, along with Stash's name, its mark and a button to stashfm.app; pausing clears it. Stash sets this status through your account's own session, which it gets from the sign-in window. If Discord needs your permission first, Settings opens Discord's permission page in your browser. Agreeing sends your browser on to a blank page at `paraliyzed.net`, with a one-time code in the address that Stash doesn't use. The README's [First-time setup](https://github.com/rawnaldclark/Stash#first-time-setup) explains exactly how it works and what that means for your account, so read it before you connect.

### Sharing, linking and sessions

These features use a Worker the project runs. It answers at `stashfm.app`, the domain this website is on, and at its first address, `stash-share.rawnaldclark.workers.dev`. Depending on its version, Stash uses one address or the other. Versions that use `stashfm.app` switch to the other address when `stashfm.app` can't be reached.

- **Shared mixes**, only when you share, open or follow one. Sharing a mix sends its name, its songs (title, artist and, when known, album, length, ISRC and Spotify/YouTube IDs), up to four album-art links and, if you choose, a display name. Editing it sends the new version, and deleting it sends a delete that takes the link down. Opening or following a mix reads it back; followed mixes are re-checked after syncs and on app start at most every 6 hours. Nothing about your account, device or listening is sent. The Worker uses your IP address to rate-limit and doesn't store it. Anyone with a mix's link can read it; links can't be guessed and nothing lists them.
- **Song links**, only when you share a song as a Stash link or open one. A long song link carries the song's details in the link itself, so making one, or opening one in Stash, sends nothing. A short song link (`stashfm.app/t/` and a code) is stored on the Worker instead. Making one sends the song's title, artist and, when known, album, length, ISRC, Spotify/YouTube IDs and album-art link, and opening one in Stash reads them back. A short link holds the song and when the link was first made, nothing about who made it, and it doesn't expire. Anyone with a song link can read it. The Worker uses your IP address to rate-limit and doesn't store it.
- **Private sessions** (called Listen Together before): starting or joining one opens a connection to a short-lived room. The room sees each member's display name (if they set one), the songs played in it (the same descriptors as a shared mix), including the host's upcoming queue (up to 200 songs), sent when a session starts, and play, pause, seek, suggestion, reaction and quick phrase messages. Each phone also sends its sync status (ready, buffering, can't play this song, catching up) and exchanges clock pings with the room to stay in sync; a ping carries only the time since the session started, not how long your phone has been on. Room codes are 8 characters, and looking a room up is rate-limited (60 a minute per IP), so a live session can't be found by guessing codes. Your IP address is used only for rate limiting and isn't stored, and nothing is kept once the room closes (5 minutes after the last person leaves, or 12 hours after it started), apart from Cloudflare's 30-day recovery history, which only the owner could use to restore a closed room.
- **Community**, only while you've turned it on in Home layout. The first time you post or vote, your phone makes a random key that identifies it; posting, voting, a 30-second listen from a post and taking a post down send it. Home reads the list each time it shows the section, and opening a post reads that post. Once your phone has a key, reads carry it, so your own votes and posts show as yours, and they send nothing else about you. Posting sends the playlist's or song's details (the same descriptors as a shared mix, with album-art links) and your display name; voting sends which post and which way. Playing a song from a post for 30 seconds, in the app or the web player, sends which post it was, once: voting needs it, so only people who listened can vote. It doesn't say which song or for how long, and nothing you play outside Community is sent. Posts are public to anyone, with your display name; vote counts are public, but who voted which way isn't.

  The server never stores your key or IP address as they are. Rate limiting uses your IP address without keeping it. Each post and vote is kept with a scrambled form of your key (a hash), and a scrambled form of your IP address (a salted hash) used for the limits per connection; for IPv6, Community uses only the part of the address that identifies your connection. A vote (which post, which way, when) is kept until you take it back or its post is deleted. That you listened to a post is kept as the post, your key's hash and when, with no IP address, song or listening time; it's deleted with the post, at most 31 days after it was posted. If the owner blocks your phone, a record of the block (the key's hash, when, and which post) is kept until it's lifted. A post leaves Community as soon as it's taken down, or 30 days after posting; a once-a-day cleanup then deletes it and its votes 30–31 days after posting, or 1–2 days after a take-down, whichever comes first. Anything Community deletes stays restorable by the owner from Cloudflare's always-on database backups for up to 30 days.

- **Your Stash account and linked devices**: a separate Worker the project runs, at `sync.stashfm.app`, used only after you make a Stash account or link a browser or computer without one (Settings › Library & Storage › Your Stash). It stores, end-to-end encrypted with a key only your devices have, what they share: your likes, playlists (with covers you picked) and plays, all of them with an account and only what you chose to mirror without one; what's playing and your queue (when "Pick up where you left off" is on); and anything you send to another device. The Worker can't read any of it; it sees sizes, times and a random id per device. Each device checks it when Stash opens and sends to it when what's playing or your mirrored library changes; while mirroring is on, the app also checks every 6 hours in the background and Stash on the web every few minutes while it's open. Logins, files, downloads and settings never go. Your IP address is used for rate limiting and isn't stored. A device that hasn't been seen for 90 days is removed, and a link with no devices left is deleted (an account's library stays as long as the account, below); what's playing is deleted after 7 days, and a send after 7 days or when it's received. Unlinking a device, or signing it out, cuts it off at once. Cloudflare's 30-day recovery history holds the same data in the same form.
- **What an account adds** to that Worker: your Stash name; a hash of a proof your device makes from your password, and one from your recovery code; your account's key, sealed on your device with each of them; a few values your devices need to sign in, none of them secret; your answer to "Share my listening"; and when the account was made, last seen and last given a new password. Your password and your recovery code never leave your device, and none of this opens your library. That's also why the project can't reset a password. Someone who stole this data could still try to guess a short password, so pick a long one. Wrong sign-ins are counted under a scrambled form of the network's address (a keyed hash) until 15 minutes after the last one. Deleting your account deletes its library from the Worker too, and only the name is held, for 30 days, so nobody else can take it. An account nobody opens for about 4 months is deleted the same way.
- **"Share my listening"** is a choice you make with the account, and you can change it any time. The Worker stores your answer, when you gave it and which wording you saw. Nothing else is sent because of it today, whichever you pick.

### Playing on a speaker or another device

- **Google Cast**: only once you open the speaker list in Now Playing. Until then Stash only checks whether your phone has Google Play services. Opening the list starts Google's Cast library (part of Play services: Google's code, not Stash's), which looks for speakers on your Wi-Fi; until Stash is closed, it may look again now and then while Stash is open. Connecting to a speaker goes through it too, and the speaker loads Google's media receiver app from Google.
- **DLNA speakers**: Stash looks for these itself, only while the speaker list is open, and no Google service is part of it. It asks your Wi-Fi which speakers take DLNA and reads each one's name and controls. Playing on one stays between your phone and that speaker.
- **What the speaker gets**: the song's title, artist and album and, with Google Cast, its cover. A cover from the web goes as its link, which the speaker loads itself. The audio, and covers stored on your phone, come from your phone: while casting, Stash runs a small web server on your local network, at an address that can't be guessed, and stops it when you stop casting. Like casting from any app on a home network, that connection isn't encrypted. Streamed songs are fetched by your phone, from the same hosts as normal playback.
- **A linked browser or computer**, when you pick one under Play on: your phone sends it the songs, and play, pause and skip, through `sync.stashfm.app` (above). They're end-to-end encrypted, and that Worker passes them on without storing them.

### Stash Bot

Off until you turn it on. It makes playlists with an AI service, Anthropic's Claude, so it's the one feature that sends something about your listening to an AI.

- **When**: the first time you open Stash Bot, Stash tells you what it would send and asks whether to turn it on. Nothing is sent before you say yes. After that, opening it asks its server how many playlists you have left, with a random id or a supporter's pass, and what you type and your listening are sent each time you ask for a playlist or a change to one. In versions up to 0.9.129, Stash shows a note instead of asking, and checks how many playlists you have left when you open it.
- **Stash Bot's server** (`playlists.stashfm.app`, a Worker the project runs): it gets your request from the app and passes it on to Anthropic (`api.anthropic.com`), without your IP address or an id.
- **What a request holds**: what you type; how many songs you want and how new they should be; the artists and playlists you pick to build around, with each playlist's name and up to 50 of its songs; and the names, notes and up to 150 songs of the last 6 playlists it made for you, so a new one isn't the same again. For a change, also the playlist as it is and the songs you took out.
- **The summary of your listening** that goes with it: how many songs, likes and plays you have and since when, your top genres, the artists and songs you play most, the songs you played or liked lately, liked songs you haven't played in a while or ever, artists you've stopped playing, what you skip early, and which artists you play at which time of day. It's names, counts and how long ago, for about 300 songs at most. Any song in your library can be in it, by title and artist, also one from your own files. Songs from your cloud storage are left out; versions up to 0.9.129 could include them. Your name, accounts, logins, files and location are never in it.
- **What the server keeps**: none of your request and none of the playlist, not even in a log. It counts how many playlists were made and what they cost: per week under a random id your phone made for this alone or, for supporters, per month under an id made from a hash of your Ko-fi email. For everyone else it also counts per week how many came from your connection, under a hash of its IP address that changes every week. A nightly clean-up deletes the counts per connection once their week is over; the owner could still restore them from Cloudflare's database backups for up to 30 days. Nothing deletes the other counts yet.
- **What Anthropic keeps**: that's up to Anthropic. Its terms for services like this one say that it deletes requests and answers within 30 days, or later when its safety rules or the law ask for it, and that it doesn't train its models on them by default.
- **On your phone**: the playlist, what you asked for and Stash Bot's notes stay in the app, so you can open the playlist again. To check that new songs are real, Stash looks up the artists and songs Stash Bot suggests on Last.fm, through the proxy described above.

### Cloud storage hosts

Only after you connect a provider, and only in builds and on the web player where that provider is turned on. What each one is asked for and what it's sent is under [Your cloud storage](#cloud-storage).

- **Dropbox** (`www.dropbox.com` for its sign-in page, `api.dropboxapi.com`, and the `*.dropboxusercontent.com` links your files are read from).
- **OneDrive** (`login.microsoftonline.com` for the Microsoft sign-in, `graph.microsoft.com`, and the download host each file's link points to, such as `*.files.1drv.com`, `my.microsoftpersonalcontent.com` or `*.sharepoint.com`).
- **Google Drive** (`accounts.google.com` for the Google sign-in, `www.googleapis.com` for the songs you picked and, if you ask the app to, for saving your downloads to it, and `oauth2.googleapis.com` to revoke access; in the app the sign-in and file picker are Google Play services' own, on the web the picker loads from `apis.google.com` and `docs.google.com`).

### Updates and housekeeping

- **GitHub** (`api.github.com`): the update checks, for Stash itself and for yt-dlp's nightly builds, at every cold start and daily.
- **GitHub release downloads** (`github.com`, `release-assets.githubusercontent.com`): a newer yt-dlp nightly build when there is one, and a helper script yt-dlp needs for YouTube playback. These are fetched whether or not you use streaming.
- **`stash-tipjar.rawnaldclark.workers.dev`**: the public supporters list behind the supporter pill on Home. Fetching the list tells it nothing about you. If you tap that you already support Stash, the app sends it your Ko-fi email, then the 6-digit code it emails you, and gets back a supporter code with nothing about you in it. The 6-digit code works for 10 minutes and is deleted within a day. Which supporter code belongs to which email is kept for good. Both are kept only as keyed hashes. A supporter's app also sends that supporter code here when you open Stash Bot, for a pass that lasts as long as your support covers.

### Album art

- **Album art and artist photos** load straight from the service they come from: Spotify (`i.scdn.co`, `mosaic.scdn.co`, and `*.spotifycdn.com` hosts such as `pickasso.spotifycdn.com` for its mixes), YouTube (`i.ytimg.com`, `lh3.googleusercontent.com`, `yt3.googleusercontent.com`, `yt3.ggpht.com`), Last.fm (`lastfm.freetls.fastly.net`, `lastfm-img.freetls.fastly.net`), Qobuz (`static.qobuz.com`), SoundCloud (`*.sndcdn.com`) and JioSaavn (`c.saavncdn.com`). A short song link or a Deezer link can also bring a cover from Deezer (`cdn-images.dzcdn.net`, `e-cdns-images.dzcdn.net`). A playlist cover loads from whatever image address its service hands back. Each image host sees your IP address, as with any image on the web.
- **Covers in Your record** (`api.deezer.com`, then `itunes.apple.com`): the plays you import have no covers, so Your record and its card on Home look them up by artist and album or song name, first at Deezer, then at Apple. The images come from `*.dzcdn.net` and `*.mzstatic.com`.
- **Covers you look for** (`itunes.apple.com` and `api.deezer.com`): only when you tap "Find other covers" while you edit a song. Both are sent the title and artist in the sheet, with no account or key. The covers they find load from Apple (`*.mzstatic.com`) and Deezer (`cdn-images.dzcdn.net`, `e-cdns-images.dzcdn.net`). Each sees your IP address, as with any website.

<div id="cloud-storage"></div>

## Your cloud storage (Dropbox, OneDrive, Google Drive)

You can play music you keep in your own Dropbox, OneDrive or Google Drive, in the Android app (Settings › Accounts) and in the web player at `play.stashfm.app` (Settings › Cloud storage). Each provider appears only in builds where it's turned on, and nothing is contacted until you connect it.

Your browser or phone talks to the provider directly. Your sign-in, your file list, tags, covers and the audio go straight between the provider and you, and no Stash server, the web player's own included, ever sees a token, a file name or a byte of audio. What your songs are called is used like any other song's: see [What else uses a song's title and artist](#what-else-uses-a-songs-title-and-artist).

### What each provider is asked for

- **Dropbox**: read-only access, `files.metadata.read` and `files.content.read`. Stash lists the folders you pick and reads the songs in them.
- **OneDrive**: read-only access, `Files.Read`, plus `offline_access` (to stay signed in) and `User.Read` (to show which account is connected). Stash lists the folders you pick and reads the songs in them.
- **Google Drive**: `drive.file`, which lets Stash see only the files you pick in Google's own file picker, and nothing else in your Drive. The same permission lets Stash create files and see the files it created. The app uses that only when you ask it to save your downloads (below); otherwise Stash only reads the songs you picked. It never changes, moves or deletes any file it didn't create.

Stash never writes to your Dropbox or OneDrive.

### Saving your downloads to Google Drive (app only)

Only if you ask: "Save to Google Drive" in a song's, album's or playlist's menu, or the "Back up my downloads to Google Drive" switch in Settings › Accounts (off by default). Then:

- The app uploads the songs it downloaded, straight from your phone to Google, into a folder called **Stash** in your Drive (Stash › artist › album). Songs from All Songs and songs already in your cloud are never uploaded.
- Each file is labelled in Drive with a private tag only Stash reads (that it came from Stash, and the song's ISRC or its artist, title and length), so the same song isn't uploaded twice and your other phones signed in to the same Google account find it.
- Uploads follow the Sync tab's Wi-Fi only setting, and pick up where they stopped after a dropped connection.
- Stash never deletes anything from your Drive, with one exception: a file it has just uploaded that arrives damaged (its checksum doesn't match) is removed and sent again. Removing a download from your phone, or disconnecting, leaves the Drive copy where it is.


### What Stash reads, and where it's kept

- **File names and details** (name, size, when it changed, and a version or checksum) of the songs in the folders you pick, or the songs you pick in Google Drive, so Stash can list them and notice when one is added, changed, trashed or removed.
- **The start of each new or changed song** (a few hundred KB, sometimes its end too), for its tags (title, artist, album) and its cover.
- **The song itself**, when you play it or, in the app, download it.
- **Your account's name and email**, only to label the connected account in Settings.

The app checks your picked folders and songs for changes about twice a day, and when you tap Rescan now; the web player checks when you open it, at most every 3 hours. The provider sees which of your files are opened, and your IP address, as with any app you connect to it.

All of this stays on your phone or in your browser. In the app, the sign-in tokens are stored encrypted with Google's [Tink](https://developers.google.com/tink), keyed in Android's hardware-backed Keystore, and are sent only to the provider they came from. In the web player, the tokens, the song list and the covers are kept in that browser's IndexedDB, for stashfm.app only. Google Drive songs in the web player play through the player's own service worker, which runs in your browser and adds your Google token to the request to Google; it keeps nothing.

Your files, their names and your sign-in are never sent to Stash's servers or to anyone but the provider. Stash never uses data from your cloud storage for advertising, never sells it, never trains AI or machine-learning models with it, and no person reads it.

### What else uses a song's title and artist

Once a cloud song is in your library, Stash uses its title, artist and album the way it does for every other song, each time for something you see in the app. Your files and your account with the provider are never part of it.

- **Without asking**: they go to the services under [Lyrics](#lyrics), to find its words, and to the ones that supply covers and artist photos. While Stash Mixes is on, they also go to Last.fm, through the project's proxy, to find similar music.
- **Only if you use it**: scrobbling and Discord show what you play, and a mix, a post or a private session shows the songs you put in it. With a Stash account they're in your library on the sync Worker, end-to-end encrypted.
- **Never**: a cloud song isn't part of what Stash Bot is sent (versions up to 0.9.129 could include it), isn't looked up at Qobuz or the project's Tidal relay, and is never swapped for a copy from somewhere else.

### Disconnecting and revoking access

- **In Stash**: Disconnect in the app's Settings › Accounts, or in the web player's Settings › Cloud storage. Stash forgets the tokens and removes that account's songs from your library; songs the app already downloaded stay on your phone as ordinary files, and songs it saved to your Google Drive stay in your Drive. The web player also asks Dropbox and Google to revoke its token when you disconnect.
- **At the provider**, which removes Stash's access everywhere at once: [Google Account › Third-party connections](https://myaccount.google.com/connections), [Microsoft account › Apps and services](https://account.live.com/consent/Manage), or [Dropbox › Connected apps](https://www.dropbox.com/account/connected_apps).

### Google API Services

Stash's use and transfer to any other app of information received from Google APIs will adhere to the [Google API Services User Data Policy](https://developers.google.com/terms/api-services-user-data-policy), including the Limited Use requirements.

## What runs without being asked

Some of the requests above happen without you tapping anything. These are all of them, grouped by what turns them off.

**Every time Stash starts**, with no setting to turn it off:

- A visitor id from `music.youtube.com` and a security check with `www.youtube.com`, so YouTube playback starts sooner. This runs even if you never play anything from YouTube.
- With a connection: a warm-up request to `music.youtube.com`, the Stash and yt-dlp update checks on `api.github.com` (a newer yt-dlp is downloaded from GitHub when there is one), and a test run of yt-dlp on one public YouTube video, through `www.youtube.com`.
- In the official release build, the Tidal relay config, then every 6 hours while Stash runs.
- A fill-in for missing album art on downloaded songs. Their artist and title go to Last.fm through the proxy, or Stash uses the song's YouTube thumbnail from `i.ytimg.com`.
- On Wi-Fi, an artist-photo lookup that sends `music.youtube.com` the name of each artist in your library that has no photo yet. It also runs after each sync.
- Downloads you started that are still waiting are picked up again, and retried later.
- If you follow shared mixes, a check for new versions, at most every 6 hours.

**On a schedule**, with no setting to turn it off:

- Daily: the Stash and yt-dlp update checks.
- Once after each app update, with a connection: album art for downloaded songs whose files don't carry their tags yet, from the hosts listed under Album art.
- Twice a day, while you have cloud storage connected: a check of your picked folders or songs for changes, with that provider only (see [Your cloud storage](#cloud-storage)).

**While a song plays and Stash is on screen**: its lyrics, from the hosts listed under Lyrics, and the back cover and inside pages of its album and the next one, from MusicBrainz, the Cover Art Archive and Discogs. Data saver holds the covers back on mobile data.

**While Stash Mixes is on**, which is the default (turn it off with "Stash Mixes (beta)" in Settings › Library & Storage):

- At each launch and daily: the artists and songs you've played most in the last day or two, your longer-term top artists and songs, and your top genres go to Last.fm's similar-artist, similar-song and genre lookups, through the proxy.
- Daily, on the network your download setting allows (Wi-Fi while charging, by default): the artist and title of each downloaded song that has no genre tags yet go to Last.fm, through the proxy, for its tags.
- Neither needs a Last.fm account. If the proxy fails, these go to Last.fm directly.
- With Last.fm connected, your top artists and songs are also read from your account, and your downloaded songs are looked up daily under your username, straight from `ws.audioscrobbler.com`.

**While Lossless is on**, which is the default:

- With Download on, after downloads finish: a pass that looks for FLAC copies of downloaded songs that came in lossy, through your Qobuz account if you connected one, then Tidal.

**Only if you turn it on**: Auto-sync, which syncs your library on the days and at the time you pick; and scrobbling, likes mirroring, YouTube Music history, Discord Rich Presence, SoundCloud, casting, Stash Bot, cloud storage, and a Stash account or linked devices, as described above.

Opening Home also loads the Qobuz rows, unless you've turned them off, and the supporters list.

## This website

The site's own pages run no analytics and load their fonts and images from stashfm.app itself, nothing from anyone else. They set cookies only when you ask for a sign-in code or sign in (below). The site is hosted on Cloudflare. Cloudflare's security features can set a cookie of their own, but only if they're turned on for this domain. The Download button takes you to GitHub, where the app is published.

Shared song pages, at `stashfm.app/t` and at the share Worker's first address, come from the share Worker described above. They set no cookies and run no analytics either, but they show the song's album art straight from where it's hosted (Spotify, YouTube, Last.fm, Qobuz, JioSaavn or Deezer). So your browser loads that image from there, and that service sees your IP address. To find the art, the Worker may look the song up on Spotify or Deezer by its Spotify id or ISRC; that request comes from the Worker, not your browser. Shared mix and private session invite pages show no images.

### Early access and signing in

The Stash web player is in early access, and you sign in to it here: people who have supported Stash are on the list as a thank-you, and anyone else can ask to be added. Now and then it's opened to everyone for a limited time, and the home page says until when. This is only about the web player; the website itself and the app need no sign-in.

- **The access list** holds a scrambled form of each email address (a hash), never the address itself, with where it came from (Ko-fi, an approved request, or added by hand) and when. A plain hash can't be turned back into an address, but anyone holding a copy of the list could check whether an address they already know is on it. So the hash is keyed with a secret (a "pepper") that only the project's Workers hold, and without that secret the list can't be checked that way. Ko-fi's notice of each donation includes the donor's email. To add up an email's donations toward $5, the project's tip jar Worker keeps the amount of each one made while that email isn't on the list yet, with the time, under the email's keyed hash and Ko-fi's id for that donation. Once they reach $5 it puts the hash on the list. Those amounts are kept for good, unless you ask for that email to be taken off the list (below): that deletes them too, whether or not it had reached $5. Past Ko-fi supporters were added from Ko-fi's records. GitHub Sponsors and PayPal supporters are added by hand. When a maintainer adds you or approves your request, the list also notes which maintainer did it (their address, not yours) and when.
- **Open windows**: while the web player is open to everyone, anyone can ask for a code, and signing in keeps the same keyed hash of your email, with the time, as an open-window sign-up. It's kept apart from the access list, and it stays after the window closes until a maintainer either adds it to the list (noting which maintainer did it) or removes it. While a window is open, the site also counts how many codes it sends each day to addresses that aren't on the list, as a plain number, to cap them.
- **Signing in**: you type your email, and if it's on the list (or a window is open), an 8-digit code is emailed to you from `access@stashfm.app`. The code is sent through Cloudflare's Email Service, which handles your address to deliver it, and it's in the email's body, not its subject. It only works in the browser where you asked for it, so nobody else can use it, or use it up with wrong guesses. The page says the same thing whether or not your email is on the list, so it doesn't tell anyone who has access. Only scrambled forms of your codes are kept, each for 10 minutes, along with how many codes went to that email in the last hour (by its hash), to stop floods. Your IP address is used for rate limits and isn't stored.
- **The cookies**: asking for a code sets `stash_signin`, a random id that ties the code to that browser. It holds nothing about you, is sent only to stashfm.app's sign-in pages, and lasts 30 minutes; signing in deletes it. Signing in sets `stash_access`, which holds the hash of your email and an expiry date, signed so it can't be forged, and is sent only to stashfm.app. A session lasts 90 days unless you're taken off the list, which ends it within a few minutes. Signing out, at the bottom of the home page, deletes it from that browser. The site sets no other cookies.
- **Asking for access** keeps the email and note you send until one of the project's two maintainers answers, and deletes them after 30 days if nobody has. If you're let in, you get one email saying so, and only the hash of your address stays.
- **The monthly goal** adds up the month's donations: Ko-fi's automatically, and GitHub Sponsors and PayPal by hand. Its entries keep each amount and where it came from, not who gave it. (The amounts kept toward $5, above, are separate: those are tied to the keyed hash of the donor's email.)
- **To be taken off the list**, or to have a request deleted, email `access@stashfm.app`. Mail to that address is forwarded to the maintainer's own inbox.

## Security

Found a security issue? Please don't post it publicly. Use the disclosure process in [SECURITY.md](https://github.com/rawnaldclark/Stash/blob/master/SECURITY.md), which starts with a [private security advisory](https://github.com/rawnaldclark/Stash/security/advisories/new).
