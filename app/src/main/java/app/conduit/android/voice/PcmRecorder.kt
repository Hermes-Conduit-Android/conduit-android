package app.conduit.android.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import java.io.ByteArrayOutputStream

/**
 * Records the microphone as 16 kHz mono 16-bit PCM, the format iOS records
 * for Hermes (`DictationRecognizers.swift`, "16 kHz mono PCM16"), until
 * [stop]. The caller holds RECORD_AUDIO. A thread reads into memory; the
 * clip is capped at [MAXIMUM_SECONDS] (iOS `VoiceMessageRecorder.maximumDuration`).
 *
 * The microphone is opened from [MicInputPolicy.SOURCES]: `VOICE_RECOGNITION`
 * first, then `VOICE_COMMUNICATION`, then `MIC`. Some devices open the first
 * source and then deliver nothing but zeros (issue #220, Xiaomi 14T Pro on
 * Android 16, where the same microphone records fine through
 * `VOICE_COMMUNICATION`); [MicInputPolicy.step] decides when a source is dead
 * so the next one can be tried, and [onDeadInput] fires when every source has
 * been tried and none carried audio. Without that signal the caller would sit
 * on "Listening" with a flat level forever, which is exactly the bug.
 */
class PcmRecorder(
    private val onLevel: (Float) -> Unit = {},
    /** Each slice as it is read (for Hermes' live transcription socket). */
    private val onChunk: (ByteArray) -> Unit = {},
    /**
     * Every source opened but none delivered audio: the input is dead, not
     * merely quiet. Called once, on the recorder thread, after the read loop
     * has stopped; the caller surfaces an error instead of staying on
     * "Listening".
     */
    private val onDeadInput: () -> Unit = {},
) {
    private val capture = ActiveCapture<AudioRecord> {
        runCatching { it.stop() }
        it.release()
    }
    private var thread: Thread? = null
    private val out = ByteArrayOutputStream()
    @Volatile
    private var deadInputReported = false

    /** Opens the microphone and starts reading; false when it can't be opened. */
    @SuppressLint("MissingPermission")
    fun start(onLimit: () -> Unit = {}): Boolean {
        val first = openNext(0)
        if (first == null) {
            Log.w(VOICE_LOG_TAG, "PcmRecorder no source opened")
            return false
        }
        capture.begin(first.first)
        thread = Thread({ readLoop(first.second, onLimit) }, "conduit-pcm-recorder").also { it.start() }
        return true
    }

    /** Ends the recording and returns everything captured. */
    fun stop(): ByteArray {
        capture.markStopped()
        thread?.join(500)
        thread = null
        capture.releaseCurrent()
        return synchronized(out) { out.toByteArray() }
    }

    /** Drops the recording. */
    fun cancel() {
        stop()
    }

    @SuppressLint("MissingPermission")
    private fun open(index: Int): AudioRecord? {
        val minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minimum <= 0) return null
        val r = try {
            AudioRecord(
                MicInputPolicy.SOURCES[index],
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minimum, SAMPLE_RATE / 2),
            )
        } catch (e: Exception) {
            return null
        }
        if (r.state != AudioRecord.STATE_INITIALIZED) {
            r.release()
            return null
        }
        try {
            r.startRecording()
        } catch (e: Exception) {
            r.release()
            return null
        }
        return r
    }

    private fun readLoop(startIndex: Int, onLimit: () -> Unit) {
        val buffer = ByteArray(SAMPLE_RATE / 5)
        val limit = SAMPLE_RATE * 2 * MAXIMUM_SECONDS
        var index = startIndex
        var attemptStartedAt = System.currentTimeMillis()
        var sawAudio = false
        while (capture.isRunning) {
            val r = capture.current() ?: return
            val n = try {
                r.read(buffer, 0, buffer.size)
            } catch (e: Exception) {
                -1
            }
            if (!capture.isRunning) return
            if (n > 0) {
                if (hasAudio(buffer, n)) sawAudio = true
                synchronized(out) { out.write(buffer, 0, n) }
                onLevel(level(buffer, n))
                onChunk(buffer.copyOf(n))
                if (synchronized(out) { out.size() } >= limit) {
                    capture.markStopped()
                    onLimit()
                    return
                }
            }
            val elapsed = System.currentTimeMillis() - attemptStartedAt
            when (MicInputPolicy.step(index, elapsed, sawAudio, n > 0)) {
                MicInputPolicy.Step.KEEP -> Unit
                MicInputPolicy.Step.NEXT_SOURCE -> {
                    Log.w(VOICE_LOG_TAG, "PcmRecorder dead input, switching source index=$index elapsedMs=$elapsed")
                    // Release the dead input first: most devices allow only one
                    // active capture at a time, so opening the next source while
                    // this one still records would fail.
                    capture.releaseCurrent()
                    val next = openNext(index + 1)
                    if (next == null) {
                        if (capture.isRunning) reportDeadInput()
                        return
                    }
                    if (!capture.publish(next.first)) return
                    index = next.second
                    attemptStartedAt = System.currentTimeMillis()
                    sawAudio = false
                }
                MicInputPolicy.Step.FAIL -> {
                    reportDeadInput()
                    return
                }
            }
        }
    }

    /** The first source from [from] that opens, with its index, or null when none does. */
    private fun openNext(from: Int): Pair<AudioRecord, Int>? {
        for (index in from until MicInputPolicy.SOURCES.size) {
            val opened = open(index)
            if (opened != null) {
                Log.i(VOICE_LOG_TAG, "PcmRecorder opened index=$index source=${MicInputPolicy.SOURCES[index]}")
                return opened to index
            }
            Log.w(VOICE_LOG_TAG, "PcmRecorder open failed index=$index source=${MicInputPolicy.SOURCES[index]}")
        }
        return null
    }

    private fun reportDeadInput() {
        capture.markStopped()
        if (deadInputReported) return
        deadInputReported = true
        Log.w(VOICE_LOG_TAG, "PcmRecorder reportDeadInput")
        onDeadInput()
    }

    /** Whether any sample in [n] bytes is non-zero (silence from a dead source is all zeros). */
    private fun hasAudio(buffer: ByteArray, n: Int): Boolean {
        var i = 0
        while (i + 1 < n) {
            if (buffer[i].toInt() != 0 || buffer[i + 1].toInt() != 0) return true
            i += 2
        }
        return false
    }

    private fun level(buffer: ByteArray, n: Int): Float {
        var peak = 0
        var i = 0
        while (i + 1 < n) {
            val s = (buffer[i].toInt() and 0xFF) or (buffer[i + 1].toInt() shl 8)
            peak = maxOf(peak, Math.abs(s.toShort().toInt()))
            i += 2
        }
        return peak / 32768f
    }

    companion object {
        const val SAMPLE_RATE = 16_000
        /** As iOS' `VoiceMessageRecorder.maximumDuration`: 15 minutes. */
        const val MAXIMUM_SECONDS = 15 * 60
    }
}

