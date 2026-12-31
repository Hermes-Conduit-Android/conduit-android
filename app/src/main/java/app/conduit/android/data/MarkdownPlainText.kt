package app.conduit.android.data

/**
 * Renders Markdown source to plain text without Android or voice dependencies.
 *
 * Fenced code blocks (` ``` `, 4+ backticks, `~~~`) are preserved verbatim without
 * stripping indentation or syntax; one inside a quote loses only that quote's marks.
 * Outside code fences, headings, blockquotes, list bullets, and inline emphasis are
 * stripped, while link handling differs:
 * - [forSpeech] drops link URLs (`[label](url)` -> `label`) for TTS.
 * - [forCopy] keeps link URLs (`[label](url)` -> `label (url)`, deduplicating `[url](url)`).
 * Inline formulas (`$…$`, `\(…\)`) are copied and spoken as written, never treated as
 * Markdown marks by mistake.
 */
object MarkdownPlainText {
    private const val LINK_PATTERN =
        """!?\[([^\]]*+)]\(([^()\s]*+(?:\([^()\s]*+\)[^()\s]*+)*+)(?:[ \t]+"[^"\n]*+")?\)"""
    private val openFence = Regex("""^[ \t]{0,3}(`{3,}|~{3,})([^\n]*)$""")
    private val quoteMark = Regex("""[ \t]{0,3}>[ \t]?""")
    private val quote = Regex("""(?m)^(?:$quoteMark)+""")
    private val heading = Regex("""(?m)^[ \t]{0,3}#{1,6}[ \t]+""")
    private val bullet = Regex("""(?m)^[ \t]*[-*+][ \t]+""")
    private val emphasis = Regex("""(\*\*|__|\*|~~|`)""")
    private val linkOrEmphasis = Regex("""$LINK_PATTERN|(\*\*|__|\*|~~|`)""")
    private val markdownLink = Regex(LINK_PATTERN)
    private val drawnLine = Regex("""(?m)^[ \t]*::(?:page|preview|conduit-board)\{.*\}[ \t]*$""")
    private val blankRuns = Regex("\n{3,}")

    /** Plain text for speech: Markdown marks, link URLs and the lines that draw a page are dropped. */
    fun forSpeech(text: String): String = strip(text, keepLinkUrls = false)

    /** Plain text for clipboard copy: Markdown marks are dropped, link URLs stay as `label (url)`. */
    fun forCopy(text: String): String = strip(text, keepLinkUrls = true)

    private fun strip(text: String, keepLinkUrls: Boolean): String {
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val out = ArrayList<String>(lines.size)
        val prose = ArrayList<String>()
        var fenceChar = '\u0000'
        var fenceLen = 0
        var fenceQuotes = 0

        fun flushProse() {
            if (prose.isEmpty()) return
            out += stripProse(prose.joinToString("\n"), keepLinkUrls).split('\n')
            prose.clear()
        }

        for (source in lines) {
            var line = source
            if (fenceLen > 0) {
                val code = withoutQuoteMarks(source, fenceQuotes)
                // The quote ended, and the code in it with it.
                if (code == null) fenceLen = 0 else line = code
            }
            if (fenceLen > 0) {
                val trimmed = line.trimStart(' ', '\t')
                val indent = line.length - trimmed.length
                val closingLen = trimmed.takeWhile { it == fenceChar }.length
                val isClosing = indent <= 3 && closingLen >= fenceLen &&
                    trimmed.substring(closingLen).all { it == ' ' || it == '\t' }
                if (isClosing) {
                    fenceLen = 0
                } else {
                    out += line
                }
            } else {
                val marks = quote.find(line)?.value.orEmpty()
                val match = openFence.matchEntire(line.substring(marks.length))
                val marker = match?.groupValues?.get(1)
                val info = match?.groupValues?.get(2).orEmpty()
                if (marker != null && (marker[0] != '`' || '`' !in info)) {
                    flushProse()
                    fenceChar = marker[0]
                    fenceLen = marker.length
                    fenceQuotes = marks.count { it == '>' }
                } else {
                    prose += line
                }
            }
        }
        flushProse()

        val first = out.indexOfFirst { it.isNotBlank() }
        if (first < 0) return ""
        val last = out.indexOfLast { it.isNotBlank() }
        return out.subList(first, last + 1).joinToString("\n").replace(blankRuns, "\n\n")
    }

    /** [line] without its first [count] quote marks; null when it has fewer. */
    private fun withoutQuoteMarks(line: String, count: Int): String? {
        var start = 0
        repeat(count) { start = quoteMark.matchAt(line, start)?.range?.last?.plus(1) ?: return null }
        return line.substring(start)
    }

