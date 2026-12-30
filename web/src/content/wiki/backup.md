---
title: Backup and a new phone
description: Save your library, move to a new phone, and find your downloads again after a reinstall.
group: devices
order: 6
words: [backup, automatic backup, schedule, restore, export, import, new phone, reinstall, transfer, move, lost everything, playlists gone, reset, repair, factory, migrate, zip]
related: [storage, stash-account, install]
---

## Make a backup

1. Go to **Settings › Library & Storage** and tap **Export backup**.
2. Choose what to save. **Everything** has your library, history and settings.
3. Pick a place outside the phone, such as Google Drive, or copy the file to a computer.

The backup holds the list of your songs, your playlists, likes, history and settings. It doesn't hold the audio files or your sign-ins.

Backups made before version 0.9.126 may contain sign-ins. Keep those private, or delete them and make a new one.

## Restore a backup

Tap **Import backup** in the same place, pick the file, and choose:

- **Merge into library** adds what's missing and changes nothing else. When in doubt, take this one.
- **Replace library only** or **Restore settings only** does just that part.
- **Replace everything** puts it back exactly as it was, and can't be undone.

Then connect your accounts again.

## Move to a new phone

**On the old phone**

1. If your downloads are inside the app, move them to a folder first. See [Move songs I already downloaded](/wiki/storage#move-songs-i-already-downloaded).
2. Export a backup.
3. Copy the backup and the music folder to the new phone, or put the SD card in it.

**On the new phone**

1. Install Stash and import the backup.
2. In **Settings › Library & Storage**, tap **Pick SD / folder** and choose the copied music folder.
3. Open **Library Health** and tap **Verify**.
4. Connect your accounts and sync.

With a [Stash account](/wiki/stash-account), your likes, playlists and history also come back when you sign in.

## My songs are still there, but Stash doesn't see them

After a reinstall, Stash has to be told where the files are. Pick the same folder under **Download location**, choose the same **Folder structure** as before, then open **Library Health** and tap **Verify**. Songs you have won't be downloaded again. If a few still are, merge them under **Possible duplicates**.

## I uninstalled Stash without a backup

- **Downloads in a folder or on an SD card** are still there. Follow the steps above.
- **Downloads inside the app** are gone with it. Your playlists come back from Spotify and YouTube Music with a sync, and the songs download again.
- **Playlists and likes you made in Stash** come back only from a backup or a Stash account.

## Can Stash make backups by itself?

Yes, once you turn it on.

1. Go to **Settings › Library & Storage** and tap **Automatic backups**.
2. Choose **Every day** or **Every week**.
3. Pick a folder. The first backup lands there within a few minutes.

- Each one is the same file as **Export backup** makes, so you restore it the same way.
- The newest seven stay in the folder. Stash only ever deletes backups it saved there itself.
- If the folder was moved or deleted, Stash tells you once and asks you to pick it again.

The folder is on your phone, so copy a backup somewhere else now and then, or pick a folder that another app keeps in the cloud. A [Stash account](/wiki/stash-account) also keeps your likes, playlists and history safe, and [Google Drive](/wiki/cloud#back-up-my-downloads-to-google-drive) can keep a copy of your downloads.

## Move from Android to iPhone, or back

Your playlists come along through your Spotify or YouTube Music account. The iPhone beta can't read an Android backup yet.
