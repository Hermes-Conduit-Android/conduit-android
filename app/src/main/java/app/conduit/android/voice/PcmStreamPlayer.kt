package app.conduit.android.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.PlaybackParams
import android.os.Build
import android.os.SystemClock
import app.conduit.android.data.tr
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Plays streamed 16-bit mono PCM on an [AudioTrack], with live speed,
 * pause/resume and a clean drain before stopping. Replaces iOS' AVAudioEngine
 * playback for Hermes' `speak-stream` and the speech server's Realtime audio.
 * Writes run on one writer thread so socket callbacks never block on audio.
 */
class PcmStreamPlayer(
    private val usage: Int = AudioAttributes.USAGE_MEDIA,
    private val onPlaybackStarted: () -> Unit = {},
) {
    private val lock = Any()
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "conduit-pcm-player") }
    @Volatile private var track: AudioTrack? = null
    @Volatile private var generation = 0L
    @Volatile private var released = false
    @Volatile private var paused = false
    @Volatile private var drainCancelled = false
    @Volatile private var failure: Throwable? = null
    private var playbackStarted = false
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
            failure = null
            playbackStarted = false
            framesWritten = 0L
            drainCancelled = false
        }
        submit {
            if (gen != generation || released) return@submit
            val previous = synchronized(lock) { track.also { track = null } }
            previous?.let { runCatching { it.stop() }; runCatching { it.release() } }
            val minimum = AudioTrack.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minimum <= 0) {
                recordFailure(gen, IOException(tr("Could not start audio playback.")))
                return@submit
            }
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
            } catch (e: Exception) {
                recordFailure(gen, IOException(tr("Could not start audio playback."), e))
                return@submit
            }
            if (created.state != AudioTrack.STATE_INITIALIZED) {
                created.release()
                recordFailure(gen, IOException(tr("Could not start audio playback.")))
                return@submit
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val capacity = created.bufferCapacityInFrames
                if (capacity > 0) {
                    val threshold = minOf(capacity, maxOf(1, sampleRate / 20))
                    runCatching { created.setStartThresholdInFrames(threshold) }
                }
            }
            var discard = false
            var playError: Throwable? = null
            synchronized(lock) {
                if (gen != generation || released) {
                    discard = true
                } else {
                    track = created
                    val currentRate = this.rate
                    runCatching { created.setPlaybackParams(PlaybackParams().setSpeed(currentRate)) }
                    if (paused) {
                        // A paused track starts on some Android releases when given a speed.
                        runCatching { created.pause() }
                    } else {
                        runCatching { created.play() }.onFailure { playError = it }
                    }
                }
            }
            if (discard) {
                created.release()
                return@submit
            }
            playError?.let {
                recordFailure(gen, IOException(tr("Could not start audio playback."), it))
            }
        }
    }

    fun enqueue(pcm16: ByteArray) {
        if (pcm16.isEmpty()) return
        synchronized(lock) { failure }?.let { throw it }
        outputPeak = peak(pcm16)
        outputPeakAtMillis = SystemClock.elapsedRealtime()
        val gen = generation
        val acceptedBytes = pcm16.size
        submit {
            if (gen != generation || released || synchronized(lock) { failure != null }) return@submit
            val t = synchronized(lock) { track } ?: run {
                recordFailure(gen, IOException(tr("Could not start audio playback.")))
                return@submit
            }
            var offset = 0
            var zeroWriteSince = 0L
            while (offset < acceptedBytes && gen == generation && !released) {
                val written = try {
                    t.write(pcm16, offset, acceptedBytes - offset, AudioTrack.WRITE_NON_BLOCKING)
                } catch (e: Exception) {
                    recordFailure(gen, IOException(tr("Could not play streamed audio."), e))
                    break
                }
                when {
                    written > 0 -> {
                        offset += written
                        zeroWriteSince = 0L
                        val notify = synchronized(lock) {
                            if (gen == generation && !released && !paused && !playbackStarted &&
                                runCatching { t.playState }.getOrDefault(0) == AudioTrack.PLAYSTATE_PLAYING
                            ) {
                                playbackStarted = true
                                true
                            } else {
                                false
                            }
                        }
                        if (notify) onPlaybackStarted()
                    }
                    written < 0 -> {
                        recordFailure(gen, IOException(tr("Could not play streamed audio.")))
                        break
                    }
                    else -> {
                        if (paused) {
                            zeroWriteSince = 0L
                            if (!sleepQuietly(10)) break
                        } else {
                            val now = SystemClock.elapsedRealtime()
                            if (zeroWriteSince == 0L) {
                                zeroWriteSince = now
                            } else if (now - zeroWriteSince >= MAX_ZERO_WRITE_WAIT_MS) {
                                recordFailure(gen, IOException(tr("Could not play streamed audio.")))
                                break
                            }
                            if (!sleepQuietly(5)) break
                        }
                    }
                }
            }
            if (offset > 0) synchronized(lock) { framesWritten += (offset / 2).toLong() }
        }
    }

    fun setRate(rate: Float) {
        synchronized(lock) {
            this.rate = rate
            track?.let { t ->
                runCatching { t.setPlaybackParams(PlaybackParams().setSpeed(rate)) }
                // A paused track starts on some Android releases when given a speed.
                if (paused) runCatching { t.pause() }
            }
        }
    }

    fun pause() {
        synchronized(lock) {
            if (paused) return
            paused = true
            track?.let { runCatching { it.pause() } }
        }
    }

    fun resume() {
        val notify = synchronized(lock) {
            if (!paused) return
            paused = false
            val t = track ?: return
            runCatching { t.play() }
            if (!playbackStarted && framesWritten > 0 &&
                runCatching { t.playState }.getOrDefault(0) == AudioTrack.PLAYSTATE_PLAYING
            ) {
                playbackStarted = true
                true
            } else {
                false
            }
        }
        if (notify) onPlaybackStarted()
    }

    /** Waits for every queued chunk to play, then stops the track cleanly without clipping. */
    suspend fun drainAndFinish() = suspendCancellableCoroutine<Unit> { continuation ->
        val existingFailure = synchronized(lock) { failure }
        if (existingFailure != null) {
            if (continuation.isActive) continuation.resumeWithException(existingFailure)
            return@suspendCancellableCoroutine
        }
        val gen = generation
        drainCancelled = false
        continuation.invokeOnCancellation { drainCancelled = true }
        try {
            executor.execute {
                try {
                    drainLoop(gen)
                } finally {
                    val err = synchronized(lock) { if (gen == generation) failure else null }
                    if (continuation.isActive) {
                        if (err != null) continuation.resumeWithException(err)
                        else continuation.resume(Unit)
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            val err = synchronized(lock) { if (gen == generation) failure else null }
            if (continuation.isActive) {
                if (err != null) continuation.resumeWithException(err)
                else continuation.resume(Unit)
            }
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
        var loweredThreshold = false
        while (gen == generation && !released && !drainCancelled) {
            if (synchronized(lock) { failure != null }) return
            val target = synchronized(lock) { framesWritten }
            val head = runCatching { t.playbackHeadPosition.toLong() and 0xFFFF_FFFFL }.getOrDefault(0L)
            if (paused) {
                lastTick = SystemClock.elapsedRealtime()
                if (!sleepQuietly(10)) break
                continue
            }
            if (!loweredThreshold && target > 0L && head == 0L && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                loweredThreshold = true
                val capacity = runCatching { t.bufferCapacityInFrames }.getOrDefault(0)
                if (capacity > 0) {
                    val threshold = target.coerceIn(1L, capacity.toLong()).toInt()
                    runCatching { t.setStartThresholdInFrames(threshold) }
                }
            }
            if (head >= target) break
            val now = SystemClock.elapsedRealtime()
            playingMs += now - lastTick
            lastTick = now
            val sample = synchronized(lock) { sampleRate }
            val speed = synchronized(lock) { rate }.coerceAtLeast(0.5f)
            val expectedMs = if (sample > 0) ((target - head).toDouble() / sample / speed * 1000.0).toLong() else 0L
            if (playingMs > expectedMs + 3000L) break
            if (!sleepQuietly(10)) break
        }
        if (gen == generation && !released && !drainCancelled && synchronized(lock) { failure == null }) {
            runCatching { t.stop() }
        }
    }

    private fun recordFailure(gen: Long, error: Throwable) {
        synchronized(lock) {
            if (gen == generation && !released && failure == null) {
                failure = error
            }
        }
    }

    private fun sleepQuietly(ms: Long): Boolean = try {
        Thread.sleep(ms)
        true
    } catch (_: InterruptedException) {
        false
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
        const val MAX_ZERO_WRITE_WAIT_MS = 2_000L
    }
}
