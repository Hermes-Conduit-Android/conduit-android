package app.conduit.android.voice

import app.conduit.android.data.VoiceBackend
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** The slice of a WebSocket the Hermes speech streams use, so tests can script one. */
interface SpeechSocket {
    /** Queues a text frame; false when the socket is closed. */
    fun send(text: String): Boolean
    fun send(bytes: ByteArray): Boolean
    fun close()
}

/**
 * Live speech to text over Hermes' `/api/audio/transcribe-stream` socket
 * (`stt.streaming`), ported from iOS `HermesLiveTranscription`
 * (`Conduit/Voice/HermesLiveTranscription.swift`). Conduit sends
 * `{"sample_rate": N}`, then binary PCM16 frames, then `{"eos": true}`; Hermes
 * answers `partial` frames while it recognizes speech and one `final`, or an
 * `error`, after which the recording is uploaded as before.
 *
 * An `error` frame before any partial and before the end of speech means this
 * profile has no live STT, so [onUnavailable] tells the caller to stop opening
 * it. A transport failure (a blip, a Hermes without the socket) only sends this
 * utterance to the upload; the next one tries again.
 *
 * The socket's owner forwards what it receives to [onText] and its failure or
 * close to [onTransportFailure]. Thread-safe.
 */
class HermesLiveTranscription(
    private val socket: SpeechSocket,
    sampleRate: Int,
    private val finishTimeoutMs: Long = FINISH_TIMEOUT_MS,
    private val onPartial: (String) -> Unit,
    private val onUnavailable: () -> Unit,
) {
    private sealed class Outcome {
        data class Final(val text: String) : Outcome()
        data object Failed : Outcome()
        /** Hermes answered `error`: no live STT here. */
        data object Refused : Outcome()
    }

    private val result = CompletableDeferred<Outcome>()
    internal val receiving: Boolean get() = !result.isCompleted
    private val lock = Any()
    private var sawPartial = false
    private var ended = false

    init {
        socket.send("""{"sample_rate":$sampleRate}""")
    }

    /** A PCM16 frame of the recording. */
    fun push(pcm16: ByteArray) {
        synchronized(lock) { if (ended || result.isCompleted || pcm16.isEmpty()) return }
        if (!socket.send(pcm16)) resolve(Outcome.Failed)
    }

    /** A frame from Hermes. */
    fun onText(text: String) {
        val frame = try { Json.parseToJsonElement(text) as? JsonObject } catch (_: Exception) { null } ?: return
        when ((frame["type"] as? JsonPrimitive)?.contentOrNull) {
            "partial" -> {
                val words = ((frame["text"] as? JsonPrimitive)?.contentOrNull ?: "").trim()
                if (words.isEmpty() || result.isCompleted) return
                synchronized(lock) { sawPartial = true }
                onPartial(words)
            }
            "final" -> resolve(Outcome.Final((frame["transcript"] as? JsonPrimitive)?.contentOrNull ?: ""))
            "error" -> resolve(Outcome.Refused)
        }
    }

    /** The socket failed or closed without a final. */
    fun onTransportFailure() = resolve(Outcome.Failed)

    /**
     * The final transcript, or null when the upload must be used instead (an
     * error, an empty result, or no answer within the timeout).
     */
    suspend fun finish(): String? {
        if (result.isCompleted) return transcript(result.await())
        val first = synchronized(lock) { (!ended).also { ended = true } }
        // One caller per session; a second waits for nothing.
        if (!first) return null
        socket.send("""{"eos":true}""")
        val outcome = try {
            withTimeoutOrNull(finishTimeoutMs) { result.await() } ?: Outcome.Failed.also { resolve(it) }
        } catch (e: CancellationException) {
            cancel()
            throw e
        }
        return transcript(outcome)
    }

    fun cancel() {
        synchronized(lock) { ended = true }
        resolve(Outcome.Failed)
    }

    private fun resolve(outcome: Outcome) {
        val refusedLive: Boolean
        synchronized(lock) {
            if (!result.complete(outcome)) return
            refusedLive = outcome is Outcome.Refused && !sawPartial && !ended
        }
        if (refusedLive) onUnavailable()
        socket.close()
    }

    /** Hermes' own clients fall back to the recording on an empty live result. */
    private fun transcript(outcome: Outcome): String? =
        (outcome as? Outcome.Final)?.text?.trim()?.takeIf { it.isNotEmpty() }

    companion object {
        const val FINISH_TIMEOUT_MS = 10_000L
        const val PATH = "/api/audio/transcribe-stream"
    }
}

/** Buffers PCM16 slices while Hermes' live transcription socket opens, then streams them in order. */
internal class HermesLiveFeed(
    scope: CoroutineScope,
    hermes: VoiceBackend,
    sampleRate: Int,
    onPartial: (String) -> Unit,
) {
    private val held = mutableListOf<ByteArray>()
    private var live: HermesLiveTranscription? = null
    val receiving: Boolean get() = synchronized(this) { live?.receiving == true }
    private var openDone = false
    private var cancelled = false
    private val opening: Job = scope.launch {
        val opened = try { hermes.openLiveTranscription(sampleRate, onPartial) }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
        synchronized(this@HermesLiveFeed) {
            openDone = true
            if (cancelled) { opened?.cancel(); return@launch }
            live = opened
            held.forEach { opened?.push(it) }
            held.clear()
        }
    }

    fun push(chunk: ByteArray) = synchronized(this) {
        live?.push(chunk) ?: if (!cancelled && !openDone) held += chunk else Unit
    }

    suspend fun finish(): String? = try {
        opening.join()
        synchronized(this) { live }?.finish()
    } catch (e: CancellationException) {
        cancel()
        throw e
    }

    fun cancel() {
        synchronized(this) { cancelled = true; openDone = true; held.clear(); live?.cancel(); live = null }
        opening.cancel()
    }
}
