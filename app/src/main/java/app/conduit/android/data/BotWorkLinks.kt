package app.conduit.android.data

import app.conduit.android.launch.ConduitSessionLink
import java.net.URI
import java.util.Locale

/**
 * One workstream link extracted from a Bot Chat reply
 * (`[Open W46](conduit://session/…)` or `[W7: title](conduit://session/…)`).
 */
data class BotWorkLink(
    val ref: String,
    val label: String,
    val sessionId: String,
    val profile: String?,
    val dashboardId: String?,
    val url: String,
)

/**
 * The links to its work a Bot Chat's reply carries (`[Open W46](conduit://session/…)`,
 * which the plugin hands the bot): drawn as work cards under the reply instead of
 * plain links among its words.
 *
 * Mirrors iOS `BotWorkLinks` (`Conduit/Services/BotWorkstreams.swift`).
 */
object BotWorkLinks {

    data class SplitResult(
        val text: String,
        val links: List<BotWorkLink>,
    )

    private data class Span(val start: Int, val end: Int) {
        fun containsLocation(location: Int): Boolean = location in start until end
        fun intersects(other: Span): Boolean = maxOf(start, other.start) < minOf(end, other.end)
    }

    /**
     * A fenced code block's delimiter: three or more backticks or tildes.
     * Matches iOS `MarkdownFence` (`MarkdownText.swift`).
     */
    private data class MarkdownFence(val character: Char, val length: Int) {
        fun closes(trimmed: String): Boolean =
            trimmed.length >= length && trimmed.all { it == character }

        companion object {
            fun opening(trimmed: String): MarkdownFence? {
                val first = trimmed.firstOrNull() ?: return null
                if (first != '`' && first != '~') return null
                var count = 0
                while (count < trimmed.length && trimmed[count] == first) count++
                return if (count >= 3) MarkdownFence(first, count) else null
            }
        }
    }

    /**
     * The link's words: "Open W3" as the plugin writes it, or the ref with the
     * bot's own title after it ("W7: Provision the LXC", "W8 — Rotate keys").
     */
    private const val LABEL_PATTERN = """(?:Open )?(W\d+)(?:(?::|\s+[—–-])[^\]\n]*)?"""

    private val LINK_PATTERN = Regex("""\[($LABEL_PATTERN)\]\((conduit://session/[^)\s]+)\)""")

    /**
     * Hermes Desktop's session reference (`@session:<profile>/<id>` or `@session:<id>`)
     * that the conduit_push plugin emits alongside a work link. Group 1 is the session id.
     */
    private const val DESKTOP_REF_BODY =
        """@session:(?:[A-Za-z0-9][A-Za-z0-9_-]{0,63}/)?([A-Za-z0-9_.:-]*[A-Za-z0-9_])"""

    private val ADJACENT_DESKTOP_REF = Regex(
        """[ \t]*$DESKTOP_REF_BODY(?![A-Za-z0-9_/]|[.:-][A-Za-z0-9_])""",
    )

    private val STANDALONE_DESKTOP_REF_LINE = Regex("""(?m)^[ \t]*$DESKTOP_REF_BODY[ \t]*(?:\r?\n|$)""")

    private val LOCAL_HEX_ID = Regex("""local-[0-9a-fA-F]{12,}""")

    /**
     * An inline code span closed by a run of as many backticks as opened it
     * within its paragraph (so `` ``a ` b`` `` is one span).
     */
    private val INLINE_CODE_PATTERN = Regex(
        """(?<!`)(`+)(?!`)(?:(?!\r?\n[ \t]*\r?\n)[\s\S])*?(?<!`)\1(?!`)""",
    )

    private val QUOTE_PREFIX_PATTERN = Regex("""^\s*(?:>\s?)*""")
    private val LINE_MARKS_PATTERN = Regex("""^\s*(?:>\s?)*(?:[-*+]\s+|\d+[.)]\s+)?""")
    private val TRAILING_CLOSERS_PATTERN = Regex("""[*_~`"'”’)\]]+$""")

    /** A ref named in a reply's words ("W50 found …"), not already a link, path, or longer word. */
    private val NAMED_REF_PATTERN = Regex("""(?<![\w/\[])(W\d+)\b(?!\]\(|\.\w)""")

