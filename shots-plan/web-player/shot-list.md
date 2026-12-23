# Web player photoshoot: shot list

Status: direction approved Dec 23, own account. Shoot once the new like and radio icons are in the build being shot.
Replaces the pictures in `web/src/assets/player/{dark,light}/` in rawnaldclark/stash. The four mock-ups beside this file show the direction: `new-now-playing`, `new-home`, `new-artist`, `new-album`.
They're drawings: the lyrics, playlist names, song counts and artist photo in them are stand-ins. Layout, light and color are what to match.

## The idea
One record per picture. The player takes its colors from the cover, so each picture gets its own color. They're the same four records
as the phone pictures and the site's color sections, so both sets read as one photoshoot.

| File | Theme that leads | Screen | Playing | Color |
|---|---|---|---|---|
| now-playing | dark | Now Playing, big lyrics | Tame Impala, "Let It Happen" (Currents) | crimson |
| home | dark | Home, side panel closed | Laura Misch, "Hide To Seek" | amber |
| artist (new) | light | Laura Misch's artist page, side panel closed | Laura Misch, "Climb" | sky |
| album | dark | Portishead, Dummy, side panel on Sound | Portishead, "Sour Times" | navy |
| search | light | Search for "laura misch", side panel on Lyrics | Laura Misch, "Climb" | sky |

Take all five in dark and in light: 10 pictures. The site needs a pair for every name.

## Setup
1. The build that has the new like and radio icons, with real sources, signed in to the owner's own account.
2. Chrome window with a page area of exactly 1280 x 800 at device scale 2, so files are 2560 x 1600. Zoom 100%. No browser frame in the picture: the site draws its own.
   The player's own capture scripts already do this size.
3. Lossless quality on, so the bar shows a FLAC chip.
4. No account name, email or avatar in view. No toasts, banners or tooltips.

## Prepare the library first (this is most of the difference)
It's a real account, so use what is already there. Where the library falls short of the points below, say so and ask the owner before changing any playlist or like.
No playlist with a person's name in its title in view.
- 100 or more liked songs, all four songs above among them.
- Six playlists with moods for names, 15 to 45 songs each, and four different covers in the first four songs. For example:
  Sunday morning, Late night drive, Golden hour, Rain on the window, Kitchen dancing, Slow cooking.
- Recently played: play one song each from five different albums, so Home shows five different covers. "Hide To Seek" last, so it comes first.
  Keep covers that are mostly text apart from each other.
- Daily Discover filled, with four different covers in its picture.

## Before every shot
- Wait until the color change, fades and scrolling have finished (3 seconds). In the old set artist names were caught half faded.
- Mouse out of the window, no focus ring, no text cursor.
- Every cover loaded. No gray squares, no initials in place of a photo.
- Nothing cut off at the right edge, and the bar at the bottom covers no line of text: scroll a little if it does.
- Playing, not paused, 15 to 40% into the song.

## The shots
1. **now-playing.** Open Now Playing full size, Lyrics on.
   - Stop at a long line with its first two or three words lit. That line sits near the top, about y 200 to 240 (page pixels).
   - The color glow moves in a slow circle: take several over 20 seconds and keep the one with the glow behind the lyrics.
   - The front of the cover showing, not the back.
   - The new like button shows as liked.
2. **home.** Scrolled to the top, side panel closed (X at its top right).
   - Daily Discover whole, five covers in Recently played, the top of Your playlists under it.
3. **artist.** Laura Misch, scrolled to the top, side panel closed.
   - The banner photo edge to edge, the name over it, the new radio icon beside Play, "Climb" marked as playing, two songs liked.
   - If their banner is a poor photo, use another artist with a wide, light photo, and tell us which one.
4. **album.** Dummy, side panel open on Sound.
   - Equalizer on with a preset that has a clear curve (Warm or Bass). "Sour Times" marked as playing.
5. **search.** Type "laura misch", side panel open on Lyrics.
   - Laura Misch as top result with a real photo, five songs beside it, at least one liked.

## Pieces the early access page cuts out (PR #1132, `web/src/pages/gate/front.astro`)
Numbers are left, top, width, height in the finished 2560 x 1600 picture.
| Picture | Cut today | With this set |
|---|---|---|
| dark/now-playing | 1100, 220, 1460, 800 | Same, as long as the lit line sits where shot 1 says |
| dark/home | 480, 160, 1360, 340 | The card is wider with the panel closed: 480, 160, 2032, 336. Change it in the pull request, and "37 songs" in the alt text |
| light/search | 450, 130, 1400, 800 | Same, with the panel open |

## Hand over
- PNG, untouched, named `web-raw/{dark,light}/{now-playing,home,artist,album,search}.png`, on a branch of this repo that never gets merged, such as `shots/web-player-2026-12-23`.
- Look at each picture at full size before handing over: names, emails, private playlists, anything half loaded.

## What happens after
WebP files, `artist` added to `web/src/data/player-shots.ts` with alt text, WebPlayer.astro shows now-playing (dark), artist (light) and home (dark),
the crops above, the site's checks, and a draft pull request. Merge and deploy wait for the owner's yes.
