package app.conduit.android.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.PlaybackParams
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import app.conduit.android.data.tr
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal interface PcmTrack {
    val playbackHeadPosition: Long
    val bufferCapacityInFrames: Int
    fun setStartThresholdInFrames(frames: Int)
    fun setSpeed(rate: Float)
    fun setOnFirstFramePlayed(onPlayed: () -> Unit)
    fun play()
    fun pause()
    fun flush()
    fun stop()
    fun release()
    fun writeNonBlocking(bytes: ByteArray, offset: Int, length: Int): Int
}

private class AndroidPcmTrack(private val track: AudioTrack) : PcmTrack {
    override val playbackHeadPosition: Long
        get() = runCatching { track.playbackHeadPosition.toLong() and 0xFFFF_FFFFL }.getOrDefault(0L)

    override val bufferCapacityInFrames: Int
        get() = runCatching { track.bufferCapacityInFrames }.getOrDefault(0)

    override fun setStartThresholdInFrames(frames: Int) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { track.setStartThresholdInFrames(frames) }
        }
    }

    override fun setSpeed(rate: Float) {
        runCatching { track.setPlaybackParams(PlaybackParams().setSpeed(rate)) }
    }

    override fun setOnFirstFramePlayed(onPlayed: () -> Unit) {
        runCatching {
            track.setNotificationMarkerPosition(1)
            track.setPlaybackPositionUpdateListener(
                object : AudioTrack.OnPlaybackPositionUpdateListener {
                    override fun onMarkerReached(t: AudioTrack?) { onPlayed() }
                    override fun onPeriodicNotification(t: AudioTrack?) {}
                },
                Handler(Looper.getMainLooper()),
            )
        }
    }

    override fun play() { track.play() }
    override fun pause() { runCatching { track.pause() } }
    override fun flush() { runCatching { track.flush() } }
    override fun stop() { runCatching { track.stop() } }
    override fun release() {
        runCatching { track.setPlaybackPositionUpdateListener(null) }
        runCatching { track.release() }
    }

    override fun writeNonBlocking(bytes: ByteArray, offset: Int, length: Int): Int =
        track.write(bytes, offset, length, AudioTrack.WRITE_NON_BLOCKING)
}

/** Plays one reply's streamed PCM: [PcmStreamPlayer], or [KeptPcmPlayer] where it can be sought. */
interface PcmPlayer {
    val outputLevel: Float get() = 0f
    /** Where playback stands once everything it was given has been heard. Null while sound is playing. */
    fun drainedPosition(previous: Long?): Long? = null
    fun hasPlaybackStarted(): Boolean
    fun start(sampleRate: Int, rate: Float)
    fun enqueue(pcm16: ByteArray)
    fun setRate(rate: Float)
    fun pause()
    fun resume()
    suspend fun drainAndFinish()
    fun stopAndReportPlayed(): Boolean
    fun stopNow() { stopAndReportPlayed() }
}

/**
 * Plays streamed 16-bit mono PCM on an [AudioTrack], with live speed,
 * pause/resume, bounded queueing, and a clean drain before stopping. Replaces
 * iOS' AVAudioEngine playback for Hermes' `speak-stream` and the speech
 * server's Realtime audio. Writes run on one writer thread so socket callbacks
 * never block on audio.
 */
