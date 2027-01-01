---
title: Install and update
description: How to put Stash on your Android phone, keep it up to date, and what to do when the install fails.
group: start
order: 2
words: [apk, download, sideload, obtainium, version, unknown sources, android 8, upgrade, downgrade, older version, fire stick, tablet, chromebook]
related: [setup, backup, fix]
---

You need a phone or tablet with Android 8.0 or newer. The download is about 85 MB.

## Install Stash

1. On your phone, open [stashfm.app](/) and tap **Download**. You get a file called `Stash.apk`.
2. Open the file. If Android says it can't install apps from this source, tap **Settings**, allow it for your browser, and go back.
3. Tap **Install**, then open Stash.

The same file is on the [releases page on GitHub](https://github.com/rawnaldclark/Stash/releases/latest), next to the notes for each version.

## Where is it safe to download Stash?

Only from [stashfm.app](/) or [GitHub](https://github.com/rawnaldclark/Stash/releases). Copies on other sites and app stores aren't from us, may be old, and may have been changed.

## Update Stash

Stash looks for a new version once a day and each time you open it. When there is one, a sheet shows what's new:

- **Update now** downloads and installs it. The first time, Android asks you to turn on **Allow from this source** for Stash.
- **Later** asks again tomorrow.
- **Skip this version** stays quiet until the next one.

To look yourself, go to **Settings › About & Help › Check for updates**. Your library, downloads and settings stay as they are.

## Update with Obtainium

If you use [Obtainium](https://obtainium.imranr.dev/), add `https://github.com/rawnaldclark/Stash` there and it tells you about every release.

## Can I go back to an older version?

Not without losing your library. A new version upgrades your library, and an older one can't open it, so you would have to uninstall first. Make a [backup](/wiki/backup) before you update if you think you might want to go back.

## Stash won't install

- **"App not installed" on a Chromebook, emulator or TV box.** Stash is made for ARM processors, which is nearly every Android phone. Devices with an Intel or AMD processor can't install it.
- **"There was a problem parsing the package".** The phone is older than Android 8.0, or the download stopped partway. Download the file again.
- **The update won't install over your copy.** Your copy may not be ours. Export a [backup](/wiki/backup), uninstall it, and install Stash from GitHub.
- **You're out of space.** Android needs a few hundred MB free to install an app.

## Stash closes right after it opens

Version 0.9.128 did that on Android 8 and 9. Install the newest version over it, and your library is still there.

## Does Stash work on a tablet, a TV or a Fire Stick?

Tablets work. On Android TV, the same `Stash.apk` has its own layout that you use with the remote. It's new in 0.9.130 and has been tried on one real TV so far, so [tell us](/wiki/support#report-a-bug) if something is off on yours. We haven't tried it on a Fire Stick. You can also [cast to your TV](/wiki/play-on#play-on-a-speaker-or-tv) from your phone.

## Can I build Stash myself?

Yes. [CONTRIBUTING.md](https://github.com/rawnaldclark/Stash/blob/master/CONTRIBUTING.md) has the steps. A build of your own leaves out a few services that need the project's keys.
