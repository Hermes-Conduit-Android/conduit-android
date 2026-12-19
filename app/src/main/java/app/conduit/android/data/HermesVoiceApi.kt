package app.conduit.android.data

import app.conduit.android.push.DashboardRequest
import app.conduit.android.voice.FallbackSpeechStream
import app.conduit.android.voice.HermesLiveTranscription
import app.conduit.android.voice.HermesSpeech
import app.conduit.android.voice.HermesSpeechStream
import app.conduit.android.voice.OneShotSpeechStream
import app.conduit.android.voice.SpeechServerSpeechStream
import app.conduit.android.voice.SpeechSocket
import app.conduit.android.voice.VoiceSpeechOutput
import app.conduit.android.voice.VoiceSpeechStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.IOException

/**
 * Hermes' own speech to text and text to speech over the signed-in dashboard,
 * ported from iOS `HermesVoiceGateway.transcribe`, `loadFallbackAudio` and
 * `openSpeechStream` (`Conduit/Voice/HermesVoiceGateway.swift`). Live
 * transcription uses `/api/audio/transcribe-stream`; streaming speech uses
 * `/api/audio/speak-stream`, the user's speech server uses
 * `/local-live/socket?mode=speak`, and failures before audio fall back to
 * `/api/audio/speak` and then to this phone's voice.
 */
interface VoiceBackend {
    /** The words in a recording (a base64 WAV `data:` URL); empty for quiet audio. */
    suspend fun transcribe(dataUrl: String): String

    /** The audio of [text] spoken in the profile's Hermes voice (WAV/MP3 bytes). */
    suspend fun speak(text: String): ByteArray

    /**
     * Opens Hermes' live transcription socket for one utterance (iOS
     * `openLiveTranscription`); null when it can't be opened, or when this
     * profile has no live speech to text (the upload is used instead).
     */
    suspend fun openLiveTranscription(
        sampleRate: Int,
        onPartial: (String) -> Unit,
    ): HermesLiveTranscription? = null

    /**
     * Opens one reply's speech stream for [output] (iOS `openSpeechStream`).
     * [fallsBackToOnDevice] wraps Hermes or the speech server in a fallback to
     * [openOnDevice] when the primary fails before any audio played.
     */
    suspend fun openSpeechStream(
        output: VoiceSpeechOutput,
        fallsBackToOnDevice: Boolean,
        onStart: (Int) -> Unit,
        onPcm16: (ByteArray, Int) -> Unit,
        onEncodedAudio: suspend (ByteArray) -> Unit,
        openOnDevice: () -> VoiceSpeechStream,
        hasStartedPlayback: (() -> Boolean)? = null,
        onDiscardPendingAudio: () -> Boolean = { false },
    ): VoiceSpeechStream =
        if (output == VoiceSpeechOutput.OnDevice) openOnDevice()
        else OneShotSpeechStream({ speak(it) }, onEncodedAudio)

    /** Forgets the per-profile Hermes speech failure latch (a voice setting changed). */
    fun resetSpeechFallback() {}

    /** Invalidates pending speech and latches when the signed-in dashboard or profile changes. */
    fun onDestinationChanged() { resetSpeechFallback() }
}

/** Buffers socket frames until the stream that consumes them is built, in arrival order. */
private class FrameGate<T> {
    private val lock = Any()
    private var target: T? = null
    private var draining = false
    private val pending = ArrayList<(T) -> Unit>()

    fun deliver(action: (T) -> Unit) {
        val ready = synchronized(lock) {
            val current = target
            if (current != null && !draining) current else {
                pending += action
                null
            }
        }
        if (ready != null) action(ready)
    }

    fun attach(value: T) {
        synchronized(lock) {
            target = value
            draining = true
        }
        while (true) {
            val batch = synchronized(lock) {
                if (pending.isEmpty()) {
                    draining = false
                    null
                } else {
                    pending.toList().also { pending.clear() }
                }
            } ?: return
            batch.forEach { it(value) }
        }
    }
}