    private fun stripProse(text: String, keepLinkUrls: Boolean): String {
        val math = ArrayList<String>()
        // A private-use character absent from the text, so a formula's slot cannot collide with prose.
        val sentinel = ('\uE000'..'\uF8FF').firstOrNull { it !in text }
        val guarded = if (sentinel == null) text else keepMath(text, math, sentinel)
        var t = if (keepLinkUrls) guarded else drawnLine.replace(guarded, "")
        t = quote.replace(t, "")
        t = heading.replace(t, "")
        t = bullet.replace(t, "")
        t = linkOrEmphasis.replace(t) { m ->
            if (m.groups[3] != null) return@replace ""
            val label = emphasis.replace(m.groupValues[1], "")
            if (sentinel == null) {
                val trimmed = label.trim()
                if (!keepLinkUrls) return@replace trimmed
                return@replace linkText(trimmed, m.groupValues[2].trim())
            }
            val plainLabel = restoreMath(label, math, sentinel).trim()
            if (!keepLinkUrls) return@replace plainLabel
            linkText(plainLabel, restoreMath(m.groupValues[2].trim(), math, sentinel))
        }
        t = t.split('\n').joinToString("\n") { it.trim() }
        return if (sentinel == null) t else restoreMath(t, math, sentinel)
    }

    private fun linkText(label: String, url: String): String = when {
        label.isEmpty() -> url
        url.isEmpty() || label == url -> label
        else -> "$label ($url)"
    }

    /**
     * Swaps each inline formula's source for a [sentinel]-wrapped slot, so the Markdown
     * marks stripped below (`*`, `**`, `~~`, links) never change a formula that is copied
     * or spoken as written. Code spans and link targets keep their own Markdown; a formula
     * inside a link label stays inside that label. [math] receives the distinct sources.
     */
    private fun keepMath(text: String, math: MutableList<String>, sentinel: Char): String {
        if ('$' !in text && "\\(" !in text && "\\[" !in text) return text
        val links = markdownLink.findAll(text).toList()
        var nextLink = 0
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            while (nextLink < links.size && links[nextLink].range.last < i) nextLink++
            val current = links.getOrNull(nextLink)
            if (current != null && i in current.range) {
                val label = current.groups[1]?.range
                if (label != null && i in label) {
                    val spanEnd = appendCodeSpan(text, i, out)
                    if (spanEnd > i) {
                        i = spanEnd
                        continue
                    }
                    val end = InlineMath.matchEnd(text, i, label.last + 1)
                    if (end > i) {
                        appendMath(out, text.substring(i, end), math, sentinel)
                        i = end
                        continue
                    }
                }
                out.append(text[i])
                i++
                continue
            }
            val spanEnd = appendCodeSpan(text, i, out)
            if (spanEnd > i) {
                i = spanEnd
                continue
            }
            val end = InlineMath.matchEnd(text, i)
            if (end > i && !endsInsideLink(links, nextLink, end)) {
                appendMath(out, text.substring(i, end), math, sentinel)
                i = end
            } else {
                out.append(text[i])
                i++
            }
        }
        return out.toString()
    }

    /** True when [end] lands inside a link starting at or after [fromLink], before that link ends. */
    private fun endsInsideLink(links: List<MatchResult>, fromLink: Int, end: Int): Boolean {
        var k = fromLink
        while (k < links.size && links[k].range.first < end) {
            if (links[k].range.last >= end) return true
            k++
        }
        return false
    }

    /** Copies a complete inline code span at [i] as written; returns the new index, or [i] when none. */
    private fun appendCodeSpan(text: String, i: Int, out: StringBuilder): Int {
        if (text[i] != '`') return i
        val end = codeSpanEnd(text, i)
        if (end > i) {
            out.append(text, i, end)
            return end
        }
        var run = 0
        while (i + run < text.length && text[i + run] == '`') run++
        out.append(text, i, i + run)
        return i + run
    }

    private fun appendMath(out: StringBuilder, source: String, math: MutableList<String>, sentinel: Char) {
        var slot = math.indexOf(source)
        if (slot < 0) {
            slot = math.size
            math.add(source)
        }
        out.append(sentinel).append(slot).append(sentinel)
    }

    private fun restoreMath(text: String, math: List<String>, sentinel: Char): String {
        if (math.isEmpty() || sentinel !in text) return text
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            if (text[i] == sentinel) {
                val close = text.indexOf(sentinel, i + 1)
                val slot = if (close > i + 1) text.substring(i + 1, close).toIntOrNull() else null
                if (slot != null && slot in math.indices) {
                    out.append(math[slot])
                    i = close + 1
                    continue
                }
            }
            out.append(text[i])
            i++
        }
        return out.toString()
    }

    /** Exclusive end of a complete inline code span at [start], or -1 when it has no closing backticks. */
    private fun codeSpanEnd(text: String, start: Int): Int {
        var run = 0
        while (start + run < text.length && text[start + run] == '`') run++
        var j = start + run
        while (j < text.length && text[j] != '\n') {
            if (text[j] == '`') {
                var close = j
                while (close < text.length && text[close] == '`') close++
                if (close - j == run) return close
                j = close
            } else {
                j++
            }
        }
        return -1
    }
}