    /** What is already a link or part of one: Markdown link/image, autolink, or bare URL. */
    private val LINK_SPANS_PATTERN = Regex(
        """!?\[[^\]\n]*\]\([^)\n]*\)|<[^>\s]+>|\b[A-Za-z][A-Za-z0-9+.-]*://[^\s)]+""",
    )

    private val MAY_NAME_WORK_PATTERN = Regex("""W\d""")

    private const val SENTENCE_ENDINGS = ".!?。！？؟"

    /**
     * Splits [original] into cleaned markdown prose and its extracted work links
     * in order (each workstream ref once), or returns null when it has none.
     *
     * Links inside fenced code blocks (`` ``` `` / `~~~`, including inside blockquotes)
     * and inline code spans stay untouched. When a sentence reads through a link,
     * the link stays inline as `[W53](url)` (with [keptLink] overriding the URL if
     * provided) while still returning the extracted [BotWorkLink] for card rendering.
     */
    fun split(
        original: String,
        knownRefsToSessionIds: Map<String, String> = emptyMap(),
        listDashboard: String? = null,
        keptLink: ((BotWorkLink) -> String)? = null,
    ): SplitResult? {
        if (!original.contains("conduit://session/")) return null

        var text = original
        if (text.contains("@session:")) {
            text = stripAdjacentDesktopRefs(text, knownRefsToSessionIds, listDashboard)
        }

        val quoted = codeRanges(text)
        val links = mutableListOf<BotWorkLink>()
        val candidateIds = mutableSetOf<String>()
        val kept = StringBuilder(text)
        val matches = LINK_PATTERN.findAll(text).toList()
        for (match in matches.asReversed()) {
            val matchSpan = Span(match.range.first, match.range.last + 1)
            if (inCode(quoted, matchSpan)) continue

            val label = match.groupValues[1]
            val ref = match.groupValues[2]
            val urlStr = match.groupValues[3]
            val parsed = parseSessionUrl(urlStr) ?: continue

            val link = BotWorkLink(
                ref = ref,
                label = label,
                sessionId = parsed.sessionId,
                profile = parsed.profile,
                dashboardId = parsed.dashboardId,
                url = urlStr,
            )
            candidateIds.add(link.sessionId)
            candidateIds.add(resolveTarget(link, knownRefsToSessionIds, listDashboard).sessionId)
            if (links.none { it.ref == ref }) {
                links.add(0, link)
            }

            if (readsThrough(text, matchSpan.start, ref, wrappedBounds(text, matchSpan.start, matchSpan.end) != null)) {
                val opens = keptLink?.invoke(link) ?: urlStr
                kept.replace(matchSpan.start, matchSpan.end, "[$ref]($opens)")
                continue
            }

            // Strip spaces before the link and any "(…)" that becomes empty around it.
            val outer = wrappedBounds(kept, matchSpan.start, matchSpan.end)
            kept.delete(outer?.start ?: spacesBefore(matchSpan.start, kept), outer?.end ?: matchSpan.end)
        }

        if (links.isEmpty()) return null
        val cleaned = kept.toString().let {
            if (it.contains("@session:")) stripStandaloneDesktopRefLines(it, candidateIds) else it
        }
        return SplitResult(text = cleaned.trim(), links = links)
    }

    /** Strips same-line Desktop `@session:` refs immediately following a work link (or its closing `)`). */
    private fun stripAdjacentDesktopRefs(
        text: String,
        knownRefsToSessionIds: Map<String, String>,
        listDashboard: String?,
    ): String {
        val quoted = codeRanges(text)
        val sb = StringBuilder(text)
        for (match in LINK_PATTERN.findAll(text).toList().asReversed()) {
            val linkSpan = Span(match.range.first, match.range.last + 1)
            if (inCode(quoted, linkSpan)) continue
            val urlStr = match.groupValues[3]
            val parsed = parseSessionUrl(urlStr) ?: continue
            val link = BotWorkLink(match.groupValues[2], match.groupValues[1], parsed.sessionId, parsed.profile, parsed.dashboardId, urlStr)
            val resolvedId = resolveTarget(link, knownRefsToSessionIds, listDashboard).sessionId
            val afterAnchor = wrappedBounds(text, linkSpan.start, linkSpan.end)?.end ?: linkSpan.end
            val refMatch = ADJACENT_DESKTOP_REF.matchAt(text, afterAnchor) ?: continue
            val refId = refMatch.groupValues[1]
            if (!sessionIdsMatch(parsed.sessionId, refId) && !sessionIdsMatch(resolvedId, refId)) continue
            val refEnd = refMatch.range.last + 1
            if (quoted.none { it.intersects(Span(afterAnchor, refEnd)) }) sb.delete(afterAnchor, refEnd)
        }
        return sb.toString()
    }

