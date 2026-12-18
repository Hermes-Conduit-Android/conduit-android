package app.conduit.android.voice

import app.conduit.android.data.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import java.io.IOException

/**
 * Streaming Hermes speech over `/api/audio/speak-stream`, ported from iOS
 * `HermesSpeechStream` (`Conduit/Voice/HermesVoiceGateway.swift`). Text goes
 * up as `{"text": ...}` frames and `{"done": true}`; 16-bit mono PCM comes back
 * in binary frames, with `start`, `end`, `fallback` and `error` control frames.
 *
 * Before any PCM arrives, a refused socket, send failure, dead path, `fallback`
 * frame or post-finish idle timeout switches to one-shot `POST /api/audio/speak`
 * through [fallback]. After PCM has played, a failure is reported so nothing
 * already heard is replayed. The socket's owner forwards frames to [onText] /
 * [onBinary] and its failure or close to [onTransportFailure].
 */
class HermesSpeechStream(
    private val socket: SpeechSocket,
    private val fallback: suspend (String) -> ByteArray,
    private val onStart: (Int) -> Unit,
    private val onPcm16: (ByteArray, Int) -> Unit,
    private val onEncodedAudio: suspend (ByteArray) -> Unit,
    private val finishIdleTimeoutMs: Long = FINISH_IDLE_TIMEOUT_MS,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val hasStartedPlayback: (() -> Boolean)? = null,
    private val onDiscardPendingAudio: () -> Unit = {},
) : VoiceSpeechStream {
    private val lock = Any()
    private val result = CompletableDeferred<Boolean>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val allText = StringBuilder()
    private var receivedPCM = false
    private var started = false
    private var sampleRate = SAMPLE_RATE
    private var terminal = false
    private var terminalError: Throwable? = null
    private var fallbackMode = false
    private var fallbackAttempted = false
    private var finishRequested = false
    private var cancelledByClient = false
    private var pathLost = false
    private var lastActivityMs = nowMs()
    @Volatile private var idleJob: Job? = null
    @Volatile private var fallbackJob: Job? = null

    override suspend fun append(text: String) {
        if (text.isEmpty()) return
        synchronized(lock) {
            if (cancelledByClient) throw CancellationException()
            terminalError?.let { throw it }
            if (terminal) throw CancellationException()
            allText.append(text)
            if (fallbackMode) return
        }
        if (sendText(buildJsonObject { put("text", text) })) return
        val played = hasPlayedAudio()
        val error = synchronized(lock) {
            if (cancelledByClient) throw CancellationException()
            terminalError?.let { throw it }
            if (terminal) throw CancellationException()
            if (played) IOException(tr("Lost the connection to Hermes speech."))
            else {
                // The socket never carried speech (a refused handshake or an
                // early drop). The text is already kept for the one-shot fallback.
                fallbackMode = true
                null
            }
        }
        if (error != null) {
            fail(error)
            throw error
        }
        onDiscardPendingAudio()
        socket.close()
        if (synchronized(lock) { finishRequested }) launchFallbackIfNeeded()
    }

    override suspend fun finish(): Boolean {
        synchronized(lock) {
            if (terminal) {
                terminalError?.let { throw it }
                return receivedPCM
            }
            if (cancelledByClient) throw CancellationException()
            finishRequested = true
        }
        if (synchronized(lock) { pathLost }) {
            val error = IOException(tr("Lost the connection to Hermes speech."))
            fail(error)
            throw error
        }
        if (synchronized(lock) { fallbackMode }) {
            launchFallbackIfNeeded()
            return awaitResult()
        }
        val sendFailure: Throwable? = try {
            if (sendText(buildJsonObject { put("done", true) })) null
            else IOException(tr("Lost the connection to Hermes speech."))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            e
        }
        if (sendFailure != null) {
            finishSendFailed(sendFailure)
        } else {
            armFinishIdleTimeout()
        }
        return awaitResult()
    }

    override fun cancel() {
        synchronized(lock) {
            if (cancelledByClient || terminal) return
            cancelledByClient = true
        }
        idleJob?.cancel(); idleJob = null
        fallbackJob?.cancel(); fallbackJob = null
        completeFailure(CancellationException())
    }

    /** One text frame from Hermes. */
    fun onText(text: String) {
        markActivity()
        if (synchronized(lock) { terminal || cancelledByClient || fallbackMode }) return
        val frame = try { Json.parseToJsonElement(text) as? JsonObject } catch (_: Exception) { null } ?: return
        handleControl(frame)
    }

    /** One binary frame from Hermes: PCM, or a JSON control object sent in a binary frame. */
    fun onBinary(bytes: ByteArray) {
        markActivity()
        if (bytes.isEmpty()) return
        if (synchronized(lock) { terminal || cancelledByClient || fallbackMode }) return
        if (bytes[0] == '{'.code.toByte()) {
            val control = try { Json.parseToJsonElement(String(bytes, Charsets.UTF_8)) as? JsonObject } catch (_: Exception) { null }
            val type = (control?.get("type") as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
            if (control != null && type != null) {
                handleControl(control)
                return
            }
        }
        emitPcm(bytes)
    }

    /** The socket failed, closed early, or its keepalive ping went unanswered. */
    fun onTransportFailure() {
        val played = hasPlayedAudio()
        val lostAfterAudio: Boolean
        val fallbackNow: Boolean
        val enteredFallback: Boolean
        synchronized(lock) {
            if (terminal || cancelledByClient || fallbackMode) return
            if (played) {
                if (!finishRequested) {
                    pathLost = true
                    return
                }
                lostAfterAudio = true
                fallbackNow = false
                enteredFallback = false
            } else {
                fallbackMode = true
                lostAfterAudio = false
                fallbackNow = finishRequested
                enteredFallback = true
            }
        }
        if (enteredFallback) onDiscardPendingAudio()
        if (lostAfterAudio) {
            fail(IOException(tr("Lost the connection to Hermes speech.")))
        } else if (fallbackNow) {
            launchFallbackIfNeeded()
        }
    }

    private fun hasPlayedAudio(): Boolean = hasStartedPlayback?.invoke() ?: synchronized(lock) { receivedPCM }

    /** Alias for the socket's close callback. */
    fun onClosed() = onTransportFailure()

    private fun markActivity() {
        synchronized(lock) {
            lastActivityMs = nowMs()
            if (pathLost && !terminal && !cancelledByClient) pathLost = false
        }
    }

    private fun handleControl(frame: JsonObject) {
        val type = (frame["type"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        if (type != "fallback" && synchronized(lock) { terminal || cancelledByClient || fallbackMode }) return
        when (type) {
            "start" -> {
                val rate = ((frame["sample_rate"] as? JsonPrimitive)?.doubleOrNull
                    ?: (frame["sampleRate"] as? JsonPrimitive)?.doubleOrNull)?.toInt()?.takeIf { it > 0 } ?: SAMPLE_RATE
                synchronized(lock) {
                    sampleRate = rate
                    if (terminal || cancelledByClient || fallbackMode) return
                }
                ensureStarted(rate)
            }
            "end" -> completeSuccess(synchronized(lock) { receivedPCM })
            "fallback" -> {
                val played = hasPlayedAudio()
                var lostAfterAudio = false
                val startNow = synchronized(lock) {
                    if (terminal || cancelledByClient || fallbackMode) return
                    if (played) {
                        lostAfterAudio = true
                        false
                    } else {
                        fallbackMode = true
                        finishRequested
                    }
                }
                if (lostAfterAudio) {
                    fail(IOException(tr("Lost the connection to Hermes speech.")))
                    return
                }
                onDiscardPendingAudio()
                socket.close()
                if (startNow) launchFallbackIfNeeded()
            }
            "error" -> {
                val message = (frame["message"] as? JsonPrimitive)?.contentOrNull
                fail(IOException(HermesSpeech.failureMessage(message.orEmpty())))
            }
        }
    }

    private fun emitPcm(bytes: ByteArray) {
        val rate: Int
        val wasStarted: Boolean
        synchronized(lock) {
            if (terminal || cancelledByClient || fallbackMode) return
            rate = sampleRate
            wasStarted = started
        }
        ensureStarted(rate)
        if (!wasStarted) {
            // ensureStarted may have failed the stream (onStart threw).
            if (synchronized(lock) { terminal || cancelledByClient }) return
        }
        synchronized(lock) {
            if (terminal || cancelledByClient || fallbackMode) return
            receivedPCM = true
        }
        try {
            onPcm16(bytes, rate)
        } catch (e: CancellationException) {
            fail(e)
            return
        } catch (e: Exception) {
            fail(e)
            return
        }
    }

    private fun ensureStarted(rate: Int) {
        val call: Boolean
        synchronized(lock) {
            if (terminal || cancelledByClient) return
            call = !started
            if (call) started = true
        }
        if (!call) return
        try {
            onStart(rate)
        } catch (e: CancellationException) {
            fail(e)
        } catch (e: Exception) {
            fail(e)
        }
    }

    private fun sendText(frame: JsonObject): Boolean {
        val encoded = try {
            frame.toString()
        } catch (e: Exception) {
            throw IOException(tr("Could not encode speech request."))
        }
        return socket.send(encoded)
    }

    private fun finishSendFailed(error: Throwable) {
        val played = hasPlayedAudio()
        val pcm = synchronized(lock) {
            if (terminal || cancelledByClient) return
            if (played) true else {
                fallbackMode = true
                false
            }
        }
        if (pcm) fail(error) else {
            onDiscardPendingAudio()
            socket.close()
            launchFallbackIfNeeded()
        }
    }

    private fun armFinishIdleTimeout() {
        synchronized(lock) {
            if (terminal || cancelledByClient) return
            lastActivityMs = nowMs()
        }
        idleJob?.cancel()
        idleJob = scope.launch {
            while (true) {
                val wait = synchronized(lock) {
                    if (terminal || cancelledByClient) return@launch
                    lastActivityMs + finishIdleTimeoutMs - nowMs()
                }
                if (wait <= 0L) break
                delay(wait)
                if (synchronized(lock) { terminal || cancelledByClient }) return@launch
                if (synchronized(lock) { nowMs() - lastActivityMs >= finishIdleTimeoutMs }) break
            }
            val played = hasPlayedAudio()
            val action = synchronized(lock) {
                if (terminal || cancelledByClient) return@launch
                if (fallbackAttempted) return@launch
                if (played) 1 else {
                    fallbackMode = true
                    2
                }
            }
            if (action == 1) fail(IOException(tr("Hermes speech streaming timed out.")))
            else {
                onDiscardPendingAudio()
                launchFallbackIfNeeded()
            }
        }
    }

    private fun launchFallbackIfNeeded() {
        val text: String
        synchronized(lock) {
            if (terminal || cancelledByClient || fallbackAttempted || !finishRequested) return
            fallbackAttempted = true
            text = allText.toString()
        }
        idleJob?.cancel(); idleJob = null
        fallbackJob = scope.launch {
            try {
                val data = fallback(text)
                if (synchronized(lock) { terminal || cancelledByClient }) throw CancellationException()
                onEncodedAudio(data)
                if (synchronized(lock) { terminal || cancelledByClient }) throw CancellationException()
                completeSuccess(false)
            } catch (e: CancellationException) {
                completeFailure(e)
            } catch (e: Throwable) {
                completeFailure(e)
            }
        }
    }

    private suspend fun awaitResult(): Boolean = try {
        result.await()
    } catch (e: CancellationException) {
        if (synchronized(lock) { !terminal }) cancel()
        throw e
    }

    private fun completeSuccess(value: Boolean) {
        synchronized(lock) {
            if (terminal) return
            terminal = true
            terminalError = null
        }
        idleJob?.cancel(); idleJob = null
        socket.close()
        result.complete(value)
        scope.cancel()
    }

    private fun fail(error: Throwable) = completeFailure(error)

    private fun completeFailure(error: Throwable) {
        synchronized(lock) {
            if (terminal) return
            terminal = true
            terminalError = error
        }
        idleJob?.cancel(); idleJob = null
        socket.close()
        result.completeExceptionally(error)
        scope.cancel()
    }

    companion object {
        const val PATH = "/api/audio/speak-stream"
        const val SAMPLE_RATE = 24_000
        const val FINISH_IDLE_TIMEOUT_MS = 20_000L
    }
}
