package app.conduit.android.data

/**
 * Inline formulas as written in a line of Markdown: `$…$`, `\(…\)` and `\[…\]`.
 *
 * The dollar rules follow Pandoc and KaTeX so money and shell variables
 * (`$50 and $100`, `$10-$20`, `$HOME`) stay prose. A formula is drawn as its
 * source in the line (Compose `Text` lays out synchronously, so a formula is
 * not typeset inline); display math (`$$…$$`, `\[…\]` on its own lines, math
 * code fences) is handled by `MarkdownSplitter`.
 */
object InlineMath {
    /**
     * The exclusive end of the inline formula starting at [start] in [s], or -1
     * when none starts there. A formula never passes [limit] or the end of the line.
     */
    fun matchEnd(s: String, start: Int, limit: Int = s.length): Int {
        if (start + 1 >= limit) return -1
        val ch = s[start]
        if (ch == '\\') {
            val close = when (s[start + 1]) {
                '(' -> "\\)"
                '[' -> "\\]"
                else -> return -1
            }
            val end = lineEnd(s, start, limit)
            val at = s.indexOf(close, start + 2)
            return if (at >= start + 3 && at + 2 <= end) at + 2 else -1
        }
        if (ch != '$') return -1
        // Opening $ cannot be followed by whitespace or another $, nor sit in $$ or after \ or a word.
        val next = s[start + 1]
        if (next == '$' || next.isWhitespace()) return -1
        if (start > 0 && (s[start - 1] == '$' || s[start - 1] == '\\' || s[start - 1].isLetterOrDigit())) return -1
        val end = lineEnd(s, start, limit)
        val close = findClosingDollar(s, start + 1, end)
        return if (close > start + 1) close + 1 else -1
    }

    private fun lineEnd(s: String, start: Int, limit: Int): Int {
        var end = start
        while (end < limit && s[end] != '\n') end++
        return end
    }

    private fun findClosingDollar(s: String, start: Int, end: Int): Int {
        var j = start
        while (j < end) {
            val ch = s[j]
            if (ch == '\\' && j + 1 < end) {
                j += 2
                continue
            }
            // Do not match across an inline code span.
            if (ch == '`') return -1
            if (ch == '$') {
                // Closing $ cannot be preceded by whitespace, nor immediately followed by
                // another $ or an alphanumeric char (blocks "$50-$100", "$50/$100", "$HOME/$USER").
                val prev = s[j - 1]
                val followedByAlnumOrDollar = j + 1 < end && (s[j + 1].isLetterOrDigit() || s[j + 1] == '$')
                if (!prev.isWhitespace() && !followedByAlnumOrDollar) return j
                // A $ that failed as a closing delimiter (e.g. "$50 and $100") aborts this
                // candidate rather than pairing with a third $ further down the line.
                return -1
            }
            j++
        }
        return -1
    }
}
