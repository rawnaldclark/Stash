package com.stash.feature.library.madeforyou

import com.stash.core.data.madeforyou.Pick

/**
 * What the making screen shows, in the order it arrived. The view model appends; the screen's [Pacer] reveals.
 * Text entries only ever grow by appending, so what the pacer has shown stays a prefix of what is there.
 */
sealed interface Feed {
    /** Characters of reading this costs. */
    val units: Int

    /** The app's own line: "Reading 2,318 likes and 14,906 plays.", "Looking up songs by ...". Appears whole. */
    data class Note(val text: String, val about: About = About.Other) : Feed {
        override val units get() = text.length

        /** What the screen's header takes from the note once it shows; the words can be in any language. */
        enum class About { Looking, Refill, Other }
    }

    /** A **line** of the summarised thinking, once it is whole. */
    data class Heading(val text: String) : Feed { override val units get() = text.length }

    /**
     * A paragraph of the thinking, or a song's aside ([ref]: the song it is about, "Title · Artist"). Marks are
     * stripped and line breaks made spaces. [open]: more of it is still arriving.
     */
    data class Para(val text: String, val open: Boolean = false, val ref: String? = null) : Feed { override val units get() = text.length }

    /** A chosen song. It goes to the playlist on its own clock and costs the story no reading time. */
    data class Song(val pick: Pick) : Feed { override val units get() = 0 }
}

/**
 * Cleaning the model's summarised thinking for the screen: marks stripped, and what it says about its own answer
 * (the JSON, the format, the output) left out, since that is not thinking about music.
 */
internal object Thinking {
    private val MARKS = Regex("[*#`_>]+")
    private val BULLET = Regex("(?m)^\\s*[-•]\\s+")
    private val SPACES = Regex("\\s+")
    private val SENTENCE_GAP = Regex("(?<=[.!?])\\s+")
    private val ABBREVIATIONS = setOf("mr", "mrs", "ms", "dr", "vs", "st", "e.g", "i.e", "etc", "feat", "no")

    /** [raw] without marks, bullets or line breaks. */
    fun plain(raw: String): String = raw.replace(BULLET, "").replace(MARKS, "").replace(SPACES, " ").trim()

    /** The sentences of [text] (already plain). */
    fun sentences(text: String): List<String> = if (text.isBlank()) emptyList() else text.split(SENTENCE_GAP).map(String::trim).filter(String::isNotEmpty)

    /** Whether the last sentence of [text] has surely ended: it stops with . ! or ? that is not an abbreviation or a number. */
    private fun endsWhole(text: String): Boolean {
        val t = text.trimEnd('"', '\'', ')', '”', '’')
        if (t.isEmpty() || t.last() !in ".!?") return false
        if (t.last() != '.') return true
        val word = t.dropLast(1).substringAfterLast(' ').lowercase()
        return word.length > 1 && word !in ABBREVIATIONS && !word.last().isDigit()
    }

    /**
     * The text of a paragraph for the screen. While it is [closed] that is every sentence that is not about the
     * answer's format; while it is still arriving, only the sentences that have ended, so nothing shown is taken
     * back when the rest of a sentence arrives.
     */
    fun clean(raw: String, closed: Boolean): String {
        val all = sentences(plain(raw))
        val whole = if (closed || all.isEmpty() || endsWhole(all.last())) all else all.dropLast(1)
        return whole.filterNot(::isMeta).joinToString(" ")
    }

    private val JSON = Regex("\\bjson\\b", RegexOption.IGNORE_CASE)
    private const val ANSWER = "(?:response|output|answer|reply)"
    private const val SHAPE = "(?:format|formatted|formatting|schema|structure|structured|structuring|fields?|array|object|valid|required|specified|template|markdown|syntax|parse|parseable)"

