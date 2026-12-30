package com.stash.feature.library.madeforyou

import android.content.res.Resources
import androidx.annotation.StringRes
import com.stash.core.data.madeforyou.Allowance
import com.stash.core.data.madeforyou.Brief
import com.stash.core.data.madeforyou.ListeningSummary
import com.stash.core.data.madeforyou.Live
import com.stash.core.data.madeforyou.Opening
import com.stash.core.data.madeforyou.Pick
import com.stash.core.data.madeforyou.Version
import com.stash.core.model.Track
import com.stash.feature.library.R

/** Which part of the screen is showing. [TurnOn] asks whether Stash Bot may be on, with what it sends. */
enum class Stage { Loading, Offer, TurnOn, Ask, Building, Result }

/** Why supporting is offered: playlists are for supporters only, or the week's free ones are used. */
enum class OfferWhy { Gate, Limit }

/** Whose songs the playlist is made of: the listener's own, both, or only ones new to them. */
enum class Balance(@param:StringRes val labelRes: Int, val wire: String) {
    Mine(R.string.madeforyou_balance_mine, "mine"), Blend(R.string.madeforyou_balance_blend, "blend"), New(R.string.madeforyou_balance_new, "new")
}

/** Something to build the playlist around: an artist, or one of the listener's playlists ([playlistId] set). */
data class Source(val name: String, val image: String?, val sub: String = "", val playlistId: Long? = null) {
    val key: String get() = (if (playlistId != null) "p:$playlistId" else "a:") + name.lowercase()
}

/** Where the supporter claim is: asking for the email, or for the emailed code. */
/** [direct]: opened from the first screen's Supporter sign-in, so Back returns there in one step. */
data class Claim(val email: String = "", val code: String = "", val sent: Boolean = false, val busy: Boolean = false, val note: String? = null, val direct: Boolean = false)

/**
 * The making screen as it stands: one ordered [feed] of everything that has arrived (the app's own notes, the
 * thinking as headings and paragraphs, each chosen song and the aside it carries). The screen's [Pacer] decides how
 * much of it is shown and when; nothing here waits. [ready]: the answer is whole and saved, and the screen stays
 * until the listener opens the playlist.
 */
data class Making(
    /** What is finished, in order. */
    val done: List<Feed> = emptyList(),
    /** The source of the thought still arriving (everything since the last finished block). */
    val raw: String = "",
    /** The ask, as the header says it. */
    val title: String = "",
    val refilling: Boolean = false,
    val ready: Boolean = false,
    val count: Int = Brief.DEFAULT_COUNT,
    /** A change to a playlist already made, not a first playlist: stopping it goes back to that playlist. */
    val change: Boolean = false,
    /** Characters of text in [done], kept to a large safety bound. */
    private val chars: Int = done.sumOf { it.units },
) {
    /** Everything that has arrived, including the paragraph being written (its finished sentences). */
    val feed: List<Feed> = FeedBuilder.openEntry(raw)?.let { done + it } ?: done

    /** The songs chosen so far, in order. */
    val landed: List<Pick> = done.mapNotNull { (it as? Feed.Song)?.pick }

    fun after(event: Live, resources: Resources): Making = when (event) {
        is Live.Thought -> thought(event.text)
        is Live.Landed -> closed().let { m ->
            val aside = event.aside.trim()
            val song = Feed.Song(event.pick)
            m.add(if (aside.isEmpty() || Thinking.isMeta(aside)) listOf(song) else listOf(song, Feed.Para(aside, ref = "${event.pick.title} \u00B7 ${event.pick.artist}")))
        }
        is Live.Looking -> closed().add(listOf(Feed.Note(looking(event.artists, resources), Feed.Note.About.Looking)))
        Live.Refill -> closed().add(listOf(Feed.Note(resources.getString(R.string.madeforyou_refill_note), Feed.Note.About.Refill))).copy(refilling = true)
    }

    /** The answer is whole: the paragraph still arriving is finished, and [count] is what it came to. */
    fun finished(count: Int): Making = closed().copy(ready = true, count = count)

    /**
     * How far the list is with [got] songs on it: "7 of 25". What a change comes to is not known before it is whole ("Longer"),
     * so until then it says only what is there.
     */
    fun tally(got: Int, resources: Resources): String = when {
        !change || ready -> resources.getString(R.string.madeforyou_tally_of, got, count.coerceAtLeast(got))
        got == 0 -> ""
        else -> BotSession.songs(got, resources)
    }

    private fun add(entries: List<Feed>) = copy(done = done + entries, chars = chars + entries.sumOf { it.units })

    /** The thought still arriving, finished. */
    private fun closed(): Making = if (raw.isBlank()) copy(raw = "") else thought("\n\n")

    private fun thought(piece: String): Making {
        if (chars >= MAX_CHARS) return this
        val blocks = FeedBuilder.blocks(raw + piece)
        val tail = blocks.lastOrNull()?.takeIf { !it.closed }
        val entries = blocks.filter { it.closed }.mapNotNull(FeedBuilder::entry)
        val next = when {
            tail == null -> ""
            tail.heading -> "**" + tail.raw
            else -> tail.raw
        }
        return copy(raw = next).add(entries)
    }

    private fun looking(artists: List<String>, resources: Resources): String {
        val named = artists.take(3).joinToString(", ")
        return if (artists.size > 3) resources.getString(R.string.madeforyou_looking_artists_more, named, artists.size - 3)
        else resources.getString(R.string.madeforyou_looking_artists, named)
    }

    private companion object {
        /** A safety bound, far past any real answer. */
        const val MAX_CHARS = 200_000
    }
}

