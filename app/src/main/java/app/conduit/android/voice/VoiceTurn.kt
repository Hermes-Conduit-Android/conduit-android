package app.conduit.android.voice

import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role

/**
 * The pure rules of a Classic voice conversation (iOS `VoiceConversationController`
 * and `VoiceSpeechDetector`): when the person has finished speaking, when
 * Hermes has finished answering, and what is shown meanwhile. No Android
 * types, so they unit-test on the JVM.
 */

/** What a voice conversation is doing (iOS `VoiceConversationController.State`, minus `muted`, which is a flag here). */
sealed class VoiceState {
    data object Idle : VoiceState()
    data object Listening : VoiceState()
    data object Transcribing : VoiceState()
    data object Thinking : VoiceState()
    data object Speaking : VoiceState()
    data class Failed(val detail: String) : VoiceState()
}

/**
 * Detects a turn from 100 ms microphone slices. RMS sets the level, and the
 * pitch of the original samples distinguishes vowels from a noisy room.
 * Keep the recording from the beginning, including the unconfirmed onset.
 */
class SpeechDetector(
    private val trailingSilenceMillis: Long = TRAILING_SILENCE_MILLIS,
    private val noSpeechTimeoutMillis: Long = NO_SPEECH_TIMEOUT_MILLIS,
) {
    enum class Event { None, SpeechStarted, SpeechEnded, NoSpeech }

    var isSpeaking = false
        private set
    var hearsVoice = false
        private set

    var quietLevel = 1f
        private set

    /** A deliberate send can rescue faint syllables that never started a turn. */
    val hasSpeechForSend: Boolean get() = isSpeaking || faintSlices >= 3

    private var faintSlices = 0
    private var lastBurst = -1_000L
    private var elapsed = 0L
    private var candidate = -1_000L
    private var previous = -1_000L
    private var singleSlice = false
    private var lastVoice = 0L
    private var lastSound = 0L
    private var peak = 0f
    private var floor = 0.006f

    /** Changed live words confirm speech even when the room masks the voice. */
    fun wordsHeard() {
        isSpeaking = true
        singleSlice = false
        lastVoice = elapsed
        lastSound = elapsed
    }

    /** Without pitch information, require a rise above the recent room level. */
    fun feed(level: Float, millis: Long, pitch: Float? = null): Event {
        // A delayed callback carries at most 100 ms of audio. The wait is not silence.
        elapsed += millis.coerceIn(1, 100)
        val gap = elapsed - lastVoice
        val continuing = isSpeaking && gap < 1_250
        val threshold = when {
            !isSpeaking -> PITCH_START
            gap <= 2_000 -> PITCH_CONTINUE
            else -> PITCH_RESUME
        }
        quietLevel = minOf(level, quietLevel * 1.08f).coerceAtLeast(0.001f)
        if (pitch != null && pitch >= PITCH_FAINT && level >= maxOf(0.002f, quietLevel * 1.05f)) faintSlices++

        // A whisper can lack pitch. Require two distinct slices well above
        // room sound to start, and don't revive a long pause on level alone.
        val burst = pitch != null && level >= maxOf(0.03f, if (isSpeaking) floor * 1.25f else quietLevel * 3)
        val whisper = burst && (if (isSpeaking) gap <= 2_000 else elapsed - lastBurst <= 200)
        if (burst) lastBurst = elapsed
        val strong = when (pitch) {
            null -> level >= maxOf(MINIMUM_START, floor * 2)
            else -> level >= maxOf(0.003f, peak * 0.15f) && pitch >= threshold
        }
        val possible = when (pitch) {
            null -> level >= maxOf(MINIMUM_KEEP, floor * 1.6f)
            else -> pitch >= PITCH_POSSIBLE && level >= maxOf(0.002f, peak * 0.12f)
        }
        peak *= 0.98f
        floor += (level - floor) * if (level < floor) 0.2f else 0.05f

        // A click is one slice. Allow consonants between vowels. After a
        // pause, require a fresh run before restarting the silence timer.
        hearsVoice = whisper || strong && when {
            pitch == null -> elapsed - candidate <= 500 || level >= CERTAIN_START
            continuing -> true
            isSpeaking && gap > 2_000 -> elapsed - previous <= 600
            else -> elapsed - candidate <= 300 || elapsed - previous <= 600
        }
        if (strong) {
            previous = candidate
            candidate = elapsed
        }
        // Fainter syllables can extend a sentence for up to three seconds.
        if (possible && gap <= 3_000) lastSound = elapsed
        if (hearsVoice) {
            singleSlice = false
            peak = maxOf(peak, level)
            lastVoice = elapsed
            lastSound = elapsed
            if (!isSpeaking) {
                isSpeaking = true
                singleSlice = pitch == null && elapsed - previous > 500
                return Event.SpeechStarted
            }
        }
        if (isSpeaking && elapsed - lastSound >= trailingSilenceMillis) {
            isSpeaking = false
            if (!singleSlice) return Event.SpeechEnded
        }
        return if (!isSpeaking && elapsed >= noSpeechTimeoutMillis) Event.NoSpeech else Event.None
    }

    companion object {
        const val TRAILING_SILENCE_MILLIS = 1_300L
        const val NO_SPEECH_TIMEOUT_MILLIS = 12_000L
        const val MINIMUM_START = 0.006f
        const val MINIMUM_KEEP = 0.004f
        const val CERTAIN_START = 0.04f

        /** How strongly a slice must repeat at a voice's pitch: to start a turn, go on, and come back after a pause. */
        const val PITCH_START = 0.75f
        const val PITCH_CONTINUE = 0.68f
        const val PITCH_RESUME = 0.8f
        /** Enough for a deliberate send, and to extend a sentence for a moment. */
        const val PITCH_FAINT = 0.6f
        const val PITCH_POSSIBLE = 0.55f
    }
}

