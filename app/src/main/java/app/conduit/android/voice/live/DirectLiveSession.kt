package app.conduit.android.voice.live

import kotlinx.serialization.json.JsonObject

/**
 * What the shared live-voice controller needs from a session. Gemini and Grok
 * use [GeminiLiveSession] over WebSockets; Qwen uses [QwenLiveSession], which
 * prefers WebRTC and falls back to the WebSocket session.
 */
interface DirectLiveSession {
    val isOpen: Boolean

    /** True while WebRTC owns the call's microphone and speaker instead of [LiveMicrophone] and [LiveSpeaker]. */
    val usesWebRtcAudio: Boolean get() = false
    val inputLevel: Float get() = 0f
    val outputLevel: Float get() = 0f

    fun start()
    fun send(message: JsonObject)
    fun sendAudio(pcm16: ByteArray)
    fun sendPhoto(jpeg: ByteArray): Boolean
    fun setMicrophoneEnabled(enabled: Boolean) = Unit
    fun setSpeakerEnabled(enabled: Boolean) = Unit
    fun stop()
}
