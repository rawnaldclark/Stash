# One feature: Sessions, private or public

**Status:** built for the owner's ask of 2026-12-26: "Listen together should merge together with sessions as a feature,
it's just a private session essentially". The choices marked *(pick)* are ours and wait for the owner's yes with the rest.

Listen Together and Sessions were already the same room on the server (`ListenRoom`); a public one only has `s.pub`
besides. On the phone they were two features with two names, two buttons, two screens and two sets of reactions. This
makes them one.

## What changes for people

- **The name.** *Listen Together* is gone from the app. There are **sessions**, and a session is **private** (friends
  with your invite, up to 10) or **public** (your station, for anyone in Community).
- **Starting one.** Now Playing has one action, **Start a session**, in place of *Listen together* and *Go live*. Its
  sheet asks Private or Public. Private is chosen when it opens *(pick)*: it needs nothing switched on, and a tap can't
  put anyone on the air by accident. Public leads to Go live as it was (the first time, name your station).
- **Community off.** Private works, as before. Public is shown but dimmed, with where to turn Community on *(pick)*.
- **Joining.** The same sheet has **Join with a code**: 8 characters, with or without the dash. Invite links, old and
  new, open the Join page as they always have.
- **Inviting.** A session's menu has **Invite**: the code, a QR code any phone's camera opens, Copy link and Share. A
  private session shows it as soon as it starts, and keeps the code in the room while nobody else is there.
- **The room.** A private session has the public one's room: the player with the room as a panel at its foot, who's here,
  the feed, the faces and the phrases. The old bar, its Session sheet and the six-emoji picker are gone.
- **What stays private-only:** the host's *Let guests add songs* switch, suggestions while it's off, handing the session
  to someone else, and it carrying on when its host leaves.
- **What stays public-only:** the station (its card, vote, followers, schedule), co-hosts, removing someone, the crowd's
  counts, the recap, "End after this song", and the open decks. Decks in a private session are a later step.
- **What public gains:** the code and QR invite, and the host's editing of Up next (drag to reorder, swipe to remove).
- Private or public is chosen at the start. A session doesn't switch between the two while it runs *(pick)*: the people
  in a private one were told friends only.

## Protocol (additive; `infra/share-worker/src/room.js`, `core/model/.../listen/RoomProtocol.kt`)

| | Before | Now |
|---|---|---|
| A private room's `state.v` | 2 | 4: it takes `say` and the text faces |
| The app's `hello.v` | 3 | 4 |
| `react` in a private room | the six emoji | the 17 faces too |
| `say` in a private room | dropped | passed on as `said` |

- **Released apps keep working.** They draw a private room's reaction as the text it carries, so a member whose hello
  said less than 4 is sent the emoji nearest the face. They ignore `said` in a private room. Their own emoji reach
  everyone, and the new app draws them.
- **A private room never sends a `session` frame.** Released apps take one to mean the room is a public session.
- **Either side can ship first.** On an older server the new app offers the six emoji in the room's strip and leaves the
  phrases out (`InRoom.livelyRoom` is false).

## The phone

- `NowPlayingAction.LISTEN_TOGETHER` keeps its stored name, so a pin stays pinned; it reads "Start a session".
  `GO_LIVE` is retired: a saved pin of it becomes the session pin.
- `StartSessionSheet` (feature/nowplaying) is the one start; `LocalGoLive` still starts a public session from the
  Community pages, and gains `join(code)`.
- `ListenTogetherState.InRoom.session` is still null in a private room. The session layer draws both, and asks it only
  where the two differ (`SessionPlayerUi`, unit-tested).

## Other platforms

- **Web player and desktop:** they have public sessions only. Merging there means adding private ones: start, join by
  link or code, and the same room. A separate job, after this.
- **iPhone:** neither yet. It gets the one feature when it gets sessions.
