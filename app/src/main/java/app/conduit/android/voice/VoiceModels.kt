package app.conduit.android.voice

import app.conduit.android.data.MarkdownPlainText

import java.util.Base64 as JavaBase64

/**
 * The pure rules behind the rest of the voice features, ported from iOS
 * (`Conduit/Voice/VoiceTypes.swift`, `DictationEngine.swift`,
 * `SpokenTextFilter.swift`, `Wake/WakePhraseMatcher.swift`,
 * `HermesVoiceGateway.swift`, `VoiceSpokenCommands.swift`). No Android types
 * here, so they unit-test on the JVM.
 */

/** How fast a reply is read aloud (iOS `ReadAloudSpeed`, VoiceTypes.swift:410-438). */
enum class ReadAloudSpeed(val rate: Float) {
    Normal(1.0f), Fast(1.25f), Faster(1.5f), Fastest(1.75f), Double(2.0f);

    /** "1x", "1.25x", …: the same in every language, like a media player's. */
    val label: String get() = (if (rate == rate.toInt().toFloat()) rate.toInt().toString() else rate.toString()) + "x"

    companion object {
        /** The choice nearest a rate. */
        fun closest(rate: Float): ReadAloudSpeed = entries.minBy { Math.abs(it.rate - rate) }

        /** The stored choice; anything missing or unrecognised reads as 1x. */
        fun of(stored: Float?): ReadAloudSpeed = entries.firstOrNull { it.rate == stored } ?: Normal
    }
}

/** How long a pause ends a hands-free turn, in Classic or the assistant overlay. Android only: iOS always waits 1.25 s. */
enum class TurnPause(val key: String, val title: String, /** Null: each engine keeps its own timing. */ val silenceMillis: Long?) {
    Standard("standard", "Standard", null),
    Longer("longer", "Longer", 3_500L),
    Longest("longest", "Longest", 5_000L);

    companion object {
        /** The stored choice; anything missing or unrecognised reads as Standard. */
        fun of(key: String?): TurnPause = entries.firstOrNull { it.key == key } ?: Standard
    }
}

/** Which speech recognizer writes dictated words (iOS `DictationEngine`, minus Apple's two). */
enum class DictationEngine(val key: String, val title: String) {
    /** This phone's own recognizer (iOS' "Apple"). */
    Android("android", "Android"),

    /** The speech to text the connected Hermes uses. */
    Hermes("hermes", "Hermes");

    val summary: String
        get() = when (this) {
            Android -> "Your phone's own dictation, on this phone when it has an on-device model. Words appear as you speak."
            Hermes -> "The speech to text your Hermes uses, such as Whisper. Audio goes to your Hermes. Words appear when you stop."
        }

    companion object {
        /** The stored choice. Anything missing or unknown reads as this phone's own. */
        fun resolved(raw: String?): DictationEngine = entries.firstOrNull { it.key == raw } ?: Android

        /**
         * The engine for voice messages: its own choice when there is one,
         * else dictation's (iOS `VoiceMessageEngine.resolved`, DictationEngine.swift:75-100).
         */
        fun forVoiceMessage(raw: String?, dictation: DictationEngine): DictationEngine =
            entries.firstOrNull { it.key == raw } ?: dictation
    }
}

/**
 * Which engine a dictation or a voice turn runs with when this phone's own
 * recognizer cannot hear the phone's language (every one of them failed
 * before a word): Hermes takes it, but only when Hermes is connected. With no
 * Hermes either, the person is told as before.
 */
object DictationFallback {
    fun engine(preferred: DictationEngine, hermesAvailable: Boolean, androidUnusable: Boolean): DictationEngine =
        if (preferred == DictationEngine.Android && androidUnusable && hermesAvailable) DictationEngine.Hermes else preferred
}

/**
 * Drops what a persona writes but nobody should hear (iOS `SpokenTextFilter`,
 * `SpokenTextFilter.swift`): emoji, and narrated actions in single asterisks
 * or underscores ("*sets down the gavel*"), plus Hermes' `MEDIA:` file tags.
 * The chat transcript is never filtered. This is the whole-text form of the
 * iOS streaming filter (`SpokenTextFilter.filter`), which a reading that has
 * the whole reply at once uses. `@session:` links are not named here.
 *
 * [forDevice] also takes out Markdown marks, as iOS does for its own voice
 * (`OnDeviceSpeech.speakNext` runs `PreviewText.plain`): Hermes strips them
 * on the host, the phone's voice would read "asterisk".
 */
