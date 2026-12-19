package app.conduit.android.voice

import kotlinx.coroutines.CancellationException

/**
 * A speech stream whose primary voice (Hermes or the user's speech server)
 * falls back to this phone's voice when it fails before any audio played,
 * ported from iOS `FallbackSpeechStream` (`Conduit/Voice/OnDeviceSpeech.swift`).
 * Text is buffered so the phone voice can speak the whole reply; audio that
 * already started is never replayed.
 */
class FallbackSpeechStream private constructor(
    private val openOnDevice: ((Int) -> Unit, (ByteArray, Int) -> Unit) -> VoiceSpeechStream,
    private val onFallback: (Throwable) -> Unit,
    private val onStart: (Int) -> Unit,
    private val onPcm16: (ByteArray, Int) -> Unit,
    private val hasStartedPlayback: (() -> Boolean)?,
    private val onDiscardPendingAudio: () -> Boolean,
) : VoiceSpeechStream {
    private val lock = Any()
    private val buffered = StringBuilder()
    private var current: VoiceSpeechStream? = null
    private var primaryError: Throwable? = null
    private var audioStarted = false
    private var usingFallback = false
    private var cancelled = false

    override suspend fun append(text: String) {
        if (synchronized(lock) { cancelled }) throw CancellationException()
        var target: VoiceSpeechStream? = null
        synchronized(lock) {
            buffered.append(text)
            if (usingFallback) target = current
            else if (primaryError != null || current == null) return
            else target = current
        }
        try {
            target?.append(text)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (synchronized(lock) { usingFallback }) throw e
            primaryFailed(e)
        }
    }

    override suspend fun finish(): Boolean {
        if (synchronized(lock) { cancelled }) throw CancellationException()
        if (!synchronized(lock) { usingFallback } && synchronized(lock) { primaryError != null }) {
            switchToOnDevice()
        }
        val stream = synchronized(lock) { current } ?: throw synchronized(lock) { primaryError } ?: CancellationException()
        return try {
            val streamed = stream.finish()
            synchronized(lock) { buffered.setLength(0) }
            streamed
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (synchronized(lock) { usingFallback }) throw e
            primaryFailed(e)
            switchToOnDevice()
            val fallback = synchronized(lock) { current } ?: throw CancellationException()
            val streamed = fallback.finish()
            synchronized(lock) { buffered.setLength(0) }
            streamed
        }
    }

    override fun cancel() {
        val stream: VoiceSpeechStream?
        synchronized(lock) {
            if (cancelled) return
            cancelled = true
            stream = current
        }
        stream?.cancel()
    }

    private fun hasAudioStarted(): Boolean =
        synchronized(lock) { audioStarted } || (hasStartedPlayback?.invoke() == true)

    private fun primaryFailed(error: Throwable) {
        if (error is CancellationException) throw error
        val played = hasAudioStarted()
        synchronized(lock) {
            if (cancelled || usingFallback || played) throw error
            primaryError = error
        }
    }

    private suspend fun switchToOnDevice() {
        val error = synchronized(lock) {
            val failed = primaryError ?: return
            if (usingFallback || cancelled) return
            failed
        }
        synchronized(lock) { current }?.cancel()
        val alreadyPlayed = hasAudioStarted() || onDiscardPendingAudio()
        if (alreadyPlayed) throw error
        val saved = synchronized(lock) {
            if (cancelled) throw CancellationException()
            if (usingFallback) return
            usingFallback = true
            buffered.toString()
        }
        onFallback(error)
        if (synchronized(lock) { cancelled }) throw CancellationException()
        val fallback = openOnDevice(onStart, onPcm16)
        synchronized(lock) { current = fallback }
        if (synchronized(lock) { cancelled }) {
            fallback.cancel()
            throw CancellationException()
        }
        if (saved.isNotEmpty()) fallback.append(saved)
    }

    companion object {
        /**
         * Opens [primary] with callbacks wrapped to notice playback start,
         * returning a stream that falls back to [onDevice] before any audio
         * actually played. A primary that fails to open is not an error here:
         * its buffered text is spoken on the phone when [finish] is called.
         */
        suspend fun open(
            primary: suspend (
                onStart: (Int) -> Unit,
                onPcm16: (ByteArray, Int) -> Unit,
                onEncodedAudio: suspend (ByteArray) -> Unit,
            ) -> VoiceSpeechStream,
            onDevice: (onStart: (Int) -> Unit, onPcm16: (ByteArray, Int) -> Unit) -> VoiceSpeechStream,
            onStart: (Int) -> Unit,
            onPcm16: (ByteArray, Int) -> Unit,
            onEncodedAudio: suspend (ByteArray) -> Unit,
            onFallback: (Throwable) -> Unit = {},
            hasStartedPlayback: (() -> Boolean)? = null,
            onDiscardPendingAudio: () -> Boolean = { false },
        ): VoiceSpeechStream {
            val stream = FallbackSpeechStream(
                openOnDevice = onDevice,
                onFallback = onFallback,
                onStart = onStart,
                onPcm16 = onPcm16,
                hasStartedPlayback = hasStartedPlayback,
                onDiscardPendingAudio = onDiscardPendingAudio,
            )
            try {
                stream.current = primary(
                    { rate -> onStart(rate) },
                    { pcm, rate ->
                        if (hasStartedPlayback == null && pcm.isNotEmpty()) {
                            synchronized(stream.lock) { stream.audioStarted = true }
                        }
                        onPcm16(pcm, rate)
                    },
                    { data ->
                        if (hasStartedPlayback == null && data.isNotEmpty()) {
                            synchronized(stream.lock) { stream.audioStarted = true }
                        }
                        onEncodedAudio(data)
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                synchronized(stream.lock) { stream.primaryError = e }
            }
            return stream
        }
    }
}
