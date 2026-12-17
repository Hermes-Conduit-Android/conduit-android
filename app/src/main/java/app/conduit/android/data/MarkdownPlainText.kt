package app.conduit.android.data

/**
 * Renders Markdown source to plain text without Android or voice dependencies.
 *
 * Both policies share the same syntax stripping (code fence markers, headings,
 * blockquotes, list bullets, and inline emphasis), and differ only in link handling:
 * - [forSpeech] drops link URLs (`[label](url)` -> `label`) for TTS.
 * - [forCopy] keeps link URLs (`[label](url)` -> `label (url)`) for clipboard copy.
 */
object MarkdownPlainText {
    private val fence = Regex("""(?m)^[ \t]*```[^\n]*\n?""")
    private val link = Regex("""!?\[([^\]]*)]\(((?:[^()\s]+|\([^()\s]*\))*)(?:\s+"[^"]*")?\)""")
    private val heading = Regex("""(?m)^\s{0,3}#{1,6}\s+""")
    private val quote = Regex("""(?m)^\s{0,3}>\s?""")
    private val bullet = Regex("""(?m)^\s*[-*+]\s+""")
    private val emphasis = Regex("""(\*\*|__|\*|~~|`)""")
    private val blankRuns = Regex("\n{3,}")

    /** Plain text for speech: Markdown marks and link URLs are dropped. */
    fun forSpeech(text: String): String = strip(text, keepLinkUrls = false)

    /** Plain text for clipboard copy: Markdown marks are dropped, link URLs stay as `label (url)`. */
    fun forCopy(text: String): String = strip(text, keepLinkUrls = true)

    private fun strip(text: String, keepLinkUrls: Boolean): String {
        var t = fence.replace(text, "")
        t = heading.replace(t, "")
        t = quote.replace(t, "")
        t = bullet.replace(t, "")
        t = if (!keepLinkUrls) {
            emphasis.replace(link.replace(t, "$1"), "")
        } else {
            // Strip emphasis outside links and inside labels while leaving URLs intact
            // so `__` or `*` in a URL path is not stripped as Markdown emphasis.
            val out = StringBuilder(t.length)
            var cursor = 0
            for (m in link.findAll(t)) {
                out.append(emphasis.replace(t.substring(cursor, m.range.first), ""))
                val label = emphasis.replace(m.groupValues[1], "").trim()
                val url = m.groupValues[2].trim()
                when {
                    label.isEmpty() -> out.append(url)
                    url.isEmpty() -> out.append(label)
                    else -> out.append(label).append(" (").append(url).append(')')
                }
                cursor = m.range.last + 1
            }
            out.append(emphasis.replace(t.substring(cursor), ""))
            out.toString()
        }
        return t.lines().joinToString("\n") { it.trim() }.replace(blankRuns, "\n\n").trim()
    }
}