object SpokenText {
    /** An emphasised word or two ("*really*") is speech; an action is longer. */
    const val MINIMUM_ACTION_WORDS = 3
    /** What is longer is a passage in italics, which is read: a higher number would silence more of those. */
    const val MAXIMUM_HELD_CHARACTERS = 400

    fun filter(text: String): String = speakable(dropActions(dropMediaTags(text)))

    /** Stateful streaming form of [filter] that holds incomplete media tags and action markers across chunks. */
    class StreamFilter {
        private val pending = StringBuilder()
        private var previousRaw: Char? = null
        private var previousEmitted: Char? = null

        private val mediaPending = StringBuilder()
        private var mediaInTag = false
        private var mediaTagLineStart = false
        private var mediaLeadingSpaces = ""
        private val mediaTrailingSpaces = StringBuilder()
        private var mediaAwaitLineEnd = false
        private var mediaAtLineStart = true
        private var mediaPrevIsWord = false

        fun append(chunk: String): String {
            if (chunk.isEmpty()) return ""
            pending.append(stripMedia(chunk, flush = false))
            return drain(flush = false)
        }

        fun finish(): String {
            pending.append(stripMedia("", flush = true))
            return drain(flush = true)
        }

        private enum class MediaMatch { Hold, TagStart, Literal, None }

        private fun matchMediaAt(input: String, pos: Int, flush: Boolean): MediaMatch {
            val rem = input.length - pos
            if (rem < MEDIA_PREFIX.length) {
                return if (!flush && MEDIA_PREFIX.startsWith(input.substring(pos))) MediaMatch.Hold else MediaMatch.None
            }
            if (!input.startsWith(MEDIA_PREFIX, pos)) return MediaMatch.None
            val after = pos + MEDIA_PREFIX.length
            if (after == input.length) return if (!flush) MediaMatch.Hold else MediaMatch.Literal
            return if (!input[after].isWhitespace()) MediaMatch.TagStart else MediaMatch.Literal
        }

