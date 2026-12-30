# Checks for test build 24

On the Pixel 5 only. The app: branch test/android-dec24, commit c05d658cf, run 52701698708 (Unit tests), file stash-debug-apk. (That run shows one failed test: the test itself, which looked a moment too early, is corrected in the commit after it. The app is the same.) Do this list after test build 22's, and only what's here: it's what is new since then. It goes over build 22 and keeps the data (library version 84). Its version code is 166, build 22's was 165, so going back needs `adb install -r -d`. Nothing gets merged by this.

What it is: what 0.9.130 becomes, then automatic backups, own files, Deezer links and translated lyrics, then everything from build 22, a switch that evens out streamed songs, a volume for each song, Stash Bot and New mix with the faster search, and two fixes that came last: shuffle on Songs, and blocking a renamed song. (There was a test build 23 without them; skip it.) The four from "then" on passed before, each in an older test app; here they're together for the first time.

Copy the data first, do the parts in this order, and put the data and settings back at the end. For each check: passed or not, what you saw, and the log around anything that fails. For parts 1 and 2 also the levels you measured. Part 7 changes the database, so it comes after everything that needs the library as it is. Leave part 8 out: it needs a person.

For parts 1 and 2: media volume at half and not touched, the phone's sound recorded digitally (scrcpy, FLAC or WAV). Loudness normalization, volume boost, equalizer, crossfade and Tuning off unless a check says otherwise.

## 1. A volume for each song

The slider: Now Playing, menu, Equalizer, scroll down to "This song" (-10 to +10). Measure steps UP on quiet songs only: a very loud one gains under 1 dB, as the limiter holds it.

P1. Two quiet album songs that run on into each other, the first at +8, the next at -8. Record the join. WANTED: 16 dB apart within 20 ms, no click, no gap. Again with Tuning at 432.
P2. The same two with a 6 s crossfade. WANTED: each at its own level, no jump when the fade ends.
P3. While a song plays, tap the slider's far ends five times. WANTED: it swells and falls, no click, the time bar runs on.
P4. The same 20 s of a quiet song at 0, +6 and -6. WANTED: 6 dB apart, no flat-topped peaks.
P5. A loud song at +10 with the boost at +10. WANTED: no crackle, nothing over full scale.
P6. Force stop, open, play. WANTED: each song has its value from the first note, others have 0.
P7. A streamed song at +4, then download it, then remove the download. WANTED: +4 each time. A file under All Songs keeps one too.
P8. Library Health, Possible duplicates, if there's a pair: set only the copy that goes, then merge. WANTED: the one that stays has its value.
P9. Leave the sheet open until the next song starts. WANTED: name and value change to that song's.
P10. A lossless song at +4: tap the quality line. WANTED: "Lossless + song volume", and Stash's step says "Volume for this song". At 0 neither is there.
P11. Only if a browser is linked: play on it. WANTED: both sliders are grey and the line under the boost names it.
P12. Largest font size: every word of "This song" and of the volume boost can be read. (The equalizer above them, the mini player and the "Settings" tab still cut words there: known from build 22, not in this build.) The slider's description is "Volume of this song, <title>", its state "+4 dB".
Then all songs back to 0.

## 2. Streamed songs at an even volume, off at first

The new switch: Settings > Audio & Quality, "Even out streamed songs", right under Loudness normalization. Boost and equalizer off, "This song" at 0.

With the switch off, as it comes:

L1. Before you touch anything. WANTED: Loudness normalization is as you left it, the new switch is off.
L2. A loud modern YouTube song, streamed, not downloaded: 20 s with normalization on, then off, then in the normal Stash if it's on the phone. WANTED: the same level each time, and in the signal path (tap the quality line) Stash's step says "Untouched".
L3. Log, tag SongLevel: "the stream of track ... says -8.x LUFS". Tell me the line, or that there is none: that decides whether YouTube's word reaches the app.

With normalization and the switch on:

L4. Turn the switch on and off while that song plays. WANTED: at once quieter by what the line says it is over -14 (-8 LUFS: 6 dB), and back. No click.
L5. A song from a tap, from Next, at a gapless join, and after a seek. WANTED: at its level from the start, no step later.
L6. A quiet YouTube song (a line under -14). WANTED: never raised, within 1 dB of off.
L7. A downloaded song that was measured, then a streamed one, both loud. WANTED: within 2 dB of each other, and the download the same as with the switch off.
L8. Crossfade 6 s from a downloaded song to a streamed one, with the switch off, then on. WANTED: each at its own level, no jump.
L9. Normalization off. WANTED: the new switch is grey, off, and says "Turn on Loudness normalization first." Normalization back on: the switch is as you left it.
L10. Songs in a picked folder: Settings > Library & Storage, pick a new empty folder, download two songs. Then on the charger run the worker: `adb shell cmd jobscheduler run -f com.stash.app.debug <job id of LoudnessBackfillWorker>`. WANTED: in the database both have loudness_lufs filled in, and no picked_folder_song.tmp is left in the app's cache. Then back to Internal storage, and the switch off.

Tidal's streams aren't evened out yet, with the switch on either: that is right for now, don't check or report it.

## 3. New mix finds songs sooner

Online, no Stash Bot ask. Log tag: StashMixRefresh. "New" means the setting furthest toward new songs ("Mostly new").

X1. One genre: New mix, House, 25 songs, new. WANTED: full within about 15 seconds. The log's "House Mix' search: ... songs fit" comes within about 3 minutes; it took 13 before.
X2. Two genres at once: Shoegaze and Dream pop, 50 songs, new. Play its first song and watch the page. WANTED: songs join a few at a time ("more songs" in the log), clearly more after about a minute, the song playing goes on. Its search ends within about 8 minutes.
X3. Years: Rock, 1990s, 30 songs. WANTED: the first songs within about half a minute, no song that first came out in other years.
X4. Press Refresh this mix on the House mix. WANTED: done in seconds. If enough of its finds haven't been played, the log says "... finds not heard yet for 25 places, nothing more to look for today", with no search after it.
X5. The daily refresh. Close the app, take last_full_refresh_at out of shared_prefs/stash_mix_refresh.xml, open it. WANTED: for each New mix that has plenty of unplayed finds the same "nothing more to look for today" line, and all mixes keep their songs.
X6. Picks: play ten songs from each of the three. WANTED: they fit what was asked as well as before, and no artist takes over.
X7. Look through the log: no refusal or rate limit from Last.fm during any of this. Tell me how many questions went to Last.fm for the House mix, if you can count them.
X8. New mix with Edit details, together for the first time: rename a well-known song (title and artist, to names nobody has), then make a mix from that song, 15 songs. WANTED: songs that go with the real song come, not an empty mix. Put the original back.

## 4. Two small corrections

W1. Library, hold a song > Delete. WANTED: under "Also block this song from future syncs" it says "Blocked songs never re-download. You can unblock them in Sync, under “History, blocked songs, undo”.", and that row on the Sync tab leads to Blocked Songs. Cancel.
W2. The first sync's page, the same way as S5 in build 22's list (sync_history empty, sync_preferences.preferences_pb moved away): "How should your music arrive?". WANTED: the "Recommended" badge is in one piece, beside "Stream everything" or under it, at the normal font size and at the largest. Close it without choosing.

## 5. Shuffle on Songs

Read the queue in the player's queue sheet or in the app's saved queue. The player holds 500 songs at a time, so a list over 500 shows 500 there; then compare songs, not the count. For each check tell me how many songs the list and the queue had.

Before the fix, with streaming off, Shuffle on Library > Songs played every downloaded song, whatever the filter or the search showed.

