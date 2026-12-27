package app.conduit.android.voice

import android.content.Context

/**
 * The pure rules behind the composer's dictate button, ported from iOS
 * (`Conduit/Voice/DictationEngine.swift`, `ComposerDictationService.swift`).
 * No Android types here except the preference store, so they unit-test on the JVM.
 */

/**
 * Words dictation should expect: names, companies, product names
 * (iOS `DictationCustomWords`, DictationEngine.swift:110-144). The recognizer
 * takes them as biasing strings.
 */
object DictationCustomWords {
    /** iOS stops at 100 words of 60 characters, as Apple suggests for its recognizer. Android names no limit. */
    const val MAXIMUM_COUNT = 500
    const val MAXIMUM_LENGTH = 100

    /** One entry as it is kept: spaces collapsed, ends trimmed, capitals left alone. */
    fun canonicalized(word: String): String =
        word.split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ").take(MAXIMUM_LENGTH)

    /** Entries in order, empty ones dropped, a repeat (ignoring case) keeping the first spelling. */
    fun canonicalized(words: List<String>): List<String> {
        val seen = HashSet<String>()
        val result = ArrayList<String>()
        for (raw in words) {
            val word = canonicalized(raw)
            if (word.isEmpty() || !seen.add(word.lowercase())) continue
            result.add(word)
            if (result.size == MAXIMUM_COUNT) break
        }
        return result
    }

    private const val PREFS = "conduit_dictation"
    private const val KEY = "customWords"
    // Words may hold any character, so the list is kept as one JSON-free string
    // with a separator no entry can contain (newlines collapse to spaces above).
    private const val SEPARATOR = "\n"

    fun load(context: Context): List<String> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
            ?: return emptyList()
        return canonicalized(raw.split(SEPARATOR))
    }

    fun save(context: Context, words: List<String>) {
        val kept = canonicalized(words)
        val edit = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (kept.isEmpty()) edit.remove(KEY) else edit.putString(KEY, kept.joinToString(SEPARATOR))
        edit.apply()
    }
}

/**
 * Where dictated text goes in the draft, and what the button and Send's Stop
 * do (iOS `ComposerDictation`, ComposerDictationService.swift:480-585).
 */
object ComposerDictation {
    /** What a tap on the composer's dictate button does. */
    enum class Tap { Start, Stop, CancelStart, Nothing }

    fun tap(isCapturing: Boolean, isStarting: Boolean, canDictate: Boolean, isTranscribing: Boolean = false): Tap = when {
        isCapturing -> Tap.Stop
        isStarting -> Tap.CancelStart
        isTranscribing -> Tap.Nothing
        canDictate -> Tap.Start
        else -> Tap.Nothing
    }

    /**
     * While a dictation runs, from the tap that starts it until its last words
     * are in, Send's slot holds a Stop (#1309): the words are looked over
     * before anything goes.
     */
    fun holdsSendSlot(isDictating: Boolean, isStarting: Boolean): Boolean = isDictating || isStarting

    /** What that Stop shows. */
    enum class SlotFace { Stop, CancelStart, Finishing, Transcribing }

    fun slotFace(isCapturing: Boolean, isStarting: Boolean, isTranscribing: Boolean, settleCanEnd: Boolean): SlotFace = when {
        isCapturing -> SlotFace.Stop
        isStarting -> SlotFace.CancelStart
        isTranscribing || !settleCanEnd -> SlotFace.Transcribing
        else -> SlotFace.Finishing
    }

    /** What a tap on that Stop does: it never starts a dictation. */
    fun slotTap(face: SlotFace): Tap = when (face) {
        SlotFace.Stop -> Tap.Stop
        SlotFace.CancelStart, SlotFace.Finishing -> Tap.CancelStart
        SlotFace.Transcribing -> Tap.Nothing
    }

    /** Whether a change to the draft counts as typing: any change but what dictation last wrote. */
    fun isTyping(text: String, dictationWrote: String?): Boolean = text != dictationWrote

    /** Whether the draft is still what dictation last wrote, or what it began from. */
    fun draftIsAsDictationLeftIt(text: String, prefix: String, lastWrite: String?): Boolean =
        text == (lastWrite ?: prefix)

    fun draft(before: String, dictated: String): String {
        val words = dictated.trim()
        if (words.isEmpty()) return before
        val last = before.lastOrNull() ?: return words
        return if (last.isWhitespace()) before + words else "$before $words"
    }
}