    /** Strips standalone `@session:` lines (outside code) matching any extracted work link. */
    private fun stripStandaloneDesktopRefLines(
        text: String,
        candidateIds: Set<String>,
    ): String {
        val quoted = codeRanges(text)
        val sb = StringBuilder(text)
        for (match in STANDALONE_DESKTOP_REF_LINE.findAll(text).toList().asReversed()) {
            val start = match.range.first
            val end = match.range.last + 1
            if (quoted.any { it.intersects(Span(start, end)) }) continue
            if (candidateIds.none { sessionIdsMatch(it, match.groupValues[1]) }) continue
            sb.delete(start, end)
            val blankBefore = (start >= 2 && sb.startsWith("\n\n", start - 2)) ||
                (start >= 4 && sb.startsWith("\r\n\r\n", start - 4))
            if (blankBefore) {
                if (sb.startsWith("\r\n", start)) sb.delete(start, start + 2)
                else if (sb.startsWith("\n", start)) sb.deleteCharAt(start)
            }
        }
        return sb.toString()
    }

    /** Exact match, or two `local-<hex>` hashes sharing at least 8 hex chars (covering LLM truncation/tail corruption). */
    internal fun sessionIdsMatch(a: String?, b: String): Boolean {
        if (a.isNullOrEmpty() || b.isEmpty()) return false
        if (a == b) return true
        return LOCAL_HEX_ID.matches(a) && LOCAL_HEX_ID.matches(b) && a.commonPrefixWith(b).length >= 14
    }

    /**
     * Mends a link whose session id was truncated/corrupted by matching [BotWorkLink.ref]
     * against [knownRefsToSessionIds], ONLY when [sameDashboard] is true and the link's
     * current [BotWorkLink.sessionId] is not already a listed session id.
     */
    fun resolveTarget(
        link: BotWorkLink,
        knownRefsToSessionIds: Map<String, String>,
        sameDashboard: Boolean = true,
    ): BotWorkLink {
        if (!sameDashboard) return link
        if (link.sessionId in knownRefsToSessionIds.values) return link
        val targetSessionId = knownRefsToSessionIds[link.ref]?.takeIf { it.isNotEmpty() } ?: return link
        val mendedUrl = sessionUrl(
            sessionId = targetSessionId,
            profile = link.profile,
            dashboardId = link.dashboardId,
        )
        return link.copy(sessionId = targetSessionId, url = mendedUrl)
    }

    /**
     * Dashboard-aware overload matching iOS `BotWorkLinks.target(_:items:listDashboard:)`:
     * a link naming a dashboard is only mended from a list read on that same dashboard.
     */
    fun resolveTarget(
        link: BotWorkLink,
        knownRefsToSessionIds: Map<String, String>,
        listDashboard: String?,
    ): BotWorkLink {
        val written = link.dashboardId
        val sameDashboard = written == null || written.equals(listDashboard, ignoreCase = true)
        return resolveTarget(link, knownRefsToSessionIds, sameDashboard = sameDashboard)
    }

    /** Cheap check for whether a reply could name a workstream ref (`W\d`). */
    fun mayNameWork(text: String): Boolean = MAY_NAME_WORK_PATTERN.containsMatchIn(text)