/**
 * Synchronizes [PcmRecorder]'s active capture handle with [PcmRecorder.stop] so
 * a source switch racing shutdown cannot publish an unowned recorder or release
 * one twice. Generic over [T] so the shutdown race unit-tests on the JVM.
 */
internal class ActiveCapture<T : Any>(private val release: (T) -> Unit) {
    private val lock = Any()
    private var running = false
    private var current: T? = null

    val isRunning: Boolean get() = synchronized(lock) { running }

    fun begin(initial: T) = synchronized(lock) {
        running = true
        current = initial
    }

    fun current(): T? = synchronized(lock) { if (running) current else null }

    fun releaseCurrent() {
        val old = synchronized(lock) { current.also { current = null } }
        if (old != null) release(old)
    }

    /** Publishes [next] while running; otherwise releases [next] and returns false. */
    fun publish(next: T): Boolean {
        val accepted = synchronized(lock) {
            if (running) {
                current = next
                true
            } else {
                false
            }
        }
        if (!accepted) release(next)
        return accepted
    }

    fun markStopped() = synchronized(lock) { running = false }
}

/**
 * Which microphone source to open, and when an opened one is dead. Pure so the
 * fallback can be unit-tested without an `AudioRecord` (issue #220).
 *
 * A source is dead when its read fails (a negative or zero read means the
 * record stopped delivering) or when it has delivered only zeros for
 * [DEAD_INPUT_MILLIS]. One switch per source, never a loop: the last source
 * failing is a failure, not another retry.
 */
internal object MicInputPolicy {
    val SOURCES: List<Int> = listOf(
        MediaRecorder.AudioSource.VOICE_RECOGNITION,
        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        MediaRecorder.AudioSource.MIC,
    )

    /** How long an opened source may deliver only zeros before it counts as dead. */
    const val DEAD_INPUT_MILLIS = 1_800L

    enum class Step { KEEP, NEXT_SOURCE, FAIL }

    fun step(
        index: Int,
        elapsedMillis: Long,
        sawAudio: Boolean,
        lastReadPositive: Boolean,
        sources: Int = SOURCES.size,
    ): Step {
        if (sawAudio) return Step.KEEP
        val dead = !lastReadPositive || elapsedMillis >= DEAD_INPUT_MILLIS
        if (!dead) return Step.KEEP
        return if (index + 1 < sources) Step.NEXT_SOURCE else Step.FAIL
    }
}