        private fun stripMedia(chunk: String, flush: Boolean): String {
            val input = if (mediaPending.isEmpty()) chunk else mediaPending.toString() + chunk
            mediaPending.setLength(0)
            val out = StringBuilder()
            var i = 0
            while (i < input.length) {
                if (mediaInTag) {
                    while (i < input.length && !input[i].isWhitespace()) i++
                    if (i == input.length) break
                    mediaInTag = false
                    if (mediaTagLineStart) {
                        mediaAwaitLineEnd = true
                        mediaTrailingSpaces.setLength(0)
                    } else {
                        mediaAtLineStart = false
                    }
                    continue
                }
                if (mediaAwaitLineEnd) {
                    while (i < input.length && (input[i] == ' ' || input[i] == '\t')) {
                        mediaTrailingSpaces.append(input[i++])
                    }
                    if (i == input.length) break
                    mediaAwaitLineEnd = false
                    mediaTagLineStart = false
                    if (input[i] == '\n') {
                        i++
                        mediaLeadingSpaces = ""
                        mediaTrailingSpaces.setLength(0)
                        mediaAtLineStart = true
                        mediaPrevIsWord = false
                        continue
                    }
                    out.append(mediaLeadingSpaces).append(mediaTrailingSpaces)
                    mediaLeadingSpaces = ""
                    mediaTrailingSpaces.setLength(0)
                    mediaAtLineStart = false
                    mediaPrevIsWord = false
                    continue
                }
                if (mediaAtLineStart) {
                    var j = i
                    while (j < input.length && (input[j] == ' ' || input[j] == '\t')) j++
                    if (j == input.length) {
                        if (!flush && j - i < MAX_HELD_INDENT) {
                            mediaPending.append(input, i, input.length)
                        } else {
                            out.append(input, i, input.length)
                            if (j > i) { mediaAtLineStart = false; mediaPrevIsWord = false }
                        }
                        break
                    }
                    when (matchMediaAt(input, j, flush)) {
                        MediaMatch.Hold -> { mediaPending.append(input, i, input.length); break }
                        MediaMatch.TagStart -> {
                            mediaLeadingSpaces = input.substring(i, j)
                            mediaInTag = true
                            mediaTagLineStart = true
                            i = j + MEDIA_PREFIX.length + 1
                            continue
                        }
                        MediaMatch.Literal -> {
                            val after = j + MEDIA_PREFIX.length
                            out.append(input, i, after)
                            i = after; mediaAtLineStart = false; mediaPrevIsWord = false
                            continue
                        }
                        MediaMatch.None -> if (j > i) {
                            out.append(input, i, j)
                            i = j; mediaAtLineStart = false; mediaPrevIsWord = false
                            continue
                        }
                    }
                }
                if (!mediaPrevIsWord && input[i] == 'M') {
                    when (matchMediaAt(input, i, flush)) {
                        MediaMatch.Hold -> { mediaPending.append(input, i, input.length); break }
                        MediaMatch.TagStart -> {
                            mediaInTag = true
                            mediaTagLineStart = false
                            i += MEDIA_PREFIX.length + 1
                            continue
                        }
                        MediaMatch.Literal -> {
                            val after = i + MEDIA_PREFIX.length
                            out.append(input, i, after)
                            i = after; mediaAtLineStart = false; mediaPrevIsWord = false
                            continue
                        }
                        MediaMatch.None -> {}
                    }
                }
                val c = input[i++]
                out.append(c)
                mediaAtLineStart = (c == '\n')
                mediaPrevIsWord = isMediaWord(c)
            }
            if (flush) {
                mediaInTag = false
                mediaTagLineStart = false
                mediaAwaitLineEnd = false
                mediaLeadingSpaces = ""
                mediaTrailingSpaces.setLength(0)
            }
            return out.toString()
        }

        private fun isMediaWord(c: Char): Boolean = c.isLetterOrDigit() || c == '_'

        private fun drain(flush: Boolean): String {
            val text = pending.toString()
            pending.setLength(0)
            if (text.isEmpty()) return ""
            val out = StringBuilder()
            var i = 0
            while (i < text.length) {
                val before = if (out.isEmpty()) previousRaw else out.last()
                val open = firstActionMarker(text, i, before)
                if (open < 0) {
                    out.append(text, i, text.length)
                    break
                }
                val marker = text[open]
                out.append(text, i, open)
                when (val closing = closingMarker(marker, text, open + 1, flush)) {
                    is Closing.Close -> {
                        val inner = text.substring(open + 1, closing.index)
                        if (isAction(inner)) out.append(' ') else out.append(text, open, closing.index + 1)
                        i = closing.index + 1
                    }
                    is Closing.Reopen -> {
                        out.append(text, open, closing.index)
                        i = closing.index
                    }
                    Closing.None -> {
                        val bodyLength = text.length - (open + 1)
                        val hasBreak = text.indexOf('\n', open + 1) >= 0 || text.indexOf('\r', open + 1) >= 0
                        if (!flush && !hasBreak && bodyLength < MAXIMUM_HELD_CHARACTERS - 1) {
                            pending.append(text, open, text.length)
                            break
                        }
                        out.append(marker)
                        i = open + 1
                    }
                }
            }
            if (out.isNotEmpty()) previousRaw = out.last()
            var emitted = speakable(out.toString())
            if (previousEmitted == ' ' && emitted.startsWith(' ')) {
                emitted = emitted.trimStart(' ')
            }
            if (emitted.isNotEmpty()) previousEmitted = emitted.last()
            return emitted
        }

        private companion object {
            const val MEDIA_PREFIX = "MEDIA:"
            const val MAX_HELD_INDENT = 64
        }
    }

    /** What this phone's own voice is given: [filter], then Markdown marks removed. */
    fun forDevice(text: String): String = plainMarkdown(filter(text))

    private val mediaTag = Regex("""(?m)^[ \t]*MEDIA:\S+[ \t]*$\n?""")
    private val inlineMediaTag = Regex("""\bMEDIA:\S+""")