    /**
     * Auto-links bare `W\d+` refs in a Bot Chat reply to their workstream chat URLs,
     * skipping fenced/inline code, existing markdown/bare/angle links, file paths, and identifiers.
     */
    fun linkingNamedRefs(text: String, refToUrl: (String) -> String?): String {
        if (!text.contains('W')) return text
        val skipped = codeRanges(text) + LINK_SPANS_PATTERN.findAll(text).map {
            Span(it.range.first, it.range.last + 1)
        }
        val out = StringBuilder(text.length)
        var last = 0
        for (match in NAMED_REF_PATTERN.findAll(text)) {
            val span = Span(match.range.first, match.range.last + 1)
            if (skipped.any { it.intersects(span) }) continue
            val ref = match.groupValues[1]
            val url = refToUrl(ref) ?: continue
            out.append(text, last, span.start)
            out.append('[').append(ref).append("](").append(url).append(')')
            last = span.end
        }
        if (last == 0) return text
        out.append(text, last, text.length)
        return out.toString()
    }

    /** Convenience overload taking a static ref -> URL map. */
    fun linkingNamedRefs(text: String, refToUrl: Map<String, String>): String =
        linkingNamedRefs(text) { refToUrl[it] }

    /** Builds a canonical `conduit://session/<id>[?profile=...][&dashboard=...]` URL. */
    fun sessionUrl(
        sessionId: String,
        profile: String? = null,
        dashboardId: String? = null,
    ): String {
        val sb = StringBuilder("conduit://session/")
        sb.append(percentEncode(sessionId, allowColon = true))
        var sep = '?'
        if (!profile.isNullOrEmpty()) {
            sb.append(sep).append("profile=").append(percentEncode(profile, allowColon = false))
            sep = '&'
        }
        if (!dashboardId.isNullOrEmpty()) {
            sb.append(sep).append("dashboard=").append(percentEncode(dashboardId, allowColon = false))
        }
        return sb.toString()
    }

    private data class ParsedSessionUrl(
        val sessionId: String,
        val profile: String?,
        val dashboardId: String?,
    )

    private fun parseSessionUrl(rawUrl: String): ParsedSessionUrl? {
        val base = ConduitSessionLink.parse(rawUrl) ?: return null
        val dashboardId = extractDashboardParam(rawUrl)
        return ParsedSessionUrl(
            sessionId = base.sessionId,
            profile = base.profile,
            dashboardId = dashboardId,
        )
    }

    private fun extractDashboardParam(rawUrl: String): String? {
        val rawQuery = runCatching { URI(rawUrl).rawQuery }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return null
        for (part in rawQuery.split('&')) {
            val eq = part.indexOf('=')
            if (eq < 0) continue
            val name = percentDecode(part.substring(0, eq))
            if (name != "dashboard") continue
            val value = percentDecode(part.substring(eq + 1)).trim()
            if (value.isNotEmpty()) return value
        }
        return null
    }

    private fun codeRanges(text: String): List<Span> {
        if (!text.contains('`') && !text.contains("~~~")) return emptyList()
        val ranges = mutableListOf<Span>()
        var fence: MarkdownFence? = null
        var fenceStart = 0
        var offset = 0
        for (line in text.split('\n')) {
            val length = line.length
            val trimmed = QUOTE_PREFIX_PATTERN.replaceFirst(line, "").trim()
            val open = fence
            if (open != null) {
                if (open.closes(trimmed)) {
                    ranges.add(Span(fenceStart, offset + length))
                    fence = null
                }
            } else {
                val opened = MarkdownFence.opening(trimmed)
                if (opened != null) {
                    fence = opened
                    fenceStart = offset
                }
            }
            offset += length + 1
        }
        if (fence != null) {
            ranges.add(Span(fenceStart, text.length))
        }

        // Blank out fenced blocks with newlines so inline code spans cannot pair across them.
        val prose = if (ranges.isEmpty()) {
            text
        } else {
            val sb = StringBuilder(text)
            for (block in ranges) {
                for (i in block.start until block.end) {
                    sb.setCharAt(i, '\n')
                }
            }
            sb.toString()
        }
        val spans = INLINE_CODE_PATTERN.findAll(prose).map {
            Span(it.range.first, it.range.last + 1)
        }.toList()
        return ranges + spans
    }

    private fun inCode(ranges: List<Span>, span: Span): Boolean =
        ranges.any { it.containsLocation(span.start) }

