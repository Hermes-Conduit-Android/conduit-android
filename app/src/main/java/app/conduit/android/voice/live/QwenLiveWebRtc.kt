package app.conduit.android.voice.live

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import livekit.org.webrtc.AudioSource
import livekit.org.webrtc.AudioTrack
import livekit.org.webrtc.DataChannel
import livekit.org.webrtc.IceCandidate
import livekit.org.webrtc.MediaConstraints
import livekit.org.webrtc.MediaStream
import livekit.org.webrtc.MediaStreamTrack
import livekit.org.webrtc.PeerConnection
import livekit.org.webrtc.PeerConnectionFactory
import livekit.org.webrtc.RtpReceiver
import livekit.org.webrtc.RtpTransceiver
import livekit.org.webrtc.SdpObserver
import livekit.org.webrtc.SessionDescription
import livekit.org.webrtc.audio.JavaAudioDeviceModule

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
 * [QwenLivePeer] over WebRTC, reusing the audio/device plumbing of [WebRtcGptLivePeer]. Everything touching
 * WebRTC runs on one thread of its own, so closing never races setup.
 */
class WebRtcQwenLivePeer(
    context: Context,
    private val listener: QwenLivePeer.Listener,
    /** Null in a call from Hermes, whose audio Android's call system routes. */
    private val route: GptLiveAudioRoute?,
) : QwenLivePeer {
    private val context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { Thread(it, "conduit-qwen-live") }
    private val webRtc = executor.asCoroutineDispatcher()

    private var factory: PeerConnectionFactory? = null
    private var connection: PeerConnection? = null
    private var transceiver: RtpTransceiver? = null
    private var microphoneSource: AudioSource? = null
    private var microphone: AudioTrack? = null
    /** Read from the session thread by [send]. */
    @Volatile private var channel: DataChannel? = null
    @Volatile private var eventChannel: DataChannel? = null

    @Volatile private var microphoneEnabled = true
    @Volatile private var speakerEnabled = true
    @Volatile private var microphoneAttached = false
    @Volatile private var closed = false
    private var interrupted = false

    private val input = LevelMeter()
    private val output = LevelMeter()
    override val inputLevel: Float get() = if (microphoneEnabled && microphoneAttached) input.level else 0f
    override val outputLevel: Float get() = if (speakerEnabled) output.level else 0f

    override suspend fun makeOffer(): String {
        route?.start()
        return withContext(webRtc) {
            if (closed) throw QwenLivePeerException()
            connect()
            try {
                val offer = describe { live().createOffer(it, MediaConstraints()) } ?: throw QwenLivePeerException()
                describe { live().setLocalDescription(it, offer) }
            } catch (e: SdpException) {
                Log.w(TAG, "Qwen Live's offer failed")
                throw QwenLivePeerException()
            }
            withTimeoutOrNull(ICE_GATHERING_TIMEOUT_MS) {
                while (live().iceGatheringState() != PeerConnection.IceGatheringState.COMPLETE) delay(50)
            }
            live().localDescription?.description?.takeIf { it.isNotEmpty() } ?: throw QwenLivePeerException()
        }
    }

    private fun live(): PeerConnection = connection?.takeIf { !closed } ?: throw QwenLivePeerException()

    private fun connect() {
        WebRtcRuntime.initialize(context)
        val device = JavaAudioDeviceModule.builder(context)
            .setSamplesReadyCallback { input.feed(it.data) }
            .setPlaybackSamplesReadyCallback { output.feed(it.data) }
            .setAudioRecordErrorCallback(MicrophoneErrors())
            .createAudioDeviceModule()
        val factory = PeerConnectionFactory.builder().setAudioDeviceModule(device).createPeerConnectionFactory()
            .also { factory = it }
        device.release()
        // Alibaba's answer carries its own address: no STUN or TURN server is needed.
        val configuration = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }
        val peer = factory.createPeerConnection(configuration, ConnectionObserver()) ?: throw QwenLivePeerException()
        connection = peer
        val audio = peer.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV),
        ) ?: throw QwenLivePeerException()
        transceiver = audio
        preferOpus(factory, audio)
        // The microphone track is attached only after session.updated.
        val events = peer.createDataChannel(EVENT_CHANNEL, DataChannel.Init()) ?: throw QwenLivePeerException()
        channel = events
        bindChannel(events)
    }

    private fun preferOpus(factory: PeerConnectionFactory, audio: RtpTransceiver) {
        val opus = factory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO).codecs
            .filter { it.name.equals("opus", ignoreCase = true) }
            .map { codec ->
                codec.parameters = HashMap(codec.parameters ?: emptyMap()).apply {
                    put("maxplaybackrate", "16000")
                    put("minptime", "10")
                    put("useinbandfec", "1")
                }
                codec
            }
        if (opus.isNotEmpty()) audio.setCodecPreferences(opus)
        runCatching {
            val sender = audio.sender
            val parameters = sender.parameters
            parameters.encodings.forEach { it.maxBitrateBps = UPLINK_MAX_BITRATE_BPS }
            sender.setParameters(parameters)
        }
    }

    override suspend fun acceptAnswer(sdp: String) = withContext(webRtc) {
        val peer = connection
        if (closed || peer == null) throw QwenLivePeerException()
        try {
            describe {
                peer.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, normalizeSdp(sdp)))
            }
        } catch (e: SdpException) {
            Log.w(TAG, "Qwen Live's answer was rejected")
            throw QwenLivePeerException()
        }
        applySpeaker()
    }

    override fun attachMicrophone() {
        onWebRtc {
            if (microphoneAttached) return@onWebRtc
            val factory = factory ?: return@onWebRtc
            val sender = transceiver?.sender ?: return@onWebRtc
            try {
                val processing = MediaConstraints().apply {
                    listOf("googEchoCancellation", "googAutoGainControl", "googNoiseSuppression").forEach {
                        optional.add(MediaConstraints.KeyValuePair(it, "true"))
                    }
                }
                val source = factory.createAudioSource(processing).also { microphoneSource = it }
                val track = factory.createAudioTrack("conduit-qwen-microphone", source).also { microphone = it }
                track.setEnabled(microphoneEnabled)
                if (!sender.setTrack(track, true)) {
                    track.dispose()
                    source.dispose()
                    microphone = null
                    microphoneSource = null
                    report { onMicrophoneFailed() }
                    return@onWebRtc
                }
                microphoneAttached = true
                applySpeaker()
            } catch (_: Exception) {
                Log.w(TAG, "The Qwen Live microphone couldn't start")
                report { onMicrophoneFailed() }
            }
        }
    }

    /** Runs [block] on the WebRTC thread unless the peer is closed or its executor has shut down. */
    private fun onWebRtc(block: () -> Unit) {
        if (closed) return
        try {
            executor.execute { if (!closed) block() }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // Closed while scheduling.
        }
    }

    override fun send(text: String): Boolean {
        if (closed) return false
        val open = eventChannel?.takeIf { it.state() == DataChannel.State.OPEN }
            ?: channel?.takeIf { it.state() == DataChannel.State.OPEN }
            ?: return false
        return open.send(DataChannel.Buffer(ByteBuffer.wrap(text.toByteArray()), false))
    }

    override fun setMicrophoneEnabled(enabled: Boolean) {
        microphoneEnabled = enabled
        onWebRtc { microphone?.setEnabled(microphoneEnabled) }
    }

    override fun setSpeakerEnabled(enabled: Boolean) {
        speakerEnabled = enabled
        onWebRtc { applySpeaker() }
    }

    private fun applySpeaker() {
        connection?.receivers?.forEach { (it.track() as? AudioTrack)?.setEnabled(speakerEnabled) }
    }

    override fun close() {
        if (closed) return
        closed = true
        executor.execute {
            listOfNotNull(eventChannel, channel).distinct().forEach { dataChannel ->
                dataChannel.unregisterObserver()
                runCatching { dataChannel.close() }
                dataChannel.dispose()
            }
            connection?.dispose()
            microphone?.dispose()
            microphoneSource?.dispose()
            factory?.dispose()
            eventChannel = null
            channel = null
            connection = null
            transceiver = null
            microphone = null
            microphoneSource = null
            factory = null
        }
        executor.shutdown()
        route?.stop()
    }

    private fun bindChannel(dataChannel: DataChannel) {
        dataChannel.registerObserver(ChannelObserver(dataChannel))
        if (eventChannel == null) eventChannel = dataChannel
    }

    private fun report(event: QwenLivePeer.Listener.() -> Unit) {
        main.post { if (!closed) listener.event() }
    }

    private inner class MicrophoneErrors : JavaAudioDeviceModule.AudioRecordErrorCallback {
        override fun onWebRtcAudioRecordInitError(message: String?) = failed()
        override fun onWebRtcAudioRecordStartError(code: JavaAudioDeviceModule.AudioRecordStartErrorCode?, message: String?) = failed()
        override fun onWebRtcAudioRecordError(message: String?) = failed()

        private fun failed() {
            Log.w(TAG, "The Qwen Live microphone failed")
            report { onMicrophoneFailed() }
        }
    }

    private inner class ConnectionObserver : PeerConnection.Observer {
        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            when (state) {
                PeerConnection.PeerConnectionState.CONNECTED -> report {
                    if (interrupted) { interrupted = false; onInterrupted(false) }
                }
                PeerConnection.PeerConnectionState.DISCONNECTED -> report {
                    if (!interrupted) { interrupted = true; onInterrupted(true) }
                }
                PeerConnection.PeerConnectionState.FAILED, PeerConnection.PeerConnectionState.CLOSED -> report { onDisconnected() }
                else -> Unit
            }
        }

        override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) = Unit
        override fun onIceCandidate(candidate: IceCandidate?) = Unit
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
        override fun onAddStream(stream: MediaStream?) = Unit
        override fun onRemoveStream(stream: MediaStream?) = Unit
        override fun onDataChannel(dataChannel: DataChannel?) {
            dataChannel?.let(::bindChannel)
        }
        override fun onRenegotiationNeeded() = Unit
        override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {
            onWebRtc { applySpeaker() }
        }
    }

    private inner class ChannelObserver(private val events: DataChannel) : DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) = Unit

        override fun onStateChange() {
            when (events.state()) {
                DataChannel.State.OPEN -> eventChannel = events
                DataChannel.State.CLOSED -> report { onDisconnected() }
                else -> Unit
            }
        }

        override fun onMessage(buffer: DataChannel.Buffer) {
            if (buffer.binary) return
            eventChannel = events
            // The buffer is only valid during this call.
            val text = Charsets.UTF_8.decode(buffer.data).toString()
            report { onMessage(text) }
        }
    }

    private class QwenLivePeerException : Exception()
    private class SdpException : Exception()

    /** Runs one SDP step and waits for it: the description it made, or null for a step that only sets one. */
    private suspend fun describe(step: (SdpObserver) -> Unit): SessionDescription? = suspendCancellableCoroutine { waiting ->
        step(object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription?) = waiting.resume(description)
            override fun onSetSuccess() = waiting.resume(null)
            override fun onCreateFailure(error: String?) = waiting.resumeWithException(SdpException())
            override fun onSetFailure(error: String?) = waiting.resumeWithException(SdpException())
        })
    }

    private companion object {
        const val TAG = "ConduitQwenLive"
        const val ICE_GATHERING_TIMEOUT_MS = 3_000L
        const val EVENT_CHANNEL = "oai-events"
        const val UPLINK_MAX_BITRATE_BPS = 32_000

        fun normalizeSdp(sdp: String): String {
            val lines = sdp.trim().replace("\r\n", "\n").replace('\r', '\n').replace("\n", "\r\n")
            return if (lines.endsWith("\r\n")) lines else "$lines\r\n"
        }
    }
}

/** WebRTC allows one initialization per process, shared by GPT-Live and Qwen Live. */
internal object WebRtcRuntime {
    private var initialized = false

    @Synchronized
    fun initialize(context: Context) {
        if (initialized) return
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions(),
        )
        initialized = true
    }
}
