package app.conduit.android.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.PlaybackParams
import android.os.SystemClock
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.coroutines.resume

/**
 * Plays streamed 16-bit mono PCM on an [AudioTrack], with live speed,
 * pause/resume and a clean drain before stopping. Replaces iOS' AVAudioEngine
 * playback for Hermes' `speak-stream` and the speech server's Realtime audio.
 * Writes run on one writer thread so socket callbacks never block on audio.
 */
class PcmStreamPlayer(
    private val usage: Int = AudioAttributes.USAGE_MEDIA,
) {
    private val lock = Any()
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "conduit-pcm-player") }
    @Volatile private var track: AudioTrack? = null
    @Volatile private var generation = 0L
    @Volatile private var released = false
    @Volatile private var paused = false
    @Volatile private var drainCancelled = false
    private var rate = 1f
    private var sampleRate = 0
    private var framesWritten = 0L

    @Volatile private var outputPeak = 0f
    @Volatile private var outputPeakAtMillis = 0L

    /** How loud the streamed voice is right now (0..1), decaying after the last chunk. */
    val outputLevel: Float
        get() {
            val peak = outputPeak
            if (peak <= 0f) return 0f
            val elapsed = (SystemClock.elapsedRealtime() - outputPeakAtMillis).coerceAtLeast(0L)
            val remaining = 1f - elapsed.toFloat() / OUTPUT_DECAY_MILLIS
            return if (remaining <= 0f) 0f else peak * remaining
        }

    fun start(sampleRate: Int, rate: Float) {
        val gen: Long
        synchronized(lock) {
            if (released) return
            gen = generation
            this.sampleRate = sampleRate
            this.rate = rate
            framesWritten = 0L
            drainCancelled = false
        }
        submit {
            if (gen != generation || released) return@submit
            track?.let { runCatching { it.stop() }; runCatching { it.release() } }
            val minimum = AudioTrack.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minimum <= 0) return@submit
            val created = try {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(usage)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build(),
                    )
                    .setBufferSizeInBytes(minimum * 2)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            } catch (_: Exception) {
                null
            }
            if (created == null || created.state != AudioTrack.STATE_INITIALIZED) {
                created?.release()
                return@submit
            }
            var discard = false
            var playNow = false
            var speed = 1f
            synchronized(lock) {
                if (gen != generation || released) {
                    discard = true
                } else {
                    speed = rate
                    playNow = !paused
                    track = created
                }
            }
            if (discard) {
                created.release()
                return@submit
            }
            runCatching { created.setPlaybackParams(PlaybackParams().setSpeed(speed)) }
            if (playNow) {
                synchronized(lock) {
                    if (gen == generation && !released) runCatching { created.play() }
                }
            }
        }
    }

    fun enqueue(pcm16: ByteArray) {
        if (pcm16.isEmpty()) return
        outputPeak = peak(pcm16)
        outputPeakAtMillis = SystemClock.elapsedRealtime()
        val gen = generation
        val acceptedBytes = pcm16.size
        submit {
            if (gen != generation || released) return@submit
            val t = track ?: return@submit
            var offset = 0
            while (offset < acceptedBytes && gen == generation && !released) {
                val written = runCatching {
                    t.write(pcm16, offset, acceptedBytes - offset, AudioTrack.WRITE_NON_BLOCKING)
                }.getOrDefault(0)
                when {
                    written > 0 -> offset += written
                    written < 0 -> break
                    else -> try {
                        Thread.sleep(5)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
            if (offset > 0) synchronized(lock) { framesWritten += (offset / 2).toLong() }
        }
    }

    fun setRate(rate: Float) {
        synchronized(lock) { this.rate = rate }
        track?.let { t ->
            runCatching { t.setPlaybackParams(PlaybackParams().setSpeed(rate)) }
            // A paused track starts on some Android releases when given a speed.
            if (paused) runCatching { t.pause() }
        }
    }

    fun pause() {
        synchronized(lock) {
            if (paused) return
            paused = true
        }
        track?.let { runCatching { it.pause() } }
    }

    fun resume() {
        synchronized(lock) {
            if (!paused) return
            paused = false
        }
        track?.let { runCatching { it.play() } }
    }

    /** Waits for every queued chunk to play, then stops the track cleanly without clipping. */
    suspend fun drainAndFinish() = suspendCancellableCoroutine<Unit> { continuation ->
        val gen = generation
        drainCancelled = false
        continuation.invokeOnCancellation { drainCancelled = true }
        try {
            executor.execute {
                try {
                    drainLoop(gen)
                } finally {
                    if (continuation.isActive) continuation.resume(Unit)
                }
            }
        } catch (_: RejectedExecutionException) {
            if (continuation.isActive) continuation.resume(Unit)
        }
    }

    /** Immediately drops queued audio and releases the track. */
    fun stopNow() {
        val old: AudioTrack?
        synchronized(lock) {
            generation++
            released = true
            paused = false
            drainCancelled = true
            framesWritten = 0L
            old = track
            track = null
        }
        outputPeak = 0f
        // Unblock a non-blocking write loop and drop whatever is still sounding.
        old?.let { t ->
            runCatching { t.pause() }
            runCatching { t.flush() }
        }
        if (old != null) {
            try {
                executor.execute {
                    runCatching { old.stop() }
                    runCatching { old.release() }
                }
                executor.shutdown()
            } catch (_: RejectedExecutionException) {
                runCatching { old.stop() }
                runCatching { old.release() }
                executor.shutdownNow()
            }
        } else {
            executor.shutdown()
        }
    }

    private fun drainLoop(gen: Long) {
        val t = synchronized(lock) { track } ?: return
        var playingMs = 0L
        var lastTick = SystemClock.elapsedRealtime()
        while (gen == generation && !released && !drainCancelled) {
            val target = synchronized(lock) { framesWritten }
            val head = runCatching { t.playbackHeadPosition.toLong() and 0xFFFF_FFFFL }.getOrDefault(0L)
            if (paused) {
                lastTick = SystemClock.elapsedRealtime()
                Thread.sleep(10)
                continue
            }
            if (head >= target) break
            val now = SystemClock.elapsedRealtime()
            playingMs += now - lastTick
            lastTick = now
            val sample = synchronized(lock) { sampleRate }
            val speed = synchronized(lock) { rate }.coerceAtLeast(0.5f)
            val expectedMs = if (sample > 0) ((target - head).toDouble() / sample / speed * 1000.0).toLong() else 0L
            if (playingMs > expectedMs + 3000L) break
            try {
                Thread.sleep(10)
            } catch (_: InterruptedException) {
                break
            }
        }
        if (gen == generation && !released && !drainCancelled) runCatching { t.stop() }
    }

    private fun submit(block: () -> Unit) {
        try {
            executor.execute { if (!released) block() }
        } catch (_: RejectedExecutionException) {
            // The stream already stopped.
        }
    }

    private fun peak(pcm: ByteArray): Float {
        var peak = 0
        var i = 0
        while (i + 1 < pcm.size) {
            val sample = (pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)
            val v = kotlin.math.abs(sample.toShort().toInt())
            if (v > peak) peak = v
            i += 2
        }
        return (peak / 32768f).coerceIn(0f, 1f)
    }

    private companion object {
        const val OUTPUT_DECAY_MILLIS = 400f
    }
}
