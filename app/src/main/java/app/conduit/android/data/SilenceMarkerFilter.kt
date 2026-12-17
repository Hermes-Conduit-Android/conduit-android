package app.conduit.android.data

import app.conduit.android.proto.StreamEvent
import java.util.Locale

/**
 * Hermes' `SilenceMarkerStreamHold`, per chat, for every reply stream the app
 * reads. Gateway-hosted chats stream deltas as the model writes them and end a
 * silent turn with an empty reply, so a bare `[SILENT]` (or a closing marker on
 * its own last line) would otherwise appear in the chat. Held here, a silence
 * marker is never shown, spoken, or counted, while text that turns out not to be
 * a marker arrives in full.
 *
 * Mirrors iOS `SilenceMarkerStreamFilter` (`Conduit/Services/SilenceMarkers.swift`).
 *
 * Note: Android's existing `proto/SilenceMarkers.kt` handles static transcript
 * reload (`isMarker`, `strippingTrailingMarker`, `shown`) but lacked streaming
 * hold (`couldBecomeMarker` + `SilenceMarkerStreamFilter`) and also excluded
 * Unicode initial/final quote punctuation (`Pi`/`Pf`, e.g. `“[SILENT]”`, `«SILENT»`)
 * while including math/currency symbols (`Sm`/`Sc`). This class implements the
 * full iOS Unicode-scalar rules consistently for both streaming holds and final
 * text sanitization.
 */
class SilenceMarkerStreamFilter {

    /** Result of filtering an interim commentary message. */
    data class InterimResult(
        /** Any held delta tail released ahead of the interim (null when none). */
        val releasedDelta: String?,
        /** The sanitized interim text with any trailing marker stripped. */
        val interimText: String,
    )

    private class Hold {
        private val buffer = StringBuilder()
        private var sent = 0
        private var nonBlank = 0
        private var firstNonBlank = -1
        var turnId: String? = null

        private data class LastLine(
            val tail: String,
            val headEnd: Int,
            val headIsText: Boolean,
        )

        private val mayBeOneMarker: Boolean
            get() = nonBlank <= LENGTH_CAP

        fun feed(delta: String): String {
            var i = 0
            while (i < delta.length) {
                val cp = delta.codePointAt(i)
                if (!isBlank(cp)) {
                    if (firstNonBlank < 0) firstNonBlank = buffer.length + i
                    nonBlank++
                }
                i += Character.charCount(cp)
            }
            buffer.append(delta)
            if (mayBeOneMarker && couldBecomeMarker(buffer.toString(), holdingPunctuation = true)) {
                return ""
            }
            val last = lastLine()
            if (last != null && last.headIsText && couldBecomeMarker(last.tail, holdingPunctuation = true)) {
                return release(last.headEnd)
            }
            return release(buffer.length)
        }

        fun finish(): String {
            if (mayBeOneMarker && isMarker(buffer.toString())) return ""
            val last = lastLine()
            if (last != null && last.headIsText && isMarker(last.tail)) {
                return release(last.headEnd)
            }
            return release(buffer.length)
        }

        private fun lastLine(): LastLine? {
            var end = buffer.length
            while (end > 0) {
                val cp = Character.codePointBefore(buffer, end)
                if (!isBlank(cp)) break
                end -= Character.charCount(cp)
            }
            var cursor = end
            var lineNonBlank = 0
            while (cursor > 0) {
                val cp = Character.codePointBefore(buffer, cursor)
                val before = cursor - Character.charCount(cp)
                if (cp == '\n'.code) {
                    var headEnd = before
                    while (headEnd > 0) {
                        val prior = Character.codePointBefore(buffer, headEnd)
                        if (!isBlank(prior)) break
                        headEnd -= Character.charCount(prior)
                    }
                    val headIsText = firstNonBlank in 0 until headEnd
                    return LastLine(
                        tail = buffer.substring(cursor, end),
                        headEnd = headEnd,
                        headIsText = headIsText,
                    )
                }
                if (!isBlank(cp)) {
                    lineNonBlank++
                    if (lineNonBlank > LENGTH_CAP) return null
                }
                cursor = before
            }
            return null
        }

