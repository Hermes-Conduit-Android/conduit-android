package app.conduit.android.voice.live

import android.content.Context
import livekit.org.webrtc.MediaStreamTrack
import livekit.org.webrtc.PeerConnectionFactory
import livekit.org.webrtc.RtpTransceiver

/** The host's SDP proxy couldn't hand back an answer. [reason] is a short, safe category only. */
class QwenSdpException(val reason: String) : Exception(reason)

/**
 * The WebRTC transport of one Qwen Live connection, behind a seam so the session is testable without WebRTC.
 * Audio is a sendrecv RTP track and model events arrive on the `oai-events` DataChannel (or a server-created
 * one). The microphone track is attached only after `session.updated` ([attachMicrophone]).
 */
interface QwenLivePeer {
    interface Listener {
        /** One text event from a data channel. */
        fun onMessage(text: String)

        /** ICE lost the path for now (true), or found it again (false). */
        fun onInterrupted(interrupted: Boolean)

        /** The connection failed or closed. */
        fun onDisconnected()

        /** The microphone couldn't be opened, or stopped. */
        fun onMicrophoneFailed()
    }

    /** 0..1, how loud the microphone and the model are right now. */
    val inputLevel: Float
    val outputLevel: Float

    /** Opens the peer, data channel and sendrecv audio transceiver without a microphone track, and returns the offer. */
    suspend fun makeOffer(): String
    suspend fun acceptAnswer(sdp: String)
    /** Attaches the microphone track after `session.updated`; safe to call once. */
    fun attachMicrophone()
    fun send(text: String): Boolean
    fun setMicrophoneEnabled(enabled: Boolean)
    fun setSpeakerEnabled(enabled: Boolean)
    fun close()
}

/**
 * [QwenLivePeer] over WebRTC, using the shared [WebRtcAudioPeer] plumbing. Its audio transceiver is Opus-only
 * with DTX requested and a 32 kbps uplink cap, and the microphone attaches only after `session.updated`.
 */
class WebRtcQwenLivePeer(
    context: Context,
    listener: QwenLivePeer.Listener,
    route: GptLiveAudioRoute?,
) : QwenLivePeer {
    private val core = WebRtcAudioPeer(
        context = context,
        listener = object : WebRtcAudioPeer.Listener {
            override fun onConnected() = Unit
            override fun onInterrupted(interrupted: Boolean) = listener.onInterrupted(interrupted)
            override fun onDisconnected() = listener.onDisconnected()
            override fun onMicrophoneFailed() = listener.onMicrophoneFailed()
            override fun onMessage(text: String) = listener.onMessage(text)
        },
        route = route,
        options = WebRtcAudioPeer.Options(
            threadName = "conduit-qwen-live",
            tag = TAG,
            channelName = EVENT_CHANNEL,
            trackId = "conduit-qwen-microphone",
            lateMicrophone = true,
            serverChannels = true,
            normalizeAnswer = true,
            configureTransceiver = { factory, audio -> preferOpus(factory, audio) },
            afterNegotiation = { audio -> capUplink(audio) },
            offerFailed = { QwenLivePeerException() },
            answerRejected = { QwenLivePeerException() },
        ),
    )

    override val inputLevel: Float get() = core.inputLevel
    override val outputLevel: Float get() = core.outputLevel

    override suspend fun makeOffer(): String = core.makeOffer()
    override suspend fun acceptAnswer(sdp: String) = core.acceptAnswer(sdp)
    override fun attachMicrophone() = core.attachMicrophone()
    override fun send(text: String): Boolean = core.send(text)
    override fun setMicrophoneEnabled(enabled: Boolean) = core.setMicrophoneEnabled(enabled)
    override fun setSpeakerEnabled(enabled: Boolean) = core.setSpeakerEnabled(enabled)
    override fun close() = core.close()

    private fun preferOpus(factory: PeerConnectionFactory, audio: RtpTransceiver) {
        val opus = factory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO).codecs
            .filter { it.name.equals("opus", ignoreCase = true) }
            .map { codec ->
                codec.parameters = HashMap(codec.parameters ?: emptyMap()).apply {
                    put("maxplaybackrate", "16000")
                    put("minptime", "10")
                    put("useinbandfec", "1")
                    put("usedtx", "1")
                }
                codec
            }
        if (opus.isNotEmpty()) audio.setCodecPreferences(opus)
    }

    /** Sets the uplink Opus cap once the answer has created the sender's encodings, logging only safe outcomes. */
    private fun capUplink(audio: RtpTransceiver) {
        val applied = runCatching {
            val sender = audio.sender
            val parameters = sender.parameters
            parameters.encodings.forEach { it.maxBitrateBps = UPLINK_MAX_BITRATE_BPS }
            sender.setParameters(parameters)
        }.getOrDefault(false)
        if (!applied) LiveVoiceLog.event("qwen", "uplink cap not applied")
    }

    private class QwenLivePeerException : Exception()

    private companion object {
        const val TAG = "ConduitQwenLive"
        const val EVENT_CHANNEL = "oai-events"
        const val UPLINK_MAX_BITRATE_BPS = 32_000
    }
}
