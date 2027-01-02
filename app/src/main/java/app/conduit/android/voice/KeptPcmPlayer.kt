package app.conduit.android.voice

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.annotation.DrawableRes
import androidx.annotation.VisibleForTesting
import app.conduit.android.R
import app.conduit.android.data.tr
import kotlinx.coroutines.CompletableDeferred
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlin.math.ceil

/**
 * How far a reply has been read at [atMs] on the phone's clock, which moves it on at [speed]: 0 while it
 * waits for audio. Without a [positionMs] it moves by the sentence, as the phone's voice does.
 */
data class ReplyProgress(
    val positionMs: Long?,
    /** Until all of the audio has arrived it is [estimated], and never less than what has. */
    val durationMs: Long? = null,
    val speed: Float = 1f,
    val atMs: Long = SystemClock.elapsedRealtime(),
    val estimated: Boolean = false,
    /** It can be moved up to here, which is what has arrived; 0 while it can't be moved. */
    val reachMs: Long = durationMs ?: 0L,
) {
    val bySentence get() = positionMs == null
    /** Back, then forward. */
    val skips get() = if (bySentence) listOf(ReplySkip.BackSentence, ReplySkip.ForwardSentence) else listOf(ReplySkip.Back15, ReplySkip.Forward15)
}

/** The buttons that move a reply, in the app and in the media controls. */
enum class ReplySkip(val forward: Boolean, @param:DrawableRes val icon: Int) {
    Back15(false, R.drawable.ic_media_back_15),
    Forward15(true, R.drawable.ic_media_forward_15),
    BackSentence(false, R.drawable.ic_media_back),
    ForwardSentence(true, R.drawable.ic_media_forward);

    val label: String
        get() = when (this) {
            Back15 -> tr("Back 15 seconds")
            Forward15 -> tr("Forward 15 seconds")
            BackSentence -> tr("Back one sentence")
            ForwardSentence -> tr("Forward one sentence")
        }
}

/**
 * How long a text takes to say, for a reading whose audio hasn't all arrived. It learns each voice's pace
 * from the readings that have, in memory only.
 */
internal object SpeechLength {
    private const val MS_PER_LETTER = 65.0
    /** Fewer say little about the pace. */
    private const val ENOUGH_LETTERS = 40
    private val paces = ConcurrentHashMap<VoiceSpeechOutput, Double>()
    /** Hermes gets the text with its Markdown and leaves these out itself. */
    private val unsaid = Regex("""```[\s\S]*?(?:```|$)|https?://[^\s)]+|\bMEDIA:\S+""")

    /** Spaces and stops count too, as the voice pauses there. A Chinese, Japanese or Korean letter takes about as long as three others. */
    fun letters(text: String): Int = unsaid.replace(text, "").sumOf { c ->
        when { c in "*_#`|>~[]()" -> 0; c.code in 0x2E80..0xD7FF -> 3; else -> 1 }.toInt()
    }

    /** In whole seconds. */
    fun ofLetters(letters: Int, output: VoiceSpeechOutput): Long =
        ceil(letters * (paces[output] ?: MS_PER_LETTER) / 1000).toLong().coerceAtLeast(1L) * 1000

    fun learn(output: VoiceSpeechOutput, letters: Int, ms: Long) {
        if (letters >= ENOUGH_LETTERS && ms > 0) paces[output] = ms.toDouble() / letters
    }

    @VisibleForTesting fun forget() = paces.clear()
}

/**
 * Read Aloud's [PcmPlayer]: plays streamed PCM as it comes and keeps it in a file, so that it can be
 * sought. Calls and the assistant use [PcmStreamPlayer], which keeps nothing.
 *
 * One thread owns the track. Audio waits in memory until it has been both heard and kept, so the file
 * is only read after a seek or when it stands in for a full memory. A second thread fills the file,
 * from the first write on the track on: no sound waits for storage.
 */