    fun dropMediaTags(text: String): String =
        inlineMediaTag.replace(mediaTag.replace(text, ""), "")

    private fun isWord(c: Char) = c.isLetter() || c.isDigit()

    private fun dropActions(text: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < text.length) {
            val open = firstActionMarker(text, i, if (out.isEmpty()) null else out.last())
            if (open < 0) {
                out.append(text, i, text.length)
                break
            }
            val marker = text[open]
            out.append(text, i, open)
            when (val closing = closingMarker(marker, text, open + 1)) {
                is Closing.Close -> {
                    val inner = text.substring(open + 1, closing.index)
                    if (isAction(inner)) out.append(' ') else out.append(text, open, closing.index + 1)
                    i = closing.index + 1
                }
                is Closing.Reopen -> {
                    out.append(text, open, closing.index)
                    i = closing.index
                }
                Closing.None -> {
                    // Never closed: not an action; the marker is text.
                    out.append(marker)
                    i = open + 1
                }
            }
        }
        return out.toString()
    }

    private fun firstActionMarker(text: String, from: Int, before: Char?): Int {
        var index = from
        while (index < text.length) {
            val c = text[index]
            if (c != '*' && c != '_') { index++; continue }
            val previous = if (index > from) text[index - 1] else before
            val doubled = (index + 1 < text.length && text[index + 1] == c) || previous == c
            if (doubled) {
                while (index < text.length && text[index] == c) index++
                continue
            }
            if (index + 1 < text.length && text[index + 1].isWhitespace()) { index++; continue }
            val wordStart = previous?.let { !isWord(it) } ?: true
            if (wordStart) return index
            index++
        }
        return -1
    }

    private sealed class Closing {
        data class Close(val index: Int) : Closing()
        data class Reopen(val index: Int) : Closing()
        data object None : Closing()
    }

    private fun closingMarker(marker: Char, text: String, from: Int, flush: Boolean = true): Closing {
        var index = from
        val limit = minOf(text.length, from + MAXIMUM_HELD_CHARACTERS - 1)
        while (index < limit) {
            val c = text[index]
            if (c == '\n' || c == '\r') return Closing.None
            if (c != marker) { index++; continue }
            val next = index + 1
            if (!flush && next == text.length && text.length - from < MAXIMUM_HELD_CHARACTERS - 1) {
                return Closing.None
            }
            if (next < text.length && text[next] == marker) { index = next + 1; continue }
            if (index > from && text[index - 1].isWhitespace()) {
                if (next < text.length && !text[next].isWhitespace()) return Closing.Reopen(index)
                index = next
                continue
            }
            if (next < text.length && isWord(text[next]) && index > from && isWord(text[index - 1])) {
                index = next
                continue
            }
            return Closing.Close(index)
        }
        return Closing.None
    }

    private fun isAction(inner: String): Boolean =
        inner.split(Regex("\\s+")).count { it.isNotEmpty() } >= MINIMUM_ACTION_WORDS

    /** Removes emoji and collapses the double spaces they and dropped actions leave. */
    fun speakable(text: String): String {
        if (text.isEmpty()) return text
        val out = StringBuilder()
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (!isEmoji(cp)) out.appendCodePoint(cp)
            i += Character.charCount(cp)
        }
        var result = out.toString()
        while (result.contains("  ")) result = result.replace("  ", " ")
        return result
    }

    private fun isEmoji(cp: Int): Boolean = when (cp) {
        0x200D, 0xFE0E, 0xFE0F, 0x20E3 -> true
        in 0x1F3FB..0x1F3FF -> true
        in 0xE0020..0xE007F -> true
        in 0x1F000..0x1FAFF -> true // pictographs, emoticons, transport, symbols
        in 0x2194..0x2199, 0x21A9, 0x21AA -> true // arrows that are emoji; plain arrows are read
        0x231A, 0x231B, 0x2328, 0x23CF, in 0x23E9..0x23F3, in 0x23F8..0x23FA -> true
        in 0x2600..0x27BF -> true // miscellaneous symbols, dingbats (☀ ♥ ✔)
        in 0x2B05..0x2B07, 0x2B1B, 0x2B1C, 0x2B50, 0x2B55 -> true
        0x3030, 0x303D, 0x3297, 0x3299 -> true
        else -> false
    }

    /** Markdown marks are written, not said: "**Québec**" reads "Québec". */
    fun plainMarkdown(text: String): String = MarkdownPlainText.forSpeech(text)

    /** Copy policy: markdown marks are removed, but a link keeps its target (`label (url)`). */
    fun copyMarkdown(text: String): String = MarkdownPlainText.forCopy(text)

    const val MAXIMUM_TITLE_LENGTH = 80

    /** A short title from a reply: its first spoken line (iOS `ReadAloudNowPlaying.title`). */
    fun title(content: String): String {
        val spoken = filter(content)
        val source = if (spoken.isBlank()) content else spoken
        val line = plainMarkdown(source).lines().map { it.trim('#', '>', '-', '•', ' ', '\t') }.firstOrNull { it.isNotEmpty() }.orEmpty()
        if (line.length <= MAXIMUM_TITLE_LENGTH) return line
        return line.take(MAXIMUM_TITLE_LENGTH - 1).trimEnd() + "…"
    }

    /**
     * Moves every finished sentence out of [text]: a sentence ends at . ! ? …
     * or a CJK full stop followed by whitespace (so "3.5" isn't split), or at
     * a line break. The unfinished tail is [Sentences.rest]. A period after a
     * list number or a short title ("1.", "Dr.", "e.g.") doesn't end one.
     */
    fun sentences(text: String): Sentences {
        val done = ArrayList<String>()
        var start = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val ends = when {
                c == '\n' -> true
                c in "。！？" -> true
                c == '.' || c == '!' || c == '?' || c == '…' -> {
                    var j = i + 1
                    while (j < text.length && text[j] in "\"')]”’»") j++
                    val boundary = j < text.length && text[j].isWhitespace()
                    if (boundary) {
                        i = j - 1
                        !(c == '.' && isAbbreviation(text.substring(start, i + 1)))
                    } else false
                }
                else -> false
            }
            if (ends) {
                val s = text.substring(start, i + 1).trim()
                if (s.isNotEmpty()) done.add(s)
                start = i + 1
            }
            i++
        }
        return Sentences(done, text.substring(start))
    }

    data class Sentences(val finished: List<String>, val rest: String)

    /**
     * [text] in pieces of at most [limit] characters, cut after finished
     * sentences (a sentence longer than the limit is cut at a space), so each
     * piece is one request to Hermes' voice and the first starts speaking soon.
     */
    fun chunks(text: String, limit: Int = 1_200): List<String> {
        val parts = sentences(text).let { it.finished + it.rest.trim() }.filter { it.isNotEmpty() }
        val out = ArrayList<String>()
        val current = StringBuilder()
        fun flush() { if (current.isNotEmpty()) { out.add(current.toString()); current.setLength(0) } }
        for (part in parts) {
            var rest = part
            while (rest.length > limit) {
                val cut = rest.lastIndexOf(' ', limit).let { if (it <= 0) limit else it }
                flush()
                out.add(rest.substring(0, cut).trim())
                rest = rest.substring(cut).trim()
            }
            if (current.isNotEmpty() && current.length + 1 + rest.length > limit) flush()
            if (current.isNotEmpty()) current.append(' ')
            current.append(rest)
        }
        flush()
        return out.filter { it.isNotEmpty() }
    }

    private val abbreviations = setOf("dr", "mr", "mrs", "ms", "prof", "sr", "jr", "st", "vs", "etc", "e.g", "i.e", "no")

    private fun isAbbreviation(sentence: String): Boolean {
        val s = sentence.trim().removeSuffix(".")
        val last = s.substringAfterLast(' ').lowercase()
        if (last.isNotEmpty() && last.all { it.isDigit() } && s == last) return true // "1."
        return last in abbreviations
    }
}

