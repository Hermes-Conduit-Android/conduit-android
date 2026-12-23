package app.conduit.android.voice

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** A live call without audio or a provider: a test sets what it is doing. */
internal class FakeVoiceCall(
    /** What the call would tell its provider of an earlier one. */
    val earlier: suspend () -> String = { "" },
) : VoiceCall {
    override var state: VoiceState by mutableStateOf(VoiceState.Idle)
    override var isMicrophonePaused by mutableStateOf(false)
    override var isOutputMuted by mutableStateOf(false)
    override var isActive by mutableStateOf(false)
    override val level = 0f
    override var lastHeard by mutableStateOf("")
    override var lastReply by mutableStateOf("")
    override val interruptAvailable = false
    override val transcript = CallTranscript()
    var released = false

    override fun start() { isActive = true; state = VoiceState.Listening }
    override fun listen() { isMicrophonePaused = false }
    override fun interrupt() = Unit
    override fun pauseMicrophone() { isMicrophonePaused = true }
    override fun muteOutput(muted: Boolean) { isOutputMuted = muted }
    override fun close() { isActive = false; transcript.settle() }
    override fun release() { released = true }
}
