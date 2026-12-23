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
 * Decides, from the microphone level, when a person began and finished
 * speaking. As iOS' `VoiceSpeechDetector`, it learns the room's noise floor
 * and keeps hysteresis between starting and continuing: speech starts when
 * two slices in a row rise [START_RATIO] above the floor (and over
 * [MINIMUM_START]), or one is plainly loud, and ends once the level has
 * stayed under the lower continuation level for [trailingSilenceMillis].
 * iOS' levels are peaks; [PcmRecorder]'s are RMS, several times lower for
 * the same voice, so the thresholds here are lower too. Feed it one level
 * per slice of audio.
 */
class SpeechDetector(
    private val trailingSilenceMillis: Long = TRAILING_SILENCE_MILLIS,
    private val noSpeechTimeoutMillis: Long = NO_SPEECH_TIMEOUT_MILLIS,
) {
    enum class Event { None, SpeechStarted, SpeechEnded, NoSpeech }

    private var floor = INITIAL_FLOOR
    private var speaking = false
    private var candidate = false
    private var silentFor = 0L
    private var waited = 0L
    private var spokeMillis = 0L

    /** The run of slices, while speaking, whose level has held steady. */
    private var steadyFor = 0L
    private var steadyLow = 0f
    private var steadyHigh = 0f

    val isSpeaking: Boolean get() = speaking

    /** [level] is 0…1 (RMS level of the slice) and [millis] its length. */
    fun feed(level: Float, millis: Long): Event {
        if (!speaking) {
            waited += millis
            val start = maxOf(MINIMUM_START, floor * START_RATIO)
            if (level >= start) {
                if (candidate || level >= maxOf(CERTAIN_START, start)) {
                    speaking = true
                    candidate = false
                    silentFor = 0
                    spokeMillis = 0
                    steadyFor = 0
                    steadyLow = level
                    steadyHigh = level
                    return Event.SpeechStarted
                }
                candidate = true
            } else {
                candidate = false
                floor += (level - floor) * if (level < floor) FLOOR_FALL else FLOOR_RISE
            }
            return if (waited >= noSpeechTimeoutMillis) Event.NoSpeech else Event.None
        }
        spokeMillis += millis
        followRoomWhileSpeaking(level, millis)
        if (level >= maxOf(MINIMUM_KEEP, floor * KEEP_RATIO)) {
            silentFor = 0
            return Event.None
        }
        silentFor += millis
        if (silentFor >= trailingSilenceMillis && spokeMillis - silentFor >= MINIMUM_SPEECH_MILLIS) {
            speaking = false
            return Event.SpeechEnded
        }
        if (silentFor >= trailingSilenceMillis) {
            // A click or a cough, not a turn: back to waiting.
            speaking = false
            silentFor = 0
        }
        return Event.None
    }

    /**
     * A voice dips between words; a fan or traffic holds. A level that holds
     * for [STEADY_ROOM_MILLIS] is the room, so it can't keep a turn open
     * (iOS `activeRunHeldSteady`).
     */
    private fun followRoomWhileSpeaking(level: Float, millis: Long) {
        if (level < floor) floor += (level - floor) * FLOOR_FALL
        val low = minOf(steadyLow, level)
        val high = maxOf(steadyHigh, level)
        if (high - low < maxOf(STEADY_ROOM_RANGE, high / 3)) {
            steadyLow = low
            steadyHigh = high
            steadyFor += millis
            if (steadyFor >= STEADY_ROOM_MILLIS) floor = maxOf(floor, low)
        } else {
            steadyLow = level
            steadyHigh = level
            steadyFor = 0
        }
    }

    companion object {
        const val TRAILING_SILENCE_MILLIS = 1_300L
        const val NO_SPEECH_TIMEOUT_MILLIS = 12_000L
        const val MINIMUM_SPEECH_MILLIS = 250L
        const val MINIMUM_START = 0.006f
        const val MINIMUM_KEEP = 0.004f

        /** Loud enough to be speech on its own; a click's RMS stays under it. */
        const val CERTAIN_START = 0.04f
        const val START_RATIO = 2f
        const val KEEP_RATIO = 1.6f
        const val INITIAL_FLOOR = 0.006f
        const val FLOOR_FALL = 0.2f
        const val FLOOR_RISE = 0.05f
        const val STEADY_ROOM_MILLIS = 1_500L
        const val STEADY_ROOM_RANGE = 0.002f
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