/**
 * Finds a bound wake phrase inside a running speech transcript (iOS
 * `WakePhraseMatcher`, Wake/WakePhraseMatcher.swift): Latin-script phrases
 * match as whole words in order ("hey fam" matches "ok hey fam what's up"
 * but never "hey family"); Han, kana, Hangul and Thai match as a contiguous
 * run of characters, because the recognizer does not space those words.
 */
object WakePhraseMatcher {
    /** A phrase needs at least two words (two characters when unspaced). */
    fun isUsable(phrase: String): Boolean {
        val words = tokens(phrase)
        if (words.isEmpty()) return false
        return if (usesWordSpacing(words)) words.size >= 2 else words.joinToString("").length >= 2
    }

    /** The phrase the transcript contains, the most specific winning ("hey fam work" over "hey fam"). */
    fun match(transcript: String, phrases: List<String>): String? {
        val said = tokens(transcript)
        if (said.isEmpty()) return null
        val compact = said.joinToString("")
        var best: String? = null
        var bestLength = 0
        for (phrase in phrases) {
            if (!isUsable(phrase)) continue
            val words = tokens(phrase)
            val matched: Boolean
            val length: Int
            if (usesWordSpacing(words)) {
                matched = containsRun(words, said)
                length = words.size
            } else {
                val c = words.joinToString("")
                matched = compact.contains(c)
                length = c.length
            }
            if (matched && (best == null || length > bestLength)) {
                best = phrase
                bestLength = length
            }
        }
        return best
    }