class PcmStreamPlayer internal constructor(
    private val usage: Int = AudioAttributes.USAGE_MEDIA,
    private val onPlaybackStarted: () -> Unit = {},
    private val maxQueuedBytes: Long = MAX_QUEUED_PCM_BYTES,
    private val drainTimeoutGraceMs: Long = DRAIN_TIMEOUT_GRACE_MS,
    private val nowMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val sleepMs: (Long) -> Boolean = ::sleepQuietlyDefault,
    private val trackFactory: (sampleRate: Int, usage: Int) -> PcmTrack? = ::createAudioTrack,
) : PcmPlayer {
    constructor(
        usage: Int = AudioAttributes.USAGE_MEDIA,
        onPlaybackStarted: () -> Unit = {},
    ) : this(
        usage = usage,
        onPlaybackStarted = onPlaybackStarted,
        maxQueuedBytes = MAX_QUEUED_PCM_BYTES,
        drainTimeoutGraceMs = DRAIN_TIMEOUT_GRACE_MS,
        nowMs = { SystemClock.elapsedRealtime() },
        sleepMs = ::sleepQuietlyDefault,
        trackFactory = ::createAudioTrack,
    )

    private val lock = Any()
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "conduit-pcm-player") }
    @Volatile private var track: PcmTrack? = null
    @Volatile private var generation = 0L
    @Volatile private var released = false
    @Volatile private var paused = false
    @Volatile private var drainCancelled = false
    @Volatile private var failure: Throwable? = null
    private var playbackStarted = false
    private var rate = 1f
    private var sampleRate = 0
    private var bytesWritten = 0L
    private var framesWritten = 0L
    private val pendingChunks = ArrayDeque<ByteArray>()
    private var queuedBytes = 0L
    private var writerScheduled = false

    @Volatile private var outputPeak = 0f
    @Volatile private var outputPeakAtMillis = 0L

    /** How loud the streamed voice is right now (0..1), decaying after the last chunk. */
    override val outputLevel: Float
        get() {
            val peak = outputPeak
            if (peak <= 0f) return 0f
            val elapsed = (nowMs() - outputPeakAtMillis).coerceAtLeast(0L)
            val remaining = 1f - elapsed.toFloat() / OUTPUT_DECAY_MILLIS
            return if (remaining <= 0f) 0f else peak * remaining
        }

    /** A refill only breaks a gap once the track plays another frame. */
    override fun drainedPosition(previous: Long?): Long? {
        val head = track?.playbackHeadPosition ?: return null
        return synchronized(lock) {
            head.takeIf { it == previous || queuedBytes == 0L && it >= framesWritten }
        }
    }

    /** True once the track's playback head has actually consumed at least one frame. */
    override fun hasPlaybackStarted(): Boolean {
        val t: PcmTrack?
        synchronized(lock) {
            if (playbackStarted) return true
            if (released) return false
            t = track
        }
        val progressed = t != null && t.playbackHeadPosition > 0L
        if (progressed) {
            synchronized(lock) {
                if (!released) playbackStarted = true
            }
        }
        return progressed
    }

    override fun start(sampleRate: Int, rate: Float) {
        val gen: Long
        synchronized(lock) {
            if (released) return
            gen = generation
            this.sampleRate = sampleRate
            this.rate = rate
            failure = null
            playbackStarted = false
            bytesWritten = 0L
            framesWritten = 0L
            drainCancelled = false
            pendingChunks.clear()
            queuedBytes = 0L
        }
        submit {
            if (gen != generation || released) return@submit
            val previous = synchronized(lock) { track.also { track = null } }
            previous?.let { it.stop(); it.release() }
            val created = try {
                trackFactory(sampleRate, usage)
            } catch (e: Exception) {
                recordFailure(gen, IOException(tr("Could not start audio playback."), e))
                return@submit
            }
            if (created == null) {
                recordFailure(gen, IOException(tr("Could not start audio playback.")))
                return@submit
            }
            val capacity = created.bufferCapacityInFrames
            if (capacity > 0) {
                val threshold = minOf(capacity, maxOf(1, sampleRate / 20))
                created.setStartThresholdInFrames(threshold)
            }
            created.setOnFirstFramePlayed { checkAndNotifyPlaybackStarted(gen, created) }
            var discard = false
            var playError: Throwable? = null
            synchronized(lock) {
                if (gen != generation || released) {
                    discard = true
                } else {
                    track = created
                    val currentRate = this.rate
                    created.setSpeed(currentRate)
                    if (paused) {
                        // A paused track starts on some Android releases when given a speed.
                        created.pause()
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

    override fun enqueue(pcm16: ByteArray) {
        if (pcm16.isEmpty()) return
        val gen: Long
        val shouldSchedule: Boolean
        synchronized(lock) {
            if (released) return
            failure?.let { throw it }
            if (pcm16.size.toLong() > maxQueuedBytes - queuedBytes) {
                val err = IOException(tr("Could not play streamed audio."))
                failure = err
                pendingChunks.clear()
                queuedBytes = 0L
                throw err
            }
            pendingChunks.addLast(pcm16)
            queuedBytes += pcm16.size
            gen = generation
            shouldSchedule = !writerScheduled
            if (shouldSchedule) writerScheduled = true
        }
        outputPeak = peak(pcm16)
        outputPeakAtMillis = nowMs()
        if (shouldSchedule) submit { writeQueued(gen) }
    }

    private fun writeQueued(gen: Long) {
        while (true) {
            val chunk: ByteArray = synchronized(lock) {
                if (gen != generation || released || failure != null) {
                    pendingChunks.clear()
                    queuedBytes = 0L
                    writerScheduled = false
                    return
                }
                val next = pendingChunks.removeFirstOrNull()
                if (next == null) {
                    writerScheduled = false
                    return
                }
                next
            }
            try {
                writeChunk(gen, chunk)
            } finally {
                synchronized(lock) {
                    queuedBytes = (queuedBytes - chunk.size).coerceAtLeast(0L)
                }
            }
        }
    }

    private fun writeChunk(gen: Long, pcm16: ByteArray) {
        val t = synchronized(lock) { track } ?: run {
            recordFailure(gen, IOException(tr("Could not start audio playback.")))
            return
        }
        var offset = 0
        var zeroWriteSince = 0L
        while (offset < pcm16.size && gen == generation && !released) {
            val written = try {
                t.writeNonBlocking(pcm16, offset, pcm16.size - offset)
            } catch (e: Exception) {
                recordFailure(gen, IOException(tr("Could not play streamed audio."), e))
                break
            }
            when {
                written > 0 -> {
                    offset += written
                    zeroWriteSince = 0L
                    synchronized(lock) {
                        bytesWritten += written.toLong()
                        framesWritten = bytesWritten / 2L
                    }
                    checkAndNotifyPlaybackStarted(gen, t)
                }
                written < 0 -> {
                    recordFailure(gen, IOException(tr("Could not play streamed audio.")))
                    break
                }
                else -> {
                    checkAndNotifyPlaybackStarted(gen, t)
                    if (paused) {
                        zeroWriteSince = 0L
                        if (!sleepMs(10)) break
                    } else {
                        val now = nowMs()
                        if (zeroWriteSince == 0L) {
                            zeroWriteSince = now
                        } else if (now - zeroWriteSince >= MAX_ZERO_WRITE_WAIT_MS) {
                            recordFailure(gen, IOException(tr("Could not play streamed audio.")))
                            break
                        }
                        if (!sleepMs(5)) break
                    }
                }
            }
        }
    }

    override fun setRate(rate: Float) {
        synchronized(lock) {
            this.rate = rate
            track?.let { t ->
                t.setSpeed(rate)
                // A paused track starts on some Android releases when given a speed.
                if (paused) t.pause()
            }
        }
    }

    override fun pause() {
        synchronized(lock) {
            if (paused) return
            paused = true
            track?.pause()
        }
    }

    override fun resume() {
        val t: PcmTrack
        val gen: Long
        synchronized(lock) {
            if (!paused) return
            paused = false
            t = track ?: return
            gen = generation
            runCatching { t.play() }
        }
        checkAndNotifyPlaybackStarted(gen, t)
    }

    /** Waits for every queued chunk to play, then stops the track cleanly without clipping. */
    override suspend fun drainAndFinish() = suspendCancellableCoroutine<Unit> { continuation ->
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

    /**
     * Immediately stops and releases the track, dropping any queued audio, and
     * reports whether playback had already consumed at least one frame before
     * stopping. Checking the playback head after pausing and before flushing
     * prevents playback from starting between the check and discard.
     */
    override fun stopAndReportPlayed(): Boolean {
        val old: PcmTrack?
        var played: Boolean
        synchronized(lock) {
            old = track
            played = playbackStarted
            generation++
            released = true
            paused = false
            drainCancelled = true
            bytesWritten = 0L
            framesWritten = 0L
            pendingChunks.clear()
            queuedBytes = 0L
            writerScheduled = false
            track = null
        }
        outputPeak = 0f
        if (old != null) {
            old.pause()
            if (!played && old.playbackHeadPosition > 0L) played = true
            old.flush()
            try {
                executor.execute {
                    old.stop()
                    old.release()
                }
                executor.shutdown()
            } catch (_: RejectedExecutionException) {
                old.stop()
                old.release()
                executor.shutdownNow()
            }
        } else {
            executor.shutdown()
        }
        return played
    }

    /** Immediately drops queued audio and releases the track. */
    override fun stopNow() {
        stopAndReportPlayed()
    }

    private fun checkAndNotifyPlaybackStarted(gen: Long, candidate: PcmTrack? = null) {
        val t = candidate ?: synchronized(lock) {
            if (gen != generation || released || playbackStarted) return
            track
        } ?: return
        if (t.playbackHeadPosition <= 0L) return
        val notify = synchronized(lock) {
            if (gen == generation && !released && !playbackStarted) {
                playbackStarted = true
                true
            } else {
                false
            }
        }
        if (notify) onPlaybackStarted()
    }

    private fun drainLoop(gen: Long) {
        val t = synchronized(lock) { track } ?: return
        val initialHead = t.playbackHeadPosition
        val target = synchronized(lock) { framesWritten }
        val remainingAtStart = (target - initialHead).coerceAtLeast(0L)
        var lastHead = initialHead
        var stalledMs = 0L
        var playingMs = 0L
        var lastTick = nowMs()
        var loweredThreshold = false
        while (gen == generation && !released && !drainCancelled) {
            if (synchronized(lock) { failure != null }) return
            val currentTarget = synchronized(lock) { framesWritten }
            val head = t.playbackHeadPosition
            if (head > 0L) checkAndNotifyPlaybackStarted(gen, t)
            if (paused) {
                lastTick = nowMs()
                if (!sleepMs(10)) break
                continue
            }
            if (!loweredThreshold && currentTarget > 0L && head == 0L) {
                loweredThreshold = true
                val capacity = t.bufferCapacityInFrames
                if (capacity > 0) {
                    val threshold = currentTarget.coerceIn(1L, capacity.toLong()).toInt()
                    t.setStartThresholdInFrames(threshold)
                }
            }
            if (head >= currentTarget) break
            val now = nowMs()
            val dt = (now - lastTick).coerceAtLeast(0L)
            lastTick = now
            playingMs += dt
            if (head > lastHead) {
                lastHead = head
                stalledMs = 0L
            } else {
                stalledMs += dt
            }
            val sample = synchronized(lock) { sampleRate }
            val speed = synchronized(lock) { rate }.coerceAtLeast(0.5f)
            val expectedMs = if (sample > 0) (remainingAtStart.toDouble() / sample / speed * 1000.0).toLong() else 0L
            if (stalledMs > drainTimeoutGraceMs || playingMs > expectedMs + drainTimeoutGraceMs) {
                recordFailure(gen, IOException(tr("Could not play streamed audio.")))
                break
            }
            if (!sleepMs(10)) break
        }
        if (gen == generation && !released && !drainCancelled && synchronized(lock) { failure == null }) {
            t.stop()
        }
    }

    private fun recordFailure(gen: Long, error: Throwable) {
        synchronized(lock) {
            if (gen == generation && !released && failure == null) {
                failure = error
            }
        }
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

    internal companion object {
        const val OUTPUT_DECAY_MILLIS = 400f
        const val MAX_ZERO_WRITE_WAIT_MS = 2_000L
        const val DRAIN_TIMEOUT_GRACE_MS = 3_000L

        /** Bounds unplayed PCM backlog (~2.9 min of 24 kHz 16-bit mono PCM). */
        const val MAX_QUEUED_PCM_BYTES = 8L * 1024L * 1024L

        private fun sleepQuietlyDefault(ms: Long): Boolean = try {
            Thread.sleep(ms)
            true
        } catch (_: InterruptedException) {
            false
        }

        fun createAudioTrack(sampleRate: Int, usage: Int): PcmTrack? {
            val minimum = AudioTrack.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minimum <= 0) return null
            val created = AudioTrack.Builder()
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
            if (created.state != AudioTrack.STATE_INITIALIZED) {
                created.release()
                return null
            }
            return AndroidPcmTrack(created)
        }
    }
}
