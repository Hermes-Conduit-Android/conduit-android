package app.conduit.android.assistant

import androidx.compose.runtime.*
import app.conduit.android.voice.ReplySpeaker

internal interface AssistantReplySpeaker {
    /** [onStart] runs when sound begins, [onEnd] once the reply is over. */
    fun speak(text: String, useHermes: Boolean, rate: Float, onStart: () -> Unit, onEnd: (ReplySpeaker.Outcome) -> Unit)
    fun pause()
    fun resume()
    fun stop()
    fun shutdown()
    fun handoff(adopt: (ReplySpeaker) -> Boolean): Boolean = false
}

internal fun ReplySpeaker.forAssistant() = object : AssistantReplySpeaker {
    private val speaker = this@forAssistant
    override fun speak(text: String, useHermes: Boolean, rate: Float, onStart: () -> Unit, onEnd: (ReplySpeaker.Outcome) -> Unit) =
        speaker.speak(text = text, useHermes = useHermes, rate = rate, onStart = onStart, onEnd = onEnd)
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

    private class Reply(val text: String, val messageId: String?) { var hasSound = false }

    private var reply: Reply? = null
    /** Set once Read Aloud has taken the speaker over: it is no longer the overlay's to stop. */
    private var detached = false

    var state by mutableStateOf(State.None); private set
    val isHeld: Boolean get() = state != State.None

    /** The voice loop's cue that the held reply is over. */
    var onEnd: ((ReplySpeaker.Outcome) -> Unit)? = null
    /** Told after each change of [state]. */
    var onChange: () -> Unit = {}

    fun speak(text: String, useHermes: Boolean, rate: Float, messageId: String? = null) {
        if (detached) return
        val current = Reply(text, messageId)
        reply = current; state = State.Preparing
        speaker.speak(text, useHermes, rate, onStart = { started(current) }, onEnd = { ended(current, it) })
        // Once the speaker has it, as whoever hears this may pause it at once.
        onChange()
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
        clear()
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
    fun stop() { if (isHeld && !detached) speaker.stop() }
    fun shutdown() { if (!detached) speaker.shutdown() }

    /** Hands the held reply to [adopt], playing or paused, without interrupting it. */
    fun handoff(adopt: (messageId: String?, text: String, speaker: ReplySpeaker) -> Boolean): Boolean {
        val current = reply ?: return false
        // First, as the new owner ends the old one, and that is now the same reply.
        detached = true
        if (!speaker.handoff { adopt(current.messageId, current.text, it) }) { detached = false; return false }
        clear()
        onChange()
        return true
    }

    private fun change(next: State) { state = next; onChange() }
    private fun clear() { reply = null; state = State.None }
}
