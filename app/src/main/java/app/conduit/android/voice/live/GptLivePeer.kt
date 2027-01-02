package app.conduit.android.voice.live

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import app.conduit.android.data.tr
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

/**
 * The transport of one GPT-Live session (iOS `GPTLivePeer`), a seam that keeps the session and its controller
 * testable without WebRTC or audio hardware. Called on the main thread, which is also where [Listener] is called.
 */
interface GptLivePeer {
    interface Listener {
        fun onConnected()

        /** ICE lost the path for now (true), or found it again (false). */
        fun onInterrupted(interrupted: Boolean)

        /** The connection failed or closed. */
        fun onDisconnected()

        /** The microphone couldn't be opened, or stopped. */
        fun onMicrophoneFailed()

        /** One text message from the data channel. */
        fun onMessage(text: String)
    }

    /** 0..1, how loud the microphone and the model are right now. */
    val inputLevel: Float
    val outputLevel: Float

    /** Opens the microphone and the data channel, and returns the SDP offer with its ICE candidates in it. */
    suspend fun makeOffer(): String
    suspend fun acceptAnswer(sdp: String)

    /** False when the data channel isn't open or refused the message. */
    fun send(text: String): Boolean

    /** Muting disables a track: GPT-Live has no event for it. Both can be set before the call connects. */
    fun setMicrophoneEnabled(enabled: Boolean)
    fun setSpeakerEnabled(enabled: Boolean)
    fun close()
}

/**
 * [GptLivePeer] over WebRTC: the microphone and the model's voice are audio tracks, which WebRTC records, plays and
 * echo-cancels itself. The WebRTC plumbing is shared with Qwen Live in [WebRtcAudioPeer].
 */
class WebRtcGptLivePeer(
    context: Context,
    listener: GptLivePeer.Listener,
    route: GptLiveAudioRoute?,
) : GptLivePeer {
    private val core = WebRtcAudioPeer(
        context = context,
        listener = object : WebRtcAudioPeer.Listener {
            override fun onConnected() = listener.onConnected()
            override fun onInterrupted(interrupted: Boolean) = listener.onInterrupted(interrupted)
            override fun onDisconnected() = listener.onDisconnected()
            override fun onMicrophoneFailed() = listener.onMicrophoneFailed()
            override fun onMessage(text: String) = listener.onMessage(text)
        },
        route = route,
        options = WebRtcAudioPeer.Options(
            threadName = "conduit-gpt-live",
            tag = TAG,
            channelName = GptLiveProtocol.DATA_CHANNEL,
            trackId = "conduit-microphone",
            offerFailed = { GptLiveException(tr("Couldn't prepare the GPT-Live call.")) },
            answerRejected = { GptLiveException(tr("GPT-Live's call answer couldn't be used.")) },
        ),
    )

    override val inputLevel: Float get() = core.inputLevel
    override val outputLevel: Float get() = core.outputLevel

    override suspend fun makeOffer(): String = core.makeOffer()
    override suspend fun acceptAnswer(sdp: String) = core.acceptAnswer(sdp)
    override fun send(text: String): Boolean = core.send(text)
    override fun setMicrophoneEnabled(enabled: Boolean) = core.setMicrophoneEnabled(enabled)
    override fun setSpeakerEnabled(enabled: Boolean) = core.setSpeakerEnabled(enabled)
    override fun close() = core.close()

    private companion object {
        const val TAG = "ConduitGptLive"
    }
}

/**
 * Shared WebRTC plumbing for one live call ([WebRtcGptLivePeer] and [WebRtcQwenLivePeer]): one audio
 * sendrecv track and one event data channel, with device routing and level meters. Everything that touches
 * WebRTC runs on one thread of its own, so closing never races the setup.
 */
