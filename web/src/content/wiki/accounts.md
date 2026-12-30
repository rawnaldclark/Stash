---
title: Spotify, YouTube Music and SoundCloud
menu: Connect your accounts
description: How to connect your accounts, what Stash does with them, and what to do when a sign-in fails.
group: music
order: 1
words: [login, sign in, cookie, sp_dc, session expired, reconnect, second account, brand account, banned, safe, likes, switch account, apple music, deezer]
related: [sync, privacy-safety, scrobbling]
---

All accounts are in **Settings › Accounts & Sync**. Your logins are encrypted on your phone, and each one is only ever sent back to the service it belongs to.

## Connect Spotify or YouTube Music

1. Go to **Settings › Accounts & Sync** and tap **Connect** next to the service.
2. Sign in on the page that opens.
3. Open the **Sync** tab and tap **Sync now**.

## Sign-in doesn't work

Spotify and Google sometimes block sign-ins inside an app. You can then sign in on a computer and copy the sign-in over. This copied text works like a password, so don't share it with anyone.

**Spotify**

1. On a computer, open [open.spotify.com](https://open.spotify.com) in a normal window, not a private one, and log in.
2. Press **F12** and open the **Application** tab (**Storage** in Firefox).
3. Under **Cookies**, click `https://open.spotify.com`, find `sp_dc`, and copy its value.
4. In Stash, tap **Connect** next to Spotify, then **Paste cookie**, and paste it.

**YouTube Music**

1. On a computer, open [music.youtube.com](https://music.youtube.com) and log in.
2. Press **F12**, open the **Network** tab, and refresh the page.
3. Type `browse` in the filter box and click any request in the list.
4. Under **Request Headers**, copy everything after `cookie:`. It's long.
5. In Stash, tap **Connect** next to YouTube Music, then **Paste cookie**, and paste it.

## "Session expired. Reconnect to keep syncing."

The service ended your sign-in, for example after you changed your password. Tap **Reconnect** and sign in with the same account. Until you do, nothing new comes in from that service. Your other accounts keep syncing, and nothing in your library is lost. For Spotify and YouTube Music, the **Sync** tab tells you too.

## Switch to a different Spotify account

Tap **Disconnect** on the Spotify card first, then **Connect**. If Spotify signs you straight back into the old account, choose email instead of **Continue with Google**.

If your playlists are set to **Refresh**, the new account's first sync takes the old account's playlists out of Stash. **Undo last sync** brings them back.

## Use more than one Spotify account

On the Spotify card, tap **Add another Spotify account**. You can add up to three, for a partner's account or an old one. Stash reads their playlists and liked songs, and your hearts still go to your main account.

## YouTube Music shows the wrong library

Your music is probably on another profile of the same Google account, called a Brand Account. Go to **Settings › Accounts & Sync › YouTube Music › Profile** and pick the one that has your music.

## Connect SoundCloud

Tap **Connect** next to SoundCloud, or choose **Or use a public profile** and paste the profile's address. Your likes, playlists and SoundCloud's mixes come in with the next sync. Songs play as the exact upload you liked. A song SoundCloud only lets you preview has a **Preview** badge and can't be downloaded.

## Send your likes back to Spotify, YouTube Music or Last.fm

It's off by default. Turn on **Like on Spotify too**, **Like on YouTube Music too** or **Love on Last.fm too** in **Settings › Accounts & Sync**. From then on, a heart in Stash also likes the song there, and taking the heart away takes that like back. Likes that were already there are never removed.

## Does Spotify see what I play in Stash?

No. Stash never tells Spotify what you play, so your plays there, your Wrapped and your recommendations don't change. Sending your likes (above) does help Spotify's mixes follow your taste.

YouTube Music can get your plays if you want: turn on **Add plays to your YouTube Music history**.

## Can my account get banned for using Stash?

Stash reads your library with your own login, the way your browser does. It doesn't use Spotify's or YouTube's official API, because those don't allow apps like this. That means nobody can promise you what a service will do.

What you can control: syncing only reads. The three switches that write to an account (sending likes to Spotify or YouTube Music, and adding plays to your YouTube Music history) are off until you turn them on, and each one tells you about the risk first. Discord has its own warning: see [Discord status](/wiki/scrobbling#is-the-discord-status-safe).

## Can I connect Apple Music, Deezer or another service?

Not as an account. A public Deezer playlist, album or song [opens from its link](/wiki/bring-music#add-a-playlist-album-or-song-from-a-link), and you can bring playlists over from almost any other service with a file. See [Import a playlist file](/wiki/bring-music#import-a-playlist-from-another-app).