        private fun release(upTo: Int): String {
            if (upTo <= sent) return ""
            val chunk = buffer.substring(sent, upTo)
            sent = upTo
            return chunk
        }
    }

    private val holds = mutableMapOf<String, Hold>()

    /**
     * Returns the stream events to deliver for [event]: empty for a held delta,
     * any held non-marker tail released ahead of segment-ending events, and
     * completed text sanitized with [shown].
     */
    fun filter(event: StreamEvent): List<StreamEvent> = when (event) {
        is StreamEvent.MessageStart -> {
            holds.remove(event.sessionId)
            listOf(event)
        }
        is StreamEvent.MessageDelta -> {
            val hold = holds.getOrPut(event.sessionId) { Hold() }
            if (event.turnId != null) hold.turnId = event.turnId
            val shown = hold.feed(event.text)
            if (shown.isEmpty()) emptyList() else listOf(event.copy(text = shown))
        }
        is StreamEvent.MessageComplete -> {
            val rest = endSegment(event.sessionId)
            val completed = event.copy(content = event.content?.let(::shown))
            rest + completed
        }
        is StreamEvent.ToolStart,
        is StreamEvent.Error,
        is StreamEvent.Interrupted,
        -> endSegment(event.sessionId) + event
        is StreamEvent.Busy -> if (!event.busy) endSegment(event.sessionId) + event else listOf(event)
        is StreamEvent.Running -> if (!event.running) endSegment(event.sessionId) + event else listOf(event)
        else -> listOf(event)
    }

    /**
     * Filters an interim commentary string for [sessionId]. Returns null when the
     * interim is only a silence marker (dropping any held buffer too); otherwise
     * releases any held non-marker delta tail ahead of the sanitized interim.
     */
    fun filterInterim(sessionId: String, text: String): InterimResult? {
        val shownText = shown(text)
        if (trimBlank(shownText).isEmpty()) {
            holds.remove(sessionId)
            return null
        }
        val released = finish(sessionId)
        return InterimResult(
            releasedDelta = released.takeIf { it.isNotEmpty() },
            interimText = shownText,
        )
    }

    /** Feeds a raw delta chunk for [sessionId] and returns the safe-to-show portion. */
    fun feed(sessionId: String, delta: String): String {
        val hold = holds.getOrPut(sessionId) { Hold() }
        return hold.feed(delta)
    }

    /** Finishes the active segment for [sessionId] and releases any held non-marker tail. */
    fun finish(sessionId: String): String {
        val hold = holds.remove(sessionId) ?: return ""
        return hold.finish()
    }

    /** Clears held state for [sessionId]. */
    fun clear(sessionId: String) {
        holds.remove(sessionId)
    }

    /** Clears held state for all sessions. */
    fun reset() {
        holds.clear()
    }

    private fun endSegment(sessionId: String): List<StreamEvent> {
        val hold = holds.remove(sessionId) ?: return emptyList()
        val rest = hold.finish()
        return if (rest.isEmpty()) emptyList() else listOf(
            StreamEvent.MessageDelta(sessionId = sessionId, text = rest, turnId = hold.turnId),
        )
    }