/**
 * Tracks what one dictation session has written into the composer draft so rapid
 * partial results arriving before Compose recomposes are not mistaken for the
 * user editing the draft, while genuine external edits still end dictation.
 */
class DictationDraftSession(val prefix: String) {
    // Ordered drafts from the most recently observed UI state through every
    // newer draft we emitted that Compose may not have recomposed yet.
    private val inFlight = ArrayDeque<String>().apply { addLast(prefix) }
    private var externallyModified = false

    val lastWritten: String get() = inFlight.last()

    /**
     * Records the composer [text] currently observed by Compose.
     * Returns `false` when [text] does not match any draft this session started from
     * or wrote, meaning the user or another UI action modified the draft externally.
     */
    fun observeDraft(text: String): Boolean {
        if (externallyModified) return false
        val matchIndex = inFlight.indexOfLast { it == text }
        if (matchIndex < 0) {
            externallyModified = true
            return false
        }
        repeat(matchIndex) { inFlight.removeFirst() }
        return true
    }

    /**
     * Computes the next composer draft for [transcript] given Compose's latest
     * observed [currentDraft]. Returns `null` if the draft was modified externally.
     */
    fun nextDraft(currentDraft: String, transcript: String): String? {
        if (!observeDraft(currentDraft)) return null
        val next = ComposerDictation.draft(prefix, transcript)
        if (next != inFlight.last()) {
            inFlight.addLast(next)
            // Keep the queue bounded if a caller stops recomposing, while
            // preserving index 0 (the last observed UI baseline).
            while (inFlight.size > MAX_IN_FLIGHT) {
                inFlight.removeAt(1)
            }
        }
        return next
    }

    private companion object {
        const val MAX_IN_FLIGHT = 128
    }
}

/**
 * Pure lifecycle and error-handling decisions for single-utterance Android
 * [android.speech.SpeechRecognizer] composer dictation (modeled after Kyllene's
 * `AndroidDeviceDictation`: auto-stop cleanly once speech finishes or times out,
 * never looping infinitely with repeated start/stop earcons).
 */
object DictationErrorPolicy {
    /** How [ComposerDictationService] should react to a recognizer final result or error code. */
    enum class Action {
        /** Commit any captured words and auto-stop cleanly without showing an error. */
        FinishCleanly,
        /** One brief grace retry when a recognizer timed out immediately before any speech arrived. */
        GraceRetry,
        /** Wait briefly and restart the same recognizer (transient busy error before speech). */
        RetryAfterBackoff,
        /** Report microphone unavailable and end dictation. */
        FailMicrophone,
        /** Try the next installed recognizer or fall back to Hermes. */
        FallbackOrFail,
    }

    const val MAX_GRACE_RETRIES = 1
    const val MAX_TRANSIENT_RETRIES = 2
    /** Window after start during which an immediate zero-speech timeout may perform one grace retry. */
    const val INITIAL_GRACE_WINDOW_MILLIS = 1_500L

    // Android SpeechRecognizer error constants mirrored here so this stays pure JVM.
    private const val ERROR_AUDIO = 3
    private const val ERROR_CLIENT = 5
    private const val ERROR_SPEECH_TIMEOUT = 6
    private const val ERROR_NO_MATCH = 7
    private const val ERROR_RECOGNIZER_BUSY = 8

    /**
     * Decides how to handle a final `onResults` callback.
     * Any non-empty final result or previously captured partial auto-stops cleanly;
     * an empty result with zero speech in the opening grace window gets at most one
     * grace retry before auto-stopping cleanly.
     */
    fun decideOnFinalResult(
        stopped: Boolean,
        hasResultText: Boolean,
        producedText: Boolean,
        beganSpeech: Boolean = false,
        withinInitialGraceWindow: Boolean = false,
        graceRetries: Int = 0,
    ): Action = when {
        stopped -> Action.FinishCleanly
        hasResultText || producedText || beganSpeech -> Action.FinishCleanly
        withinInitialGraceWindow && graceRetries < MAX_GRACE_RETRIES -> Action.GraceRetry
        else -> Action.FinishCleanly
    }