    private fun namesRef(text: String, ref: String): Boolean {
        val words = LINK_PATTERN.replace(text, "")
        val refRegex = Regex("""(?<![\w/\[])""" + Regex.escape(ref) + """\b(?!\]\(|\.\w)""")
        return refRegex.containsMatchIn(words)
    }

    private fun readsThrough(text: String, location: Int, ref: String, wrapped: Boolean): Boolean {
        if (wrapped || namesRef(text, ref)) return false
        val newline = text.lastIndexOf('\n', startIndex = (location - 1).coerceAtLeast(0))
            .takeIf { location > 0 } ?: -1
        val start = if (newline < 0) 0 else newline + 1
        var line = text.substring(start, location)
        line = LINK_PATTERN.replace(line, "")
        line = LINE_MARKS_PATTERN.replaceFirst(line, "")
        val words = TRAILING_CLOSERS_PATTERN.replace(line.trim(), "")
        val last = words.lastOrNull() ?: return false
        return last !in SENTENCE_ENDINGS
    }

    private fun wrappedBounds(text: CharSequence, start: Int, end: Int): Span? {
        val before = spacesBefore(start, text)
        var after = end
        while (after < text.length && (text[after] == ' ' || text[after] == '\t')) after++
        return if (before > 0 && after < text.length && text[before - 1] == '(' && text[after] == ')') {
            Span(spacesBefore(before - 1, text), after + 1)
        } else {
            null
        }
    }

    private fun spacesBefore(index: Int, text: CharSequence): Int {
        var lower = index
        while (lower > 0 && (text[lower - 1] == ' ' || text[lower - 1] == '\t')) lower--
        return lower
    }

    private fun percentEncode(value: String, allowColon: Boolean): String {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val out = StringBuilder(bytes.size)
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            val safe = (c in 'A'.code..'Z'.code) ||
                (c in 'a'.code..'z'.code) ||
                (c in '0'.code..'9'.code) ||
                c == '-'.code || c == '.'.code || c == '_'.code || c == '~'.code ||
                (allowColon && c == ':'.code)
            if (safe) {
                out.append(c.toChar())
            } else {
                out.append('%')
                out.append("0123456789ABCDEF"[c ushr 4])
                out.append("0123456789ABCDEF"[c and 0x0F])
            }
        }
        return out.toString()
    }

    private fun percentDecode(value: String): String {
        if (!value.contains('%')) return value
        val out = ByteArray(value.length)
        var outLen = 0
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '%' && i + 2 < value.length) {
                val hi = Character.digit(value[i + 1], 16)
                val lo = Character.digit(value[i + 2], 16)
                if (hi >= 0 && lo >= 0) {
                    out[outLen++] = ((hi shl 4) or lo).toByte()
                    i += 3
                    continue
                }
                return value
            }
            if (ch.code < 0x80) {
                out[outLen++] = ch.code.toByte()
                i++
            } else {
                val cp = value.codePointAt(i)
                val charCount = Character.charCount(cp)
                val utf8 = value.substring(i, i + charCount).toByteArray(Charsets.UTF_8)
                val needed = outLen + utf8.size
                if (needed > out.size) {
                    // Fallback for multi-byte chars mixed with percent escapes
                    return percentDecodeFallback(value)
                }
                System.arraycopy(utf8, 0, out, outLen, utf8.size)
                outLen = needed
                i += charCount
            }
        }
        return String(out, 0, outLen, Charsets.UTF_8)
    }

    private fun percentDecodeFallback(value: String): String {
        val bytes = ArrayList<Byte>(value.length * 2)
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '%' && i + 2 < value.length) {
                val hi = Character.digit(value[i + 1], 16)
                val lo = Character.digit(value[i + 2], 16)
                if (hi >= 0 && lo >= 0) {
                    bytes.add(((hi shl 4) or lo).toByte())
                    i += 3
                    continue
                }
                return value
            }
            val cp = value.codePointAt(i)
            val charCount = Character.charCount(cp)
            for (b in value.substring(i, i + charCount).toByteArray(Charsets.UTF_8)) {
                bytes.add(b)
            }
            i += charCount
        }
        return String(bytes.toByteArray(), Charsets.UTF_8)
    }
}
