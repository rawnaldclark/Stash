# Checks for test build 29

On the Pixel 5 only. The app: branch test/android-dec24, commit 5eb372be8, run 52892053091 (Unit tests), file stash-debug-apk. Only what's here: it's what is new since test build 28. It goes over the app on the phone and keeps the data (library version 84, version code 166 as before, so `adb install -r`). Nothing gets merged by this list itself.

New in it: what test build 28 showed. View Album for a song kept on its own single, and for one whose album the search doesn't list; the player that left the screen on quick swipes up; Up next that closed when flicked on at its end; shuffle turned on over the paused song after a fresh start; "bad guy" as the version with Justin Bieber; a new mix that swapped its first songs while it filled.

Copy the app's data first and put it and every setting back at the end. Post nothing, vote for nothing, ask Stash Bot for nothing. For each check: passed, failed or not tried, what you saw, and for what fails a picture and the log around it.

What each check lets go in:

- F3 to F8, P1 to P3, H1 to H5 and B1: the branch claude/android-dec24-list-fa0i4s (no pull request yet). H5 also needs claude/radio-tab-1075-rrlykw (live radio) beside it.
- M1: the branch claude/new-mix-first-songs, on top of claude/new-mix-faster-search.

"A fresh start" below means: pause, close the app from the list of recent apps, `adb shell am force-stop com.stash.app.debug`, then open it.

## 1. View Album

F3. "Blinding Lights" by The Weeknd, its menu, View Album: from a playlist, and from Now Playing. WANTED: After Hours opens, five times of five. Write down how long it takes from the tap (up to 10 seconds is allowed, 2 or 3 is what I expect).
F4. "Flowers" by Miley Cyrus. WANTED: Endless Summer Vacation, and never Plastic Hearts.
F5. Shape of You, Viva la Vida, Say So and Circles once more. WANTED: the same pages as in build 28 (÷, Viva La Vida, Hot Pink, Hollywood's Bleeding).
F6. Three more songs whose row names an album called like the song itself, from three acts: write down the song, the album its row names and the page that opens. WANTED: an album the song is on (look at the page's own list of songs), or its single where the song is on no album.
F7. A song that gave its album its name, played from that album (After Hours itself will do): that album opens. Two songs from the middle of an album: that album.
F8. In airplane mode, "Blinding Lights": the library's own album page, or a line that it couldn't be found.

## 2. Swipes

P1. Now Playing open, on a song without a "View lyrics" line and on one with it: three quick swipes up in a row (`input swipe 450 1950 450 750 70`, three times), four rounds of it. WANTED: the player gives a little and comes back each time: Dismiss, Queue and the menu are on the screen. On the song with lyrics the lyrics may open instead; Back closes them. Then one swipe down closes the player to the bar, and one swipe up on the bar opens it.
P2. Up next, on a queue longer than the screen: swipe to its end, then four quick swipes up in a row (the same command, four times), four rounds of it. WANTED: Up next stays open, at its end. A swipe down in the middle of the list scrolls it; at its top a swipe down closes it, and so does the X.
P3. The same four quick swipes up at the end of a song's menu, of Save to playlist, and of Settings' longest sheet. WANTED: each stays open. Each still closes with a swipe down, with Back and with a tap beside it. A sheet that opens at half height still goes to its full height with one swipe up.

## 3. Shuffle over the paused song

H1. Shuffle off, repeat off, a playlist of 20 songs or more, its seventh song playing. A fresh start. Don't press Play: open Now Playing and Up next, and turn shuffle on. WANTED: Up next is shuffled at once, with every other song of the playlist in it, and nothing starts to play. Write down its first six. Then Play. WANTED: the same six in the same order, with no jump of the artwork or of the list while it starts, and Next goes through three of them as listed. Turn shuffle off: Up next is back in the playlist's own order.
H2. The same up to the shuffled list, but instead of Play tap its fourth song. WANTED: that song plays, and the ones after it are the fifth, sixth and seventh of the list as it was. Once more with Next instead: the first of the list, still paused.
H3. A fresh start with shuffle already on. WANTED: Up next is shuffled before Play, and Play keeps that order. Another fresh start, shuffle off before Play: the playlist's own order, on the same song. Shuffle on and off three times quickly: the last press counts, and no song is missing.
H4. After the player has shut down by itself (pause, home screen, wait 6 minutes, open the app), with shuffle on: write down the first six of Up next, then Play. WANTED: the same six. Then a radio started from an artist, the same wait, shuffle on and off before Play: its songs are as they were.
H5. Shuffle on, a playlist playing, then a live radio station, then stop it. WANTED: the playlist is back with Up next as it was before the station (this shares its code with H1).

## 4. "bad guy"

B1. In a copy of the database: `SELECT song_key, remote_id, title, artist FROM addon_refs WHERE title LIKE 'bad guy%' OR song_key LIKE '%bad guy%'`. The phone keeps a match for 30 days, so take that row out of the app's database first (with the app closed), or the old match plays again. Not downloaded, "bad guy" by Billie Eilish from Search or a playlist, lossless streaming on. WANTED: her own version, not the one with Justin Bieber, and the new row's title says so. Then "bad guy (with Justin Bieber)" itself, if Search lists it: that one plays with him. Two more songs that also exist with a guest, of your choice: write down which version was asked for and which played.

## 5. A new mix while it fills

M1. New mix, two genres you have many songs of (Rock and Folk will do), 30 songs, half new. As soon as it opens, write down its songs (or read them from a copy of the database: `SELECT p.position, t.id, t.artist, t.title FROM playlist_tracks p JOIN tracks t ON t.id = p.track_id WHERE p.playlist_id = ID AND p.removed_at IS NULL ORDER BY p.position`), press Play and let the first song play past its half. When the page says it's done, read them again. WANTED: every one of the first songs is still in the mix, and Up next holds no song that the mix no longer has. Twice, with other genres the second time. Then Refresh this mix: its songs may change now.

Then the data and every setting back as they were.
