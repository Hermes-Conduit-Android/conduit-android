package app.conduit.android.voice.live

import app.conduit.android.data.tr
import app.conduit.android.data.trf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.OkHttpClient

/**
 * One Qwen Live session. Tries WebRTC first (SDP through the Hermes host, audio over RTP, events over the
 * `oai-events` DataChannel), with a microphone gated until `session.updated`. Any WebRTC failure or
 * unavailability falls back to the existing Qwen WebSocket session. Manual turn detection has no WebRTC
 * transport, so it always uses WebSocket.
 */
class QwenLiveSession(
    private val http: OkHttpClient,
    private val scope: CoroutineScope,
    private val tokens: GeminiLiveTokenClient,
    private val setup: (GeminiLiveToken, String?) -> JsonObject,
    private val listener: GeminiLiveSession.Listener,
    private val makePeer: ((QwenLivePeer.Listener) -> QwenLivePeer)? = null,
    private val manualTurnDetection: Boolean = false,
    private val makeWebSocket: (
        GeminiLiveSession.Listener,
        (GeminiLiveToken, String?) -> JsonObject,
        Boolean,
    ) -> DirectLiveSession = { wsListener, wsSetup, manual ->
        GeminiLiveSession(
            client = http,
            scope = scope,
            freshToken = { tokens.freshToken() },
            setup = wsSetup,
            listener = wsListener,
            provider = DirectLiveProvider.Qwen,
            qwenManualTurnDetection = manual,
        )
    },
) : DirectLiveSession {
    private var webRtcDisabled = manualTurnDetection || makePeer == null
    private var peer: QwenLivePeer? = null
    private var wire: QwenLiveAdapter? = null
    private var setupFrame: JsonObject? = null
    private var setupSent = false
    private var webRtcReady = false
    private var webSocket: DirectLiveSession? = null
    private var connectJob: Job? = null
    private var reconnectWatchdog: Job? = null
    private var readySignal: CompletableDeferred<Boolean>? = null
    private var peerGeneration = 0
    private var attempts = 0
    private var stopped = false
    private var microphoneEnabled = true
    private var speakerEnabled = true

    override val isOpen: Boolean
        get() = webSocket?.isOpen ?: (webRtcReady && peer != null)
    override val usesWebRtcAudio: Boolean get() = webSocket == null && webRtcReady
    override val inputLevel: Float get() = if (usesWebRtcAudio) peer?.inputLevel ?: 0f else 0f
    override val outputLevel: Float get() = if (usesWebRtcAudio) peer?.outputLevel ?: 0f else 0f

    override fun start() {
        if (stopped) return
        connect()
    }

    private fun connect() {
        if (stopped) return
        connectJob?.cancel()
        connectJob = scope.launch {
            if (!webRtcDisabled) {
                val connected = try {
                    tryWebRtc()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!stopped) LiveVoiceLog.event("qwen", "webrtc unavailable: ${e.javaClass.simpleName}")
                    false
                }
                if (stopped) return@launch
                if (connected) return@launch
                webRtcDisabled = true
                LiveVoiceLog.event("qwen", "fallback=websocket")
            } else if (attempts == 0) {
                LiveVoiceLog.event("qwen", if (manualTurnDetection) "transport=websocket manual" else "transport=websocket")
            }
            openWebSocket()
        }
    }

    private suspend fun tryWebRtc(): Boolean {
        val createPeer = makePeer ?: return false
        if (manualTurnDetection) return false
        LiveVoiceLog.event("qwen", "transport=webrtc")
        val token = try {
            tokens.freshToken()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LiveVoiceLog.event("qwen", "webrtc unavailable: token ${e.javaClass.simpleName}")
            return false
        }
        if (stopped) return false
        val adapter = QwenLiveAdapter(token.voice, webrtc = true)
        val frame = setup(token, null)
        val generation = ++peerGeneration
        val signal = CompletableDeferred<Boolean>()
        readySignal = signal
        val next = try {
            createPeer(peerListener(generation))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            LiveVoiceLog.event("qwen", "webrtc unavailable: ${e.javaClass.simpleName}")
            return false
        }
        if (stopped) {
            next.close()
            return false
        }
        peer = next
        wire = adapter
        setupFrame = frame
        setupSent = false
        webRtcReady = false
        next.setMicrophoneEnabled(microphoneEnabled)
        next.setSpeakerEnabled(speakerEnabled)
        try {
            val offer = next.makeOffer()
            val answer = tokens.webrtcAnswer(offer)
            next.acceptAnswer(answer)
        } catch (e: CancellationException) {
            closePeer(generation)
            throw e
        } catch (e: Exception) {
            LiveVoiceLog.event("qwen", "webrtc unavailable: ${webrtcReason(e)}")
            closePeer(generation)
            return false
        }
        val connected = withTimeoutOrNull(WEBRTC_READY_TIMEOUT_MS) { signal.await() } ?: false
        if (stopped) {
            closePeer(generation)
            return false
        }
        if (!connected) {
            closePeer(generation)
            return false
        }
        return true
    }

    private fun webrtcReason(e: Exception): String = when (e) {
        is QwenSdpException -> e.reason
        else -> e.javaClass.simpleName
    }

    private fun peerListener(generation: Int) = object : QwenLivePeer.Listener {
        override fun onMessage(text: String) = handlePeerMessage(generation, text)
        override fun onInterrupted(interrupted: Boolean) = handleInterrupted(generation, interrupted)
        override fun onDisconnected() = handleDisconnected(generation)
        override fun onMicrophoneFailed() = handleMicrophoneFailed(generation)
    }

    private fun current(generation: Int) = !stopped && generation == peerGeneration

    private fun handlePeerMessage(generation: Int, text: String) {
        if (!current(generation)) return
        val adapter = wire ?: return
        val activePeer = peer ?: return
        if (!setupSent && eventType(text) == "session.created") {
            val setup = setupFrame ?: return
            setupSent = true
            try {
                write(adapter, setup, activePeer, generation)
            } catch (e: LiveWireException) {
                handleWireFailure(generation, e)
                return
            }
        }
        val mapped = try {
            adapter.inbound(text)
        } catch (e: LiveWireException) {
            handleWireFailure(generation, e)
            return
        }
        mapped.replies.forEach { if (current(generation)) activePeer.send(it.toString()) }
        for (event in mapped.events) {
            when (event) {
                GeminiLiveProtocol.ServerEvent.SetupComplete -> if (!webRtcReady) {
                    webRtcReady = true
                    attempts = 0
                    LiveVoiceLog.event("qwen", "webrtc ready")
                    activePeer.attachMicrophone()
                    listener.onReady()
                    readySignal?.complete(true)
                }
                GeminiLiveProtocol.ServerEvent.Interrupted -> {
                    LiveVoiceLog.event("qwen", "speech started")
                    listener.onEvent(event)
                }
                GeminiLiveProtocol.ServerEvent.TurnComplete -> {
                    LiveVoiceLog.event("qwen", "turn complete")
                    listener.onEvent(event)
                }
                is GeminiLiveProtocol.ServerEvent.ToolCall -> {
                    LiveVoiceLog.event("qwen", "tool call ${event.calls.joinToString(",") { it.name }}")
                    listener.onEvent(event)
                }
                else -> listener.onEvent(event)
            }
        }
    }

    private fun handleInterrupted(generation: Int, interrupted: Boolean) {
        if (!current(generation) || !webRtcReady) return
        if (!interrupted) {
            reconnectWatchdog?.cancel()
            reconnectWatchdog = null
            return
        }
        reconnectWatchdog?.cancel()
        reconnectWatchdog = scope.launch {
            delay(RECONNECT_GRACE_MS)
            if (current(generation) && webRtcReady) dropReadyPeer(generation)
        }
    }

    private fun handleDisconnected(generation: Int) {
        if (!current(generation)) return
        if (!webRtcReady) {
            LiveVoiceLog.event("qwen", "webrtc failed before ready")
            readySignal?.complete(false)
            return
        }
        dropReadyPeer(generation)
    }

    private fun handleMicrophoneFailed(generation: Int) {
        if (!current(generation)) return
        LiveVoiceLog.event("qwen", "microphone failed")
        readySignal?.complete(false)
        listener.onFailed(tr("The microphone is not available right now."))
        stop()
    }

    private fun handleWireFailure(generation: Int, e: LiveWireException) {
        if (!current(generation)) return
        LiveVoiceLog.event("qwen", "webrtc wire failure: ${e.kind.name.lowercase()}")
        if (!webRtcReady) {
            readySignal?.complete(false)
            return
        }
        // A broken WebRTC event channel reconnects over the WebSocket fallback.
        webRtcDisabled = true
        dropReadyPeer(generation)
    }

    private fun dropReadyPeer(generation: Int) {
        if (!current(generation)) return
        LiveVoiceLog.event("qwen", "webrtc disconnected")
        closePeer(generation)
        listener.onReconnecting()
        scheduleReconnect()
    }

    private fun scheduleReconnect() {
        attempts += 1
        if (attempts > MAX_RECONNECTS) {
            fail(trf("The connection to %s was lost.", DirectLiveProvider.Qwen.displayName))
            return
        }
        val waitMs = RECONNECT_DELAY_MS * attempts
        connectJob?.cancel()
        connectJob = scope.launch {
            delay(waitMs)
            if (stopped) return@launch
            if (!webRtcDisabled) {
                val connected = try {
                    tryWebRtc()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    false
                }
                if (stopped) return@launch
                if (connected) return@launch
                webRtcDisabled = true
                LiveVoiceLog.event("qwen", "fallback=websocket")
            }
            openWebSocket()
        }
    }

    private fun openWebSocket() {
        if (stopped) return
        val session = makeWebSocket(listener, setup, manualTurnDetection)
        webSocket = session
        session.start()
    }

    private fun closePeer(generation: Int) {
        if (generation != peerGeneration) return
        peerGeneration++
        val old = peer
        peer = null
        wire = null
        setupFrame = null
        setupSent = false
        webRtcReady = false
        readySignal?.let { if (!it.isCompleted) it.complete(false) }
        readySignal = null
        old?.close()
    }

    private fun write(adapter: QwenLiveAdapter, message: JsonObject, activePeer: QwenLivePeer, generation: Int) {
        val frames = adapter.outbound(message)
        for (frame in frames) if (current(generation)) activePeer.send(frame.toString())
    }

    private fun eventType(text: String): String? = try {
        val obj = json.parseToJsonElement(text) as? JsonObject ?: return null
        (obj["type"] as? JsonPrimitive)?.contentOrNull
    } catch (_: Exception) {
        null
    }

    override fun send(message: JsonObject) {
        val ws = webSocket
        if (ws != null) {
            ws.send(message)
            return
        }
        if (!webRtcReady) return
        val adapter = wire ?: return
        val activePeer = peer ?: return
        try {
            write(adapter, message, activePeer, peerGeneration)
        } catch (e: LiveWireException) {
            handleWireFailure(peerGeneration, e)
        }
    }

    override fun sendAudio(pcm16: ByteArray) {
        // On WebRTC the microphone is an RTP track, so PCM frames are not sent on the data channel.
        webSocket?.sendAudio(pcm16)
    }

    override fun sendPhoto(jpeg: ByteArray): Boolean {
        // WebRTC has no input_image_buffer.append: only the WebSocket fallback shows Qwen a call photo.
        return webSocket?.sendPhoto(jpeg) ?: false
    }

    override fun setMicrophoneEnabled(enabled: Boolean) {
        microphoneEnabled = enabled
        peer?.setMicrophoneEnabled(enabled)
    }

    override fun setSpeakerEnabled(enabled: Boolean) {
        speakerEnabled = enabled
        peer?.setSpeakerEnabled(enabled)
    }

    override fun stop() {
        if (stopped) return
        stopped = true
        connectJob?.cancel()
        connectJob = null
        reconnectWatchdog?.cancel()
        reconnectWatchdog = null
        readySignal?.let { if (!it.isCompleted) it.complete(false) }
        readySignal = null
        peerGeneration++
        val oldPeer = peer
        peer = null
        wire = null
        setupFrame = null
        setupSent = false
        webRtcReady = false
        oldPeer?.close()
        val oldSocket = webSocket
        webSocket = null
        oldSocket?.stop()
    }

    private fun fail(message: String) {
        if (stopped) return
        LiveVoiceLog.event("qwen", "call failed")
        readySignal?.let { if (!it.isCompleted) it.complete(false) }
        listener.onFailed(message)
        stop()
    }

    companion object {
        const val WEBRTC_READY_TIMEOUT_MS = 20_000L
        const val RECONNECT_GRACE_MS = 4_000L
        const val MAX_RECONNECTS = 3
        const val RECONNECT_DELAY_MS = 800L
        private val json = Json { ignoreUnknownKeys = true }
    }
}
