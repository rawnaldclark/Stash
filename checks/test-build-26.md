# Checks for test build 26

On the Pixel 5 only. The app: branch test/android-dec24, commit 1ed6886f8, run 52783732433 (Unit tests), file stash-debug-apk. Do this list after test build 25's, and only what's here: it's what is new since then. It goes over the app on the phone and keeps the data (library version 84, version code 166 as before, so `adb install -r`). Nothing gets merged by this list itself.

New in it: a crossfade that fades at every length, the song cache's slider, five small things seen in test build 24, YouTube quality with three steps instead of five, New mix's fix for a song that came twice in a mix, and two faults at the largest text size from the wording's checks. Everything from build 25 is in it too, with the song editor and Evo's wording (#1176) as they go into master. Stash Bot's and New mix's own screens still have their texts in the code: that's right for now.

Copy the app's data first and put it and every setting back at the end. Post nothing, vote for nothing, ask Stash Bot for nothing. For each check: passed, failed or not tried, what you saw, and for what fails a picture and the log around it. For any jobscheduler command: `-n androidx.work.systemjobscheduler`. Part 5 resets the first sync's page, so it comes last. Q1 starts BEFORE the install, in the app that's on the phone now.

What each check lets go in:

- X1, X2, Y1 to Y5, L1, L2 and Q1 to Q3: the branch claude/android-dec24-list-fa0i4s (no pull request yet), together with B1 to B4 and G1 to G5 of test build 25's list.
- X3: the volume boost, #1180, beside the new crossfade.
- Z1, Z2: the branch claude/new-mix-faster-search, beside its own checks in the lists before.

## 0. BEFORE installing

Q1. The saved step. In the app that's on the phone now: Settings, Audio & Quality, write down Download quality, YouTube quality and the lossy fallback. Set YouTube quality to High (it shows with Download quality on Opus, or with the lossy fallback on). Settings, Library & Storage, Backup: export "Settings only" to a file. Then set YouTube quality to Best. Now install 26 over it, no uninstall. WANTED: YouTube quality says Max, and its sheet has three steps, Max 160 kbps, Normal 70, Low 50, with Max marked. Pick Low, then import that file with "Restore settings only". WANTED: it says Max again, not Low. Every other setting is what it was in the file.

## 1. Playback and Settings

X1. A crossfade of 1 second. Two downloaded songs in the queue, repeat off, normal speed. Settings, Playback, Crossfade on, length 1 second. Go to about 20 seconds before the end of the first song and let it run into the next, with `adb logcat -s Crossfade`. WANTED: a line "transition start" with fadeMs between 750 and 1000, and the next song goes on by itself without starting over. (Before: no such line at 1 second, the songs just followed each other.) Then the same at 2 seconds (1750 to 2000), 6 (5750 to 6000) and 12 (11750 to 12000). Once with streamed songs at 1 second. With Crossfade off: no such line.
X2. Song cache limit. Settings, Library & Storage: drag its slider to each of the six sizes and let go: 250 MB, 500 MB, 1 GB, 2 GB, 5 GB, 10 GB. WANTED: each stays where it was let go, also after leaving the page and coming back. (A smaller size drops the streamed songs played longest ago, never a download.) Once more at two other display sizes, where by calculation it failed before: `adb shell wm density 420` (500 MB, 1 GB and 5 GB jumped to the size below), then 500 (2 GB did); back with `wm density reset`.
X3. The volume boost at +6 and a crossfade of 6 seconds, two loud songs, phone volume low. WANTED: the fade is there (fadeMs 5750 to 6000), the boost is still on for the second song, and nothing in the log complains. Boost back to off.

## 2. Seen in test build 24, and at the largest text size

Y2. Settings' search with no cloud account connected: "cloud", "drive", "dropbox", "backup". WANTED: "Cloud storage" is found (it opens where an account is connected), but not "Play my cloud copies first", "Cloud folders" or "Back up my downloads to Google Drive". Any other hit opens at its row.
Y3. Play my own files first on, a playlist song that isn't downloaded but is in a scanned folder. Start a private session, play that song in it. WANTED: the quality line names the file's format and "your own file", as outside a session, not "OPUS". A song without an own file reads as before (its stream's format). End the session.
Y4. Storage used. With songs in Stash's own folder, pick a new empty folder (Settings, Library & Storage) and download two songs there. WANTED: "Storage used" is the sum of both places, for as many songs as it counts. Set the location back to internal. WANTED: the size stays about the same (the two songs still count, though they're in the folder), and the bar's "Downloads" too. Write down the figures.
Y5. A new mix, or any mix with songs that never played. WANTED: a song without a known length shows none, not "0:00", in the mix's page and in Library; once it has played its length is there. Nothing else in the row moves.

L1. Font size 2.0. A playlist's menu, Delete Playlist & Songs, and tick "Also block these songs". WANTED: the text scrolls between the title and the buttons, fades where it goes on, and can be read to its end ("... under “History, blocked songs, undo”."), and Cancel and Delete & Block are whole all the time. The same way to the last word: one song's Delete, several songs' Delete, Library & Storage's Import Backup with "Replace everything" picked, and the player's "Delete and block forever". Cancel every one. At 1.0 the questions look as before.
L2. Still at 2.0, the Sync tab. WANTED: "Downloads" is one word on one line, with what's going on whole beside it or under it; "YouTube Music" and "0 playlists · 0 mixes" are whole, and the two account cards are equally tall. Font size back to 1.0. WANTED: the page looks as before, with "Auto-sync" and its sentence on one line where they fit.

## 3. A song comes once in a mix

Online, no Stash Bot ask, nothing posted. To list a mix: `SELECT t.artist, t.title FROM playlist_tracks pt JOIN tracks t ON t.id = pt.track_id JOIN playlists p ON p.id = pt.playlist_id WHERE p.name LIKE 'House%' AND pt.removed_at IS NULL ORDER BY t.artist, t.title`.

Z1. The House mix from build 24 that holds Stardust's "Music Sounds Better With You" and its radio edit. If it's gone, or was refreshed since and has only one, skip to Z2 and say so. Write down its length and list it, press Refresh this mix, wait for "Refreshed", list it again. WANTED: that song once, whichever version, and the mix as long as before.
Z2. New mix, House, 50 songs, mostly new. When its search is over (log tag StashMixRefresh, "House Mix' search: ... songs fit"), list it. WANTED: 50 songs, and no song twice in another version (Radio Edit, Remaster, Single or Album Version, Extended Mix, Live), in brackets or behind a dash. A named remix ("... Bob Sinclar Remix") may stand beside its original, that's right. Also list Daily Discover and one mix of your own songs the same way: no song twice there either.

## 4. YouTube quality, the files themselves

Use one song of about 4 minutes that isn't downloaded yet, and remove only what these two checks download. Each time: `adb logcat -s StashDL`, download it, note the id in the line "picked STASHDL_FMT", copy the file to the PC, then remove the download and pick the next step. Compare the three files: their size, and their sound with `ffmpeg -i FILE -map 0:a -c copy -f md5 -` (the cover inside is the same each time, so go by the sound). If YouTube doesn't have a file for a song, another id comes: not a fault, write it down and take another song.

Q2. Download quality on Opus: the song on Max, on Normal and on Low. WANTED: ids 251, 250 and 249, three files with three different sounds, each smaller than the one before (for 4 minutes about 4 to 5 MB, 2 MB and 1.5 MB, beside the cover). The sheet says nothing about JioSaavn.
Q3. Download quality on Lossless with the lossy fallback on, and a song that no lossless source, Tidal or JioSaavn has (the kind G2 of build 25's list waits for). The same three. WANTED: ids 251, 250 and 249 again (141 for 251 is right on a Premium account). Before, Normal and Low gave the same file here. If the song comes from JioSaavn after all (an m4a, no StashDL line), that counts too: about 320, 160 and 96 kbps, three different files. The sheet's line under the steps: "These are YouTube's rates. JioSaavn's are 320 kbps on Max, 160 on Normal and 96 on Low."

## 5. The first sync's page (changes the app's files, so last)

Y1. The same way as W2 of build 24's list (sync_history empty, sync_preferences.preferences_pb moved away), at font size 2.0. WANTED: "Sync now" is whole at the bottom, with the line under it, and the two choices scroll above it. At 1.0 the page looks as before. Close it without choosing.

Then the data, Download quality, YouTube quality, the lossy fallback, crossfade and its length, the cache size, the display and font size, the download location, the boost and every other setting back as they were.