    private val dottedOk = Regex("""(?<![\p{L}\p{N}])o\.k\.?+(?![\p{L}\p{N}])""")

    /** Lowercased, accent-folded runs of letters and digits. */
    fun tokens(text: String): List<String> {
        val folded = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .lowercase()
            .replace(dottedOk, "ok")
        return folded.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
            .map { if (it == "okay" || it == "okey") "ok" else it }
    }

    private fun usesWordSpacing(words: List<String>): Boolean = words.all { word ->
        word.codePoints().toArray().none { isUnspaced(it) }
    }

    private fun isUnspaced(cp: Int): Boolean {
        val script = Character.UnicodeScript.of(cp)
        return script == Character.UnicodeScript.HAN || script == Character.UnicodeScript.HIRAGANA ||
            script == Character.UnicodeScript.KATAKANA || script == Character.UnicodeScript.HANGUL ||
            script == Character.UnicodeScript.THAI
    }

    private fun containsRun(needle: List<String>, haystack: List<String>): Boolean {
        if (needle.isEmpty() || needle.size > haystack.size) return false
        for (start in 0..haystack.size - needle.size) {
            if (haystack.subList(start, start + needle.size) == needle) return true
        }
        return false
    }

    /**
     * The phrases as they are kept: ends trimmed, empty ones and repeats
     * (compared as [canonicalized]) dropped, the first spelling kept (iOS
     * `VoiceSpokenCommands.canonicalizedPhraseList`).
     */
    fun canonicalizedList(phrases: List<String>): List<String> {
        val seen = HashSet<String>()
        val result = ArrayList<String>()
        for (phrase in phrases) {
            val trimmed = phrase.trim()
            val canonical = canonicalized(trimmed)
            if (canonical.isEmpty() || !seen.add(canonical)) continue
            result.add(trimmed)
        }
        return result
    }

    /** Case folded, typographic apostrophes folded, outer whitespace and punctuation stripped. */
    fun canonicalized(text: String): String =
        text.lowercase().replace('’', '\'').trim { it.isWhitespace() || isPunctuation(it) }

    private fun isPunctuation(c: Char): Boolean = when (Character.getType(c).toByte()) {
        Character.CONNECTOR_PUNCTUATION, Character.DASH_PUNCTUATION, Character.START_PUNCTUATION,
        Character.END_PUNCTUATION, Character.INITIAL_QUOTE_PUNCTUATION, Character.FINAL_QUOTE_PUNCTUATION,
        Character.OTHER_PUNCTUATION -> true
        else -> false
    }

    /** What the switch puts in the list first (iOS `suggestedWakePhrase`): "Hey" and the bot's name. */
    fun suggested(botName: String): String = "Hey " + botName.trim().ifEmpty { "Hermes" }
}

/**
 * Hermes' speech routes, as `HermesVoiceGateway` calls them
 * (HermesVoiceGateway.swift:13-33, 79-110, 201-260, 640-672).
 */
