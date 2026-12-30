# Wording checks for the Pixel 5 (pull request #1176)

Branch claude/project-thread-5lnaqt, commit 06a6b8317, GitHub run 52725741065, file stash-debug-apk. It goes over any test build on the phone (same key, library version 84). Copy the app's data first and put it back at the end. Nothing gets merged by this.

The words of Library, Now Playing and Sync moved from the code into resource files. In English none should read differently, apart from curly quotes and "…" in a few dialogs.

On every screen, look for: a raw `%1$s` or `%d`, two words run together, a space missing or doubled, "1 songs", an empty label or button, words cut off, a crash. A dump of the screen (`uiautomator dump`) shows the words faster than a picture. Cancel every delete. Ask Stash Bot for nothing and post nothing.

## Library

- **W1.** Each tab (Songs, Liked, Playlists, Artists, Albums): sort, filter, and a search for "zzzz" that finds nothing. Hold a song, a playlist and an artist, and read each menu.
- **W2.** Songs: select 1 song > Delete, then 2 songs > Delete. WANTED: "Delete 1 song?" and "Delete 2 songs?", and the count said once in the text below it. Cancel.
- **W3.** Hold a playlist > Delete Playlist & Songs, the block tick off and on. WANTED: with it on, "Those stay and aren't blocked." comes in before "This cannot be undone.", and the button says Delete & Block. Cancel.
- **W4.** Open a playlist with songs. Its menu, Edit order, then hold a song > Delete, tick off and on. WANTED, on: "Removes the song from every playlist and Liked Songs, and deletes its download." Select 1 and 2 songs > Delete. WANTED: "Remove 1 song from this playlist?" and "Remove 2 songs from this playlist?". Cancel.
- **W5.** Liked Songs of each service, an album, an artist. WANTED: the page's name is there at once, not empty first.
- **W6.** Songs on this device with its Folders dialog. WANTED, with a folder added: "Play these first" and "A playlist's song plays from your file when you have it, so it isn't streamed or downloaded." Add from a link: "A Spotify, YouTube, Deezer, SoundCloud or ListenBrainz link.", and with a word that isn't a link, "That isn't a supported music link".
- **W7.** A mix > Share > the Export row. WANTED: `A text file with a song a line, "Artist - Title". Other apps and playlist converters can read it.`, with those quotes.
- **W8.** New mix and Stash Bot's page: every screen that opens without an ask. WANTED on New mix: "N of your songs fit", or "1 of your songs fits".

## Now Playing

- **W9.** The menu and its editor for the top bar. Tap each: Lyrics (also a song that has none: "No lyrics for this song"), Queue, Sleep Timer, Playback speed, Streaming quality, Equalizer, Play on, the quality line under the title (a song that plays from your own file ends in "your own file"). In the lyrics' menu, "Translate lyrics" is there; turn it on and off without downloading anything. Delete the song from there: read it, cancel.
- **W10.** The skip button's content-desc, on the mini player and on Now Playing. WANTED: "Next" on both.
- **W11.** Start a session > Private. WANTED: the invite opens with its code. Close it and look at the mini player's faces. WANTED content-desc: "Waiting for friends to join". End the session. Then Join with a code, a made-up one of 8 letters. WANTED: "No session with that code" and a Close button.
- **W12.** Play on a linked browser, then close and open Stash. WANTED on its card: "Playing now on" or "Continue from", a space, then the browser's name.

## Sync, languages, sizes

- **W13.** Sync: the Auto-sync sentence. WANTED: "Sync daily at 6:00 AM on Wi-Fi only" (its own days, time and network) as one line that wraps between words. Each chip still opens or switches what it did. Failed songs, if there are any: Resync. WANTED: "No new matches found." or "Found N replacements."
- **W14.** The app in German: `adb shell cmd locale set-app-locales com.stash.app.debug --locales de-DE`. WANTED: "Synchronisieren … um … im …". Library and Now Playing stay English, since nobody has translated them yet, and nothing crashes. Then French and Korean, Sync only: "Synchroniser … à … sur …", "동기화 … 에서 … 에서 …". Back with `--locales ""`.
- **W15.** The largest font size: Library, a playlist's delete question, Now Playing's menu, Sync. WANTED: every word can be read, and the buttons can be reached.

Then the font, the language and the data back.

For each: passed or not, what you saw, and for what fails a picture and the log around it. If time is short, W2 to W4, W7, W10 to W13 matter most.