/**
 * Follows one turn of the chat after a spoken message was sent, and says
 * when Hermes' answer is complete: the chat is no longer busy and assistant
 * words came after what was sent. The words are what is spoken.
 */
class VoiceTurnWatcher(private val messageCountBeforeSend: Int) {
    private var sawBusy = false

    sealed class Result {
        /** The turn is over; [text] is Hermes' reply (empty when it said nothing). */
        data class Reply(val text: String) : Result()
    }

    fun observe(messages: List<ChatMessage>, busy: Boolean): Result? {
        if (busy) {
            sawBusy = true
            return null
        }
        val reply = replyAfter(messages, messageCountBeforeSend)
        // The chat reports busy a moment after the send; before that, an
        // idle chat with no new answer is the turn not yet started.
        if (!sawBusy && reply.isEmpty()) return null
        return Result.Reply(reply)
    }

    companion object {
        /** The assistant's words after the first [count] rows, in order, as one text. */
        fun replyAfter(messages: List<ChatMessage>, count: Int): String =
            messages.drop(count)
                .filter { it.role == Role.Assistant && it.clarify == null }
                .map { it.text.trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\n\n")
    }
}

/**
 * A reply as it is being written, given out piece by piece. When the bot rewrites words already given, those are
 * not given again, but anything new after them is.
 */
class ReplyPieces {
    private var given = ""

    /** What [reply], the whole text so far, adds to the last one. */
    fun next(reply: String): String {
        if (reply.startsWith(given)) return reply.substring(given.length).also { given = reply }
        val more = afterRewrite(reply)
        if (more.isBlank()) return ""
        given = reply
        return if (more.first().isWhitespace()) more else " $more"
    }

