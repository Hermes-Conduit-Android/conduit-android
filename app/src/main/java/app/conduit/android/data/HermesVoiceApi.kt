package app.conduit.android.data

import app.conduit.android.push.DashboardRequest
import app.conduit.android.voice.HermesLiveTranscription
import app.conduit.android.voice.HermesSpeech
import app.conduit.android.voice.SpeechSocket
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.IOException

/**
 * Hermes' own speech to text and text to speech over the signed-in dashboard,
 * ported from iOS `HermesVoiceGateway.transcribe` and `loadFallbackAudio`
 * (`Conduit/Voice/HermesVoiceGateway.swift:79-110, 240-260`). Both are plain
 * JSON routes. Live transcription over `/api/audio/transcribe-stream` is
 * ported in `voice/HermesLiveTranscription.kt` and opened through
 * [VoiceBackend.openLiveTranscription], so partial words appear while you
 * speak. Streaming speech over `/api/audio/speak-stream` is not ported, so a
 * reply is spoken once it has been made whole.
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
}

class HermesVoiceApi(
    private val request: DashboardRequest,
    private val profile: () -> String,
    /** Opens one of Hermes' audio sockets; null when there is no sign-in or it can't be reached. */
    private val openSocket: (suspend (path: String, profile: String, listener: WebSocketListener) -> WebSocket?)? = null,
) : VoiceBackend {

    /** Profiles whose host answered `error` to live transcription: not tried again until the app restarts (iOS `onUnavailable`). */
    private val noLiveTranscription = java.util.Collections.synchronizedSet(mutableSetOf<String>())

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
        val socket = open(HermesLiveTranscription.PATH, name, listener) ?: return null
        val adapter = object : SpeechSocket {
            override fun send(text: String) = socket.send(text)
            override fun send(bytes: ByteArray) = socket.send(bytes.toByteString())
            override fun close() { socket.close(1000, null) }
        }
        val created = HermesLiveTranscription(
            socket = adapter,
            sampleRate = sampleRate,
            onPartial = onPartial,
            onUnavailable = { noLiveTranscription += name },
        )
        live = created
        if (early) created.onTransportFailure()
        return created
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
        val response = withTimeout(HermesSpeech.SPEAK_TIMEOUT_MS) {
            request.request(
                "POST", HermesSpeech.SPEAK_PATH, profile(), emptyList(),
                buildJsonObject { put("text", text) },
            )
        }
        response.errorText()?.let { throw IOException(HermesSpeech.failureMessage(it)) }
        val dataUrl = response.string("data_url") ?: response.string("dataUrl")
        return dataUrl?.let { HermesSpeech.decodeDataUrl(it) }
            ?: throw IOException(tr("Hermes returned invalid fallback audio."))
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.errorText(): String? = string("error")?.takeIf { it.isNotEmpty() }
}
