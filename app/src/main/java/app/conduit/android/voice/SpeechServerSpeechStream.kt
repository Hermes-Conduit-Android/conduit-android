package app.conduit.android.voice

import app.conduit.android.data.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.IOException
import java.text.Normalizer
import java.util.Base64
import java.util.Locale

/**
 * One reply spoken by the user's own speech server over the notifier's relay
 * (`/api/plugins/conduit_push/local-live/socket?mode=speak`), ported from iOS
 * `SpeechServerSpeechStream` (`Conduit/Voice/SpeechServerSpeech.swift`).
 *
 * The server speaks what its model address answers. Each finished sentence is
 * sent as a user item plus `response.create`, and the server's transcript is
 * checked against the words sent so a server answering on its own fails the
 * stream instead of playing a conversation. Audio is 24 kHz PCM16 mono.
 */
class SpeechServerSpeechStream(
    private val socket: SpeechSocket,
    private val onStart: (Int) -> Unit,
    private val onPcm16: (ByteArray, Int) -> Unit,
    private val idleTimeoutMs: Long = IDLE_TIMEOUT_MS,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val maxResponseAudioBytes: Int = MAX_RESPONSE_AUDIO_BYTES,
) : VoiceSpeechStream {
    private val lock = Any()
    private val result = CompletableDeferred<Boolean>()
    private val pending = StringBuilder()
    private val queued = ArrayDeque<String>()
    private val pendingAudio = ArrayList<ByteArray>()
    private var pendingAudioBytes = 0
    private var speaking: String? = null
    private var deliveringAudio = false
    private var spokenTranscript = ""
    private var responseHadAudio = false
    private var finishRequested = false
    private var started = false
    private var receivedPCM = false
    private var terminal = false
    private var terminalError: Throwable? = null
    private var lastActivityMs = nowMs()

    init {
        if (!send(sessionUpdate(), afterEnd = true)) {
            fail(IOException(tr("Lost the connection to your speech server.")))
        }
    }

    override suspend fun append(text: String) {
        if (text.isEmpty()) return
        val ready = ArrayList<String>()
        synchronized(lock) {
            if (terminal) throw terminalError ?: CancellationException()
            pending.append(text)
            while (true) {
                val split = splitSentences(pending.toString())
                if (split.ready.isEmpty()) break
                ready += split.ready
                pending.setLength(0)
                pending.append(split.rest)
            }
        }
        for (sentence in ready) enqueue(sentence)
    }

    override suspend fun finish(): Boolean {
        val frames: List<JsonObject>
        val doneNow: Boolean
        synchronized(lock) {
            if (terminal) {
                terminalError?.let { throw it }
                return receivedPCM
            }
            finishRequested = true
            val rest = pending.toString()
            pending.setLength(0)
            if (rest.isNotBlank()) {
                val words = SpokenText.plainMarkdown(rest).trim()
                if (comparable(words).isNotEmpty()) queued.addLast(words)
            }
            frames = nextFramesLocked()
            if (speaking == null && !deliveringAudio && queued.isEmpty()) {
                doneNow = true
            } else {
                lastActivityMs = nowMs()
                doneNow = false
            }
        }
        for (frame in frames) send(frame)
        if (doneNow) {
            val streamed = synchronized(lock) { receivedPCM }
            completeSuccess(streamed)
            return streamed
        }
        return try {
            coroutineScope {
                val idle = launch {
                    while (true) {
                        val wait = synchronized(lock) {
                            if (terminal) return@launch
                            lastActivityMs + idleTimeoutMs - nowMs()
                        }
                        if (wait <= 0L) break
                        delay(wait)
                        if (synchronized(lock) { terminal || nowMs() - lastActivityMs >= idleTimeoutMs }) break
                    }
                    fail(IOException(tr("Your speech server stopped speaking.")))
                }
                try {
                    result.await()
                } finally {
                    idle.cancel()
                }
            }
        } catch (e: CancellationException) {
            if (synchronized(lock) { !terminal }) cancel()
            throw e
        }
    }

    override fun cancel() {
        fail(CancellationException(), cancelResponse = true)
    }

    /** One text frame from the speech server (or the JSON half of a binary frame). */
    fun onText(text: String) {
        synchronized(lock) { lastActivityMs = nowMs() }
        handleFrame(text)
    }

    /** A binary frame from the server; speech-server events are JSON text. */
    fun onBinary(bytes: ByteArray) = onText(String(bytes, Charsets.UTF_8))

    /** The relay socket failed or closed before the reply finished. */
    fun onTransportFailure() = fail(IOException(tr("Lost the connection to your speech server.")))

    fun onClosed() = onTransportFailure()

    private fun handleFrame(text: String) {
        if (synchronized(lock) { terminal }) return
        val frame = try { Json.parseToJsonElement(text) as? JsonObject } catch (_: Exception) { null } ?: return
        when (frame.string("type")) {
            "response.output_audio.delta", "response.audio.delta" -> {
                val delta = frame.string("delta") ?: return
                val pcm = try { Base64.getDecoder().decode(delta) } catch (_: Exception) { return }
                handleSpeech(pcm)
            }
            "response.output_audio_transcript.delta", "response.audio_transcript.delta" -> {
                val delta = frame.string("delta") ?: return
                val pair = synchronized(lock) {
                    if (terminal) return
                    val current = speaking ?: return
                    spokenTranscript += delta
                    current to spokenTranscript
                }
                if (!isReadingBack(pair.second, pair.first)) failNotReadingBack()
            }
            "response.done" -> responseFinished()
            "error" -> {
                val errorObject = frame["error"] as? JsonObject
                val raw = errorObject?.string("message") ?: frame.string("message")
                val message = raw?.let { HermesSpeech.failureMessage(it) }
                    ?: tr("Your speech server couldn't speak the reply.")
                fail(IOException(message))
            }
        }
    }

    private fun handleSpeech(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        var overflow = false
        synchronized(lock) {
            if (terminal || speaking == null) return
            if (pcm.size > maxResponseAudioBytes - pendingAudioBytes) {
                overflow = true
            } else {
                pendingAudio += pcm
                pendingAudioBytes += pcm.size
                responseHadAudio = true
            }
        }
        if (overflow) {
            fail(IOException(tr("Your speech server couldn't speak the reply.")), cancelResponse = true)
        }
    }

    private fun emitVerifiedSpeech(chunks: List<ByteArray>) {
        if (chunks.isEmpty()) return
        val shouldStart = synchronized(lock) {
            if (terminal) return
            if (!started) { started = true; true } else false
        }
        if (shouldStart) {
            try {
                onStart(SAMPLE_RATE)
            } catch (e: CancellationException) {
                fail(e)
                return
            } catch (e: Exception) {
                fail(e)
                return
            }
        }
        for (pcm in chunks) {
            synchronized(lock) {
                if (terminal) return
                receivedPCM = true
            }
            try {
                onPcm16(pcm, SAMPLE_RATE)
            } catch (e: CancellationException) {
                fail(e)
                return
            } catch (e: Exception) {
                fail(e)
                return
            }
        }
    }

    private fun enqueue(raw: String) {
        val words = SpokenText.plainMarkdown(raw).trim()
        if (comparable(words).isEmpty()) return
        val frames = synchronized(lock) {
            if (terminal) return
            queued.addLast(words)
            nextFramesLocked()
        }
        for (frame in frames) send(frame)
    }

    private fun nextFramesLocked(): List<JsonObject> {
        if (terminal || speaking != null || deliveringAudio || queued.isEmpty()) return emptyList()
        val words = queued.removeFirst()
        speaking = words
        spokenTranscript = ""
        responseHadAudio = false
        return listOf(userItem(words), responseCreate())
    }

    private fun responseFinished() {
        var markedFailure: Throwable? = null
        var cancelFirst = false
        var verifiedAudio: List<ByteArray> = emptyList()
        var delivering = false
        var frames: List<JsonObject> = emptyList()
        var completeNow = false
        synchronized(lock) {
            if (terminal) return
            val words = speaking
            if (words != null) {
                when {
                    !responseHadAudio -> {
                        cancelFirst = true
                        markedFailure = IOException(tr("Your speech server couldn't speak the reply."))
                    }
                    comparable(spokenTranscript) != comparable(words) -> {
                        cancelFirst = true
                        markedFailure = mismatchError()
                    }
                }
                if (markedFailure != null) {
                    pendingAudio.clear()
                    pendingAudioBytes = 0
                    terminal = true
                    terminalError = markedFailure
                } else {
                    verifiedAudio = pendingAudio.toList()
                    pendingAudio.clear()
                    pendingAudioBytes = 0
                    speaking = null
                    spokenTranscript = ""
                    responseHadAudio = false
                    deliveringAudio = true
                    delivering = true
                }
            } else {
                frames = nextFramesLocked()
                completeNow = finishRequested && speaking == null && !deliveringAudio && queued.isEmpty()
            }
        }
        val error = markedFailure
        if (error != null) {
            if (cancelFirst) send(responseCancel(), afterEnd = true)
            socket.close()
            result.completeExceptionally(error)
            return
        }
        if (delivering) {
            try {
                emitVerifiedSpeech(verifiedAudio)
            } finally {
                synchronized(lock) {
                    deliveringAudio = false
                    if (!terminal) {
                        frames = nextFramesLocked()
                        completeNow = finishRequested && speaking == null && queued.isEmpty()
                    }
                }
            }
        }
        if (synchronized(lock) { terminal }) return
        for (frame in frames) send(frame)
        if (completeNow) completeSuccess(synchronized(lock) { receivedPCM })
    }

    private fun failNotReadingBack() {
        fail(mismatchError(), cancelResponse = true)
    }

    private fun mismatchError(): IOException = IOException(
        tr("Your speech server answered instead of reading the reply. Set its model address to the one in Conduit's voice settings."),
    )

    private fun send(frame: JsonObject, afterEnd: Boolean = false): Boolean {
        val allowed = synchronized(lock) { afterEnd || !terminal }
        if (!allowed) return false
        val encoded = frame.toString()
        val ok = try {
            socket.send(encoded)
        } catch (_: Exception) {
            false
        }
        if (!ok && !afterEnd) fail(IOException(tr("Lost the connection to your speech server.")))
        return ok
    }

    private fun completeSuccess(value: Boolean) {
        synchronized(lock) {
            if (terminal) return
            pendingAudio.clear()
            pendingAudioBytes = 0
            terminal = true
            terminalError = null
        }
        socket.close()
        result.complete(value)
    }

    private fun fail(error: Throwable, cancelResponse: Boolean = false) {
        var sendCancel = false
        synchronized(lock) {
            if (terminal) return
            pendingAudio.clear()
            pendingAudioBytes = 0
            terminal = true
            terminalError = error
            sendCancel = cancelResponse && speaking != null
        }
        if (sendCancel) send(responseCancel(), afterEnd = true)
        socket.close()
        result.completeExceptionally(error)
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    companion object {
        const val PATH = "/api/plugins/conduit_push/local-live/socket"
        const val SAMPLE_RATE = 24_000
        const val MAXIMUM_CHUNK_CHARACTERS = 280
        const val IDLE_TIMEOUT_MS = 20_000L

        /** Per-sentence PCM verification budget (~87 s of 24 kHz 16-bit mono PCM). */
        const val MAX_RESPONSE_AUDIO_BYTES = 4 * 1024 * 1024

        data class SentenceSplit(val ready: String, val rest: String) {
            val first: String get() = ready
            val second: String get() = rest
        }

        fun sessionUpdate(): JsonObject {
            val format = buildJsonObject {
                put("type", "audio/pcm")
                put("rate", SAMPLE_RATE)
            }
            val turnDetection = buildJsonObject {
                put("type", "server_vad")
                put("create_response", false)
                put("interrupt_response", false)
            }
            val input = buildJsonObject {
                put("format", format)
                put("turn_detection", turnDetection)
            }
            val output = buildJsonObject { put("format", format) }
            val session = buildJsonObject {
                put("type", "realtime")
                put("output_modalities", buildJsonArray { add(JsonPrimitive("audio")) })
                put("audio", buildJsonObject {
                    put("input", input)
                    put("output", output)
                })
            }
            return buildJsonObject {
                put("type", "session.update")
                put("session", session)
            }
        }

        fun userItem(text: String): JsonObject = buildJsonObject {
            put("type", "conversation.item.create")
            put("item", buildJsonObject {
                put("type", "message")
                put("role", "user")
                put("content", buildJsonArray {
                    add(buildJsonObject {
                        put("type", "input_text")
                        put("text", text)
                    })
                })
            })
        }

        fun responseCreate(): JsonObject = buildJsonObject { put("type", "response.create") }

        fun responseCancel(): JsonObject = buildJsonObject { put("type", "response.cancel") }

        /**
         * The first whole sentence in [text] and the rest still streaming in.
         * A sentence ends at a newline or 。！？, or at . ! ? … followed by
         * whitespace (so "3.5" stays whole); a run past 280 characters is cut
         * at its last space, or anywhere when it has none.
         */
        fun splitSentences(text: String): SentenceSplit {
            val searchLimit = minOf(text.length, MAXIMUM_CHUNK_CHARACTERS)
            var index = 0
            while (index < searchLimit) {
                val c = text[index]
                val next = index + 1
                if (c == '\n' || c == '\r' || c in "。！？") {
                    return SentenceSplit(text.substring(0, next), text.substring(next))
                }
                if (c in ".!?…" && next < text.length && text[next].isWhitespace()) {
                    return SentenceSplit(text.substring(0, next), text.substring(next))
                }
                index = next
            }
            if (text.length > MAXIMUM_CHUNK_CHARACTERS) {
                val limit = MAXIMUM_CHUNK_CHARACTERS
                val space = text.lastIndexOf(' ', limit - 1)
                var split = if (space > 0) space else limit
                if (space <= 0 &&
                    split in 1 until text.length &&
                    Character.isHighSurrogate(text[split - 1]) &&
                    Character.isLowSurrogate(text[split])
                ) {
                    split--
                }
                return SentenceSplit(text.substring(0, split), text.substring(split))
            }
            return SentenceSplit("", text)
        }

        /** Letters and digits only, folded for case, diacritics and full-width forms. */
        fun comparable(text: String): String {
            val folded = Normalizer.normalize(text, Normalizer.Form.NFKD)
                .replace(Regex("\\p{Mn}+"), "")
                .lowercase(Locale.ROOT)
            val out = StringBuilder()
            var i = 0
            while (i < folded.length) {
                val cp = folded.codePointAt(i)
                if (Character.isLetterOrDigit(cp)) out.appendCodePoint(cp)
                i += Character.charCount(cp)
            }
            return out.toString()
        }

        /** Whether [transcript], so far, is the server reading [words] back. */
        fun isReadingBack(transcript: String, words: String): Boolean =
            comparable(words).startsWith(comparable(transcript))
    }
}
