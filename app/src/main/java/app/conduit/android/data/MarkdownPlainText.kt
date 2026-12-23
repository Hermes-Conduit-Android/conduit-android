package app.conduit.android.data

/**
 * Renders Markdown source to plain text without Android or voice dependencies.
 *
 * Fenced code blocks (` ``` `, 4+ backticks, `~~~`) are preserved verbatim without
 * stripping indentation or syntax. Outside code fences, headings, blockquotes,
 * list bullets, and inline emphasis are stripped, while link handling differs:
 * - [forSpeech] drops link URLs (`[label](url)` -> `label`) for TTS.
 * - [forCopy] keeps link URLs (`[label](url)` -> `label (url)`, deduplicating `[url](url)`).
 */
object MarkdownPlainText {
    private val openFence = Regex("""^[ \t]{0,3}(`{3,}|~{3,})([^\n]*)$""")
    private val quote = Regex("""(?m)^(?:[ \t]{0,3}>[ \t]?)+""")
    private val heading = Regex("""(?m)^[ \t]{0,3}#{1,6}[ \t]+""")
    private val bullet = Regex("""(?m)^[ \t]*[-*+][ \t]+""")
    private val emphasis = Regex("""(\*\*|__|\*|~~|`)""")
    private val linkOrEmphasis = Regex(
        """!?\[([^\]]*+)]\(([^()\s]*+(?:\([^()\s]*+\)[^()\s]*+)*+)(?:[ \t]+"[^"\n]*+")?\)|(\*\*|__|\*|~~|`)""",
    )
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

        fun flushProse() {
            if (prose.isEmpty()) return
            out += stripProse(prose.joinToString("\n"), keepLinkUrls).split('\n')
            prose.clear()
        }

        for (line in lines) {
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
                val match = openFence.matchEntire(line)
                val marker = match?.groupValues?.get(1)
                val info = match?.groupValues?.get(2).orEmpty()
                if (marker != null && (marker[0] != '`' || '`' !in info)) {
                    flushProse()
                    fenceChar = marker[0]
                    fenceLen = marker.length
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

    private fun stripProse(text: String, keepLinkUrls: Boolean): String {
        var t = if (keepLinkUrls) text else drawnLine.replace(text, "")
        t = quote.replace(t, "")
        t = heading.replace(t, "")
        t = bullet.replace(t, "")
        t = linkOrEmphasis.replace(t) { m ->
            if (m.groups[3] != null) return@replace ""
            val label = emphasis.replace(m.groupValues[1], "").trim()
            if (!keepLinkUrls) return@replace label
            val url = m.groupValues[2].trim()
            when {
                label.isEmpty() -> url
                url.isEmpty() || label == url -> label
                else -> "$label ($url)"
            }
        }
        return t.split('\n').joinToString("\n") { it.trim() }
    }
}
