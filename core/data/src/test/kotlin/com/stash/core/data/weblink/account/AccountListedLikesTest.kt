package com.stash.core.data.weblink.account

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import com.stash.core.data.weblink.FakeSyncServer
import com.stash.core.data.weblink.InMemoryWebLinkStore
import com.stash.core.data.weblink.LogEntry
import com.stash.core.data.weblink.SyncCrypto
import com.stash.core.data.weblink.WebLinkRepository
import com.stash.core.data.weblink.handoff.WireSong
import com.stash.core.data.weblink.mirror.FakeMirrorLibrary
import com.stash.core.data.weblink.mirror.FileMirrorStore
import com.stash.core.data.weblink.mirror.FirstMergeChoice
import com.stash.core.data.weblink.mirror.InMemoryMirrorStore
import com.stash.core.data.weblink.mirror.MirrorEngine
import com.stash.core.data.weblink.mirror.MirrorOp
import com.stash.core.data.weblink.mirror.MirrorRecord
import com.stash.core.data.weblink.mirror.MirrorRun
import com.stash.core.data.weblink.mirror.MirrorWire
import com.stash.core.data.weblink.mirror.SpaceView
import com.stash.core.data.weblink.mirror.song
import com.stash.core.model.weblink.Hlc
import java.util.Random
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Two phones of one account that both have a Spotify Liked Songs list: a phone takes Spotify back only from a like its own list has
 * held (sync-v1 §7.1 rules 5 to 7, §7.4). What an empty list lacks, or one switched off, half filled or of another Spotify account,
 * is no unlike: the other phone's likes stay in the account, at the sign-in and after it, and nothing goes back and forth.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class AccountListedLikesTest {
    private val server = FakeSyncServer()
    private var clock = 3_000_000L
    private val quick = Argon2id { pw, salt, m, t, p, n -> SyncCrypto.sha256(pw + salt + "$m|$t|$p".toByteArray()).copyOf(n) }

    private class MemoryAccountStore : AccountStore {
        var saved: LocalAccount? = null
        override suspend fun load(): LocalAccount? = saved
        override suspend fun save(account: LocalAccount) { saved = account }
        override suspend fun clear() { saved = null }
    }

    /** A like op, short: the song, whether it is liked, and where. */
    private data class Said(val title: String, val on: Boolean, val where: List<String>? = null)

    private fun liked(title: String, vararg where: String) = Said(title, true, where.toList())
    private fun unliked(title: String) = Said(title, false)

    /** A phone with a Spotify Liked Songs list, whatever is on it, and no other service's. */
    private inner class Phone(val model: String) {
        val store = InMemoryWebLinkStore()
        val keeper = AccountKeeper(MemoryAccountStore(), store)
        val repo = WebLinkRepository(server, store, keeper)
        val lib = FakeMirrorLibrary().apply { services.clear(); services += SPOTIFY }
        val records = InMemoryMirrorStore()

        /** "Include likes from Spotify and YouTube" here; null: it can't be read. */
        var include: Boolean? = true

        /** How much one batch of a push holds: [SMALL_PART], set before the first run, cuts a push of [MANY] songs into several. */
        var partBytes = SyncCrypto.PART_BYTES
        private var minted = 0
        val engine by lazy {
            MirrorEngine(
                server, store, repo, records, lib, { clock }, { "m_${model.filter { it.isLetterOrDigit() }}%05d".format(++minted).padEnd(18, '0').take(18) },
                partBytes, includeExternalLikes = { include },
            )
        }
        val accounts by lazy { AccountRepository(server, store, repo, keeper, quick, engine, { model }) }
        val me: String get() = store.id!!.deviceId

        suspend fun sync(): MirrorRun = engine.sync().also { clock += 1_000 }

        suspend fun signsIn() {
            assertThat(accounts.signIn(NAME, PASSWORD, byCode = false)).isEqualTo(AccountResult.Ok)
            accounts.firstSync()
        }

        /** The batches this phone wrote that are still in the log, opened. */
        suspend fun batches(): List<String> {
            val sp = store.space()!!
            return server.spaces.getValue(sp.spaceId).log.filter { it.device == me }.map {
                SyncCrypto.open(SyncCrypto.dataKey(sp.keyFor(it.env.e)!!, sp.spaceId), sp.spaceId, SyncCrypto.Place.LOG, it.env)
            }
        }

        /** Every like op among them, in order. */
        suspend fun said(): List<Said> =
            batches().flatMap { MirrorWire.readOps(it).ops }.filterIsInstance<MirrorOp.Like>().map { Said(it.s.title, it.on, it.likedOn) }

        /** What the account likes and where, as this phone's last run read it. */
        fun account(): Map<String, List<String>?> = records.record!!.view.likes.filter { it.on }.associate { it.s.title to it.likedOn }

        /** This phone's note on each like: the services whose list here has held it. */
        fun notes(): Map<String, List<String>?> = records.record!!.baseLikes.filter { it.on }.associate { it.s.title to it.listed }

        /** The record as 0.9.128 saved it: no notes. */
        fun savedByThe128() {
            val saved = FileMirrorStore.json.encodeToString(MirrorRecord.serializer(), records.record!!)
            records.record = FileMirrorStore.json.decodeFromString(MirrorRecord.serializer(), saved.replace(Regex(",\"listed\":\\[[^\\]]*\\]"), ""))
            assertThat(notes().values.filterNotNull()).isEmpty()
        }

        /** On this phone's Spotify list only. */
        fun onSpotify(vararg titles: String) = titles.forEach { lib.likeOn(song(it), SPOTIFY) }

        /** Hearted here and on this phone's Spotify list. */
        fun both(title: String) = lib.likeOn(song(title), STASH, SPOTIFY)

        fun hearted(title: String) = lib.likeOn(song(title), STASH)

        /** Neither hearted here nor on a list here any more. */
        fun gone(vararg titles: String) = titles.forEach { lib.unlike(song(it)) }
    }

    private val a = Phone("Pixel 5")
    private val b = Phone("Pixel 6")

    private suspend fun aCreates() {
        assertThat(a.accounts.create(NAME, PASSWORD, false)).isEqualTo(AccountResult.Ok)
        a.sync()
    }

    private suspend fun rounds(n: Int = 3) = repeat(n) {
        b.sync()
        a.sync()
    }

    /** Whatever a test did, cut off or not: each phone's saved base has a note on every like, and none on an unlike. */
    @After fun `every like is noted`() {
        for (p in listOf(a, b)) for (l in p.records.record?.baseLikes.orEmpty()) {
            assertWithMessage("${p.model}: ${l.s.title}, liked ${l.on}, noted ${l.listed}").that(l.listed != null).isEqualTo(l.on)
        }
    }

    // ------------------------------------------------------------------------------------------------ after the sign-in

    @Test fun `a phone whose Spotify list is empty, or switched off, takes no like of the other phone out of the account`() = runTest {
        a.onSpotify("Before")
        aCreates()
        b.signsIn()
        a.onSpotify("After")
        a.sync()
        rounds()
        assertThat(b.said()).isEmpty()
        assertThat(a.said()).containsExactly(liked("Before", SPOTIFY), liked("After", SPOTIFY))
        assertThat(b.account()).containsExactly("Before", listOf(SPOTIFY), "After", listOf(SPOTIFY))
        assertThat(b.lib.liked).isEmpty() // and it makes nothing of them here
    }

    @Test fun `once a song has been on this phone's own list, its leaving that list is an unlike`() = runTest {
        aCreates()
        b.signsIn()
        a.onSpotify("On both lists", "On the first's only")
        a.sync()
        b.sync()
        b.onSpotify("On both lists") // its own Spotify sync, a little later
        rounds()
        assertThat(b.said()).isEmpty()

        b.gone("On both lists")
        rounds()
        assertThat(b.said()).containsExactly(unliked("On both lists"))
        assertThat(a.said()).hasSize(2) // the first phone's list still holds it: not sent back
        assertThat(a.account().keys).containsExactly("On the first's only")
    }

    @Test fun `a song hearted on both phones and on one Spotify list goes once, and taking the heart off leaves the Spotify like`() = runTest {
        a.both("Shared")
        aCreates()
        b.signsIn()
        assertThat(b.lib.originsOf("Shared")).containsExactly(STASH)
        rounds()
        assertThat(a.said()).containsExactly(liked("Shared", STASH, SPOTIFY))
        assertThat(b.said()).isEmpty()

        b.gone("Shared")
        rounds()
        assertThat(b.said()).containsExactly(liked("Shared", SPOTIFY))
        assertThat(a.said()).hasSize(1)
        assertThat(a.lib.originsOf("Shared")).containsExactly(SPOTIFY)
    }

    @Test fun `two phones that read one Spotify account at different times each say what their list does once`() = runTest {
        aCreates()
        b.signsIn()
        a.both("Shared")
        b.both("Shared")
        rounds()
        assertThat(a.account()).containsExactly("Shared", listOf(STASH, SPOTIFY))
        val before = a.said().size + b.said().size

        // Taken off Spotify: the first phone's list knows, the second's not yet, which still says Spotify.
        a.hearted("Shared")
        a.sync()
        rounds(4)
        assertThat(a.account()).containsExactly("Shared", listOf(STASH, SPOTIFY))
        assertThat(a.said().size + b.said().size).isEqualTo(before + 2)

        b.hearted("Shared")
        rounds(4)
        assertThat(a.account()).containsExactly("Shared", listOf(STASH))
        assertThat(a.said().size + b.said().size).isEqualTo(before + 3)
    }

    @Test fun `a Spotify list taken out of the library and back again, half filled, unlikes nothing`() = runTest {
        a.onSpotify("First", "Second")
        a.both("Third")
        aCreates()
        a.lib.services.clear()
        a.gone("First", "Second")
        a.hearted("Third")
        a.sync()
        a.lib.services += SPOTIFY
        a.onSpotify("First")
        a.sync()
        assertThat(a.said()).hasSize(3)
        assertThat(a.account()).containsExactly("First", listOf(SPOTIFY), "Second", listOf(SPOTIFY), "Third", listOf(STASH, SPOTIFY))
    }

    @Test fun `a heart from the other phone takes nothing from what this phone's own list has said`() = runTest {
        a.onSpotify("Shared")
        aCreates()
        b.onSpotify("Shared")
        b.signsIn()
        a.both("Shared")
        a.sync()
        b.include = null // it takes the heart, and compares nothing in this run
        b.sync()
        assertThat(b.lib.originsOf("Shared")).containsExactly(STASH, SPOTIFY).inOrder()
        b.hearted("Shared") // off its Spotify list before it compares again
        b.include = true
        b.sync()
        assertThat(b.said()).containsExactly(liked("Shared", STASH))
    }

    @Test fun `a like that went out though its answer was lost, read back from a snapshot, is still this phone's own`() = runTest {
        aCreates()
        b.signsIn()
        a.sync()
        a.onSpotify("Lost answer")
        server.loseNextPostAnswer = true
        assertThat(a.sync()).isInstanceOf(MirrorRun.Retry::class.java)
        // The other phone writes the whole log into a snapshot meanwhile.
        server.logLimit = 1
        b.hearted("Other")
        b.sync()
        server.logLimit = 2_000
        assertThat(server.spaces.getValue(a.store.space()!!.spaceId).snapUpto).isGreaterThan(0)

        a.gone("Lost answer") // off its list again before it could read any of that
        rounds()
        assertThat(a.said()).containsExactly(unliked("Lost answer"))
        assertThat(b.account()).containsExactly("Other", listOf(STASH))
    }

    /**
     * [title] is hearted in the account and here, and on the Spotify list here too, which this phone noted at its first merge: but that
     * was cut off before anything of it went.
     */
    private suspend fun notedAndNotSaid(title: String) {
        a.hearted(title)
        a.hearted("Heart there")
        aCreates()
        b.both(title)
        b.hearted("Mine")
        b.signsIn()
        server.failPostsAfter = 0
        assertThat(answers(FirstMergeChoice.COMBINE)).isInstanceOf(MirrorRun.Retry::class.java)
        server.failPostsAfter = null
        assertThat(b.notes()).containsEntry(title, listOf(SPOTIFY))
        assertThat(b.account()).containsEntry(title, listOf(STASH))
    }

    @Test fun `what this phone's list held before the account said so takes nothing from the other phone later`() = runTest {
        notedAndNotSaid("Shared")
        b.hearted("Shared") // off its Spotify list again
        b.sync()
        assertThat(b.notes()).containsEntry("Shared", emptyList<String>())
        a.both("Shared")
        a.sync()
        rounds()
        assertThat(b.said()).containsExactly(liked("Mine", STASH))
        assertThat(b.account()).containsEntry("Shared", listOf(STASH, SPOTIFY))
    }

    @Test fun `what the other phone's list says while the song leaves this phone's list is the other phone's word`() = runTest {
        notedAndNotSaid("Shared")
        a.both("Shared")
        a.sync()
        b.hearted("Shared") // off its own list before it reads what the first phone's says
        rounds()
        assertThat(b.said()).containsExactly(liked("Mine", STASH))
        assertThat(b.account()).containsEntry("Shared", listOf(STASH, SPOTIFY))
    }

    @Test fun `a heart no row here can hold is no unlike`() = runTest {
        aCreates()
        b.signsIn()
        b.lib.unholdable += "Too long a name"
        a.both("Too long a name")
        a.sync()
        rounds()
        assertThat(b.said()).isEmpty()
        assertThat(b.records.record!!.baseLikes.single().on).isFalse()
    }

    @Test fun `the note stays on the phone - no batch, snapshot or view has it`() = runTest {
        a.both("Shared")
        aCreates()
        b.onSpotify("Shared")
        b.signsIn()
        rounds()
        val batches = a.batches() + b.batches()
        server.logLimit = 1
        a.hearted("Another")
        a.sync() // the first phone writes the snapshot
        assertThat(a.notes()).containsExactly("Shared", listOf(SPOTIFY), "Another", emptyList<String>())
        assertThat(b.notes()).containsExactly("Shared", listOf(SPOTIFY))

        val sp = a.store.space()!!
        val space = server.spaces.getValue(sp.spaceId)
        val snapshot = SyncCrypto.openParts(
            SyncCrypto.dataKey(sp.keyFor(space.epoch)!!, sp.spaceId), sp.spaceId,
            { i, n -> SyncCrypto.Place.snapshot(space.snapUpto, i, n) }, space.snapshot.map { it.env },
        )
        val view = FileMirrorStore.json.encodeToString(SpaceView.serializer(), a.records.record!!.view)
        val texts = batches + a.batches() + snapshot + view
        for (text in listOf(texts.first(), snapshot, view)) assertThat(text).contains("Shared")
        for (text in texts) assertThat(text).doesNotContain("listed")
    }

    // ------------------------------------------------------------------------------------------------ one phone, and the update

    @Test fun `on a phone alone in its account a song taken off Spotify goes out of it`() = runTest {
        a.onSpotify("Stays", "Goes")
        a.both("Keeps its heart")
        a.hearted("Heart")
        aCreates()
        a.gone("Goes")
        a.hearted("Keeps its heart")
        a.sync()
        a.sync()
        assertThat(a.said().drop(4)).containsExactly(liked("Keeps its heart", STASH), unliked("Goes"))
        assertThat(a.account()).containsExactly("Stays", listOf(SPOTIFY), "Keeps its heart", listOf(STASH), "Heart", listOf(STASH))
    }

    @Test fun `right after the update a phone alone still takes back what left its Spotify list around it`() = runTest {
        a.onSpotify("Stays", "Goes")
        a.both("Keeps its heart")
        aCreates()
        a.savedByThe128()
        a.gone("Goes")
        a.hearted("Keeps its heart")
        a.sync()
        assertThat(a.said().drop(3)).containsExactly(liked("Keeps its heart", STASH), unliked("Goes"))
        assertThat(a.notes()).containsExactly("Stays", listOf(SPOTIFY), "Keeps its heart", emptyList<String>())
    }

    @Test fun `right after the update the other phone's likes are its own, and those on this phone's list too are both's`() = runTest {
        a.onSpotify("On both lists", "On the first's only")
        aCreates()
        b.onSpotify("On both lists")
        b.signsIn()
        b.savedByThe128()
        b.sync()
        assertThat(b.notes()).containsExactly("On both lists", listOf(SPOTIFY), "On the first's only", emptyList<String>())
        b.gone("On both lists")
        rounds()
        assertThat(b.said()).containsExactly(unliked("On both lists"))
        assertThat(a.account().keys).containsExactly("On the first's only")
    }

    @Test fun `right after the update a heart the other phone gives one of its own likes arrives here and stays`() = runTest {
        a.onSpotify("On the first's only")
        aCreates()
        b.signsIn()
        b.savedByThe128()
        a.both("On the first's only")
        a.sync()
        rounds() // the update's first run here reads that heart: nothing of the song was taken off here
        assertThat(b.lib.originsOf("On the first's only")).containsExactly(STASH)
        assertThat(b.said()).isEmpty()
        assertThat(a.account()).containsExactly("On the first's only", listOf(STASH, SPOTIFY))
    }

    // ------------------------------------------------------------------------------------------------ the first merge

    /** The account as the first phone fills it, then the second one signs in with likes of its own: it asks. */
    private suspend fun bothHoldLikes() {
        a.onSpotify("On both lists", "Only there")
        a.both("Heart on both")
        a.hearted("Heart there")
        aCreates()
        b.onSpotify("On both lists", "Mine on Spotify")
        b.hearted("Heart on both")
        b.hearted("Mine")
        b.signsIn()
        assertThat(b.engine.status.value.question).isNotNull()
        assertThat(b.said()).isEmpty()
    }

    private suspend fun answers(choice: FirstMergeChoice) = b.engine.answer(choice, b.engine.status.value.question).also { clock += 1_000 }

    private val there = mapOf(
        "On both lists" to listOf(SPOTIFY), "Only there" to listOf(SPOTIFY), "Heart on both" to listOf(STASH, SPOTIFY), "Heart there" to listOf(STASH),
    )
    private val mine = mapOf("Mine" to listOf(STASH), "Mine on Spotify" to listOf(SPOTIFY))

    @Test fun `Combine adds this phone's likes and takes nothing of the other's out`() = runTest {
        bothHoldLikes()
        assertThat(answers(FirstMergeChoice.COMBINE)).isEqualTo(MirrorRun.Done)
        rounds()
        assertThat(b.said()).containsExactly(liked("Mine", STASH), liked("Mine on Spotify", SPOTIFY))
        assertThat(a.account()).isEqualTo(there + mine)
        assertThat(b.lib.likedTitles()).containsExactly("On both lists", "Heart on both", "Heart there", "Mine", "Mine on Spotify")
    }

    @Test fun `Use theirs sends nothing and leaves the account as it was`() = runTest {
        bothHoldLikes()
        assertThat(answers(FirstMergeChoice.THEIRS)).isEqualTo(MirrorRun.Done)
        rounds()
        assertThat(b.said()).isEmpty()
        assertThat(a.account()).isEqualTo(there)
        assertThat(b.lib.likedTitles()).containsExactly("On both lists", "Heart on both", "Heart there", "Mine on Spotify")
    }

    @Test fun `Use mine takes every like out that isn't here, also those only the other phone's list has held`() = runTest {
        bothHoldLikes()
        assertThat(answers(FirstMergeChoice.MINE)).isEqualTo(MirrorRun.Done)
        assertThat(b.said()).containsAtLeast(unliked("Only there"), unliked("Heart there"), liked("Mine", STASH), liked("Mine on Spotify", SPOTIFY))
        rounds()
        // The first phone says once more that the heart is on its Spotify list as well, and that is the end of it.
        assertThat(a.account()).isEqualTo(there - "Only there" - "Heart there" + mine)
        val before = a.said().size + b.said().size
        rounds()
        assertThat(a.said().size + b.said().size).isEqualTo(before)
    }

    private val rnd = Random(11)

    /** Songs whose words don't pack: [MANY] of them are more than one batch of [SMALL_PART]. */
    private fun many(): List<WireSong> {
        val chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        fun word() = CharArray(24) { chars[rnd.nextInt(chars.length)] }.concatToString()
        return List(MANY) { song(word(), word()) }
    }

    @Test fun `Combine cut off after its first batch goes on where it was, also for a song that left the list in between`() = runTest {
        b.partBytes = SMALL_PART
        a.onSpotify("Only there")
        a.hearted("Heart there")
        aCreates()
        val here = many().onEach { b.lib.like(it, external = true) }
        b.signsIn()
        server.failPostsAfter = 1
        assertThat(answers(FirstMergeChoice.COMBINE)).isInstanceOf(MirrorRun.Retry::class.java)
        val first = b.said()
        assertThat(first.size).isIn(1 until MANY)
        assertThat(b.notes()).containsAtLeastEntriesIn(first.associate { it.title to listOf(SPOTIFY) })

        // One that is in the account by now, off Spotify before the next run.
        val left = here.single { it.title == first.first().title }
        b.lib.unlike(left)
        server.failPostsAfter = null
        assertThat(b.sync()).isEqualTo(MirrorRun.Done)
        rounds()
        assertThat(b.said().filter { !it.on }).containsExactly(unliked(left.title))
        assertThat(b.said()).hasSize(MANY + 1)
        assertThat(a.account().keys).containsExactlyElementsIn(here.map { it.title } - left.title + "Only there" + "Heart there")
    }

    @Test fun `Use theirs cut off before anything went leaves the account as it was`() = runTest {
        bothHoldLikes()
        server.failPostsAfter = 0
        assertThat(answers(FirstMergeChoice.THEIRS)).isInstanceOf(MirrorRun.Retry::class.java)
        server.failPostsAfter = null
        rounds()
        assertThat(b.engine.status.value.question).isNull()
        assertThat(b.said()).isEmpty()
        assertThat(a.account()).isEqualTo(there)
    }

    @Test fun `Use mine cut off after its first batch takes the rest out in a later run`() = runTest {
        b.partBytes = SMALL_PART
        val extras = many().onEach { a.lib.like(it, external = true) }
        aCreates()
        b.hearted("Mine")
        b.signsIn()
        server.failPostsAfter = 1
        assertThat(answers(FirstMergeChoice.MINE)).isInstanceOf(MirrorRun.Retry::class.java)
        assertThat(b.said().count { !it.on }).isIn(1 until MANY)

        server.failPostsAfter = null
        assertThat(b.sync()).isEqualTo(MirrorRun.Done)
        assertThat(b.engine.status.value.heldRemovals).isEqualTo(0)
        assertThat(b.said().filter { !it.on }.map { it.title }).containsExactlyElementsIn(extras.map { it.title })
        rounds()
        assertThat(a.account()).containsExactly("Mine", listOf(STASH))
    }

    // ------------------------------------------------------------------------------------------------ the switch, and the hold

    @Test fun `with Include likes off here, a song hearted on both phones and on both lists stays as the other phone says it`() = runTest {
        a.both("Shared")
        aCreates()
        b.include = false
        b.both("Shared")
        b.signsIn()
        rounds()
        assertThat(b.said()).isEmpty()
        assertThat(a.said()).containsExactly(liked("Shared", STASH, SPOTIFY))
    }

    @Test fun `Include likes turned off here, each phone says once what its own list has of a song hearted on both`() = runTest {
        a.both("Shared")
        aCreates()
        b.both("Shared")
        b.signsIn()
        b.include = false
        rounds()
        // This phone takes its Spotify out; the first one's list has the song too, says so, and that is the end of it.
        assertThat(b.said()).containsExactly(liked("Shared", STASH))
        assertThat(a.said()).containsExactly(liked("Shared", STASH, SPOTIFY), liked("Shared", STASH, SPOTIFY))
        assertThat(b.account()).containsExactly("Shared", listOf(STASH, SPOTIFY))
    }

    @Test fun `Include likes turned off here takes this phone's Spotify out also of a song the other phone hearted since`() = runTest {
        aCreates()
        b.onSpotify("Shared")
        b.signsIn()
        a.hearted("Shared")
        a.sync()
        rounds()
        assertThat(b.lib.originsOf("Shared")).containsExactly(STASH, SPOTIFY).inOrder()
        assertThat(b.account()).containsExactly("Shared", listOf(STASH, SPOTIFY))
        b.include = false
        rounds()
        assertThat(b.account()).containsExactly("Shared", listOf(STASH))
        b.include = true
        rounds()
        assertThat(b.said()).containsExactly(liked("Shared", SPOTIFY), liked("Shared", STASH), liked("Shared", STASH, SPOTIFY)).inOrder()
        assertThat(a.said()).containsExactly(liked("Shared", STASH, SPOTIFY))
    }

    @Test fun `with Include likes off here, a heart given and taken off here leaves the other phone's Spotify like`() = runTest {
        a.onSpotify("Shared")
        aCreates()
        b.include = false
        b.onSpotify("Shared")
        b.signsIn()
        b.both("Shared")
        rounds()
        assertThat(a.lib.originsOf("Shared")).containsExactly(STASH, SPOTIFY).inOrder()
        b.onSpotify("Shared") // the heart off again, still on the list
        rounds()
        assertThat(b.said()).containsExactly(liked("Shared", STASH, SPOTIFY), liked("Shared", SPOTIFY)).inOrder()
        assertThat(a.lib.originsOf("Shared")).containsExactly(SPOTIFY)
        assertThat(a.account()).containsExactly("Shared", listOf(SPOTIFY))
    }

    @Test fun `Include likes off and on takes this phone's own Spotify likes out and puts them back, never the other phone's`() = runTest {
        a.onSpotify("The other's", "On both lists")
        aCreates()
        b.onSpotify("On both lists")
        b.both("Mine")
        b.onSpotify("Mine on Spotify")
        b.signsIn()
        b.engine.status.value.question?.let { answers(FirstMergeChoice.COMBINE) }
        rounds()
        assertThat(b.said()).containsExactly(liked("Mine", STASH, SPOTIFY), liked("Mine on Spotify", SPOTIFY))

        b.include = false
        rounds()
        assertThat(b.said().drop(2)).containsExactly(liked("Mine", STASH), unliked("Mine on Spotify"))
        a.onSpotify("The other's next")
        a.sync()
        rounds()
        b.include = true
        rounds()
        assertThat(b.said().drop(4)).containsExactly(liked("Mine", STASH, SPOTIFY), liked("Mine on Spotify", SPOTIFY))
        assertThat(b.account()).containsExactly(
            "The other's", listOf(SPOTIFY), "On both lists", listOf(SPOTIFY), "The other's next", listOf(SPOTIFY),
            "Mine", listOf(STASH, SPOTIFY), "Mine on Spotify", listOf(SPOTIFY),
        )
    }

    @Test fun `with Include likes off, the services the account names of a song are no note of this phone's`() = runTest {
        for (p in listOf(a, b)) p.lib.services += YOUTUBE
        a.lib.likeOn(song("Shared"), YOUTUBE)
        aCreates()
        b.onSpotify("Shared")
        b.signsIn()
        rounds()
        assertThat(b.said()).containsExactly(liked("Shared", SPOTIFY, YOUTUBE))
        b.include = false
        b.sync()
        assertThat(b.said().drop(1)).containsExactly(liked("Shared", YOUTUBE)) // its own Spotify taken out
        b.engine.releaseRemovals(send = false) // Keep: carried from now on as the account has it, YouTube Music and all
        b.sync()
        assertThat(b.notes()).containsExactly("Shared", emptyList<String>())

        b.gone("Shared")
        rounds()
        assertThat(b.said()).hasSize(2)
        assertThat(a.account()).containsExactly("Shared", listOf(YOUTUBE))
    }

    @Test fun `a whole list gone here is held without the other phone's likes, and both answers do what they say`() = runTest {
        val shared = Array(MirrorEngine.MASS_REMOVALS) { "S$it" }
        a.onSpotify(*shared)
        aCreates()
        b.onSpotify(*shared)
        b.signsIn()
        a.onSpotify("New there")
        a.sync()
        b.sync()

        b.gone(*shared)
        b.sync()
        assertThat(b.engine.status.value.heldRemovals).isEqualTo(shared.size)
        b.sync() // still held, whatever runs in between
        assertThat(b.engine.status.value.heldRemovals).isEqualTo(shared.size)
        b.engine.releaseRemovals(send = false)
        rounds()
        assertThat(b.engine.status.value.heldRemovals).isEqualTo(0)
        assertThat(b.said()).isEmpty()

        b.onSpotify(*shared)
        b.sync()
        b.gone(*shared)
        b.sync()
        assertThat(b.engine.status.value.heldRemovals).isEqualTo(shared.size)
        b.engine.releaseRemovals(send = true)
        rounds()
        assertThat(b.said()).containsExactlyElementsIn(shared.map { unliked(it) })
        assertThat(a.account()).containsExactly("New there", listOf(SPOTIFY))
    }

    @Test fun `a big part of this phone's likes gone at once is held, however many likes the other phone has in the account`() = runTest {
        a.onSpotify(*Array(5 * MirrorEngine.MASS_REMOVALS_MIN) { "There $it" })
        aCreates()
        val own = Array(4 * MirrorEngine.MASS_REMOVALS_MIN) { "Own $it" }
        b.onSpotify(*own)
        b.signsIn()
        assertThat(answers(FirstMergeChoice.COMBINE)).isEqualTo(MirrorRun.Done)
        assertThat(b.account()).hasSize(9 * MirrorEngine.MASS_REMOVALS_MIN)

        b.gone(*own.copyOfRange(0, MirrorEngine.MASS_REMOVALS_MIN)) // a quarter of its own: not over it, so they go
        b.sync()
        assertThat(b.engine.status.value.heldRemovals).isEqualTo(0)
        assertThat(b.said().count { !it.on }).isEqualTo(MirrorEngine.MASS_REMOVALS_MIN)

        // As many again are a third of what it has left, and still an eighth of what the account holds.
        b.gone(*own.copyOfRange(MirrorEngine.MASS_REMOVALS_MIN, 2 * MirrorEngine.MASS_REMOVALS_MIN))
        b.sync()
        assertThat(b.engine.status.value.heldRemovals).isEqualTo(MirrorEngine.MASS_REMOVALS_MIN)
        assertThat(b.said().count { !it.on }).isEqualTo(MirrorEngine.MASS_REMOVALS_MIN)
    }

    // ------------------------------------------------- a heart from elsewhere, and this phone's own list, before one run

    @Test fun `a heart the other phone gives while this phone's Spotify sync brings the song arrives here and stays there`() = runTest {
        aCreates(); b.signsIn(); rounds()
        a.hearted("S"); a.sync()
        b.onSpotify("S")
        rounds()
        assertThat(a.lib.originsOf("S")).contains(STASH)
        assertThat(b.lib.originsOf("S")).containsExactly(STASH, SPOTIFY)
        assertThat(a.account()["S"]).containsExactly(STASH, SPOTIFY)
    }

    @Test fun `a heart the other phone gives while the song leaves this phone's Spotify list stays`() = runTest {
        a.onSpotify("S"); aCreates(); b.onSpotify("S"); b.signsIn(); rounds()
        a.both("S"); a.sync()
        b.gone("S")
        rounds()
        assertThat(a.lib.originsOf("S")).contains(STASH)
        assertThat(b.lib.originsOf("S")).contains(STASH)
        assertThat(a.account()["S"]).contains(STASH)
    }

    @Test fun `a heart given in a browser while this phone's Spotify sync brings the song arrives here and stays`() = runTest {
        aCreates(); a.sync()
        val sp = a.store.space()!!
        val space = server.spaces.getValue(sp.spaceId)
        val heart = MirrorOp.Like(song("S"), true, Hlc(server.serverNow + 5, 0, BROWSER), listOf(STASH))
        val env = SyncCrypto.seal(
            SyncCrypto.dataKey(sp.keyFor(space.epoch)!!, sp.spaceId), sp.spaceId, space.epoch, SyncCrypto.Place.LOG,
            MirrorWire.opsJson(BROWSER, listOf(heart)),
        )
        space.log += LogEntry(++space.head, BROWSER, ++server.serverNow, env)
        a.onSpotify("S")
        a.sync(); a.sync()
        assertThat(a.lib.originsOf("S")).containsExactly(STASH, SPOTIFY)
        assertThat(a.account()["S"]).containsExactly(STASH, SPOTIFY)
    }

    /** What this phone did itself still wins over what it reads in the same run. */
    @Test fun `a heart taken off here is not given back by the other phone's older one`() = runTest {
        a.hearted("S"); aCreates(); b.signsIn(); rounds()
        a.both("S"); a.sync()
        b.gone("S")
        rounds()
        assertThat(b.lib.originsOf("S")).isNull()
        assertThat(a.lib.originsOf("S")).doesNotContain(STASH)
    }

    private companion object {
        const val BROWSER = "d_web00000"
        const val NAME = "listener_one"
        const val PASSWORD = "correct horse battery staple"
        const val STASH = "stash"
        const val SPOTIFY = "spotify"
        const val YOUTUBE = "youtube"

        /** A tenth of the app's part, filled by a tenth of the songs. */
        const val SMALL_PART = SyncCrypto.PART_BYTES / 10
        const val MANY = 2_000
    }
}
