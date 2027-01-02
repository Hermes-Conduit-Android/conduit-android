package app.conduit.android.assistant

import androidx.compose.runtime.*
import app.conduit.android.voice.ReplySpeaker
import app.conduit.android.voice.VoiceSpeechOutput

internal interface AssistantReplySpeaker {
    /** Speaks the words it is given until told to finish. [onStart] runs when sound begins, [onEnd] once all is said. */
    fun begin(useHermes: Boolean, rate: Float, onStart: () -> Unit, onEnd: (ReplySpeaker.Outcome) -> Unit): Words
    fun drainedPosition(previous: Long?): Long? = null
    fun pause()
    fun resume()
    fun stop()
    fun shutdown()
    fun handoff(adopt: (ReplySpeaker) -> Boolean): Boolean = false

    interface Words {
        fun append(text: String)
        fun finish()
    }
}

internal fun ReplySpeaker.forAssistant() = object : AssistantReplySpeaker {
    private val speaker = this@forAssistant
    override fun begin(useHermes: Boolean, rate: Float, onStart: () -> Unit, onEnd: (ReplySpeaker.Outcome) -> Unit): AssistantReplySpeaker.Words {
        val stream = speaker.beginStream(if (useHermes) VoiceSpeechOutput.Hermes else VoiceSpeechOutput.OnDevice, rate, onStart, onEnd)
        return object : AssistantReplySpeaker.Words {
            override fun append(text: String) = stream.append(text)
            override fun finish() = stream.finish()
        }
    }
    override fun drainedPosition(previous: Long?) = speaker.drainedPosition(previous)
    override fun pause() = speaker.pause()
    override fun resume() = speaker.resume()
    override fun stop() = speaker.stop()
    override fun shutdown() = speaker.shutdown()
    override fun handoff(adopt: (ReplySpeaker) -> Boolean) = adopt(speaker)
}

/**
 * The reply being read aloud in the overlay. Voice and keyboard modes share it, so switching
 * between them never cuts a reply off. It is held, playing or paused, until it finishes, new
 * words are sent, or the overlay closes.
 */
internal class AssistantSpeech(private var speaker: AssistantReplySpeaker) {
    /** Preparing until the first sound, which a Hermes voice can take seconds to send. */
    enum class State { None, Preparing, Playing, Paused }

    enum class Result { Heard, Stopped, Failed, Silent }
    var result: Result? = null; private set

    /** Only the bubble waits out sentence breaks. Playback and the voice loop stay in Playing. */
    private var drainedAt: Long? = null
    private var drySince = 0L
    fun isDry(now: Long): Boolean {
        val position = speaker.drainedPosition(drainedAt)
        if (position != drainedAt) { drainedAt = position; drySince = now }
        return position != null && now - drySince >= 1_000
    }

    /** One reply, which may still be being written. Once it is stopped, fails or is replaced, more words do nothing. */
    inner class Reply internal constructor(
        internal var text: String, internal val messageId: String?, private val useHermes: Boolean = false, private val rate: Float = 1f,
        internal var isWhole: Boolean = true,
    ) {
        internal var hasSound = false
        internal var stopped = false

        internal fun result(outcome: ReplySpeaker.Outcome) = when {
            stopped -> Result.Stopped
            outcome != ReplySpeaker.Outcome.Finished || !isWhole && words != null -> Result.Failed
            hasSound -> Result.Heard
            else -> Result.Silent
        }

        /** Takes more words until told to finish. */
        private var words: AssistantReplySpeaker.Words? = null
        /** Written since [words] was told to finish. */
        internal var later = ""; private set
        val isHeld: Boolean get() = reply === this && this@AssistantSpeech.isHeld

        fun append(more: String) {
            if (reply !== this) return
            text += more
            val open = words
            if (open != null) return open.append(more)
            later += more
            if (!isHeld) { readOn(); onChange() }
        }

        /** Nothing more is written for now: the loop hears that it is over once the words so far are read. */
        fun pauseWriting() { val open = words; words = null; open?.finish() }

        fun finish() {
            isWhole = true
            pauseWriting()
            if (reply === this && !isHeld) reply = null
        }

        /** Reads what is new, paused if the words before it ended paused. */
        internal fun readOn(first: String = later) {
            val paused = state == State.Paused
            hasSound = false; later = ""; result = null; drainedAt = null
            if (state == State.None) onBegin?.invoke()
            if (!paused) state = State.Preparing
            words = speaker.begin(useHermes, rate, onStart = { started(this) }, onEnd = { ended(this, it) }).also { it.append(first) }
            if (isWhole) pauseWriting()
            if (paused) speaker.pause()
        }
    }