object HermesSpeech {
    const val TRANSCRIBE_PATH = "/api/audio/transcribe"
    const val SPEAK_PATH = "/api/audio/speak"

    /** Mirrors Hermes Desktop's transcription request policy. */
    const val MINIMUM_TRANSCRIPTION_TIMEOUT_MS = 180_000L
    const val MAXIMUM_TRANSCRIPTION_TIMEOUT_MS = 600_000L
    private const val TIMEOUT_MS_PER_DATA_URL_CHARACTER = 0.1
    const val SPEAK_TIMEOUT_MS = 90_000L

    fun transcriptionTimeoutMs(dataUrlCharacterCount: Int): Long {
        val estimated = Math.ceil(dataUrlCharacterCount * TIMEOUT_MS_PER_DATA_URL_CHARACTER).toLong()
        return minOf(MAXIMUM_TRANSCRIPTION_TIMEOUT_MS, maxOf(MINIMUM_TRANSCRIPTION_TIMEOUT_MS, estimated))
    }

    /** A recording (16 kHz mono 16-bit PCM) as the `data:` URL the transcribe route takes. */
    fun wavDataUrl(pcm16: ByteArray, sampleRate: Int = 16_000): String =
        "data:audio/wav;base64," + JavaBase64.getEncoder().encodeToString(wav(pcm16, sampleRate))

    /** A 44-byte RIFF header and the samples: mono, 16-bit, little endian. */
    fun wav(pcm16: ByteArray, sampleRate: Int): ByteArray {
        val out = ByteArray(44 + pcm16.size)
        fun int(offset: Int, value: Int) {
            out[offset] = value.toByte(); out[offset + 1] = (value shr 8).toByte()
            out[offset + 2] = (value shr 16).toByte(); out[offset + 3] = (value shr 24).toByte()
        }
        fun short(offset: Int, value: Int) {
            out[offset] = value.toByte(); out[offset + 1] = (value shr 8).toByte()
        }
        "RIFF".toByteArray().copyInto(out, 0)
        int(4, 36 + pcm16.size)
        "WAVEfmt ".toByteArray().copyInto(out, 8)
        int(16, 16); short(20, 1); short(22, 1)
        int(24, sampleRate); int(28, sampleRate * 2)
        short(32, 2); short(34, 16)
        "data".toByteArray().copyInto(out, 36)
        int(40, pcm16.size)
        pcm16.copyInto(out, 44)
        return out
    }

    /** The bytes of a base64 `data:` URL, or null when it isn't one. */
    fun decodeDataUrl(dataUrl: String): ByteArray? {
        if (!dataUrl.startsWith("data:")) return null
        val comma = dataUrl.indexOf(',')
        if (comma < 0 || !dataUrl.substring(0, comma).contains(";base64")) return null
        return try {
            JavaBase64.getMimeDecoder().decode(dataUrl.substring(comma + 1))
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    /** Hermes passes its speech provider's error through as is; people see what to do, never a link or token. */
    fun failureMessage(raw: String): String {
        val lowered = raw.lowercase()
        val isEdge = lowered.contains("(edge)") || lowered.contains("speech.platform.bing.com")
        val refusal = Regex("""\b40[13],|\b(status|code|http)\W{0,3}40[13]\b|\b40[13] (forbidden|unauthorized)""")
        if (isEdge && refusal.containsMatchIn(lowered)) {
            return "Microsoft turned away Edge TTS because the edge-tts package on your Hermes host is out of date. " +
                "Update it there (pip install -U edge-tts) and restart Hermes, or choose another speech provider in Settings > Voice."
        }
        return cleaned(raw)
    }

    /** The text without links (and the query they carry), Python's `url='…'` wrapper, or more than one short paragraph. */
    fun cleaned(raw: String): String {
        var text = raw
        for (pattern in listOf(Regex(""",?\s*(?<![\w-])url=(['"]).*?\1"""), Regex("""\b(?:wss?|https?)://\S+"""))) {
            text = pattern.replace(text, "")
        }
        text = text.split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")
        if (text.length <= 240) return text.ifEmpty { "Hermes speech stream failed." }
        return text.take(240) + "…"
    }
}