internal class WebRtcAudioPeer(
    context: Context,
    private val listener: Listener,
    /** Null in a call from Hermes, whose audio Android's call system routes. */
    private val route: GptLiveAudioRoute?,
    private val options: Options,
) {
    interface Listener {
        fun onConnected()
        fun onInterrupted(interrupted: Boolean)
        fun onDisconnected()
        fun onMicrophoneFailed()
        fun onMessage(text: String)
    }

    class Options(
        val threadName: String,
        val tag: String,
        val channelName: String,
        val trackId: String,
        /** Qwen attaches the microphone only after `session.updated`; GPT-Live attaches it at once. */
        val lateMicrophone: Boolean = false,
        /** Qwen accepts a server-created event channel; GPT-Live only uses its own. */
        val serverChannels: Boolean = false,
        /** Qwen normalizes Alibaba's answer line endings before WebRTC sees it. */
        val normalizeAnswer: Boolean = false,
        /** Runs once the audio transceiver exists, before the offer. */
        val configureTransceiver: ((PeerConnectionFactory, RtpTransceiver) -> Unit)? = null,
        /** Runs after the answer is applied. */
        val afterNegotiation: ((RtpTransceiver) -> Unit)? = null,
        val offerFailed: () -> Exception,
        val answerRejected: () -> Exception,
    )

    private val context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { Thread(it, options.threadName) }
    private val webRtc = executor.asCoroutineDispatcher()

    private var factory: PeerConnectionFactory? = null
    private var connection: PeerConnection? = null
    private var transceiver: RtpTransceiver? = null
    private var microphoneSource: AudioSource? = null
    private var microphone: AudioTrack? = null
    /** Kept apart from the WebRTC objects so its rules are testable without native WebRTC. */
    private val channels = EventChannelBook<DataChannel>(serverChannels = options.serverChannels)

    @Volatile private var microphoneEnabled = true
    @Volatile private var speakerEnabled = true
    @Volatile private var microphoneAttached = false
    @Volatile private var closed = false
    private var interrupted = false

    private val input = LevelMeter()
    private val output = LevelMeter()
    val inputLevel: Float get() = if (microphoneEnabled && microphoneAttached) input.level else 0f
    val outputLevel: Float get() = if (speakerEnabled) output.level else 0f

    suspend fun makeOffer(): String {
        route?.start()
        return withContext(webRtc) {
            if (closed) throw options.offerFailed()
            connect()
            try {
                val offer = describe { live().createOffer(it, MediaConstraints()) } ?: throw options.offerFailed()
                describe { live().setLocalDescription(it, offer) }
            } catch (e: SdpException) {
                Log.w(options.tag, "The live offer failed")
                throw options.offerFailed()
            }
            // Candidates of the phone's own addresses come almost at once; the offer goes with those it has.
            withTimeoutOrNull(ICE_GATHERING_TIMEOUT_MS) {
                while (live().iceGatheringState() != PeerConnection.IceGatheringState.COMPLETE) delay(50)
            }
            live().localDescription?.description?.takeIf { it.isNotEmpty() } ?: throw options.offerFailed()
        }
    }

    /** The connection, asked for anew after every wait: WebRTC crashes the app when a disposed one is used. */
    private fun live(): PeerConnection = connection?.takeIf { !closed } ?: throw options.offerFailed()

    private fun connect() {
        WebRtcRuntime.initialize(context)
        val device = JavaAudioDeviceModule.builder(context)
            .setSamplesReadyCallback { input.feed(it.data) }
            .setPlaybackSamplesReadyCallback { output.feed(it.data) }
            .setAudioRecordErrorCallback(MicrophoneErrors())
            .createAudioDeviceModule()
        val factory = PeerConnectionFactory.builder().setAudioDeviceModule(device).createPeerConnectionFactory()
            .also { factory = it }
        // The factory holds its own reference.
        device.release()
        // The provider's answer carries its own address: no STUN or TURN server is needed.
        val configuration = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }
        val peer = factory.createPeerConnection(configuration, ConnectionObserver()) ?: throw options.offerFailed()
        connection = peer
        if (options.lateMicrophone) {
            val audio = peer.addTransceiver(
                MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV),
            ) ?: throw options.offerFailed()
            transceiver = audio
            options.configureTransceiver?.invoke(factory, audio)
        } else {
            val track = newMicrophone(factory) ?: throw options.offerFailed()
            // A call muted before it connected sends nothing from the start.
            peer.addTrack(track, listOf("conduit"))
            microphoneAttached = true
        }
        // Before the offer, so that the offer negotiates it.
        val events = peer.createDataChannel(options.channelName, DataChannel.Init()) ?: throw options.offerFailed()
        bindChannel(events, client = true)
    }

    /** Qwen attaches the microphone track after `session.updated`; safe to call more than once. */
    fun attachMicrophone() {
        if (!options.lateMicrophone) return
        onWebRtc {
            if (microphoneAttached) return@onWebRtc
            val factory = factory ?: return@onWebRtc
            val sender = transceiver?.sender ?: return@onWebRtc
            val track = newMicrophone(factory) ?: run {
                report { onMicrophoneFailed() }
                return@onWebRtc
            }
            // Not taken over by the sender: [close] disposes the track after the connection, and WebRTC
            // disposes a track it owns, making that second dispose throw.
            if (!sender.setTrack(track, false)) {
                runCatching { track.dispose() }
                runCatching { microphoneSource?.dispose() }
                microphone = null
                microphoneSource = null
                report { onMicrophoneFailed() }
                return@onWebRtc
            }
            microphoneAttached = true
            applySpeaker()
        }
    }

    private fun newMicrophone(factory: PeerConnectionFactory): AudioTrack? {
        var source: AudioSource? = null
        return try {
            val processing = MediaConstraints().apply {
                listOf("googEchoCancellation", "googAutoGainControl", "googNoiseSuppression").forEach {
                    optional.add(MediaConstraints.KeyValuePair(it, "true"))
                }
            }
            source = factory.createAudioSource(processing).also { microphoneSource = it }
            factory.createAudioTrack(options.trackId, source).also {
                microphone = it
                it.setEnabled(microphoneEnabled)
            }
        } catch (_: Exception) {
            source?.dispose()
            microphoneSource = null
            Log.w(options.tag, "The microphone couldn't start")
            null
        }
    }

    suspend fun acceptAnswer(sdp: String): Unit = withContext(webRtc) {
        val peer = connection
        if (closed || peer == null) throw options.answerRejected()
        val answer = if (options.normalizeAnswer) normalizeSdp(sdp) else sdp
        try {
            describe { peer.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, answer)) }
        } catch (e: SdpException) {
            Log.w(options.tag, "The live answer was rejected")
            throw options.answerRejected()
        }
        applySpeaker()
        val audio = transceiver
        if (audio != null) options.afterNegotiation?.invoke(audio)
    }

    fun send(text: String): Boolean {
        if (closed) return false
        val open = channels.sendTarget { it.state() == DataChannel.State.OPEN } ?: return false
        return open.send(DataChannel.Buffer(ByteBuffer.wrap(text.toByteArray()), false))
    }

    fun setMicrophoneEnabled(enabled: Boolean) {
        microphoneEnabled = enabled
        onWebRtc { microphone?.setEnabled(microphoneEnabled) }
    }

    fun setSpeakerEnabled(enabled: Boolean) {
        speakerEnabled = enabled
        onWebRtc { applySpeaker() }
    }

    /** The model's track exists only once the answer is in, so a mute made before that is applied then. */
    private fun applySpeaker() {
        connection?.receivers?.forEach { (it.track() as? AudioTrack)?.setEnabled(speakerEnabled) }
    }

    fun close() {
        if (closed) return
        closed = true
        // After whatever [connect] is still making, so that all of it is let go.
        executor.execute {
            channels.snapshot().forEach(::disposeChannel)
            runCatching { connection?.dispose() }
            runCatching { microphone?.dispose() }
            runCatching { microphoneSource?.dispose() }
            runCatching { factory?.dispose() }
            channels.clear()
            connection = null
            transceiver = null
            microphone = null
            microphoneSource = null
            factory = null
        }
        executor.shutdown()
        route?.stop()
    }

    private fun disposeChannel(dataChannel: DataChannel) {
        runCatching { dataChannel.unregisterObserver() }
        runCatching { dataChannel.close() }
        runCatching { dataChannel.dispose() }
    }

    /** Lets go of a channel WebRTC already closed, on the WebRTC thread when it is still running. */
    private fun retire(dataChannel: DataChannel) {
        try {
            executor.execute { disposeChannel(dataChannel) }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            disposeChannel(dataChannel)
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

    private fun bindChannel(dataChannel: DataChannel, client: Boolean = false) {
        if (!channels.add(dataChannel, client)) return
        dataChannel.registerObserver(ChannelObserver(dataChannel))
        if (dataChannel.state() == DataChannel.State.OPEN) channels.activate(dataChannel)
    }

    /** WebRTC reports on its own threads; the listener hears of it on the main one, in the same order. */
    private fun report(event: Listener.() -> Unit) {
        main.post { if (!closed) listener.event() }
    }

    private inner class MicrophoneErrors : JavaAudioDeviceModule.AudioRecordErrorCallback {
        override fun onWebRtcAudioRecordInitError(message: String?) = failed()
        override fun onWebRtcAudioRecordStartError(code: JavaAudioDeviceModule.AudioRecordStartErrorCode?, message: String?) = failed()
        override fun onWebRtcAudioRecordError(message: String?) = failed()

        private fun failed() {
            Log.w(options.tag, "The microphone failed")
            report { onMicrophoneFailed() }
        }
    }

    private inner class ConnectionObserver : PeerConnection.Observer {
        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            when (state) {
                PeerConnection.PeerConnectionState.CONNECTED -> report {
                    onConnected()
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
            if (options.serverChannels) dataChannel?.let(::bindChannel)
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
                DataChannel.State.OPEN -> channels.activate(events)
                DataChannel.State.CLOSED -> {
                    // Losing the active server event channel ends the call even if the client's own
                    // channel is still open: the server may not read that passive channel, so the call
                    // would wedge instead of falling back.
                    val reportDisconnect = channels.closed(events) { it.state() == DataChannel.State.OPEN }
                    retire(events)
                    if (reportDisconnect) report { onDisconnected() }
                }
                else -> Unit
            }
        }

        override fun onMessage(buffer: DataChannel.Buffer) {
            if (buffer.binary) return
            channels.activate(events)
            // The buffer is only valid during this call.
            val text = Charsets.UTF_8.decode(buffer.data).toString()
            report { onMessage(text) }
        }
    }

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

    companion object {
        const val ICE_GATHERING_TIMEOUT_MS = 3_000L

        fun normalizeSdp(sdp: String): String {
            val lines = sdp.trim().replace("\r\n", "\n").replace('\r', '\n').replace("\n", "\r\n")
            return if (lines.endsWith("\r\n")) lines else "$lines\r\n"
        }
    }
}

/**
 * Which data channels a [WebRtcAudioPeer] has bound and which one carries model events. For Qwen the
 * client-created channel is the passive one; a server-created channel (typically `txt`) becomes the active
 * event channel, and after one has been active the client channel is never used as a silent fallback. Kept
 * free of WebRTC native types so its rules run as plain unit tests.
 */
internal class EventChannelBook<T : Any>(private val serverChannels: Boolean) {
    private val bound = LinkedHashSet<T>()
    private var client: T? = null
    private var active: T? = null
    private var serverWasActive = false

    /** Adds [channel] once; false when it was already known. */
    @Synchronized fun add(channel: T, isClient: Boolean = false): Boolean {
        if (isClient) client = channel
        return bound.add(channel)
    }

    /** A server-created channel is open or speaking; [channel] becomes the active event channel. */
    @Synchronized fun activate(channel: T) {
        if (!serverChannels || channel === client) return
        active = channel
        serverWasActive = true
    }

    /** The open channel to send on: the active server channel, else the client channel while none was active. */
    @Synchronized fun sendTarget(open: (T) -> Boolean): T? {
        active?.let { if (open(it)) return it }
        if (serverChannels && serverWasActive) return null
        return client?.takeIf(open)
    }

    /** Forgets a closed channel; true when the peer should report a disconnect. */
    @Synchronized fun closed(channel: T, open: (T) -> Boolean): Boolean {
        if (!bound.remove(channel)) return false
        if (client === channel) client = null
        val wasActive = active === channel
        if (wasActive) {
            active = null
            return true
        }
        // A passive channel closing is harmless while another one is still open.
        return bound.none(open)
    }

    /** Every channel still to unregister, close and dispose. */
    @Synchronized fun snapshot(): List<T> = LinkedHashSet<T>().apply {
        addAll(bound)
        client?.let(::add)
        active?.let(::add)
    }.toList()

    @Synchronized fun clear() {
        bound.clear()
        client = null
        active = null
        serverWasActive = false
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

/**
 * Where a GPT-Live call plays and listens: a headset when one is connected, else the loudspeaker, as iOS'
 * capture policy (`defaultToSpeaker`) has it. Without this Android plays call audio through the earpiece.
 */
class GptLiveAudioRoute(context: Context) {
    private val audio = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var running = false

    private val deviceChanges = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) = apply()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) = apply()
    }

    fun start() {
        if (running) return
        running = true
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        // Reports the devices already there at once, which makes the first choice.
        audio.registerAudioDeviceCallback(deviceChanges, Handler(Looper.getMainLooper()))
    }

    fun stop() {
        if (!running) return
        running = false
        audio.unregisterAudioDeviceCallback(deviceChanges)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) audio.clearCommunicationDevice() else legacyRoute(null)
        audio.mode = AudioManager.MODE_NORMAL
    }

    private fun apply() {
        if (!running) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val devices = audio.availableCommunicationDevices
            val type = preferred(devices.map { it.type })
            devices.firstOrNull { it.type == type }?.let(audio::setCommunicationDevice)
        } else {
            legacyRoute(preferred(audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }))
        }
    }

    @Suppress("DEPRECATION") // The only routing there is before Android 12.
    private fun legacyRoute(type: Int?) {
        val bluetooth = type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        if (bluetooth != audio.isBluetoothScoOn) {
            if (bluetooth) audio.startBluetoothSco() else audio.stopBluetoothSco()
            audio.isBluetoothScoOn = bluetooth
        }
        audio.isSpeakerphoneOn = type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
    }

    companion object {
        /** Best first. */
        @SuppressLint("InlinedApi") // Plain numbers: an older phone never reports the newer ones.
        private val ORDER = listOf(
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_HEARING_AID,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
        )

        /** The device type to use of those in [types]; null leaves the choice to Android. */
        fun preferred(types: Collection<Int>): Int? = ORDER.firstOrNull { it in types }
    }
}