class HermesVoiceApi(
    private val request: DashboardRequest,
    private val profile: () -> String,
    /** Opens one of Hermes' audio sockets; null when there is no sign-in or it can't be reached. */
    private val openSocket: (suspend (
        path: String,
        profile: String,
        extraQuery: List<Pair<String, String>>,
        pingIntervalMs: Long,
        requireSecure: Boolean,
        listener: WebSocketListener,
    ) -> WebSocket?)? = null,
    /** Identifies the currently active dashboard so delayed speech never crosses dashboards. */
    private val dashboardScope: () -> String = { "" },
    /**
     * Resolves a [DashboardRequest] pinned to the originating dashboard's client
     * when [expectedDashboard] and [expectedProfile] are still active, or null if
     * the destination changed. Invoked while holding [speechLock] alongside
     * destination validation so client selection cannot race a dashboard switch.
     */
    private val selectRequest: ((expectedDashboard: String, expectedProfile: String) -> DashboardRequest?)? = null,
) : VoiceBackend {

    /** Profiles whose host answered `error` to live transcription: not tried again until the app restarts (iOS `onUnavailable`). */
    private val noLiveTranscription = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /** The profile whose Hermes speech failed before any audio and this phone spoke instead (iOS `hermesSpeechFailed`). */
    private val speechLock = Any()
    private var hermesSpeechFailedProfile: String? = null
    private var speechEpoch = 0L
    private var destinationEpoch = 0L

    override fun resetSpeechFallback() {
        synchronized(speechLock) {
            speechEpoch++
            hermesSpeechFailedProfile = null
        }
    }

    override fun onDestinationChanged() {
        noLiveTranscription.clear()
        synchronized(speechLock) {
            destinationEpoch++
            speechEpoch++
            hermesSpeechFailedProfile = null
        }
    }

    override suspend fun openLiveTranscription(sampleRate: Int, onPartial: (String) -> Unit): HermesLiveTranscription? {
        val open = openSocket ?: return null
        val name = profile()
        if (name in noLiveTranscription) return null
        var live: HermesLiveTranscription? = null
        var early = false
        val listener = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) { live?.onText(text) }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { live?.onText(bytes.utf8()) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { early = true; live?.onTransportFailure() }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { early = true; live?.onTransportFailure() }
        }
        val socket = open(HermesLiveTranscription.PATH, name, emptyList(), AUDIO_SOCKET_PING_MS, false, listener) ?: return null
        val created = HermesLiveTranscription(
            socket = speechAdapter(socket),
            sampleRate = sampleRate,
            onPartial = onPartial,
            onUnavailable = { noLiveTranscription += name },
        )
        live = created
        if (early) created.onTransportFailure()
        return created
    }

    override suspend fun openSpeechStream(
        output: VoiceSpeechOutput,
        fallsBackToOnDevice: Boolean,
        onStart: (Int) -> Unit,
        onPcm16: (ByteArray, Int) -> Unit,
        onEncodedAudio: suspend (ByteArray) -> Unit,
        openOnDevice: () -> VoiceSpeechStream,
        hasStartedPlayback: (() -> Boolean)?,
        onDiscardPendingAudio: () -> Boolean,
    ): VoiceSpeechStream {
        val name: String
        val dashboard: String
        val epoch: Long
        val originDestination: Long
        synchronized(speechLock) {
            name = profile()
            dashboard = dashboardScope()
            if (hermesSpeechFailedProfile != null && hermesSpeechFailedProfile != name) {
                hermesSpeechFailedProfile = null
                speechEpoch++
            }
            if (output != VoiceSpeechOutput.Hermes) {
                hermesSpeechFailedProfile = null
                // An in-flight Hermes stream can't re-latch after switching away.
                speechEpoch++
            }
            epoch = speechEpoch
            originDestination = destinationEpoch
        }
        if (output == VoiceSpeechOutput.SpeechServer) {
            if (!fallsBackToOnDevice) return openSpeechServerSpeech(name, dashboard, originDestination, onStart, onPcm16)
            // A server that can't speak this reply leaves it to the phone, reply by
            // reply: the next one tries the server again.
            return FallbackSpeechStream.open(
                primary = { start, pcm, _ -> openSpeechServerSpeech(name, dashboard, originDestination, start, pcm) },
                onDevice = { _, _ -> openOnDevice() },
                onStart = onStart,
                onPcm16 = onPcm16,
                onEncodedAudio = onEncodedAudio,
                hasStartedPlayback = hasStartedPlayback,
                onDiscardPendingAudio = onDiscardPendingAudio,
            )
        }
        if (output == VoiceSpeechOutput.OnDevice ||
            (fallsBackToOnDevice && synchronized(speechLock) { hermesSpeechFailedProfile == name })
        ) {
            return openOnDevice()
        }
        if (!fallsBackToOnDevice) {
            return openHermesSpeechStream(
                originProfile = name,
                originDashboard = dashboard,
                originDestination = originDestination,
                onStart = onStart,
                onPcm16 = onPcm16,
                onEncodedAudio = onEncodedAudio,
                hasStartedPlayback = hasStartedPlayback,
                onDiscardPendingAudio = onDiscardPendingAudio,
            )
        }
        return FallbackSpeechStream.open(
            primary = { start, pcm, encoded ->
                openHermesSpeechStream(
                    originProfile = name,
                    originDashboard = dashboard,
                    originDestination = originDestination,
                    onStart = start,
                    onPcm16 = pcm,
                    onEncodedAudio = encoded,
                    hasStartedPlayback = hasStartedPlayback,
                    onDiscardPendingAudio = onDiscardPendingAudio,
                )
            },
            onDevice = { _, _ -> openOnDevice() },
            onStart = onStart,
            onPcm16 = onPcm16,
            onEncodedAudio = onEncodedAudio,
            onFallback = {
                synchronized(speechLock) {
                    if (speechEpoch == epoch && hermesSpeechFailedProfile == null) hermesSpeechFailedProfile = name
                }
            },
            hasStartedPlayback = hasStartedPlayback,
            onDiscardPendingAudio = onDiscardPendingAudio,
        )
    }

    override suspend fun transcribe(dataUrl: String): String {
        val body = buildJsonObject {
            put("data_url", dataUrl)
            put("mime_type", "audio/wav")
        }
        val response = withTimeout(HermesSpeech.transcriptionTimeoutMs(dataUrl.length)) {
            request.request("POST", HermesSpeech.TRANSCRIBE_PATH, profile(), emptyList(), body)
        }
        response.errorText()?.let { throw IOException(HermesSpeech.failureMessage(it)) }
        val raw = response.string("transcript") ?: response.string("text")
            ?: throw IOException(tr("Hermes didn't send back what you said. Try again."))
        // Hermes deliberately returns an empty transcript for quiet audio or
        // filtered hallucinations: the caller treats that as nothing said.
        return raw.trim()
    }

    override suspend fun speak(text: String): ByteArray {
        val originProfile: String
        val originDashboard: String
        val originDestination: Long
        synchronized(speechLock) {
            originProfile = profile()
            originDashboard = dashboardScope()
            originDestination = destinationEpoch
        }
        return speakFor(text, originProfile, originDashboard, originDestination)
    }

    private suspend fun speakFor(
        text: String,
        originProfile: String,
        originDashboard: String,
        originDestination: Long,
    ): ByteArray {
        val boundRequest = selectBoundRequest(originProfile, originDashboard, originDestination)
        return speakTo(text, originProfile, boundRequest)
    }

    private fun selectBoundRequest(
        originProfile: String,
        originDashboard: String,
        originDestination: Long,
    ): DashboardRequest = synchronized(speechLock) {
        if (!matchesDestinationLocked(originProfile, originDashboard, originDestination)) {
            throw CancellationException("Speech destination changed.")
        }
        val selector = selectRequest ?: return request
        selector(originDashboard, originProfile) ?: if (originDashboard.isEmpty()) {
            throw IOException(tr("Could not open the speech stream."))
        } else {
            throw CancellationException("Speech destination changed.")
        }
    }

    private suspend fun speakTo(
        text: String,
        targetProfile: String,
        targetRequest: DashboardRequest,
    ): ByteArray {
        val response = withTimeoutOrNull(HermesSpeech.SPEAK_TIMEOUT_MS) {
            targetRequest.request(
                "POST", HermesSpeech.SPEAK_PATH, targetProfile, emptyList(),
                buildJsonObject { put("text", text) },
            )
        } ?: throw IOException(tr("Hermes speech timed out."))
        response.errorText()?.let { throw IOException(HermesSpeech.failureMessage(it)) }
        val dataUrl = response.string("data_url") ?: response.string("dataUrl")
        return dataUrl?.let { HermesSpeech.decodeDataUrl(it) }
            ?: throw IOException(tr("Hermes returned invalid fallback audio."))
    }

    private fun matchesDestination(
        originProfile: String,
        originDashboard: String,
        originDestination: Long,
    ): Boolean = synchronized(speechLock) {
        matchesDestinationLocked(originProfile, originDashboard, originDestination)
    }

    private fun matchesDestinationLocked(
        originProfile: String,
        originDashboard: String,
        originDestination: Long,
    ): Boolean = destinationEpoch == originDestination &&
        profile() == originProfile &&
        dashboardScope() == originDashboard

    private fun speechAdapter(socket: WebSocket) = object : SpeechSocket {
        override fun send(text: String) = socket.send(text)
        override fun send(bytes: ByteArray) = socket.send(bytes.toByteString())
        override fun close() { socket.close(1000, null) }
    }

    private suspend fun openHermesSpeechStream(
        originProfile: String,
        originDashboard: String,
        originDestination: Long,
        onStart: (Int) -> Unit,
        onPcm16: (ByteArray, Int) -> Unit,
        onEncodedAudio: suspend (ByteArray) -> Unit,
        hasStartedPlayback: (() -> Boolean)? = null,
        onDiscardPendingAudio: () -> Boolean = { false },
    ): VoiceSpeechStream {
        val boundSpeak: suspend (String) -> ByteArray = {
            speakFor(it, originProfile, originDashboard, originDestination)
        }
        val open = openSocket ?: return OneShotSpeechStream(boundSpeak, onEncodedAudio)
        val gate = FrameGate<HermesSpeechStream>()
        val listener = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) { gate.deliver { it.onText(text) } }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { gate.deliver { it.onBinary(bytes.toByteArray()) } }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                gate.deliver { it.onTransportFailure() }
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { gate.deliver { it.onTransportFailure() } }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { gate.deliver { it.onTransportFailure() } }
        }
        if (!matchesDestination(originProfile, originDashboard, originDestination)) {
            throw CancellationException("Speech destination changed.")
        }
        val socket = try {
            open(HermesSpeechStream.PATH, originProfile, emptyList(), AUDIO_SOCKET_PING_MS, true, listener)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        } ?: run {
            if (!matchesDestination(originProfile, originDashboard, originDestination)) {
                throw CancellationException("Speech destination changed.")
            }
            return OneShotSpeechStream(boundSpeak, onEncodedAudio)
        }
        if (!matchesDestination(originProfile, originDashboard, originDestination)) {
            socket.close(1000, null)
            throw CancellationException("Speech destination changed.")
        }
        val adapter = speechAdapter(socket)
        val created = HermesSpeechStream(
            socket = adapter,
            fallback = boundSpeak,
            onStart = onStart,
            onPcm16 = onPcm16,
            onEncodedAudio = onEncodedAudio,
            hasStartedPlayback = hasStartedPlayback,
            onDiscardPendingAudio = onDiscardPendingAudio,
        )
        gate.attach(created)
        return created
    }

    private suspend fun openSpeechServerSpeech(
        originProfile: String,
        originDashboard: String,
        originDestination: Long,
        onStart: (Int) -> Unit,
        onPcm16: (ByteArray, Int) -> Unit,
    ): VoiceSpeechStream {
        val open = openSocket ?: throw IOException(tr("Could not open the speech stream."))
        if (!matchesDestination(originProfile, originDashboard, originDestination)) {
            throw CancellationException("Speech destination changed.")
        }
        val gate = FrameGate<SpeechServerSpeechStream>()
        val listener = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) { gate.deliver { it.onText(text) } }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { gate.deliver { it.onBinary(bytes.toByteArray()) } }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                gate.deliver { it.onTransportFailure() }
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { gate.deliver { it.onTransportFailure() } }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { gate.deliver { it.onTransportFailure() } }
        }
        val socket = open(
            SpeechServerSpeechStream.PATH,
            originProfile,
            listOf("mode" to "speak"),
            AUDIO_SOCKET_PING_MS,
            true,
            listener,
        ) ?: throw IOException(tr("Could not open the speech stream."))
        if (!matchesDestination(originProfile, originDashboard, originDestination)) {
            socket.close(1000, null)
            throw CancellationException("Speech destination changed.")
        }
        val created = SpeechServerSpeechStream(speechAdapter(socket), onStart, onPcm16)
        gate.attach(created)
        return created
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.errorText(): String? = string("error")?.takeIf { it.isNotEmpty() }

    companion object {
        const val AUDIO_SOCKET_PING_MS = 10_000L
    }
}