    fun decide(
        error: Int,
        stopped: Boolean,
        producedText: Boolean,
        transientRetries: Int,
        beganSpeech: Boolean = false,
        withinInitialGraceWindow: Boolean = false,
        graceRetries: Int = 0,
    ): Action = when (error) {
        ERROR_NO_MATCH, ERROR_SPEECH_TIMEOUT -> when {
            stopped || producedText || beganSpeech -> Action.FinishCleanly
            withinInitialGraceWindow && graceRetries < MAX_GRACE_RETRIES -> Action.GraceRetry
            else -> Action.FinishCleanly
        }
        ERROR_RECOGNIZER_BUSY -> when {
            stopped || producedText -> Action.FinishCleanly
            transientRetries < MAX_TRANSIENT_RETRIES -> Action.RetryAfterBackoff
            else -> Action.FailMicrophone
        }
        ERROR_CLIENT -> when {
            stopped || producedText -> Action.FinishCleanly
            else -> Action.FallbackOrFail
        }
        ERROR_AUDIO -> Action.FailMicrophone
        else -> if (stopped || producedText) Action.FinishCleanly else Action.FallbackOrFail
    }
}

/**
 * The whole of one dictation. After a pause the recognizer can start its next
 * utterance from empty, so each result is either the current utterance growing
 * or a new one; the finished ones are kept (iOS `DictationTranscript`, #333).
 */
class DictationTranscript {
    /** Utterances the recognizer has moved past. */
    var committed = ""
        private set

    /** The utterance still being recognized. */
    var current = ""
        private set

    private var atBoundary = false

    val text: String get() = join(committed, current)

    /**
     * Marks that the underlying recognizer session ended (e.g. via no-match/timeout
     * after delivering partials) before a fresh session begins, so words heard so
     * far are preserved instead of overwritten by the next session's first partial.
     */
    fun markUtteranceBoundary() {
        if (current.isNotEmpty()) atBoundary = true
    }

    /** Commits one finalized segment from an API 33+ segmented recognition session, replacing in-progress partials. */
    fun receiveSegment(result: String) {
        val trimmed = result.trim().ifEmpty { return }
        val segWords = words(trimmed)
        val committedWords = words(committed)
        val chosen = if (current.isNotEmpty() && segWords == words(current) &&
            DictationFormatter.punctuationScore(current) > DictationFormatter.punctuationScore(trimmed)
        ) current else trimmed
        committed = if (committedWords.size >= 2 && segWords.size > committedWords.size && segWords.startsWith(committedWords)) {
            chosen
        } else {
            join(committed, chosen)
        }
        current = ""
        atBoundary = true
    }

    /** Formats any unfinalized trailing partial text in place; returns true if [text] changed. */
    fun formatCurrent(formatter: (String) -> String): Boolean {
        val formatted = current.takeIf(String::isNotEmpty)?.let(formatter)?.trim().orEmpty()
        if (formatted.isEmpty() || formatted == current) return false
        current = formatted
        return true
    }

    fun receive(result: String, endsUtterance: Boolean) {
        try {
            // A result that repeats the kept utterances, rather than growing the
            // current one, is the whole text again (some final results are).
            val words = words(result)
            val committedWords = words(committed)
            if (committedWords.isNotEmpty() && current.isNotEmpty() && words.size > committedWords.size &&
                !words.startsWith(words(current)) && words.startsWith(committedWords)
            ) {
                committed = ""
                current = result
                return
            }
            if (startsOver(current, result, atBoundary)) {
                committed = join(committed, current)
                current = result
            } else if (words != words(current) ||
                DictationFormatter.punctuationScore(result) >= DictationFormatter.punctuationScore(current)
            ) {
                current = result
            }
        } finally {
            atBoundary = endsUtterance
        }
    }

    companion object {
        /**
         * Whether [next] begins a new utterance rather than revising [previous].
         * A continuation repeats more than half of what came before.
         */
        fun startsOver(previous: String, next: String, afterBoundary: Boolean): Boolean {
            val before = words(previous)
            if (before.isEmpty()) return false
            val after = words(next)
            val shared = before.zip(after).takeWhile { it.first == it.second }.size
            if (shared == before.size) return false
            if (afterBoundary) return after.size < before.size || shared * 2 <= before.size
            if (before.size < 3 || after.size * 2 > before.size) return false
            return shared == 0
        }

        private fun words(text: String): List<String> = SpeechRecognizers.normalizedWords(text)

        private fun List<String>.startsWith(prefix: List<String>): Boolean =
            size >= prefix.size && take(prefix.size) == prefix

        fun join(first: String, second: String): String {
            val a = first.trim()
            val b = second.trim()
            return when {
                a.isEmpty() -> b
                b.isEmpty() -> a
                else -> "$a $b"
            }
        }
    }
}
