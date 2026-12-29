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
        var onPause: (() -> Unit)? = null
        var onFirstFrame: (() -> Unit)? = null
        var onWrite: (() -> Unit)? = null

        override val playbackHeadPosition: Long get() = head
        override fun setStartThresholdInFrames(frames: Int) { startThreshold = frames }
        override fun setSpeed(rate: Float) {}
        override fun setOnFirstFramePlayed(onPlayed: () -> Unit) { onFirstFrame = onPlayed }
        override fun play() { playedCalls++ }
        override fun pause() { pausedCalls++; onPause?.invoke() }
        override fun flush() { flushedCalls++; head = 0L }
        override fun stop() { stoppedCalls++ }
        override fun release() { releasedCalls++ }
        override fun writeNonBlocking(bytes: ByteArray, offset: Int, length: Int): Int {
            onWrite?.invoke()
            val fixed = writeReturn
            if (fixed != null) return fixed
            bytesWritten.addAndGet(length)
            return length
        }
    }

    @Test fun gapLastsUntilTheRefillActuallyPlays() {
        val track = FakeTrack()
        val player = PcmStreamPlayer(nowMs = { 0L }, trackFactory = { _, _ -> track })
        try {
            player.start(24_000, 1f)
            player.enqueue(ByteArray(100))
            track.head = 49
            assertEquals(null, player.drainedPosition(null))
            track.head = 50
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (player.drainedPosition(null) == null && System.nanoTime() < deadline) Thread.yield()
            assertEquals(50L, player.drainedPosition(null))
            player.enqueue(ByteArray(100))
            assertEquals(50L, player.drainedPosition(50L))
            track.head++
            assertEquals(null, player.drainedPosition(50L))
        } finally { player.stopNow() }
    }

    @Test fun playbackStartDependsOnHeadProgressNotQueuedWriteOrResume() {
        val track = FakeTrack()
        val wrote = CountDownLatch(1)
        track.onWrite = { wrote.countDown() }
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
        track.onWrite = { wrote.countDown() }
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
}
