---
title: Fix a problem
description: Quick fixes for songs that won't play, syncs that stop, crashes, battery drain and more.
group: help
order: 1
words: [troubleshooting, error, broken, not working, crash, freeze, slow, battery, drain, background, vpn, stuck, loading, skips, stops, notification, covers missing, samsung, xiaomi, huawei, oneplus]
related: [support, online-offline, downloads, lossless]
---

Most problems go away with one of these three, so try them first:

1. **Update Stash.** Go to **Settings › About & Help › Check for updates**.
2. **Close it fully and open it again.** On the phone, **Settings › Apps › Stash › Force stop**. Your library is safe.
3. **Try another network,** or a VPN set to the United States. Some sources don't answer in some countries or on some networks.

## Songs won't play

- **On mobile data:** turn on [Stream on cellular](/wiki/online-offline#songs-dont-play-on-mobile-data).
- **Offline:** only downloads play. Switch to **Online**.
- **Everything loads forever or skips:** try a VPN set to the United States. If a VPN is already on, turn it off or pick another country.
- **One song only:** no source has it right now. Try [another version](/wiki/player#the-wrong-song-or-version-plays).
- **Downloads on an SD card:** the card or folder can't be reached. Pick the folder again in **Settings › Library & Storage**.

## Sync or music stops in the background

Some phones close apps to save battery, above all Samsung, Xiaomi, OnePlus, Oppo, Realme, Vivo and Huawei. On the phone, go to **Settings › Apps › Stash › Battery** and choose **Unrestricted**. You only do this once.

If that isn't enough, [dontkillmyapp.com](https://dontkillmyapp.com/) has the steps for your exact phone.

## Sync says it failed, or doesn't start

- **"Session expired":** tap **Reconnect** in **Settings › Accounts & Sync**.
- **"Waiting for network":** it starts by itself when you're online, or on Wi-Fi if you chose **Wi-Fi only**.
- **It stops partway:** see [the battery setting](#sync-or-music-stops-in-the-background) above.
- **Nothing happens at all:** force stop Stash and try again.

What happened in the last syncs is under **Sync › History**, with a log you can copy.

## Playlists or songs are missing

See [A playlist is missing](/wiki/sync#a-playlist-is-missing), [Songs are missing from a playlist](/wiki/sync#songs-are-missing-from-a-playlist), and after a reinstall, [My songs are still there, but Stash doesn't see them](/wiki/backup#my-songs-are-still-there-but-stash-doesnt-see-them).

## Stash uses a lot of battery

- Lower what runs in the background: set **Settings › Library & Storage › Background refresh** to **Wi-Fi + charging**, and sync once a day.
- Turn off **Ambient motion** and **Cycle album art** in **Settings › Appearance**.
- Use the newest version. 0.9.128 fixed a big drain on Home.
- Your phone's **Battery Saver** makes Stash rest its animations and background work too.

## Stash is slow or closes by itself

Very large libraries, with tens of thousands of songs, can still be slow to open. Update first, since the last few versions fixed several crashes with big libraries. If it keeps closing, send us the crash report: **Settings › About & Help › Share latest crash report**.

## Covers are missing

- **While offline:** covers of songs you downloaded with an older version may be missing. Open Stash once while online, or download the song again.
- **On many songs:** give it a few minutes after a sync. Covers come in a little later than songs.

## The notification or lock screen controls are gone

Allow notifications for Stash in your phone's settings. Some phones also hide players that are closed for a while. Play something, and the controls come back.

## A download can't be saved

- **Out of space:** free some up, then resume in **Sync › Downloads**.
- **Can't create a folder:** Stash lost its permission. Pick the folder again under **Download location**.
- **On a Pixel with 16 KB pages turned on:** Stash can't save songs in that mode yet. Turn off **Boot with 16KB page size** in the phone's developer options.

## Should I clear Stash's storage?

Only as a last step. **Clear cache** is harmless. **Clear storage** in the phone's settings deletes your library, your sign-ins and any downloads inside the app. Make a [backup](/wiki/backup) first.

## What does a VPN have to do with it?

Some places that Stash asks for songs, lyrics or albums only answer in certain countries. A VPN set to the United States makes them answer. Stash doesn't come with one, and most people don't need one. If songs load slowly with it on, turn it off again.

## Nothing here helps

[Ask us or report it](/wiki/support#get-help). A diagnostics file makes it much easier to find the cause.
