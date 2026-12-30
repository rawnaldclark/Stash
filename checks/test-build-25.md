# Checks for test build 25

On the Pixel 5 only. The app: branch test/android-dec24, commit 324e9307a, run 52732404409 (Unit tests), file stash-debug-apk. Do this list after test build 24's, the wording's and the genre's, and only what's here: it's what is new since then. It goes over the app on the phone and keeps the data (library version 84, version code 166 as before, so `adb install -r`). Nothing gets merged by this.

New in it: Discogs' pictures through Stash's own server, the Sound sheet at every text size, Community's new look, three small fixes, and five faults found in the lists before. The song editor's newest and Mornye's pieces on today's master are in it too, with nothing of their own to check here.

Copy the app's data first and put it and every setting back at the end. Post nothing, vote for nothing, ask Stash Bot for nothing. For each check: passed, failed or not tried, what you saw, and for what fails a picture and the log around it. Part 5 resets the sync, so it comes last.

## 1. Discogs' pictures, right after the install

BEFORE installing, in the app that's on the phone now (no test build so far has the Discogs server, and neither has 0.9.130): Settings, Appearance, Discogs art stays on, don't touch it. Play The Life of Pablo (Kanye West) until `adb logcat -s BackCover` says back=false for it (no line at all: it was looked up before, fine). Then install 25 over it, no uninstall. If Stash won't start, put the old app and the copy back and stop here.

D1. The update. Don't touch Discogs art. Play The Life of Pablo again. WANTED: "back=true (Discogs)" within 5 minutes ("lookup failed" is a busy MusicBrainz, it tries again after 2).
D2. The credit, framed cover. Full art off, Cycle album art on. Leave The Life of Pablo playing and don't touch the art. WANTED: "Data provided by Discogs" stands under the art from the moment a Discogs picture fades in until it has faded out. On the front cover it's gone.
D3. Bakesale (Sebadoh), the same way: its back is the archive's, so no line there; its pages are Discogs', so the line is there.
D4. A tap on the line opens the album's page on discogs.com. A tap on the art still turns it to the front.
D5. Turn the back up by hand and swipe slowly from Bakesale's back to its first page. WANTED: the line is up as soon as the page peeks in.
D6. Full art on. WANTED: the line is there with each Discogs picture, also while it fades to the front. Nothing invisible under the art opens Discogs.
D7. Largest text size, framed cover. WANTED: the line doesn't cover the title.

## 2. The Sound sheet and the largest text

E1. Now Playing, menu, Equalizer, at font size 1.3, 1.5 and 2.0 (`adb shell settings put system font_scale 2.0`). WANTED: every word whole ("Bass", "Treble", "0 dB", "Equalizer off.", "Save as look"), the graph's numbers don't lie over each other, and both volume sliders can be used. At 1.0 the sheet looks as before.
E2. At 2.0, a look saved under a long name. WANTED: "Saved as" shows the name whole.
E3. At 2.0, drag a point of the graph at both ends. WANTED: the bubble over the finger is whole.
B1. Still at 2.0, a song playing. WANTED: the mini player is taller, title and artist are both whole, the cover sits in the middle of its height, and the last row of a list isn't hidden behind it. At 1.0 it looks as before.
B2. Still at 2.0: tap the mini player, then pull the player down again. WANTED: the cover flies from its place and lands back in it, without a jump.
B3. Still at 2.0, each of the five tabs. WANTED: Home, Library, Search, Sync and Settings can be read whole, none touches the edge. Then the smaller display with it (`adb shell wm density 340`, back with `wm density reset`): the same.

Font size back to 1.0.

## 3. Community's new look

It passed on this phone before 0.9.130 was joined in.

C1. Home: Community's row shows one cover and its sentence, with three more under it. Left alone it moves on every 7 seconds; after a tap it stays. No stutter while Home scrolls past it.
C2. Tap one that waits: it comes to the front and nothing plays. The round button plays it in place and turns to Pause.
C3. See all, dragged up slowly and back down: one row of chips all the way, never over "Post something", and it stops under the clock beside Back.
C4. A post's page and a station's page: cover at the top, Back readable over it, the songs under it. In See all, Live: the sessions list opens, and Private sessions still start from the player's menu.
C5. Font size 2.0: Community's row on Home and See all can be read, nothing lies over something else. Back to 1.0.

## 4. Faults from the lists before

Use only songs you downloaded for this, so no file of the listener's own can be lost.

B4. Download two songs from Search, like one of them. On Your Downloads' own page, hold the liked one > Delete. WANTED: the question says that a song also in Liked Songs or another playlist only leaves Your Downloads and its file stays. Delete it: the line says "Removed from Your Downloads. It stays on your phone, for Liked Songs or another playlist.", and it still plays offline in Liked Songs. Delete the other one: "Deleted from your library.", its file is gone.
G2. Lossy fallback. Lossless on, lossy fallback off, on Wi-Fi: download songs that no lossless source has until one or more wait for lossless. Switch the lossy fallback on and touch nothing else. WANTED: they start by themselves within a few seconds. Then Pause downloads with songs still waiting, switch it off and on again. WANTED: nothing starts until Resume.
G3. A new playlist with two downloaded songs, one of them liked. Delete Playlist & Songs, no block tick. WANTED: "Deleted 1 song. Kept 1 song that's in Liked Songs or another playlist." Again with only the liked one in it. WANTED: "Playlist deleted. Its song stays: it's in Liked Songs or another playlist."
G4. Only if YouTube refuses the phone's searches again (don't provoke it): search for an album. WANTED: above the albums, "YouTube Music isn't answering right now, so songs are missing." with "Try again", and the keyboard's Search key asks again too. When YouTube answers, the line isn't there.
G5. "Blinding Lights" by The Weeknd, song menu > View Album. WANTED: not the Instrumental single. Write down the title of the page that opens and the album name the song shows. The same for two songs from an album: their album opens as before.

## 5. The first sync (resets the sync, so last)

G1. As S5 of test build 22's list: with Stash Bot's three playlists and one saved album in Library (save the album from Search; ask Stash Bot for nothing new), each with its Download on, stop the app, empty the table sync_history and move files/datastore/sync_preferences.preferences_pb away. Open it, Sync > Sync, pick Save to this phone, Sync now. WANTED: nothing from Stash Bot's playlists or the saved album is queued; all of them are still in Library, with their Download off. Switch Download on for one. WANTED: only its songs are queued. Stop them with Clear queue, and what the account's own playlists queue too.

Then the data, the font, the display size and the settings back as they were.