/** The song a press and hold opened the menu for: as the playlist has it, and as the library does. */
data class SongMenu(val pick: Pick, val track: Track)

/** The question before the shown playlist is deleted. [everywhere]: it goes from all the listener's devices. */
data class DeleteAsked(val name: String, val everywhere: Boolean)

data class MadeForYouUiState(
    val stage: Stage = Stage.Loading,
    val allowance: Allowance? = null,
    val read: ListeningSummary.Read? = null,
    val ask: String = "",
    /** What was picked to build around. */
    val around: List<Source> = emptyList(),
    /** Ways to start, from what the listener plays: tapping one writes it on the line. */
    val openings: List<Opening> = emptyList(),
    /** Artists that stay out of the playlist. */
    val leaveOut: List<String> = emptyList(),
    val artists: List<Source> = emptyList(),
    val playlists: List<Source> = emptyList(),
    /** The picker is open. */
    val picking: Boolean = false,
    /** The picker's tab: 0 artists, 1 the listener's playlists. */
    val tab: Int = 0,
    val query: String = "",
    val count: Int = Brief.DEFAULT_COUNT,
    val balance: Balance = Balance.Blend,
    val versions: List<Version> = emptyList(),
    /** The version shown. */
    val at: Int = 0,
    /** A change is being made to the shown version. */
    val changing: Boolean = false,
    /** The key of the song another one is being found for. */
    val swapping: String? = null,
    /** For a song that took another's place, the row it stands on: the key of the first one there. */
    val rows: Map<String, String> = emptyMap(),
    /** The key of the song that moved onto the row of one just taken out, with TalkBack on that row's button: its name is said. */
    val movedUp: String? = null,
    val draft: String = "",
    /** The shown playlist, as it is on screen, is saved in the library. */
    val saved: Boolean = false,
    /** The playlist was opened from Home, already saved: back leaves the screen instead of going to the ask. */
    val opened: Boolean = false,
    /** The saving is under way. */
    val saving: Boolean = false,
    /** The making screen, while a playlist is being made. */
    val making: Making = Making(),
    val message: String? = null,
    val claim: Claim? = null,
    /** Not a supporter: a few playlists a week, from the smaller model. */
    val free: Boolean = false,
    /** Stash Bot is off: a saved playlist opens and plays, and nothing is asked of a server. */
    val off: Boolean = false,
    /** It was just turned on, and what the listener has is being read. */
    val turningOn: Boolean = false,
    val offer: OfferWhy = OfferWhy.Gate,
    /** Where the offer, or the question whether to turn Stash Bot on, was opened from, and back returns to; null when there is nowhere to return to. */
    val offerFrom: Stage? = null,
    val menu: SongMenu? = null,
    val deleteAsked: DeleteAsked? = null,
    /** The playlist this page was opened for is deleted: the page closes. */
    val gone: Boolean = false,
) {
    val version: Version? get() = versions.getOrNull(at)

    /**
     * A key for each row of the shown playlist. A song swapped in keeps the row of the one it took the place of, so the row stays, and
     * whoever is on it (TalkBack, say) stays there too; with TalkBack on, the song after one taken out does the same. No key comes
     * twice, whatever was swapped back and forth.
     */
    val rowKeys: List<String>
        get() {
            val picks = version?.picks.orEmpty()
            val taken = picks.mapTo(HashSet()) { it.key }
            return picks.map { p -> rows[p.key]?.takeIf { it == p.key || taken.add(it) } ?: p.key }
        }

    /** The picker's rows for its tab and what is typed. */
    val offered: List<Source>
        get() = (if (tab == 0) artists else playlists).let { all ->
            val q = query.trim()
            if (q.isEmpty()) all.take(60) else all.filter { it.name.contains(q, ignoreCase = true) }.take(60)
        }

    /** An artist typed that the library does not have: offered as it was typed. */
    val typed: Source?
        get() = query.trim().takeIf { tab == 0 && it.length >= 2 && artists.none { a -> a.name.equals(it, ignoreCase = true) } }?.let { Source(it, null) }

    val canMake: Boolean get() = read?.thin == false

    /** Nothing said and nothing to build around: it chooses by itself. */
    val surprise: Boolean get() = ask.isBlank() && around.isEmpty()
}
