package com.stash.feature.community

import androidx.annotation.StringRes
import com.stash.core.data.community.CommunityRepository
import com.stash.core.data.community.CommunityResult
import com.stash.core.model.community.CommunityPost
import com.stash.core.ui.components.VotePillUi
import com.stash.feature.community.CommunityViewModel.Tab

/*
 * What the Community screens show, worked out from the view model's state with no Android in it, so the
 * rules are unit-tested (CommunityUiTest). The composables only draw these.
 */

/**
 * The Community page's lists, one chip each. All but Your posts come from one Worker list (`/feed`, up to 100 posts),
 * ordered here: the Worker's own order is "hot" (votes plus age, 3.6 h a vote), which is neither a top nor a newest. So
 * switching between them asks for nothing. Your posts is `/mine`; Live is the Sessions lists' own.
 */
internal enum class Segment(val tab: Tab, @param:StringRes val label: Int) {
    /** The week's top, then everything older. */
    TOP(Tab.ALL, R.string.community_segment_everything),
    NEW(Tab.ALL, R.string.community_segment_new),
    LIVE(Tab.ALL, R.string.community_segment_live),
    PLAYLISTS(Tab.ALL, R.string.community_segment_playlists),
    SONGS(Tab.ALL, R.string.community_segment_songs),
    MINE(Tab.MINE, R.string.community_segment_mine);

    /** Whether a post of [kind] belongs on this list. */
    fun takes(kind: String): Boolean = when (this) {
        PLAYLISTS -> kind != "song"
        SONGS -> kind == "song"
        else -> true
    }
}

/** One post in a list: its [rank] on the chart, or null where ranks mean nothing (New, Your posts). */
internal data class RankedPost(val rank: Int?, val post: CommunityPost)

/** What a Community list shows instead of, or with, its posts. */
internal sealed interface ListUi {
    /** Nothing loaded yet: skeletons. */
    data object Loading : ListUi

    /** Nothing loaded and the last try failed: an error card with Retry. */
    data object Failed : ListUi

    /** Loaded, and there's nothing to show. */
    data object Empty : ListUi

    /**
     * [hero] is the chart's #1 (Home, Top, Playlists and Songs) and [rows] are the rest. [thisWeek] is false when the chart had
     * to reach past the last 7 days (fewer than [TOP_WEEK_MIN] posts in them): it then says "Top" and "#1", not
     * "this week". [earlier] is Top's tail when the chart is this week's: every other live post (older than the
     * week), unranked, in the chart's order, under an "Earlier" label. It is empty everywhere else (Home, New, Your
     * posts, and a Top that already shows every post) and is not part of the chart: [chartPosts] leaves it out.
     */
    data class Ready(
        val hero: CommunityPost?,
        val rows: List<RankedPost>,
        val thisWeek: Boolean = true,
        val earlier: List<CommunityPost> = emptyList(),
    ) : ListUi
}

/** A week: what "this week" counts back from now. */
internal const val WEEK_MS = 7 * 86_400_000L

/** Fewer posts than this in the last week, and Top shows every live post instead (and stops saying "this week"). */
internal const val TOP_WEEK_MIN = 5

/** What Home takes of the chart after its #1: Front row's posts ([FRONT_POSTS]). */
internal const val HOME_RAIL = FRONT_POSTS - 1

/** The chart: [posts] by score (up − down), the newer first between equals; [thisWeek] when it's the last 7 days' only. */
internal data class Chart(val posts: List<CommunityPost>, val thisWeek: Boolean)

/** The chart's order: score (up − down) high to low, the newer first between equals. */
private val byScore = compareByDescending<CommunityPost> { it.up - it.down }.thenByDescending { it.createdAt }

/**
 * Top this week: the posts made in the last 7 days by score, then newest. With fewer than [TOP_WEEK_MIN] of
 * them it's every live post by score (the Worker keeps a post 90 days) and [Chart.thisWeek] is false. A post
 * dated after [now] (this phone's clock behind the server's) counts as this week.
 */
internal fun topChart(posts: List<CommunityPost>, now: Long): Chart {
    val week = posts.filter { now - it.createdAt < WEEK_MS }
    return if (week.size >= TOP_WEEK_MIN) Chart(week.sortedWith(byScore), thisWeek = true) else Chart(posts.sortedWith(byScore), thisWeek = false)
}

/**
 * The list [state] shows on [segment] (null: Home's section), with "this week" counted back from [now]. A state
 * still holding another tab's list (the frame between a segment tap and the load it starts) reads as loading, so
 * Your posts never flashes the chart's posts. On Top, when the chart is this week's, [ListUi.Ready.earlier] carries the
 * other live posts (older than the week) in the chart's order, so the list doesn't stop at the week's end; Home
 * (hero plus [HOME_RAIL] rows) never has any.
 */