    companion object {
        val MARKERS: Set<String> = setOf(
            "[SILENT]",
            "SILENT",
            "NO_REPLY",
            "NO REPLY",
            "[静默]",
            "静默",
            "[沉默]",
            "沉默",
        )

        /** Longer than any marker could be, even with stray punctuation. */
        const val LENGTH_CAP = 64

        /** Whether [text] is exactly a silence marker (`is_intentional_silence_response`). */
        fun isMarker(text: String): Boolean = candidates(text).any { it in MARKERS }

        /**
         * [text] without a silence marker that closes a real reply on its own line
         * (`strip_trailing_silence_marker`). A bare marker is returned unchanged.
         */
        fun strippingTrailingMarker(text: String): String {
            val (head, tail) = splitTrailingLine(text)
            return if (trimBlank(head).isNotEmpty() && isMarker(tail)) head else text
        }

        /** What a finished reply shows: empty for a bare marker, else without a closing marker. */
        fun shown(text: String): String = if (isMarker(text)) "" else strippingTrailingMarker(text)

        /**
         * Whether streamed [text] could still become a silence marker
         * (`is_partial_silence_marker`). When [holdingPunctuation] is true, stray
         * punctuation alone (e.g. `*` before `[SILENT]*`) is held as well.
         */
        fun couldBecomeMarker(text: String, holdingPunctuation: Boolean = false): Boolean {
            if (holdingPunctuation && isPunctuationOnly(text)) return true
            return candidates(text).any { candidate ->
                candidate.isNotEmpty() && MARKERS.any { it.startsWith(candidate) }
            }
        }

        private fun isPunctuationOnly(text: String): Boolean {
            val stripped = trimBlank(text)
            val length = stripped.codePointCount(0, stripped.length)
            return length in 1..LENGTH_CAP && trimBlank(stripEdgePunctuation(stripped)).isEmpty()
        }

        private fun candidates(text: String): List<String> {
            val stripped = trimBlank(text)
            val length = stripped.codePointCount(0, stripped.length)
            if (length == 0 || length > LENGTH_CAP) return emptyList()
            val depunctuated = trimBlank(stripEdgePunctuation(stripped))
            val forms = if (depunctuated == stripped) listOf(stripped) else listOf(stripped, depunctuated)
            return forms.map(::canonical)
        }

        private fun canonical(text: String): String {
            val out = StringBuilder(text.length)
            var inSpace = true
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                val step = Character.charCount(cp)
                if (isBlank(cp)) {
                    inSpace = true
                } else {
                    if (inSpace && out.isNotEmpty()) out.append(' ')
                    inSpace = false
                    out.append(text.substring(i, i + step).uppercase(Locale.ROOT))
                }
                i += step
            }
            return out.toString()
        }

        private fun isBlank(cp: Int): Boolean =
            Character.isWhitespace(cp) || Character.isSpaceChar(cp) || cp == 0x0085

        /**
         * Unicode General Category P (`Pc`, `Pd`, `Ps`, `Pe`, `Pi`, `Pf`, `Po`),
         * excluding `[` and `]` so malformed `[SILENT` cannot become `SILENT`.
         */
        private fun isEdgePunctuation(cp: Int): Boolean {
            if (cp == '['.code || cp == ']'.code) return false
            return when (Character.getType(cp).toByte()) {
                Character.DASH_PUNCTUATION,
                Character.START_PUNCTUATION,
                Character.END_PUNCTUATION,
                Character.CONNECTOR_PUNCTUATION,
                Character.OTHER_PUNCTUATION,
                Character.INITIAL_QUOTE_PUNCTUATION,
                Character.FINAL_QUOTE_PUNCTUATION,
                -> true
                else -> false
            }
        }

        private fun stripEdgePunctuation(text: String): String {
            var start = 0
            var end = text.length
            while (start < end) {
                val cp = text.codePointAt(start)
                if (!isEdgePunctuation(cp)) break
                start += Character.charCount(cp)
            }
            while (end > start) {
                val cp = Character.codePointBefore(text, end)
                if (!isEdgePunctuation(cp)) break
                end -= Character.charCount(cp)
            }
            return text.substring(start, end)
        }

        private fun trimBlank(text: String): String {
            var start = 0
            var end = text.length
            while (start < end) {
                val cp = text.codePointAt(start)
                if (!isBlank(cp)) break
                start += Character.charCount(cp)
            }
            while (end > start) {
                val cp = Character.codePointBefore(text, end)
                if (!isBlank(cp)) break
                end -= Character.charCount(cp)
            }
            return text.substring(start, end)
        }

        private fun trimTrailingBlank(text: String): String {
            var end = text.length
            while (end > 0) {
                val cp = Character.codePointBefore(text, end)
                if (!isBlank(cp)) break
                end -= Character.charCount(cp)
            }
            return text.substring(0, end)
        }

        private fun splitTrailingLine(text: String): Pair<String, String> {
            val trimmedText = trimTrailingBlank(text)
            val newline = trimmedText.lastIndexOf('\n')
            if (newline < 0) return "" to trimmedText
            val head = trimTrailingBlank(trimmedText.substring(0, newline))
            val tail = trimmedText.substring(newline + 1)
            return head to tail
        }
    }
}
