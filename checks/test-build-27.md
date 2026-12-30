# Checks for test build 27

On the Pixel 5 only. The app: branch test/android-dec24, commit 5355bdb51, run 52796934356 (Unit tests), file stash-debug-apk. Do this list after test build 26's, and only what's here: it's what is new since then. It goes over the app on the phone and keeps the data (library version 84, version code 166 as before, so `adb install -r`). Nothing gets merged by this list itself.

New in it: the three faults from test build 25 (the Discogs line under Full art, View Album for "Blinding Lights", Community at the largest text), live radio with what its first round on this phone found, Auto-sync's sentence, and the words of Stash Bot's and New mix's own screens moved out of the code. Everything from build 26 is in it too.

Copy the app's data first and put it and every setting back at the end. Post nothing, vote for nothing, ask Stash Bot for nothing. For each check: passed, failed or not tried, what you saw, and for what fails a picture and the log around it.

What each check lets go in:

- F1, F2: the branch claude/android-back-cover-sources-8qdfba (Discogs' pictures).
- F3: the branch claude/android-dec24-list-fa0i4s.
- F4: Community's new look, #1177.
- R1 to R8: the branch claude/radio-tab-1075-rrlykw. Live radio waits for a yes of its own.
- A1: the commit ad159992d on claude/project-thread-5lnaqt.
- N1: the branch claude/new-mix-faster-search.

## 1. What failed in test build 25

F1. D6 again. Discogs art on, The Life of Pablo or Bakesale playing, Full art off. Turn the cover over by hand and swipe to a page of the booklet from Discogs. Turn Full art on. Tap the two spots that opened Discogs last time, (742,1154) and (900,1154), then again in the next song. WANTED: Discogs never opens there. Full art's own line at the top still shows and still opens it. Full art off again: the line is back under the framed cover.
F2. Font size 2.0, Full art off, the back turned up by hand, on an album with a few pages from Discogs. WANTED: "Data provided by Discogs" on one line under the art, not over the picture, and no dots on it. The dots may be gone there, but at 1.0 they stand beside the line. Then let the cover turn by itself once: one line too. A picture at both text sizes, please.
F3. G5 again. "Blinding Lights" by The Weeknd, its menu, View Album, from a playlist and from Now Playing. WANTED: After Hours opens (YouTube Music lists no release titled just "Blinding Lights", so the app asks the song itself; it may take a few seconds), never the Instrumental single. Then View Album for three other songs. WANTED: each opens the album that the song's row names. In airplane mode, Blinding Lights again: the library's own album page, or a line that it couldn't be found.
F4. C5 again. Font size 2.0: Community's row on Home, then See all. WANTED: the title is whole ("Community", on a line of its own if it has to be), the rows stand apart, no name breaks in the middle of a word, and nothing lies over something else. At 1.0 both look as before.

Font size back to 1.0.

## 2. Live radio, second round

R1. Shuffle and repeat on, 5 songs in the queue, play to 1:00 on the 3rd. Note Up next. Tune in to a station, change station, Stop. WANTED: the same songs in the SAME ORDER, at the same place, paused. Again with an album or playlist of 50 or more. The log must not say "shuffle order refused".
R2. The same with 5 songs, and Stop within a second of tuning in.
R3. Both home screen widgets on a station: no Next, Pause and Play work. After Stop: the song and its Next are back.
R4. Pause a station and leave it 6 minutes. WANTED: the widget shows the song from before, and its Play plays that song.
R5. On a station, with nothing else playing first: Add to queue from Search, Play next from a Library song, Play next on 5 selected songs. WANTED: one message each time, nothing over it.
R6. No station on. Scroll down the list of stations and tap one. WANTED: its card (star, Find song) is in view by itself.
R7. While a station plays, rename a song of the queue (Edit details), then Stop. WANTED: Up next has the new name. Put the name back.
R8. Music as before, no station: shuffle on in the middle of a playlist (the playing song stays first, all others follow once), another playlist with shuffle on, Play next, 3 blends with crossfade, the widget's Next while paused.

## 3. Words

A1. Sync, Auto-sync on, a time like 10:00 PM and "any network", font size 1.3 or larger, so that the sentence wraps before "on". WANTED: the second line starts exactly under "Sync". At 1.0, on one line, it looks as before, with one space on each side of every chip. TalkBack stops at the words and the chips, not at an empty spot between them. Auto-sync back as it was.
N1. New mix, step by step up to its last page, without making one, then a mix that's already there: its page, its menu, "Change it" opened and closed. Stash Bot's page the same way, without asking for anything. WANTED: every word reads as before, whole sentences with their numbers and spaces, and nothing shows a code name, a "%" or a "\".

Then the data, the font size, Full art, shuffle, repeat, crossfade and every other setting back as they were.