S1. Download mode (streaming off), Library > Songs, filter FLAC. Tap Shuffle in the header. WANTED: it starts at once; the queue has as many songs as the list, every one a FLAC. Again with one rate picked, for example 44.1 kHz: only those.
S2. Filter off, search an artist with 5 to 50 downloaded songs, tap Shuffle. WANTED: only the songs on the page are in the queue, each once, in another order. Then search "zzzz" and tap Shuffle: the page says that no songs match, and what was playing goes on.
S3. Search cleared, no filter, tap Shuffle: the queue is every downloaded song. Set the filter to FLAC, go to Playlists, tap Shuffle: again every downloaded song, not only FLACs.
S4. Stream only, Songs, no filter: Shuffle plays songs that aren't downloaded too; with the filter Not downloaded, only those. On Liked Songs, in both modes: only liked songs.
S5. Download mode, Songs with a filter that leaves over 500 songs (Non-FLAC, for example): it starts within 2 seconds, and after 10 skips the songs still come from the list.
Then the filter and the mode back.

## 6. Everything together

Older pieces that passed on their own. One quick look each, for what the joining could have broken.

T1. Settings > About & Help says version 0.9.130. Settings' search finds "own files", "louder" and "backup", and each hit opens at its row.
T2. Automatic backups: Every day, a new empty folder. WANTED: a backup is saved there. Give a song +4 first, restore that backup, open the app. WANTED: the library is all there, and no other song got a volume.
T3. Own files: a playlist song that is also in a scanned folder plays from that file ("your own file" in the quality line), at its own "This song" level.
T4. Open a Deezer playlist's link in Stash: its songs show.
T5. A Spanish song, Translate lyrics on: the lines around the one being sung come first, and the music doesn't stutter.
T6. Now Playing, menu > Start a session, private: the code and the QR code show, a song plays, Leave or End closes it, and the queue from before is back. With the session on, move "This song" and the volume boost: tell me what they do.
T7. Delete a playlist with "Also block these songs" ticked, one of its two downloaded songs in Liked Songs. WANTED: that one stays and plays, the other one is gone and blocked.

## 7. Blocking a renamed song (changes the database)

Copy the app's data again first. Use only streamed songs, not downloaded and not liked, so no file outside that copy can be lost. Three songs: A from a synced playlist and in no other one, B and C from the library, by two other artists. Write down their titles, artists and playlists.

N1. Edit details on A: "Block test" by "Nobody Test", Save. Hold it > Delete, tick "Also block this song from future syncs", Delete & Block. WANTED: A is gone. Sync > Blocked Songs has it once, as "Block test" by "Nobody Test". In the table track_blocklist its canonical_key holds A's FIRST artist and title.
N2. Force stop. In that row set youtube_id and spotify_uri to NULL, so only the name can stop the song, as when another service brings it. Open, sync A's playlist. WANTED: A stays away under both names, the log says "Skipping blocked snapshot" with its first name, and Blocked Songs still has one row. Before the fix, A came back.
N3. Unblock it there, sync. WANTED: A is back in its playlist, once, under its first name.
N4. Rename B to exactly C's title and artist. Delete and block B (the row with B's cover). Force stop, open. WANTED: C is still in Library > Songs and plays. Blocked Songs has one row with C's title: that's B, by the name typed. Before the fix, C disappeared from Library too.
Then force stop and put the copied data back. WANTED: A, B and C are as written down, and Blocked Songs reads as before.

## 8. With a person there: Tidal's verification

R1. Verification ran out. Don't change the clock: play Tidal's songs until it ends by itself (15 to 45 minutes last time). WANTED, once: "Tidal needs to be verified again. Other sources play your songs until then." with Verify. The music goes on. Its page and the list in Settings no longer say Ready, also after saving one of its settings and after a force stop; the message doesn't come back.
R2. Press Verify: its page opens by itself. Leave "Verify you are human" to the person. After that it says Ready and Tidal plays.
R3. What waited for Tidal in build 22's list: M2, M4 and the quick pass.
