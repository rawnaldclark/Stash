APP: stash-debug-apk from GitHub run 52726814799 (Unit tests), branch claude/android-song-editor, commit 3e52ab8c9. PIXEL 5. It goes over the app that's on the phone from test build 24 or the wording's list with `adb install -r`, and keeps the data: same key, version code 166, library version 84. Copy the app's data first and put it back at the end. Nothing gets merged by this.

Song editor, one check for the Pixel 5. Needs commit 3e52ab8c9 of claude/android-song-editor in the test build.

G1. Online. Library, Songs, sort by Genre, all sources. Wait until the list stands still.
G2. Pick a song. Edit details: artist = a well-known artist of quite another genre who has NO song in this library
    and was never played on it (that is the case that failed: Stash hadn't asked for that artist's genre yet). Save.
G3. Stay on the page and don't scroll. PASS: within about 30 seconds the song is under the new artist's genre,
    without leaving the Library or picking the order again. Note how long it took.
G4. Put the original back on the same page. PASS: the song returns to its first genre at once.
If G3 fails: say whether it moves after leaving the Library and coming back, and what logcat has under the tag ArtistGenres.
