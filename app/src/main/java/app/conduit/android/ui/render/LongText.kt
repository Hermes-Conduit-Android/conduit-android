package app.conduit.android.ui.render

import androidx.compose.ui.text.AnnotatedString
import app.conduit.android.data.trf

/**
 * Pages for what can be too long to lay out at once: code, thoughts, tool results and tables.
 * **Show more** adds the next page until all of it is there.
 */
internal object LongText {
    const val PAGE_LINES = 800
    const val PAGE_CHARS = 32_000

    /** What a step shows first: a reply can have dozens, all open with Settings > Chat's Detailed. */
    const val STEP_LINES = 200
    private const val SLICE_LINES = 100
    private const val SLICE_CHARS = 4_000

    /** A table cell has no Show more, so a longer one ends in "…" (iOS `tableCellBytes`). */
    const val MAX_CELL_CHARS = 8_000

    /** The start of [text]: [firstLines] lines, and [PAGE_LINES] more for each of [taps], but at most [PAGE_CHARS] a page. */
    fun shown(text: String, taps: Int = 0, firstLines: Int = PAGE_LINES): String {
        val lineEnd = lineEnds(text).elementAtOrNull(firstLines + taps * PAGE_LINES - 1) ?: text.length
        return cut(text, minOf(lineEnd, (taps + 1) * PAGE_CHARS))
    }

    /** The Show more label for what follows the first [shown] characters of [text]. */
    fun moreLabel(text: String, shown: Int): String {
        val lines = (shown until text.length).count { text[it] == '\n' }
        return if (lines > 0) {
            trf("Show more (%s lines remaining)", lines)
        } else {
            trf("Show more (~%s KB remaining)", ((text.length - shown) / 1024).coerceAtLeast(1))
        }
    }

    /**
     * [code] in pieces of whole lines, one for each Text: the time to lay out a coloured Text grows
     * with the square of its length. A line too long for a piece gets its own, without colours.
     */
    fun slices(code: AnnotatedString): List<AnnotatedString> = buildList {
        var start = 0
        var next = 0
        var lines = 0
        fun close(end: Int) {
            add(if (end - start > SLICE_CHARS) AnnotatedString(code.text.substring(start, end)) else code.subSequence(start, end))
        }
        for (end in lineEnds(code.text) + code.length) {
            if (lines == SLICE_LINES || (lines > 0 && end - start > SLICE_CHARS)) {
                close(next - 1)
                start = next
                lines = 0
            }
            lines++
            next = end + 1
        }
        close(code.length)
    }

    /** The table rows in a page: fewer in a wide table, whose rows cost more. */
    fun pageRows(columns: Int): Int = (1_000 / columns.coerceAtLeast(1)).coerceIn(40, 100)

    fun cell(text: String): String = if (text.length > MAX_CELL_CHARS) cut(text, MAX_CELL_CHARS) + "…" else text

    private fun lineEnds(text: String): Sequence<Int> =
        generateSequence(text.indexOf('\n')) { text.indexOf('\n', it + 1) }.takeWhile { it >= 0 }

    /** The first [end] characters, never half of a surrogate pair. */
    private fun cut(text: String, end: Int): String =
        text.take(if (end in 1 until text.length && text[end - 1].isHighSurrogate()) end - 1 else end)
}
