package app.conduit.android.voice

/**
 * One reply being spoken, ported from iOS `VoiceSpeechStream`
 * (`Conduit/Voice/OnDeviceSpeech.swift`): text is appended as it arrives and
 * audio plays as it is produced.
 */
interface VoiceSpeechStream {
    /** Adds [text] to the reply; the stream may speak whole sentences as they finish. */
    suspend fun append(text: String)

    /** Ends the text and waits for the speech to finish playing. Returns true when streamed PCM played, false when one-shot encoded audio played. */
    suspend fun finish(): Boolean

    /** Stops speech and drops anything not yet played. */
    fun cancel()
}

/**
 * The default backend for a test double or an older backend: buffers the
 * whole reply and asks [speak] for one encoded clip when finished. Keeps the
 * old request/response playback path working through the streaming API.
 */
internal class OneShotSpeechStream(
    private val speak: suspend (String) -> ByteArray,
    private val onEncodedAudio: suspend (ByteArray) -> Unit,
) : VoiceSpeechStream {
    private val lock = Any()
    private val text = StringBuilder()
    private var terminal = false
    private var cancelled = false
    private var error: Throwable? = null

    override suspend fun append(text: String) {
        synchronized(lock) {
            if (cancelled) throw kotlinx.coroutines.CancellationException()
            if (terminal) throw error ?: kotlinx.coroutines.CancellationException()
            this.text.append(text)
        }
    }

    override suspend fun finish(): Boolean {
        val request = synchronized(lock) {
            if (cancelled) throw kotlinx.coroutines.CancellationException()
            if (terminal) error?.let { throw it } ?: return false
            terminal = true
            text.toString()
        }
        if (request.isBlank()) return false
        try {
            val audio = speak(request)
            if (synchronized(lock) { cancelled }) throw kotlinx.coroutines.CancellationException()
            onEncodedAudio(audio)
            if (synchronized(lock) { cancelled }) throw kotlinx.coroutines.CancellationException()
            return false
        } catch (e: Throwable) {
            synchronized(lock) { if (error == null) error = e }
            throw e
        }
    }

    override fun cancel() {
        synchronized(lock) { cancelled = true }
    }
}