internal fun listUi(state: CommunityViewModel.UiState, segment: Segment?, now: Long): ListUi {
    val tab = segment?.tab ?: Tab.HOME
    val posts = state.posts?.filter { segment == null || segment.takes(it.kind) }
    return when {
        state.tab != tab -> ListUi.Loading
        posts == null -> if (state.failed) ListUi.Failed else ListUi.Loading
        posts.isEmpty() -> ListUi.Empty
        segment == Segment.NEW -> ListUi.Ready(hero = null, rows = posts.sortedByDescending { it.createdAt }.map { RankedPost(null, it) })
        segment == Segment.MINE -> ListUi.Ready(hero = null, rows = posts.map { RankedPost(null, it) })
        // Home, Top, Playlists and Songs: the chart. The #1 is the hero; the rest keep their places from 2 (Home: up to #5).
        else -> {
            val chart = topChart(posts, now)
            val rest = chart.posts.drop(1).let { if (segment == null) it.take(HOME_RAIL) else it }
            // A page's list, this week's chart: the rest of the live posts follow, unranked. A chart of every post has none left.
            val earlier = if (segment != null && chart.thisWeek) {
                val charted = chart.posts.mapTo(HashSet()) { it.id }
                posts.filter { it.id !in charted }.sortedWith(byScore)
            } else {
                emptyList()
            }
            ListUi.Ready(
                hero = chart.posts.first(),
                rows = rest.mapIndexed { i, p -> RankedPost(i + 2, p) },
                thisWeek = chart.thisWeek,
                earlier = earlier,
            )
        }
    }
}

/** Play all / Shuffle (a taste of the chart) belongs to the chart: Top only, once it has posts. */
internal fun showsChartPlay(segment: Segment, ui: ListUi): Boolean = segment == Segment.TOP && ui is ListUi.Ready

/** The chart in its order, hero first: what Play all plays. Not the [ListUi.Ready.earlier] posts. */
internal fun ListUi.Ready.chartPosts(): List<CommunityPost> = listOfNotNull(hero) + rows.map { it.post }

/**
 * A post's vote pill: it takes taps on anyone's post but your own, and until the post is heard (30 s played from it) the
 * arrows that would cast a vote are dimmed.
 */
internal fun CommunityPost.votePill(): VotePillUi {
    val listenFirst = !mine && !heard
    return VotePillUi(
        score = up - down,
        upLit = myVote == 1,
        downLit = myVote == -1,
        enabled = !mine,
        listenFirst = listenFirst,
        upDimmed = listenFirst && myVote != 1,
        downDimmed = listenFirst && myVote != -1,
    )
}

/** [this] as heard when this phone's own marks ([heardHere], by post id) say so; the server's `heard` counts too. */
internal fun CommunityPost.heardFrom(heardHere: Set<String>): CommunityPost = if (!heard && id in heardHere) copy(heard = true) else this

/** A tap of ▲ (1) or ▼ (-1) waits for a listen: it would cast a vote (not take one back) on a post not heard yet. */
internal fun CommunityPost.needsListen(tapped: Int): Boolean = !heard && nextVote(tapped) != 0

/** A line about a vote, instead of the usual message: why it didn't go. */
enum class VoteNote {
    /** "Play it for 30 seconds to vote": a dimmed arrow was tapped, or the Worker has no listen on record. */
    LISTEN_FIRST,

    /** "Couldn't vote right now": the post's listen couldn't reach the Worker yet, so the vote wasn't sent. */
    TRY_AGAIN,
}

/** The [VoteNote] a failed vote shows instead of its message, or null for the usual message. */
internal fun voteNoteFor(result: CommunityResult<*>): VoteNote? = when ((result as? CommunityResult.Rejected)?.code) {
    CommunityRepository.LISTEN_FIRST -> VoteNote.LISTEN_FIRST
    CommunityRepository.VOTE_NOT_NOW -> VoteNote.TRY_AGAIN
    else -> null
}

/** How long ago a post went up, in the unit a list shows it in. */
internal sealed interface Age {
    data object JustNow : Age
    data class Minutes(val n: Int) : Age
    data class Hours(val n: Int) : Age
    data class Days(val n: Int) : Age
}

/** The age of something made at [then], counted to [now]. A clock behind [then] reads as just now. */
internal fun ageOf(then: Long, now: Long): Age {
    val minutes = ((now - then).coerceAtLeast(0) / 60_000).toInt()
    return when {
        minutes < 1 -> Age.JustNow
        minutes < 60 -> Age.Minutes(minutes)
        minutes < 24 * 60 -> Age.Hours(minutes / 60)
        else -> Age.Days(minutes / (24 * 60))
    }
}

/** Whole days until [expiresAt] (Your posts' "Leaves in 26 days"); 0 is today, null when the Worker didn't say. */
internal fun daysLeft(expiresAt: Long?, now: Long): Int? = expiresAt?.let { ((it - now).coerceAtLeast(0) / 86_400_000L).toInt() }

@StringRes
internal fun kindLabel(kind: String): Int = when (kind) {
    "mix" -> R.string.community_kind_mix
    "song" -> R.string.community_kind_song
    else -> R.string.community_kind_playlist
}

/** A playlist or mix post's length in whole minutes (0 when no song says how long it is). */
internal fun CommunityPost.lengthMinutes(): Long = tracks.sumOf { it.durationMs ?: 0L } / 60_000

internal fun CommunityPost.coverUrls(): List<String> = if (kind == "song") listOfNotNull(art) else covers