    /** The words after the last sentence that was given before, the same or reworded. Each given one counts once. */
    private fun afterRewrite(reply: String): String {
        val before = SENTENCE.findAll(given).map { it.value }.toList()
        var next = 0
        var end = 0
        for (now in SENTENCE.findAll(reply)) {
            val left = before.subList(next, before.size)
            val at = left.indexOf(now.value).takeIf { it >= 0 } ?: left.indexOfFirst { isReworded(it, now.value) }
            if (at < 0) continue
            next += at + 1
            // The last one given may have been only half written.
            end = now.range.first + if (next == before.size) givenOf(now.value, left[at]) else now.value.length
        }
        return reply.substring(end)
    }

    /** How much of [new] was given as [old]. Reworded while half written, as many words as [old] has. */
    private fun givenOf(new: String, old: String): Int {
        if (new.startsWith(old)) return old.length
        val ends = WORD.findAll(new).map { it.range.last + 1 }.toList()
        val count = WORD.findAll(old).count()
        return if (old.last() in SENTENCE_ENDS || count >= ends.size) new.length else ends[count - 1]
    }

    private fun isReworded(old: String, new: String): Boolean {
        val a = words(old)
        val b = words(new)
        return new.startsWith(old) || (a intersect b).size * 2 > minOf(a.size, b.size)
    }

    private fun words(sentence: String) = WORD.findAll(sentence.lowercase()).map { it.value }.toSet()

    private companion object {
        const val SENTENCE_ENDS = ".!?…。！？"
        val SENTENCE = Regex("""\S[^\n]*?(?:[.!?…]+(?=\s|$)|[。！？]+|(?=\n)|$)""")
        /** Chinese and Japanese put no spaces between words, so each character counts as one. */
        val WORD = Regex("""[぀-ヿ㐀-鿿]|[\p{L}\p{N}&&[^぀-ヿ㐀-鿿]]+""")
    }
}

/**
 * What a voice conversation says about itself, in the app's language (iOS
 * `VoiceConversationSheet.statusTitle`/`statusDetail`). iOS calls every bot Hermes here; these name the bot.
 */
object VoiceStatusCopy {
    fun title(state: VoiceState, microphonePaused: Boolean, interruptAvailable: Boolean, botName: String): String = when {
        interruptAvailable -> named("Hermes is speaking", botName)
        microphonePaused -> tr("Microphone paused")
        else -> when (state) {
            VoiceState.Idle -> tr("Ready to listen")
            VoiceState.Listening -> tr("Listening")
            VoiceState.Transcribing -> tr("Transcribing")
            VoiceState.Thinking -> named("Hermes is thinking", botName)
            VoiceState.Speaking -> named("Hermes is speaking", botName)
            is VoiceState.Failed -> tr("Voice needs attention")
        }
    }

    fun detail(state: VoiceState, microphonePaused: Boolean, interruptAvailable: Boolean, botName: String): String = when {
        interruptAvailable -> tr("Tap Interrupt to speak.")
        microphonePaused -> tr("Tap Listen when you are ready to resume.")
        else -> when (state) {
            VoiceState.Idle -> tr("Tap Listen when you are ready.")
            VoiceState.Listening -> tr("Pause the microphone whenever you need a break.")
            // Hermes itself, not the bot: the server transcribes the recording.
            VoiceState.Transcribing -> tr("Sending your speech to Hermes.")
            VoiceState.Thinking -> trf("%s is working on it. Your conversation also continues in chat.", botName)
            VoiceState.Speaking -> trf("Tap Interrupt to speak over %s.", botName)
            is VoiceState.Failed -> tr(state.detail)
        }
    }

    /**
     * [title] with the bot's name for "Hermes". iOS translates these titles only with "Hermes" written in, so the
     * name goes in after translating. Around it, Portuguese and Korean read as in iOS's sentences that take a name:
     * no article, and 이(가) for 가.
     */
    fun named(title: String, botName: String): String =
        if (botName == "Hermes") tr(title)
        else tr(title).replace("O Hermes", "Hermes").replace("Hermes가", "Hermes이(가)").replace("Hermes", botName)
}
