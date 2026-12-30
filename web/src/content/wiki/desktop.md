---
title: Stash on your computer
menu: Windows, Mac and Linux
description: Install the desktop app on Windows, Mac or Linux, bring your phone's music over, and what it can't do yet.
group: devices
order: 3
words: [pc, windows, mac, macos, linux, ubuntu, appimage, deb, dmg, exe, desktop, laptop, smartscreen, gatekeeper, usb, transfer, wine, update]
related: [stash-account, web-player, storage]
---

The desktop app plays your own music files, your Stash library and streams. It's free.

## Install it on Windows

You need Windows 10 or 11.

1. Download the file that ends in `x64-setup.exe` from the [desktop releases page](https://github.com/rawnaldclark/stash-desktop/releases) and run it.
2. If you see **Windows protected your PC**, click **More info**, then **Run anyway**. That shows because the installer isn't signed yet.

## Install it on a Mac

You need macOS 15 or newer and an M1 chip or newer.

1. Download the file that ends in `.dmg`, open it, and drag Stash to **Applications**.
2. Open Stash. Your Mac says it can't check the app. Click **Done**.
3. Go to **System Settings › Privacy & Security** and click **Open Anyway**.

After an update, your Mac also asks for your login password before Stash opens. That lets the new version read the sign-ins the old one kept. Type it and click **Always Allow**.

## Install it on Linux

You need a 64-bit Intel or AMD computer.

- **Ubuntu 24.04 or Linux Mint 22:** download the file that ends in `.deb` and open it.
- **Debian 13, Fedora 43, Arch or anything as new:** download the `.AppImage`, allow it to run in its **Properties**, and open it.

Ubuntu 22.04, Debian 12 and Linux Mint 21 are too old for it. Use the Linux version rather than running the Windows one through Wine.

If the window stays white, start Stash from a terminal and put `WEBKIT_DISABLE_DMABUF_RENDERER=1` in front of the file's name.

## Bring your music over from your phone

**On Windows, with a cable:**

1. Connect the phone and choose **File transfer** in its USB notification.
2. On the phone, go to **Settings › Library & Storage** and tap **Send to computer**.
3. Open Stash on the computer and choose which songs to take. Likes, playlists and plays come along.

**On Mac and Linux, or without a cable:** on the phone, use **Settings › Library & Storage › Export for Stash on the web**, copy the file to the computer, and import it in **Settings › Library**. This brings likes, playlists and plays, not the audio files.

After that, sign in to the same [Stash account](/wiki/stash-account) on both to keep them in step. Bring your library over first, then sign in.

## Where do songs come from on the computer?

From your own folders, which you add in **Settings › Library**, and from YouTube Music, which is built in. Every other source is an add-on you add yourself in **Settings › Sources**.

## How do I update it?

Download the new version and install it over the old one. Your library stays. There are no automatic updates yet.

## Where is my library file?

| System | Location |
| --- | --- |
| Windows | `%LOCALAPPDATA%\Stash\library.db` |
| Mac | `~/Library/Application Support/Stash/library.db` |
| Linux | `~/.local/share/Stash/library.db` |

Uninstalling leaves it there. Keep a copy somewhere safe.

## Is there anything the phone app can do that this can't?

Yes, for now: 432 Hz tuning, automatic updates, and copying downloads by cable on Mac and Linux. In return, it can edit tags, make smart playlists and playlist folders, and be used entirely from the keyboard: **Ctrl+K** finds anything.

## Show my song on Discord

Turn on **Settings › Scrobbling › Show what I'm playing on Discord**. The Discord app has to be open on the same computer.

## Report a problem with the desktop app

Use its own [issues page](https://github.com/rawnaldclark/stash-desktop/issues), and say which system you're on.
