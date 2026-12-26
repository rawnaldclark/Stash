package com.stash.core.media.tuning

import com.google.common.truth.Truth.assertThat
import com.stash.core.model.tuning.SongTuning
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Where a starting song's reading comes from ([SongReadingBook]): its row, else what was noted, else a piece
 * measured now. The measurements are deferreds the test completes; the clock is the test's.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SongReadingBookTest {
    @get:Rule val tmp = TemporaryFolder()

    private val scope = TestScope()
    private val rows = HashMap<Long, MutableStateFlow<SongTuning>>()
    private val pieces = HashMap<String, CompletableDeferred<SongReadingBook.Piece?>>()
    private val fetchingSaid = mutableListOf<String>()
    private val pieceAsked = mutableListOf<String>()
    private val storedOnRow = mutableListOf<Triple<Long, Float, Float>>()
    private var rowExists = true
    private val notesFile by lazy { tmp.newFile("notes.tsv").also { it.delete() } }

    private fun row(id: Long) = rows.getOrPut(id) { MutableStateFlow(SongTuning.NotMeasured) }

    private fun book(startFetchAtOnce: Boolean = true) = SongReadingBook(
        scope = scope.backgroundScope,
        io = StandardTestDispatcher(scope.testScheduler),
        rowTuning = { row(it) },
        notes = SongReadingNotes(notesFile),
        piece = { key, fetching ->
            pieceAsked += key
            if (startFetchAtOnce) {
                fetching()
                fetchingSaid += key
            }
            pieces.getOrPut(key) { CompletableDeferred() }.await()
        },
        storeOnRow = { id, cents, confidence ->
            if (rowExists) {
                storedOnRow += Triple(id, cents, confidence)
                row(id).value = SongTuning.of(cents, confidence, 1L)
            }
            rowExists
        },
    )

    private fun reading(cents: Double, confidence: Double, seconds: Double, of: Int) = TuningMonitor.Reading(cents, confidence, seconds, of)
    private fun held(serial: Int, key: String) = SongShiftHold.Held(serial, key, 0f, measured = false, settled = false)

    @Test fun `a measured row is the answer, and nothing else is asked`() = scope.runTest {
        row(1).value = SongTuning.Measured(21.7f)
        val book = book()
        assertThat(book.peek("1")).isEqualTo(SongReading.None(coming = true)) // its row is being read
        runCurrent()
        assertThat(book.peek("1")).isEqualTo(SongReading.Known(21.7f, settled = true))
        assertThat(pieceAsked).isEmpty()
    }

    @Test fun `a row measured as having no pitch is a standard recording, settled`() = scope.runTest {
        row(1).value = SongTuning.NoPitch
        val book = book()
        book.prepare(listOf("1"))
        runCurrent()
        assertThat(book.peek("1")).isEqualTo(SongReading.Known(0f, settled = true))
    }

    @Test fun `an unmeasured song has a piece measured, and is on its way until that lands`() = scope.runTest {
        val book = book()
        book.prepare(listOf("1"))
        runCurrent()
        assertThat(book.peek("1")).isEqualTo(SongReading.None(coming = true))

        pieces.getValue("1").complete(SongReadingBook.Piece(-17.2f, 0.93f))
        runCurrent()

        assertThat(book.peek("1")).isEqualTo(SongReading.Known(-17.2f, settled = false))
    }

    @Test fun `a piece that is not sure is no reading - and is not fetched again on the next play`() = scope.runTest {
        val first = book()
        first.prepare(listOf("1"))
        runCurrent()
        pieces.getValue("1").complete(SongReadingBook.Piece(12f, 0.4f))
        runCurrent()
        assertThat(first.peek("1")).isEqualTo(SongReading.None(coming = false))

        // Another day: the app was restarted, the song is played again.
        pieceAsked.clear()
        val later = book()
        later.prepare(listOf("1"))
        runCurrent()
        assertThat(later.peek("1")).isEqualTo(SongReading.None(coming = false))
        assertThat(pieceAsked).isEmpty()
    }

    @Test fun `a fetch that fails is no reading, and nothing is noted`() = scope.runTest {
        val book = book()
        book.prepare(listOf("1"))
        runCurrent()
        pieces.getValue("1").complete(null)
        runCurrent()
        assertThat(book.peek("1")).isEqualTo(SongReading.None(coming = false))
        assertThat(SongReadingNotes(notesFile).get("1")).isNull()
    }

    @Test fun `while the stream's link is not known the song is not on its way - nothing waits for it`() = scope.runTest {
        val book = book(startFetchAtOnce = false) // the piece source is still waiting for the link
        book.prepare(listOf("1"))
        runCurrent()
        assertThat(pieceAsked).containsExactly("1")
        assertThat(book.peek("1")).isEqualTo(SongReading.None(coming = false))
    }

    @Test fun `a piece read on an earlier play is used on the next, before the first frame`() = scope.runTest {
        val first = book()
        first.prepare(listOf("1"))
        runCurrent()
        pieces.getValue("1").complete(SongReadingBook.Piece(-17.2f, 0.93f))
        runCurrent()

        pieceAsked.clear()
        val later = book()
        later.prepare(listOf("1"))
        runCurrent()
        assertThat(later.peek("1")).isEqualTo(SongReading.Known(-17.2f, settled = false))
        assertThat(pieceAsked).isEmpty()
    }

    @Test fun `a whole-file reading that lands takes over from a piece`() = scope.runTest {
        val book = book()
        book.prepare(listOf("1"))
        runCurrent()
        row(1).value = SongTuning.Measured(-16.9f) // measured when the download finished, or when it was queued
        pieces.getValue("1").complete(SongReadingBook.Piece(-17.2f, 0.93f))
        runCurrent()
        assertThat(book.peek("1")).isEqualTo(SongReading.Known(-16.9f, settled = true))
    }

    // --- what a song reads as while it plays ---

    @Test fun `a minute of a library song as it plays is kept on its row - a downloaded file's too`() = scope.runTest {
        val book = book()
        book.prepare(listOf("1"))
        runCurrent()
        val player = Any()

        book.heard(player, held(7, "1"), reading(8.1, 0.9, 30.0, of = 7))
        runCurrent()
        assertThat(storedOnRow).isEmpty() // too early

        book.heard(player, held(7, "1"), reading(8.3, 0.9, 60.0, of = 7))
        runCurrent()
        assertThat(storedOnRow).containsExactly(Triple(1L, 8.3f, 0.9f))
        assertThat(book.peek("1")).isEqualTo(SongReading.Known(8.3f, settled = true)) // for its next play
    }

    @Test fun `a song with no row keeps its reading in the notes, under its own name`() = scope.runTest {
        rowExists = false
        val key = "-1203948" // a search result's made-up id
        val book = book()
        book.prepare(listOf(key))
        runCurrent()
        pieces.getValue(key).complete(null)
        val player = Any()

        book.heard(player, held(3, key), reading(-9.4, 0.8, 64.0, of = 3))
        runCurrent()

        assertThat(book.peek(key)).isEqualTo(SongReading.Known(-9.4f, settled = true))
        val note = SongReadingNotes(notesFile).get(key)!!
        assertThat(note.cents).isEqualTo(-9.4f)
        assertThat(note.settled).isTrue()
    }

    @Test fun `a Listen Together override never writes its listener's row`() = scope.runTest {
        val key = "pin:yt:abc"
        val book = book()
        val player = Any()
        book.heard(player, held(3, key), reading(-9.4, 0.8, 64.0, of = 3))
        runCurrent()
        assertThat(storedOnRow).isEmpty()
        assertThat(SongReadingNotes(notesFile).get(key)!!.cents).isEqualTo(-9.4f)
    }

    @Test fun `a reading is kept for the play it heard, not the one that has started since`() = scope.runTest {
        val book = book()
        val player = Any()
        book.heard(player, held(7, "1"), reading(8.0, 0.9, 30.0, of = 7))
        // Song 2 has started; song 1's last reading arrives late from the background thread.
        book.heard(player, held(8, "2"), reading(8.3, 0.9, 60.0, of = 7))
        runCurrent()
        assertThat(storedOnRow).containsExactly(Triple(1L, 8.3f, 0.9f))
    }

    @Test fun `a reading for a play nobody can name is dropped`() = scope.runTest {
        val book = book()
        book.heard(Any(), held(8, "2"), reading(8.3, 0.9, 60.0, of = 7))
        book.heard(Any(), null, reading(8.3, 0.9, 60.0, of = 7))
        book.heard(Any(), held(8, "2"), TuningMonitor.Reading(8.3, 0.9, 60.0)) // untagged
        runCurrent()
        assertThat(storedOnRow).isEmpty()
    }

    @Test fun `only the most recent songs are followed`() = scope.runTest {
        val book = book()
        for (i in 1..SongReadingBook.MAX_FOLLOWED + 4) {
            book.prepare(listOf("$i"))
            runCurrent()
        }
        assertThat(pieceAsked).hasSize(SongReadingBook.MAX_FOLLOWED + 4)
        // The oldest were let go: their piece measurements were cancelled with them.
        pieceAsked.clear()
        book.prepare(listOf("1"))
        runCurrent()
        assertThat(pieceAsked).containsExactly("1")
    }

    // --- the notes file ---

    @Test fun `notes survive a restart, keep the newest, and a settled one is not replaced by a piece`() {
        val file = tmp.newFile("n.tsv").also { it.delete() }
        var now = 100L
        val notes = SongReadingNotes(file, max = 3) { now++ }
        notes.put("a", 1f, 0.9f, settled = false)
        notes.put("b", 2f, 0.9f, settled = true)
        notes.put("b", 9f, 0.9f, settled = false) // ignored
        notes.put("c", 3f, 0.3f, settled = false)
        notes.put("d", 4f, 0.9f, settled = false) // pushes "a" out

        val again = SongReadingNotes(file, max = 3)
        assertThat(again.get("a")).isNull()
        assertThat(again.get("b")).isEqualTo(SongReadingNotes.Note(2f, 0.9f, settled = true, atMs = 101L))
        assertThat(again.get("c")!!.confidence).isEqualTo(0.3f)
        assertThat(again.get("d")!!.cents).isEqualTo(4f)
    }

    @Test fun `a damaged notes file is an empty one`() {
        val file = tmp.newFile("bad.tsv")
        file.writeText("x\tnot-a-number\t1\t1\t1\nhalf a line\n42\t3.5\t0.9\t1\t7\n")
        val notes = SongReadingNotes(file)
        assertThat(notes.get("x")).isNull()
        assertThat(notes.get("42")).isEqualTo(SongReadingNotes.Note(3.5f, 0.9f, settled = true, atMs = 7L))
    }
}
