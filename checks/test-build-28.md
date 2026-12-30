# Checks for test build 28

On the Pixel 5 only. The app: branch test/android-dec24, commit 65b304ec0, run 52851348018 (Unit tests), file stash-debug-apk. Only what's here: it's what is new since test build 27. It goes over the app on the phone and keeps the data (library version 84, version code 166 as before, so `adb install -r`). Nothing gets merged by this list itself.

New in it: the faults from test build 27 (Storage used, a song's length, View Album for "Blinding Lights", shuffle and repeat after a fresh start, the radio after a playlist of one song), songs added while shuffle is on, the widgets' Next right after a pause, and New mix's and Stash Bot's last words moved out of the code. Everything from build 27 is in it too. Build 27's own leftovers, Y1 and the widgets' Next while paused, passed on Dec 30 and are not here again.

Copy the app's data first and put it and every setting back at the end. Post nothing, vote for nothing, ask Stash Bot for nothing. For each check: passed, failed or not tried, what you saw, and for what fails a picture and the log around it. Y4 starts BEFORE the install, in the app that's on the phone now. "A fresh start" below means: pause, close the app from the list of recent apps, `adb shell am force-stop com.stash.app.debug`, then open it.

What each check lets go in:

- Y4, Y5, F3, S1 to S9 and G1: the branch claude/android-dec24-list-fa0i4s (no pull request yet).
- S10: that branch beside claude/radio-tab-1075-rrlykw (live radio), which changes the same code.
- W1, W2: the branch claude/new-mix-faster-search.

## 1. What failed in test build 27

Y4. Storage used. BEFORE installing, in build 27: pick a new empty folder (Settings, Library & Storage), download two songs there, set the location back to internal. Write down "Storage used": the two are missing from it. Now install 28 over it and look again. WANTED: the two songs count, so the figure is higher by their size. Then, in 28, the same with two other songs in that folder and back to internal. WANTED: the size stays about the same, in "Storage used" and in the bar's "Downloads". In a copy of the database, `SELECT COUNT(*) FROM tracks WHERE is_downloaded = 1 AND file_path LIKE 'content://%' AND file_size_bytes <= 0` gives 0.
Y5. A song without a length: `SELECT id, title, artist FROM tracks WHERE duration_ms <= 0 LIMIT 10`. Play one that is streamed. WANTED: a few seconds after it starts, its length is in the list it's in and in Library, and it's still there after a fresh start. The same with a second one while listening history is paused (Settings, Library & Storage): the length is saved, the play is not. Turn history on again.
F3. "Blinding Lights" by The Weeknd, its menu, View Album, from a playlist and from Now Playing. WANTED: After Hours opens (it may take up to 8 seconds), not the single with one song. Then three other hits whose row names an album called like the song itself: write down the song, the album its row names and the page that opens. WANTED: the album the song is on, or the single where YouTube Music lists one by that very name; never an instrumental, karaoke or remix one, nor another act's. Then two songs from an album: that album. In airplane mode, "Blinding Lights" again: the library's own album page, or a line that it couldn't be found.

## 2. Shuffle and repeat after a fresh start

S1. Shuffle on, repeat all on, a song from a playlist playing. A fresh start. The player shows that song paused, with both lit. Don't press Play: open another playlist and press Play All. WANTED: both stay lit, Up next is shuffled, and after another fresh start both are lit still. Again with a tap on a song in Library, and with a radio started from an artist. Last, after one more fresh start, the Shuffle button on the page of Spotify's liked songs: every song of that page is in Up next, not only the downloaded ones.
S2. A fresh start, and don't press Play: on the paused song turn shuffle off, then press repeat twice. WANTED: each press shows at once (all, one, off, in that order), Up next goes back to the playlist's own order, and nothing starts to play. Then Play: it goes on from the same place, as the buttons show. Once more: change both, and make another fresh start before Play. WANTED: they are as you left them.
S3. The same as S1 and S2 after the player has shut down by itself: pause, go to the home screen, wait 6 minutes, open the app.

## 3. Songs added while shuffle is on

S4. A playlist with ONE song, shuffle on, repeat off, "Autoplay radio" on (Settings, Playback). Play it and go to about 20 seconds before its end, so that the radio is added. Write down Up next, from its first song to its last. WANTED: every song the radio added is there after the playing one (before, some landed in front of it and never played), and Next goes through the first six as they are listed. The log doesn't say "shuffle order refused".
S5. A playlist of about 20, shuffle on, on its third song. Add to queue: one song from Search, then five selected songs from Library. WANTED: they are the last six of Up next, in the order they were added, and nothing else in Up next has moved. Play next on another song: it's first. Then swipe a song away in the middle of Up next and press Undo: it's back where it was.
S6. Shuffle on, a playlist whose songs are streamed. Write down the next five of Up next, then press Next five times, 10 seconds apart. WANTED: they play in that order.
S7. "Start song radio on tap" on (Settings, Playback), shuffle on, repeat off: tap a song in a list. WANTED: the radio's songs all come after it. Then Start radio from Now Playing with shuffle on: the song goes on, and all of the radio's songs come after it.
S8. Crossfade on 6 seconds, shuffle on, a playlist of downloaded songs. Let one song blend into the next, then Add to queue. WANTED: the song is last, and the rest of Up next stays as it was.
S9. A big list, All songs in Library with more than 500, shuffle on: Play All, three Next, Add to queue, Play next. WANTED: as in build 27: the added song is the last of the whole queue, the other one plays next.
S10. R1 of build 27's list once more, since two changes meet here: shuffle and repeat on, 5 songs, to 1:00 on the 3rd, note Up next, tune in to a station, Stop. WANTED: the same songs in the same order, at the same place, paused, shuffle and repeat lit. Then tune in again and press Play All on a playlist WITHOUT Stop: write down whether shuffle and repeat are as before the station. (By the code, repeat is off then. That belongs to live radio's branch.)

## 4. The home screen widgets

G1. Both widgets on. While a song plays, press the widget's pause and then its Next within half a second, before the picture changes. Five times on each widget. WANTED: the next song plays each time. Then pause, wait 6 minutes, Next: the next song plays. While a song plays, Next and pause work as before.

## 5. Words

W1. New mix: all four questions, All genres, Exact years, the three song tabs, Leave out, the length, then make a mix of 10 songs. WANTED: every line reads as in build 27. Nothing is blank, and no sign like %d or %1$s shows. One picked song says "1 song", two say "2 songs". While it fills and when it is whole, the line under its name counts right.
W2. Stash Bot, turned on but with nothing asked: the first page with its ways to start, each chip and what it opens (length, whose songs, build around, leave out), then one saved playlist with its buttons and a song's menu. WANTED: the same. Then Settings, turn Stash Bot off, open Stash Bot: the page that says what is sent reads whole, to the end. Put it back as it was.

Then the data, the download location, shuffle, repeat, crossfade, the radio settings, listening history, the widgets and every other setting back as they were.