internal class KeptPcmPlayer(
    private val usage: Int,
    private val onPlaybackStarted: () -> Unit = {},
    /** [progress] has changed other than by time passing. Called on any thread, and must return at once. */
    private val onChange: () -> Unit = {},
    private val maxInMemory: Long = PcmStreamPlayer.MAX_QUEUED_PCM_BYTES,
    private val stallMs: Long = PcmStreamPlayer.DRAIN_TIMEOUT_GRACE_MS,
    private val trackFactory: (sampleRate: Int, usage: Int) -> PcmTrack? = PcmStreamPlayer::createAudioTrack,
    private val openFile: () -> FileChannel,
) : PcmPlayer {
    /** Bytes of the reply from [start] on. */
    private class Part(val start: Long, val bytes: ByteArray) {
        val end get() = start + bytes.size
        operator fun contains(at: Long) = at in start until end
    }

    // All below is guarded by this lock, which is never held while a file is used.
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val ended = CompletableDeferred<Unit>()
    private var track: PcmTrack? = null
    private var file: FileChannel? = null
    private var sampleRate = 0
    private var rate = 1f
    private var paused = false
    private var playbackStarted = false
    private var over = false
    private var failure: IOException? = null

    /** What isn't yet both heard and kept, without gaps up to [arrived]. */
    private val memory = ArrayDeque<Part>()
    private var arrived = 0L
    /** All of the reply has arrived. */
    private var whole = false
    /** How long the reply is likely to be, until [whole] tells. Never less than what has [arrived]. */
    private var expectedMs = 0L
    /** Heard to the end of what has arrived, and waiting for more. */
    private var dry = false
    /** The file has the reply up to here. */
    private var kept = 0L
    private var keeps = true
    /** The next byte for the track, whose head counts from [origin]. */
    private var written = 0L
    private var origin = 0L
    private var seek: Long? = null

    /** Null only before [start]. Once storage has failed the reading goes on, but can't be moved. */
    val progress: ReplyProgress?
        get() = lock.withLock {
            if (sampleRate == 0) return null
            val sounds = !dry && (playbackStarted || heard() > 0L)
            ReplyProgress(
                millis(seek ?: heard()), if (whole) millis(arrived) else expectedMs, if (sounds) rate else 0f,
                estimated = !whole, reachMs = if (keeps) millis(arrived) else 0L,
            )
        }

    val arrivedMs: Long get() = lock.withLock { millis(arrived) }

    /** The reply is likely to last [ms]. More audio than that raises it again. */
    fun expect(ms: Long) = lock.withLock { expectedMs = maxOf(expectedMs, ms) }

    /** Moves to [ms], or as far towards it as has arrived. */
    fun seekTo(ms: Long) {
        lock.withLock {
            if (!keeps || over || sampleRate == 0) return
            seek = if (ms >= millis(arrived)) arrived / 2 * 2 else ms.coerceAtLeast(0L) * sampleRate / 1000 * 2
            changed.signalAll()
        }
    }

    private fun millis(bytes: Long) = bytes / 2 * 1000 / sampleRate

    private fun heard() = if (over) written else (origin + (track?.playbackHeadPosition ?: 0L) * 2).coerceAtMost(written)

    override fun hasPlaybackStarted(): Boolean = lock.withLock { noteStarted(); playbackStarted }

    /** Returns true the first time the track is seen to have played something. */
    private fun noteStarted(): Boolean {
        if (playbackStarted || (track?.playbackHeadPosition ?: 0L) <= 0L) return false
        playbackStarted = true
        return true
    }

    override fun start(sampleRate: Int, rate: Float) {
        lock.withLock { this.sampleRate = sampleRate; this.rate = rate }
        thread(name = "conduit-read-aloud") { run() }
    }

    override fun enqueue(pcm16: ByteArray) {
        if (pcm16.isEmpty()) return
        val tells = lock.withLock {
            failure?.let { throw it }
            if (over) return
            // What the file has can be read back from there. Without that, only the unheard may stay.
            if (isFull(pcm16.size)) forget(kept)
            val stoppedKeeping = isFull(pcm16.size) && stopKeeping()
            if (isFull(pcm16.size)) throw fail()
            memory.addLast(Part(arrived, pcm16))
            arrived += pcm16.size
            changed.signalAll()
            // In one step of a tenth, not with every packet.
            val grows = millis(arrived) > expectedMs
            if (grows) expectedMs = (millis(arrived) * 11 / 10 / 1000 + 1) * 1000
            // Paused, nothing else tells that it can now be moved.
            stoppedKeeping || grows || (paused && arrived == pcm16.size.toLong())
        }
        if (tells) onChange()
    }

    private fun isFull(more: Int) = arrived - (memory.firstOrNull()?.start ?: arrived) + more > maxInMemory

    private fun forget(upTo: Long) { while ((memory.firstOrNull() ?: return).end <= upTo) memory.removeFirst() }

    private fun stopKeeping(): Boolean {
        if (!keeps) return false
        keeps = false
        seek = null // It may lead to something that wasn't kept.
        forget(written)
        return true
    }

    private fun fail(error: IOException = IOException(tr("Could not play streamed audio."))): IOException =
        failure ?: error.also { failure = it }

    override fun setRate(rate: Float) = lock.withLock {
        this.rate = rate
        track?.setSpeed(rate)
        // A paused track starts on some Android releases when given a speed.
        if (paused) track?.pause()
    }

    override fun pause() = lock.withLock { paused = true; track?.pause(); Unit }

    override fun resume() = lock.withLock {
        paused = false
        track?.let { runCatching { it.play() } }
        changed.signalAll()
    }

    /** All has arrived: waits until the reply has been heard to its end, wherever it is moved to meanwhile. */
    override suspend fun drainAndFinish() {
        lock.withLock { whole = true; changed.signalAll() }
        onChange()
        ended.await()
    }

    override fun stopAndReportPlayed(): Boolean = lock.withLock {
        over = true
        track?.pause() // Before the look at its head, which can then no longer move.
        noteStarted()
        track?.flush()
        changed.signalAll()
        playbackStarted
    }

    /** The playing thread, from opening the track to letting go of everything. */
    private fun run() {
        var opened: PcmTrack? = null
        try {
            opened = trackFactory(sampleRate, usage) ?: throw IOException(tr("Could not start audio playback."))
            var goesOn = begin(opened)
            while (goesOn) goesOn = step(opened)
        } catch (e: Exception) {
            lock.withLock { fail(e as? IOException ?: IOException(tr("Could not play streamed audio."), e)) }
        }
        val started: Boolean
        val used: FileChannel?
        val problem: IOException?
        lock.withLock {
            started = !over && noteStarted()
            over = true
            track = null
            used = file; file = null
            memory.clear()
            problem = failure
            changed.signalAll()
        }
        if (started) onPlaybackStarted()
        opened?.stop(); opened?.release()
        runCatching { used?.close() }
        if (problem != null) ended.completeExceptionally(problem) else ended.complete(Unit)
    }

    private fun begin(opened: PcmTrack): Boolean {
        val capacity = opened.bufferCapacityInFrames
        if (capacity > 0) opened.setStartThresholdInFrames(minOf(capacity, maxOf(1, sampleRate / 20)))
        opened.setOnFirstFramePlayed { if (lock.withLock { !over && noteStarted() }) onPlaybackStarted() }
        return lock.withLock {
            if (over) return false
            track = opened
            opened.setSpeed(rate)
            if (paused) opened.pause() else opened.play()
            movedAt = now()
            true
        }
    }

    // Only the playing thread uses these.
    private var part: Part? = null
    private var lastHead = 0L
    private var movedAt = 0L
    private var filledUp = false
    private var hasKeeper = false
    private var emptySince: Long? = null

    /** Returns true when [dry] has changed. A short gap between two packets isn't told. */
    private fun noteDry(): Boolean {
        val empty = !whole && !paused && playbackStarted && written == arrived && heard() >= written
        val since = if (empty) emptySince ?: now() else null
        emptySince = since
        val was = dry
        dry = since != null && now() - since >= DRY_MS
        return dry != was
    }

    /** Writes, moves or waits a little; false once the reading is over. */
    private fun step(track: PcmTrack): Boolean {
        var started = false
        var tells = false
        val at = lock.withLock {
            if (over || failure != null) return false
            if (seek != null) track.pause() // Before the look at its head, which moving sets back.
            started = noteStarted()
            seek?.let { moveTo(track, it) }
            tells = noteDry()
            val head = track.playbackHeadPosition
            // Only a track that should be playing can stall.
            if (head != lastHead || paused || (written == arrived && !whole)) { lastHead = head; movedAt = now() }
            else if (now() - movedAt > stallMs) { fail(); return false }
            if (written == arrived) {
                // The next step ends it, once the first sound has been told; the track may have played it all since the first look.
                if (!paused && whole && heard() >= written) { if (!started) started = noteStarted(); over = true }
                else if (!whole || filledUp || head > 0L) await(if (whole) 10 else 50) else fillUp(track)
                null
            } else written
        }
        if (started) onPlaybackStarted()
        if (tells) onChange()
        if (at == null) return true
        val source = part?.takeIf { at in it } ?: read(at) ?: return true
        part = source
        val offset = (at - source.start).toInt()
        val wrote = track.writeNonBlocking(source.bytes, offset, source.bytes.size - offset)
        if (wrote < 0) { lock.withLock { fail() }; return false }
        lock.withLock {
            if (wrote == 0) await(if (paused) 50 else 5)
            else {
                written += wrote
                forget(if (keeps) minOf(written, kept) else written)
            }
        }
        if (wrote > 0 && !hasKeeper) { hasKeeper = true; thread(name = "conduit-read-aloud-file") { keep() } }
        return true
    }

    /** A track with little in its buffer may never start, so silence goes in after the end. */
    private fun fillUp(track: PcmTrack) {
        filledUp = true
        val silence = ByteArray(track.bufferCapacityInFrames * 2)
        if (silence.isNotEmpty()) track.writeNonBlocking(silence, 0, silence.size)
    }

    /** Wakes early for whatever changes, a seek above all. */
    private fun await(ms: Long) { if (seek == null && !over) changed.await(ms, TimeUnit.MILLISECONDS) }

    private fun now() = System.nanoTime() / 1_000_000L

    private fun moveTo(track: PcmTrack, to: Long) {
        track.flush() // Its head starts again from 0.
        written = to; origin = to; seek = null
        lastHead = 0L; movedAt = now(); filledUp = false
        if (!paused) track.play()
    }

    /** The audio at [at], from memory or else the file. Null if the file can't be read: it moves on to what memory has, or to what comes next. */
    private fun read(at: Long): Part? {
        val from: FileChannel?
        val bytes: ByteBuffer
        lock.withLock {
            memory.firstOrNull { at in it }?.let { return it }
            from = file
            bytes = ByteBuffer.allocate((kept - at).coerceIn(0L, READ_BYTES).toInt())
        }
        try {
            if (from == null || !bytes.hasRemaining()) throw EOFException()
            while (bytes.hasRemaining()) if (from.read(bytes, at + bytes.position()) < 0) throw EOFException()
        } catch (e: IOException) {
            storageFailed(e)
            lock.withLock { seek = memory.firstOrNull()?.start ?: arrived }
            return null
        }
        return Part(at, bytes.array())
    }

    private fun storageFailed(e: Exception) {
        Log.w(VOICE_LOG_TAG, "a reading can't be sought: ${e.javaClass.simpleName}")
        if (lock.withLock { stopKeeping() }) onChange()
    }

    /** The other thread: copies what arrives to the file until the reading is over or all is kept. */
    private fun keep() {
        try {
            val opened = openFile()
            if (lock.withLock { if (!over) file = opened; over }) return opened.close()
            while (true) {
                val next = lock.withLock {
                    while (!over && keeps && kept == arrived && !whole) changed.await()
                    if (over || !keeps || kept == arrived) return
                    memory.first { kept in it }
                }
                val bytes = ByteBuffer.wrap(next.bytes)
                while (bytes.hasRemaining()) opened.write(bytes, next.start + bytes.position())
                lock.withLock { kept = next.end; if (keeps) forget(minOf(written, kept)) }
            }
        } catch (e: Exception) {
            if (!lock.withLock { over }) storageFailed(e)
        }
    }

    companion object {
        private const val READ_BYTES = 32L * 1024L
        private const val DRY_MS = 300L

        /** Deleted as soon as it is open, so no way of ending, being killed included, leaves it behind. */
        fun openFile(context: Context): FileChannel {
            val path = Files.createTempFile(context.cacheDir.toPath(), "conduit-read-aloud", ".pcm")
            try {
                return FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE, StandardOpenOption.DELETE_ON_CLOSE)
            } catch (e: Exception) {
                Files.deleteIfExists(path)
                throw e
            }
        }
    }
}
