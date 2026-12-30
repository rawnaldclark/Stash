# Checks for test build 22

On the Pixel 5 only. The app: branch test/android-dec24, commit 6a81f91bf, run 52691543750 (Unit tests), file stash-debug-apk. It goes over any test build on there (library version 84). Private sessions aren't in it. Nothing gets merged by this.

Copy the data first, do the parts in this order, and put the data and settings back at the end. For each check: passed or not, what you saw, and the log around anything that fails. For part 2 also the average and peak levels.

## 1. Deletes

Deleting with the block ticked. D1 to D3 were tried with the fix on its own; only this is left.

D1. The words. Make a playlist in Stash with one song. Library > Playlists, hold it > Delete Playlist & Songs, tick "Also block these songs from future syncs". WANTED: the question then says "Those stay and aren't blocked.", and without the tick it doesn't. Cancel.
D4. Make a playlist "Keep test" with one downloaded song, and like that song. Open "Keep test", hold the song > Delete, tick the block. WANTED: "Removes the song from every playlist and Liked Songs, and deletes its download." Then Delete & Block: it's gone everywhere, Liked Songs too, its file is gone, and it's under Blocked Songs.

## 2. Volume boost

Media volume at half, not touched during a check. Record the phone's sound digitally (scrcpy, FLAC or WAV).

V1. Settings > Audio & Quality, "Volume boost, Off": a tap opens Sound at the slider. "louder" in Settings' search finds it.
V2. A downloaded song, Loudness normalization on: record the same 20 s at Off, +6 and +10 dB. WANTED: +6 is about 6 dB louder than Off, +10 louder still, no crackle, no flat-topped peaks.
V3. A loud modern song, normalization off, the same three. WANTED: clean, 2 to 4 dB louder.
V4. While it plays, tap the slider's far end, then its start, five times. WANTED: smooth, no click or gap.
V5. The words under the slider change with it. WANTED: nothing on the sheet jumps.
V6. Equalizer on and off, pick a look, Reset: the boost stays. Equalizer off: its line says only "Equalizer off."
V7. Force stop at +6, open again: still +6, from the song's start.
V8. Crossfade 6 s at +10, two loud songs: a clean join.
V9. The quality line under the title: "Volume boost in 32-bit float", also with the equalizer on.
V10. Play on a linked browser at +6: the slider is grey and names the browser. Back on the phone it works.
V11. Largest font size: every word on the sheet can be read.
V12. Off again, record V2's song. WANTED: the level of the first recording.

## 3. A song's files

F1. Library > Songs: select 3 downloaded songs > Delete. WANTED: "3 songs will be removed from your library and deleted from this device." In Liked, 3 downloaded and 1 that only streams: "4 songs will be removed from your library. 3 of them are also deleted from this device." Cancel both.
F2. Settings > Library & Storage > Pick SD / folder: a new, empty folder. Download two songs with synced lyrics; each has its audio file and .lrc there (.ttml too where the lyrics are word by word). Hold one in Library > Delete, tick the block, Delete & Block. WANTED: all its files are gone from the folder, the other song's are there and it plays.
F3. Import an audio file, so its copy lands in that folder. Hold it > Delete. WANTED: "... and deleted from this device."; with the block ticked "... will be removed from your library. Its file stays where it is." Delete & Block: the song goes, its file stays, the file you imported from is untouched.
F4. Replace the other song's .lrc by one of your own, same name, without the line [by:Stash]. Remove that download. WANTED: the audio goes, your .lrc stays. Then back to Internal storage.
F5. Download a song with synced lyrics from Search, leave Search open, remove the download from Library, go back. WANTED: the check mark is gone and the download button is back, without a new search; its audio, .lrc and .ttml are gone, other songs' files are there.

## 4. Mornye and genres

M2, M4 and Tidal's part of the quick pass need Tidal verified: if it isn't, skip them and say so. Don't start the verification.

M1. Up next: pause, tap a song further down. It plays at once. The same with Shuffle on.
M2. Skip to a Tidal song whose look-ahead runs ("prefetch-next-start" without its "end"). WANTED: no second "chain for" that song; the FLAC plays once it's there, no YouTube.
M3. Tap a downloaded song in Search's list, once with airplane mode on. Its file plays at once.
M4. Time bar. Songs never played on this phone, the lyrics line below the bar on, animations on, screen recording on. Press Next and tap the middle of the bar 0.3 to 1.0 s after the song starts, five times, Tidal at least twice. WANTED: bar and buttons stay where they are, and the song jumps. If a tap does nothing: the picture at that moment, and the log lines with MCImplBase.
M5. Library > Songs, Sort by Genre, online. Note the genre "Starlings" by Elbow sits under. Rename it to "Birds Test" by "Nobody Test": it stays there, not under "No genre yet". Change the artist to a real one of another genre, like Daft Punk: it moves to that genre. Put the original back: it sits where it was.
Quick pass: one song each from Tidal, Amazon and YouTube, with a jump and Next.

## 5. Menus, the offline bar and saving

S1. Three-button navigation. Hold a downloaded song in Library, in a playlist, on an album's page and in History, then a mix on Home. WANTED: each menu opens in full, its last row (Remove download, where it has one) above the buttons. In landscape it scrolls to the last row.
S2. Close the app fully, airplane mode on, open Home until "No internet connection" shows. Go to Library, airplane mode off, stay there. WANTED: the bar goes within seconds. Then Home has New releases and Top albums without a restart.
S3. Sync tab, open the account, save a playlist of about 20 songs. WANTED: "20 songs · 0 on this phone", then rising, at the end "20 songs · on this phone".
S4. Remove every download, open Settings > Library & Storage. WANTED: under Folder structure no line with nothing below it. Download a song: Send to computer shows there.
S5. First sync, no new sign-in needed. Make a playlist in Stash with 3 streamed songs. Stop the app, empty the table sync_history and move files/datastore/sync_preferences.preferences_pb away. Open it, Sync > Sync: "How should your music arrive?" shows. Pick Save to this phone, Sync now. WANTED: none of the 3 is queued or downloaded, that playlist's Download is off, and it's still in Library. The account's own playlists that were switched on may download: stop them with Clear queue.
