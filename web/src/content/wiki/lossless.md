---
title: Lossless and sound quality
description: How lossless works in Stash, the daily allowance, and what to do when songs wait or play in a lower quality.
group: listen
order: 3
signedIn: true
words: [flac, hi-res, hires, 24-bit, 192, 96, cd, lossless, tidal, qobuz, aac, opus, 320, kbps, bitrate, via yt, waiting for lossless, allowance, limit, 300, supporter, unlimited, quality, vpn, region]
related: [sound, downloads, add-ons, support]
---

Stash can stream and download lossless FLAC, up to 24-bit Hi-Res, when a source has the song that way. It's on by default, and there's nothing to set up.

## Which quality do I get?

| Quality | What it is | Size |
| --- | --- | --- |
| **Max** | FLAC up to 24-bit/192 kHz | about 140 MB for 4 minutes |
| **Hi-Res** | FLAC up to 24-bit/96 kHz | about 70 MB for 4 minutes |
| **CD** | FLAC 16-bit/44.1 kHz | about 28 MB for 4 minutes |
| **AAC 320** | Compressed, very good | about 10 MB for 4 minutes |
| **Opus** | The smallest, from YouTube | about 5 MB for 4 minutes |

These are upper limits. You get the best version that exists of the song. The line under the title in the player shows what's really playing.

Choose for streaming and for downloads separately, in **Settings › Audio & Quality**.

## Where does lossless come from?

- **Stash's own Tidal source.** It works for everyone, with a daily allowance.
- **Your own Qobuz account**, if you have a subscription. Connect it in **Settings › Audio & Quality › Lossless sources**. It's asked first and doesn't use the allowance.
- **Your own cloud files**, with [Play my cloud copies first](/wiki/cloud#play-my-cloud-copies-first).
- **Add-ons and extensions** you add yourself. See [Add-ons](/wiki/add-ons).

**Settings › Add-ons** shows the order they're asked in, and you can drag it. No Qobuz or Tidal account is built into the app.

## How many lossless songs do I get a day?

300 songs a day from Stash's Tidal source, streamed and downloaded together. FLAC and AAC both count. Songs from your own Qobuz account, your files and YouTube don't.

You can see today's number in **Settings › Audio & Quality › Lossless sources**. It starts again at midnight UTC.

## Get rid of the daily limit

Supporters who gave $5 or more on Ko-fi, all together, have no limit:

1. Go to **Settings › Audio & Quality › Lossless sources** and tap **Unlimited Tidal for supporters**.
2. Enter the email you used on Ko-fi and tap **Email me a code**.
3. Type the 6-digit code.

Gave through PayPal or GitHub instead? [Write to us on Discord](https://discord.gg/vcbjEby5PC), and we'll add you.

## Downloads say "Waiting for a lossless source"

With **Download quality** on **Lossless (FLAC)**, a song waits until a source has it in FLAC. To get it now in a smaller format, turn on **Settings › Audio & Quality › Lossy fallback**.

| It says | What it means |
| --- | --- |
| **Waiting for lossless** | No source has this song in FLAC right now. Some songs never will. |
| **Waiting for the daily reset** | Today's allowance is used up. It carries on tomorrow. |
| **Waiting for Tidal** | The source is busy. Stash tries again shortly. |
| **Not available as AAC yet** | You chose AAC 320, and the source doesn't have it that way. |
| **Waiting for Lossy fallback** | The song has no better version. Turn on **Lossy fallback** to get it. |

## Songs play "via YT" instead of FLAC

Check these in order:

1. **Settings › Audio & Quality › Lossless** is on, and **Data saver** isn't lowering it on mobile data.
2. **Lossless sources › Check again** shows your sources as **Ready**.
3. Today's allowance isn't used up.
4. You live outside the United States? A VPN set to the US fixes this for many people, because some sources are closed in some countries.
5. The song may simply not exist in FLAC there. Try a well-known one to compare.

## Upgrade songs I already have to FLAC

- **All of them:** go to **Settings › Library & Storage › Library Health** and tap **Check for upgrades**. Songs with no FLAC version are tried again after two weeks.
- **After every sync:** turn on **Settings › Audio & Quality › Upgrade to FLAC after sync**.
- **Some songs:** hold one in **Library**, pick more, and choose **Upgrade to FLAC**.

Upgrades need **Offline** mode and **Download quality** on **Lossless (FLAC)**.

## Use my own Tidal subscription

With a paid Tidal plan and the Tidal app on your phone, songs you stream can play on your own plan. Android plays the sound in the phone's Tidal app, controlled by Stash, which keeps the queue and the player.

Set it up in **Settings › Audio & Quality › Play in your Tidal app**. Android calls the permission **notification access**, and Stash only uses it to play, pause and skip in Tidal. Downloads, and songs Tidal doesn't have, play in Stash as before. The equalizer, tuning and crossfade don't work for songs that play this way.

## "One quick check" for Tidal

Stash's Tidal source will soon need each phone to pass a short check, so it isn't used up by robots. Go to **Settings › Add-ons**, tap **Check**, and it's done in a few seconds. You're asked only once.

## Is my Qobuz account safe?

Your email and password go to Qobuz once, to get a token. Stash keeps the token, encrypted, and not the password. You can also paste a token yourself. Qobuz decides what it allows on its accounts, and some people have had theirs paused after using it in other apps or through a VPN in several countries. It's your call.

## Can I hear the difference?

On good wired headphones in a quiet room, maybe. Over Bluetooth, in the car or on a phone speaker, hardly ever. **AAC 320** sounds very close and saves a lot of space.
