package com.stash.feature.library.madeforyou

import android.content.Context
import android.os.SystemClock
import com.stash.core.data.db.dao.ArtistImageDao
import com.stash.core.data.madeforyou.BotNow
import com.stash.core.data.madeforyou.BotRun
import com.stash.core.data.madeforyou.ListeningSummary
import com.stash.core.data.madeforyou.MadeForYou
import com.stash.core.data.madeforyou.MadePlaylistDeletes
import com.stash.core.data.madeforyou.Openings
import com.stash.core.data.madeforyou.SavedPlaylists
import com.stash.core.data.madeforyou.SwapSongs
import com.stash.core.data.prefs.StashBotPreference
import com.stash.core.data.repository.MusicRepository
import com.stash.core.data.supporter.SupporterRepository
import com.stash.core.media.PlayerRepository
import com.stash.core.media.RadioStarter
import com.stash.feature.library.R
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/**
 * Stash Bot's sessions. A page opens one and lets it go; the one that is making something goes on until it is done, whoever looks,
 * and the next page to open finds it: still at work, or with its playlist finished. One playlist is made at a time.
 *
 * Called from the main thread only, as the pages and their sessions are.
 */
@Singleton
class BotMaking @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val made: MadeForYou,
    private val summary: ListeningSummary,
    private val supporter: SupporterRepository,
    private val artistImages: ArtistImageDao,
    private val music: MusicRepository,
    private val savedPlaylists: SavedPlaylists,
    private val player: PlayerRepository,
    private val bot: StashBotPreference,
    private val deletes: MadePlaylistDeletes,
    private val radioStarter: RadioStarter,
    private val openings: Openings,
    private val swaps: SwapSongs,
    private val run: BotRun,
) : BotWatch {

    /** The session at work, or one that ended with nobody looking. */
    private var latest: BotSession? = null

    /** How many pages show each session: the same one can be open twice, from Home and under another tab. */
    private val pages = HashMap<BotSession, Int>()

    /** The session for a page: a saved playlist's ([playlistId]), or Stash Bot itself, with [ask] on its line. */
    fun open(playlistId: Long?, ask: String = ""): BotSession {
        val session = latest?.takeIf { it.isFor(playlistId, ask) } ?: create(playlistId, ask)
        pages[session] = (pages[session] ?: 0) + 1
        session.returned(ask)
        return session
    }

    private fun BotSession.isFor(playlistId: Long?, ask: String): Boolean = when {
        playlistId != null -> playlist == playlistId
        working -> true
        // Finished while they were elsewhere: they see that first, unless they come with something new to say, or much later.
        else -> ask.isBlank() && unseenSince?.let { SystemClock.elapsedRealtime() - it < FRESH_MS } == true
    }

    private fun create(playlistId: Long?, ask: String) = BotSession(
        context, made, summary, supporter, artistImages, music, savedPlaylists, player, bot,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate), opening = playlistId, ask = ask,
        deletes = deletes, radioStarter = radioStarter, openings = openings, swaps = swaps, watch = this,
    )

    /** A page showing [session] is closed. */
    fun left(session: BotSession) {
        val n = (pages.remove(session) ?: 1) - 1
        if (n > 0) pages[session] = n else drop(session)
    }

    /** [session]'s page came in front of the listener, or went out of sight. */
    fun shown(session: BotSession, visible: Boolean) {
        session.visible = visible
        if (visible && session.unseenSince != null) {
            session.unseenSince = null
            run.seen()
            session.returned("")
        }
    }

    /** Closes [session] once no page shows it and there is nothing in it to come back to. */
    private fun drop(session: BotSession) {
        if (session in pages || session.working || (session === latest && session.unseenSince != null)) return
        if (session === latest) latest = null
        session.close()
    }

    // ── What the sessions say ───────────────────────────────────────────────────────────────────

    override fun busy(session: BotSession): BotNow? = run.now.value?.takeIf { latest !== session && latest?.working == true }

    override fun started(session: BotSession, what: BotNow) {
        val before = latest
        latest = session
        session.unseenSince = null
        session.unseenWhy = null
        if (before != null && before !== session) drop(before)
        run.started(what)
    }

    override fun moved(session: BotSession, what: BotNow) = run.moved(what)

    override fun ended(session: BotSession) = run.ended()

    override fun done(session: BotSession, name: String, songs: Int, change: Boolean, playlistId: Long) {
        if (session.visible) return
        session.unseenSince = SystemClock.elapsedRealtime()
        val text = context.resources.getQuantityString(if (change) R.plurals.madeforyou_told_changed else R.plurals.madeforyou_told_made, songs, songs)
        run.tell(context.getString(R.string.madeforyou_told_ready, name), text, playlistId)
    }

    override fun failed(session: BotSession, why: String, playlistId: Long) {
        if (session.visible) return
        session.unseenSince = SystemClock.elapsedRealtime()
        session.unseenWhy = why
        run.tell(context.getString(R.string.madeforyou_told_failed), why, playlistId)
    }

    private companion object {
        /** Someone who opens Stash Bot this long after it finished wants to ask for another. */
        const val FRESH_MS = 30 * 60_000L
    }
}