    /** The answer named, and its shape talked about, within a few words of each other. */
    private val ANSWER_SHAPE = Regex("\\b$ANSWER\\b(?:\\W+\\w+){0,6}?\\W+$SHAPE\\b|\\b$SHAPE\\b(?:\\W+\\w+){0,6}?\\W+$ANSWER\\b", RegexOption.IGNORE_CASE)
    /** The answer's own parts named as parts: a field that stays blank, the final output, the why-lines it will fill in, "plain sentences". */
    private val ANSWER_PARTS = Regex(
        "\\bfinal output\\b|\\bwhy[- ]lines?\\b|\\bplain sentences?\\b|\\bleft (?:empty|blank)\\b|\\b(?:fields?|keys?)\\b[^.!?]*\\b(?:blank|empty)\\b|\\b(?:blank|empty)\\b[^.!?]*\\b(?:fields?|keys?)\\b|" +
            "\\bsongs? (?:stays?|remains?|is|are) (?:empty|blank)\\b|\\basides? (?:count|spots?)\\b|\\bone in (?:four|five|six|seven|eight|ten) songs\\b",
        RegexOption.IGNORE_CASE,
    )
    private val PLAIN_META = Regex("\\bschema\\b|\\bcode fences?\\b|\\bmarkdown\\b|\\b(?:songs?|name|note|aside|why) (?:field|key|array)s?\\b|\\b(?:field|key)s? (?:called|named)\\b", RegexOption.IGNORE_CASE)

    /** "I'll put together the response now": the model about to write its answer. */
    private val ABOUT_TO_WRITE = Regex("^(?:i'?m|i am|let me|now i'?ll|i'?ll|i will|i should|i need to|i'?ll need to|time to)\\b[^.!?]*\\b(?:plan|planning|draft|drafting|write|writing|compose|composing|put together|prepare|preparing|assemble|assembling|produce|producing)\\b[^.!?]{0,20}\\b$ANSWER\\b", RegexOption.IGNORE_CASE)

    /**
     * Whether [sentence] is the model talking about the shape of its answer. Conservative: it needs JSON, or the
     * answer and its shape together, so a sentence about music ("The response to Kid A was cold", "a structure that
     * builds") is never dropped.
     */
    fun isMeta(sentence: String): Boolean =
        JSON.containsMatchIn(sentence) || ANSWER_PARTS.containsMatchIn(sentence) || PLAIN_META.containsMatchIn(sentence) || ANSWER_SHAPE.containsMatchIn(sentence) || ABOUT_TO_WRITE.containsMatchIn(sentence)

    private val HEADING_META = Regex("\\b(?:formatting|structuring|preparing|drafting|writing|composing|planning|building|finali[sz]ing)\\b(?:\\W+\\w+){0,4}?\\W+$ANSWER\\b", RegexOption.IGNORE_CASE)

    /** The same for a heading ("Formatting the response"). */
    fun isMetaHeading(heading: String): Boolean = isMeta(heading) || HEADING_META.containsMatchIn(heading)
}

/** One run of the model's thinking, cut at blank lines and at the end of a `**heading**`. */
internal data class Block(val heading: Boolean, val raw: String, val closed: Boolean)

internal object FeedBuilder {
    private val BLANK = Regex("\\n[ \\t]*\\n\\s*")
    private val HEADING = Regex("^\\*\\*([^*]+?)\\*\\*")

    /**
     * Cuts [source] into blocks. A block is [Block.closed] once something follows it (a blank line, or for a
     * heading, its closing marks); only the last may be open. Pieces of any size arrive, so a blank line may be
     * split between two of them: [source] is everything since the last closed block.
     */
    fun blocks(source: String): List<Block> {
        val out = ArrayList<Block>()
        val parts = source.split(BLANK)
        parts.forEachIndexed { i, part ->
            val last = i == parts.lastIndex
            var rest = part
            while (true) {
                val t = rest.trimStart()
                if (t.isEmpty()) break
                if (t.startsWith("**")) {
                    val m = HEADING.find(t)
                    if (m != null) {
                        out += Block(heading = true, raw = m.groupValues[1], closed = true)
                        rest = t.substring(m.range.last + 1)
                        continue
                    }
                    out += Block(heading = true, raw = t.removePrefix("**"), closed = !last)
                    break
                }
                out += Block(heading = false, raw = t, closed = !last)
                break
            }
        }
        return out
    }

    /** The feed entry a closed block makes, if anything of it is left to show. */
    fun entry(block: Block): Feed? {
        if (block.heading) {
            val text = Thinking.plain(block.raw)
            return if (text.isEmpty() || Thinking.isMetaHeading(text)) null else Feed.Heading(text)
        }
        val text = Thinking.clean(block.raw, closed = true)
        return if (text.isEmpty()) null else Feed.Para(text)
    }

    /** What an open (last) block shows meanwhile: a paragraph's finished sentences; a heading waits until it is whole. */
    fun openEntry(source: String): Feed? {
        val tail = blocks(source).lastOrNull()?.takeIf { !it.closed && !it.heading } ?: return null
        val text = Thinking.clean(tail.raw, closed = false)
        return if (text.isEmpty()) null else Feed.Para(text, open = true)
    }
}
