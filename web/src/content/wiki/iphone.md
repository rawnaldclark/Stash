---
title: Stash for iPhone
menu: iPhone
description: Install Stash on your iPhone, keep it working past 7 days, and see what's in it so far.
group: devices
order: 4
words: [ios, ipad, apple, app store, sideload, sideloadly, altstore, sidestore, ipa, testflight, 7 days, expired, trust, developer mode, robot, captcha]
related: [web-player, not-yet, support]
---

Stash for iPhone streams and downloads music, plays offline, and brings in your playlists from Spotify and YouTube Music. It's newer than the Android app and can't do everything that one does yet.

## Install it

You need an iPhone with iOS 17 or newer, and a PC or Mac. It isn't in the App Store, so you install it with your own Apple ID.

1. Install [Sideloadly](https://sideloadly.io) on the computer. On Windows, it also needs iTunes and iCloud from Apple's website, not from the Microsoft Store.
2. Download the file that ends in `.ipa` from the [iPhone releases page](https://github.com/rawnaldclark/stash-ios/releases).
3. Connect the iPhone with a cable, drag the file into Sideloadly, enter your Apple ID and start.
4. On the iPhone, trust your Apple ID in **Settings › General › VPN & Device Management**.
5. Turn on **Settings › Privacy & Security › Developer Mode**. The iPhone restarts and asks once more.

**Do you use AltStore Classic or SideStore?** Add this source there: `https://raw.githubusercontent.com/rawnaldclark/stash-ios/main/source.json`

## Stash stopped opening after a week

Apps installed with a free Apple ID stop after 7 days. That's Apple's rule. Install Stash again with the same Apple ID, **without deleting it first**, and your music stays. In AltStore or SideStore, tap **Refresh All** before the week is over.

## What works, and what doesn't yet?

**Works:** search, streaming, downloads, playing offline, your own music files, playlists and liked songs from Spotify and YouTube Music, your own playlists, Auto-sync, Daily Discover and your own mixes, radio, lyrics, the equalizer, crossfade, the sleep timer, AirPlay, sharing mixes, Community, sessions, backups, and scrobbling to Last.fm and ListenBrainz.

**Not yet:** a Stash account, Stash Bot, a widget, CarPlay, and languages other than English.

We tried search, streaming, downloads, lyrics, mixes, and signing in to Spotify and YouTube Music on a real iPhone. We haven't yet tried these there: posting and voting in Community, public sessions, AirPlay to a speaker, and Last.fm and ListenBrainz with a real account. If one of them fails, please [tell us](/wiki/support#report-a-bug).

## Spotify keeps asking if I'm a robot

That check is Spotify's own, and it can come back a few times. Tap **Cancel**, then **Connect**, and try again. If it still won't let you in, [copy your sign-in over from a computer](/wiki/accounts#sign-in-doesnt-work). On the iPhone, the button for it is called **Paste cookie instead**.

## Does it work on an iPad?

It's made for the iPhone. We haven't tried it on an iPad.

## Will it come to the App Store?

Not for now. You install it yourself, as above.

## Before I delete it

Disconnect your accounts in **Settings › Accounts & Sync** first. Deleting the app also deletes the songs in it.
