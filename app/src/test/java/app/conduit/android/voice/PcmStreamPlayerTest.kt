package app.conduit.android.voice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class PcmStreamPlayerTest {
    private class FakeTrack(
        override val bufferCapacityInFrames: Int = 2400,
        var supportsStartThreshold: Boolean = true,
    ) : PcmTrack {
        @Volatile var head = 0L
        @Volatile var writeReturn: Int? = null
        var pausedCalls = 0
        var flushedCalls = 0
        var stoppedCalls = 0
        var releasedCalls = 0
        var playedCalls = 0
        var startThreshold = 0
        val bytesWritten = AtomicInteger(0)
        val writtenChunks = java.util.Collections.synchronizedList(mutableListOf<ByteArray>())
        var onPause: (() -> Unit)? = null
        var onFirstFrame: (() -> Unit)? = null
        var onWrite: ((ByteArray, Int, Int) -> Unit)? = null

        override val playbackHeadPosition: Long get() = head
        override fun setStartThresholdInFrames(frames: Int): Boolean {
            if (!supportsStartThreshold) return false
            startThreshold = frames
            return true
        }
        override fun setSpeed(rate: Float) {}
        override fun setOnFirstFramePlayed(onPlayed: () -> Unit) { onFirstFrame = onPlayed }
        override fun play() { playedCalls++ }
        override fun pause() { pausedCalls++; onPause?.invoke() }
        override fun flush() { flushedCalls++; head = 0L }
        override fun stop() { stoppedCalls++ }
        override fun release() { releasedCalls++ }
        override fun writeNonBlocking(bytes: ByteArray, offset: Int, length: Int): Int {
            onWrite?.invoke(bytes, offset, length)
            val fixed = writeReturn
            if (fixed != null) return fixed
            writtenChunks += bytes.copyOfRange(offset, offset + length)
            bytesWritten.addAndGet(length)
            return length
        }
    }

    @Test fun playbackStartDependsOnHeadProgressNotQueuedWriteOrResume() {
        val track = FakeTrack()
        val wrote = CountDownLatch(1)
        track.onWrite = { _, _, _ -> wrote.countDown() }
        var startedCount = 0
        val player = PcmStreamPlayer(
            onPlaybackStarted = { startedCount++ },
            nowMs = { 0L },
            trackFactory = { _, _ -> track },
        )
        try {
            player.start(24_000, 1f)
            player.enqueue(ByteArray(100))
            assertTrue(wrote.await(2, TimeUnit.SECONDS))
            // Track is playing and bytes were written, but playback head has not moved yet.
            assertEquals(0, startedCount)
            assertFalse(player.hasPlaybackStarted())

            // Pause and resume while head is still 0 must not falsely mark playback started.
            player.pause()
            player.resume()
            assertEquals(0, startedCount)
            assertFalse(player.hasPlaybackStarted())

            // Stopping before head advances reports false so fallback is still allowed.
            assertFalse(player.stopAndReportPlayed())
        } finally {
            player.stopNow()
        }
    }

    @Test fun stopAndReportPlayedObservesHeadProgressBeforeFlush() {
        val track = FakeTrack()
        val wrote = CountDownLatch(1)
        track.onWrite = { _, _, _ -> wrote.countDown() }
        var startedCount = 0
        val player = PcmStreamPlayer(
            onPlaybackStarted = { startedCount++ },
            nowMs = { 0L },
            trackFactory = { _, _ -> track },
        )
        try {
            player.start(24_000, 1f)
            player.enqueue(ByteArray(100))
            assertTrue(wrote.await(2, TimeUnit.SECONDS))
            assertFalse(player.hasPlaybackStarted())

            // Head advances right before pause completes (before flush resets head to 0).
            track.onPause = { track.head = 12L }
            assertTrue(player.stopAndReportPlayed())
            assertEquals(1, track.flushedCalls)
            assertEquals(0L, track.head)
        } finally {
            player.stopNow()
        }
    }

    @Test fun drainTimeoutWithOutstandingFramesReportsFailure() = runBlocking {
        val track = FakeTrack()
        val clock = AtomicLong(0L)
        val player = PcmStreamPlayer(
            drainTimeoutGraceMs = 50L,
            nowMs = { clock.get() },
            sleepMs = { ms -> clock.addAndGet(ms); true },
            trackFactory = { _, _ -> track },
        )
        try {
            player.start(24_000, 1f)
            player.enqueue(ByteArray(200))
            try {
                player.drainAndFinish()
                fail("drain timeout with unplayed frames must fail")
            } catch (e: IOException) {
                assertTrue(e.message!!.contains("Could not play streamed audio"))
            }
        } finally {
            player.stopNow()
        }
    }

    @Test fun drainSucceedsWhenHeadReachesWrittenFramesEvenForLongReply() = runBlocking {
        val track = FakeTrack()
        val clock = AtomicLong(0L)
        var startedCount = 0
        // 10 seconds of 24 kHz PCM16 = 240_000 frames; advance head at 1x speed (240 frames per 10 ms).
        val player = PcmStreamPlayer(
            onPlaybackStarted = { startedCount++ },
            drainTimeoutGraceMs = 100L,
            nowMs = { clock.get() },
            sleepMs = { ms ->
                clock.addAndGet(ms)
                track.head = minOf(240_000L, track.head + 240L)
                true
            },
            trackFactory = { _, _ -> track },
        )
        try {
            player.start(24_000, 1f)
            player.enqueue(ByteArray(480_000))
            player.drainAndFinish()
            assertEquals(1, startedCount)
            assertTrue(player.hasPlaybackStarted())
            assertEquals(1, track.stoppedCalls)
        } finally {
            player.stopNow()
        }
    }

    @Test fun drainCancellationStaysCancellationNotPlaybackFailure() = runBlocking {
        val track = FakeTrack()
        val inDrain = CountDownLatch(1)
        val player = PcmStreamPlayer(
            drainTimeoutGraceMs = 60_000L,
            nowMs = { 0L },
            sleepMs = {
                inDrain.countDown()
                try {
                    Thread.sleep(5)
                    true
                } catch (_: InterruptedException) {
                    false
                }
            },
            trackFactory = { _, _ -> track },
        )
        try {
            player.start(24_000, 1f)
            player.enqueue(ByteArray(200))
            val draining = async(SupervisorJob(), start = CoroutineStart.UNDISPATCHED) {
                player.drainAndFinish()
            }
            assertTrue(inDrain.await(2, TimeUnit.SECONDS))
            draining.cancel()
            try {
                draining.await()
                fail("cancelled drain must throw CancellationException")
            } catch (_: CancellationException) {
            }
        } finally {
            player.stopNow()
        }
    }

    @Test fun boundedQueueRejectsOverflowWhilePaused() {
        val track = FakeTrack().apply { writeReturn = 0 }
        val player = PcmStreamPlayer(
            maxQueuedBytes = 1024L,
            nowMs = { 0L },
            sleepMs = {
                try {
                    Thread.sleep(5)
                    true
                } catch (_: InterruptedException) {
                    false
                }
            },
            trackFactory = { _, _ -> track },
        )
        try {
            player.pause()
            player.start(24_000, 1f)
            player.enqueue(ByteArray(600))
            try {
                player.enqueue(ByteArray(600))
                fail("exceeding PCM queue budget must throw")
            } catch (e: IOException) {
                assertTrue(e.message!!.contains("Could not play streamed audio"))
            }
        } finally {
            player.stopNow()
        }
    }

    @Test fun preApi31ShortReplyPadsSilenceToBufferCapacityAndDrains() = runBlocking {
        val track = FakeTrack(bufferCapacityInFrames = 2400, supportsStartThreshold = false)
        val clock = AtomicLong(0L)
        var startedCount = 0
        val requiredBytesToStart = 2400 * 2
        val player = PcmStreamPlayer(
            onPlaybackStarted = { startedCount++ },
            drainTimeoutGraceMs = 100L,
            nowMs = { clock.get() },
            sleepMs = { ms ->
                clock.addAndGet(ms)
                if (track.bytesWritten.get() >= requiredBytesToStart) {
                    track.head += 50L
                }
                true
            },
            trackFactory = { _, _ -> track },
        )
        try {
            player.start(24_000, 1f)
            // Short 100-frame reply (200 bytes) well below 2400-frame track buffer.
            player.enqueue(ByteArray(200) { 42 })
            player.drainAndFinish()
            assertEquals(1, startedCount)
            assertTrue(player.hasPlaybackStarted())
            assertEquals(requiredBytesToStart, track.bytesWritten.get())
            assertEquals(100L, track.head)
            assertEquals(1, track.stoppedCalls)
            val allBytes = track.writtenChunks.fold(ByteArray(0)) { acc, chunk -> acc + chunk }
            assertEquals(requiredBytesToStart, allBytes.size)
            assertTrue(allBytes.copyOfRange(0, 200).all { it == 42.toByte() })
            assertTrue(allBytes.copyOfRange(200, requiredBytesToStart).all { it == 0.toByte() })
        } finally {
            player.stopNow()
        }
    }

    @Test fun preApi31SilencePaddingStopsEarlyOncePlaybackHeadAdvances() = runBlocking {
        val track = FakeTrack(bufferCapacityInFrames = 4096, supportsStartThreshold = false)
        val clock = AtomicLong(0L)
        val halfBufferBytes = 4096 // 2048 frames * 2 bytes
        val player = PcmStreamPlayer(
            drainTimeoutGraceMs = 100L,
            nowMs = { clock.get() },
            sleepMs = { ms ->
                clock.addAndGet(ms)
                if (track.head > 0L) track.head += 50L
                true
            },
            trackFactory = { _, _ -> track },
        )
        track.onWrite = { _, _, len ->
            if (track.bytesWritten.get() + len >= halfBufferBytes && track.head == 0L) {
                track.head = 1L
            }
        }
        try {
            player.start(24_000, 1f)
            player.enqueue(ByteArray(200) { 7 })
            player.drainAndFinish()
            assertTrue(track.bytesWritten.get() >= halfBufferBytes)
            assertTrue(track.bytesWritten.get() < 4096 * 2)
            assertEquals(1, track.stoppedCalls)
        } finally {
            player.stopNow()
        }
    }

    @Test fun api31ShortReplyLowersStartThresholdWithoutSilencePadding() = runBlocking {
        val track = FakeTrack(bufferCapacityInFrames = 2400, supportsStartThreshold = true)
        val clock = AtomicLong(0L)
        val player = PcmStreamPlayer(
            drainTimeoutGraceMs = 100L,
            nowMs = { clock.get() },
            sleepMs = { ms ->
                clock.addAndGet(ms)
                if (track.startThreshold in 1..100) track.head += 50L
                true
            },
            trackFactory = { _, _ -> track },
        )
        try {
            player.start(24_000, 1f)
            player.enqueue(ByteArray(200) { 9 })
            player.drainAndFinish()
            assertEquals(100, track.startThreshold)
            assertEquals(200, track.bytesWritten.get())
            assertEquals(1, track.stoppedCalls)
        } finally {
            player.stopNow()
        }
    }

    @Test fun preApi31ReplyAlreadyAtCapacityWritesNoSilencePadding() = runBlocking {
        val track = FakeTrack(bufferCapacityInFrames = 100, supportsStartThreshold = false)
        val clock = AtomicLong(0L)
        val player = PcmStreamPlayer(
            drainTimeoutGraceMs = 100L,
            nowMs = { clock.get() },
            sleepMs = { ms ->
                clock.addAndGet(ms)
                track.head += 100L
                true
            },
            trackFactory = { _, _ -> track },
        )
        try {
            player.start(24_000, 1f)
            player.enqueue(ByteArray(400) { 5 })
            player.drainAndFinish()
            assertEquals(400, track.bytesWritten.get())
            assertEquals(1, track.stoppedCalls)
        } finally {
            player.stopNow()
        }
    }

    @Test fun preApi31SilencePaddingWriteFailurePropagatesError() = runBlocking {
        val track = FakeTrack(bufferCapacityInFrames = 2400, supportsStartThreshold = false)
        var writes = 0
        track.onWrite = { _, _, _ ->
            writes++
            if (writes == 2) track.writeReturn = -1
        }
        val player = PcmStreamPlayer(
            drainTimeoutGraceMs = 100L,
            nowMs = { 0L },
            trackFactory = { _, _ -> track },
        )
        try {
            player.start(24_000, 1f)
            player.enqueue(ByteArray(200) { 3 })
            try {
                player.drainAndFinish()
                fail("negative write during silence padding must report failure")
            } catch (e: IOException) {
                assertTrue(e.message!!.contains("Could not play streamed audio"))
            }
        } finally {
            player.stopNow()
        }
    }
}