    private var reply: Reply? = null
    /** Set once Read Aloud has taken the speaker over: it is no longer the overlay's to stop. */
    private var detached = false

    var state by mutableStateOf(State.None); private set
    val isHeld: Boolean get() = state != State.None

    /** The voice loop's cue that a reply is about to sound. */
    var onBegin: (() -> Unit)? = null
    /** The voice loop's cue that the held reply is over, or read as far as it is written. */
    var onEnd: ((ReplySpeaker.Outcome) -> Unit)? = null
    /** Told after each change of [state]. */
    var onChange: () -> Unit = {}

    /** Reads [text]; unless it [isWhole], the returned reply takes the rest as it is written. */
    fun speak(text: String, useHermes: Boolean, rate: Float, messageId: String? = null, isWhole: Boolean = true): Reply {
        val next = Reply(text, messageId, useHermes, rate, isWhole)
        if (detached) return next
        reply = next; state = State.None
        next.readOn(text)
        // Once the speaker has it, as whoever hears this may pause it at once.
        onChange()
        return next
    }

    /** Takes over a reply [incoming] is already reading, playing or paused, without interrupting it. */
    fun adopt(messageId: String?, text: String, incoming: ReplySpeaker): Boolean {
        val current = Reply(text, messageId)
        current.hasSound = incoming.transferCallbacks({ started(current) }, { ended(current, it) }) ?: return false
        speaker.shutdown()
        speaker = incoming.forAssistant(); reply = current
        change(if (incoming.isPaused) State.Paused else if (current.hasSound) State.Playing else State.Preparing)
        return true
    }

    private fun started(current: Reply) {
        current.hasSound = true
        if (reply === current && state == State.Preparing) change(State.Playing)
    }

    private fun ended(current: Reply, outcome: ReplySpeaker.Outcome) {
        if (reply !== current) return
        if (outcome == ReplySpeaker.Outcome.Finished && current.later.isNotEmpty()) { current.readOn(); return onChange() }
        result = current.result(outcome)
        state = State.None
        if (outcome != ReplySpeaker.Outcome.Finished || current.isWhole) reply = null
        onEnd?.invoke(outcome)
        onChange()
    }

    fun pause() { if (isHeld && state != State.Paused) { speaker.pause(); change(State.Paused) } }
    fun resume() {
        if (state != State.Paused) return
        val current = reply
        speaker.resume()
        // The phone's voice can fail at once, and then there is no reply left.
        if (current != null && reply === current) change(if (current.hasSound) State.Playing else State.Preparing)
    }
    fun togglePause() = if (state == State.Paused) resume() else pause()
    fun stop() {
        if (!isHeld || detached) return
        reply?.stopped = true
        speaker.stop()
    }
    fun shutdown() { if (!detached) speaker.shutdown() }

    /** Hands the held reply to [adopt], playing or paused, without interrupting it. */
    fun handoff(adopt: (messageId: String?, text: String, speaker: ReplySpeaker) -> Boolean): Boolean {
        val current = reply?.takeIf { it.isHeld } ?: return false
        // First, as the new owner ends the old one, and that is now the same reply.
        detached = true
        val taken = speaker.handoff {
            it.isPart = !current.isWhole
            // Written after the words being read were told to finish, as at an approval card.
            adopt(current.messageId, current.text, it).also { ok -> if (ok) it.readAfterwards(current.later) }
        }
        if (!taken) { detached = false; return false }
        reply = null; state = State.None
        onChange()
        return true
    }

    private fun change(next: State) { drainedAt = null; state = next; onChange() }
}
