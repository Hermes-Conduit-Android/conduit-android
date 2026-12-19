package app.conduit.android.voice

import android.app.Application
import android.media.AudioAttributes
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class PcmStreamPlayerAndroidTest {

    @Test
    fun preApi31AudioTrackShortReplyPadsSilenceAndPlaysInsteadOfStalling() = runBlocking {
        val delegate = PcmStreamPlayer.createAudioTrack(24_000, AudioAttributes.USAGE_MEDIA)
        assertNotNull("AudioTrack must initialize on API 28", delegate)
        val realTrack = delegate!!
        val capacity = realTrack.bufferCapacityInFrames
        assertTrue("bufferCapacityInFrames must be positive on API 28", capacity > 0)
        assertFalse(
            "setStartThresholdInFrames must report unsupported on API 28",
            realTrack.setStartThresholdInFrames(100),
        )

        val requiredBytesToStart = capacity * 2
        val totalWritten = AtomicInteger(0)
        val thresholdRejected = AtomicBoolean(false)
        val head = AtomicLong(0L)
        val paddedChunks = java.util.Collections.synchronizedList(mutableListOf<ByteArray>())

        // Delegates every AudioTrack call to the real API 28 AndroidPcmTrack while
        // simulating Android 9/10 AudioFlinger holding playbackHeadPosition at 0
        // until the written frames fill the track's buffer capacity.
        val observedTrack = object : PcmTrack by realTrack {
            override val playbackHeadPosition: Long get() = head.get()

            override fun setStartThresholdInFrames(frames: Int): Boolean {
                val supported = realTrack.setStartThresholdInFrames(frames)
                if (!supported) thresholdRejected.set(true)
                return supported
            }

            override fun writeNonBlocking(bytes: ByteArray, offset: Int, length: Int): Int {
                val written = realTrack.writeNonBlocking(bytes, offset, length)
                if (written > 0) {
                    val prev = totalWritten.getAndAdd(written)
                    if (prev >= 200) {
                        paddedChunks += bytes.copyOfRange(offset, offset + written)
                    }
                }
                return written
            }
        }

        val clock = AtomicLong(0L)
        var startedCount = 0
        val player = PcmStreamPlayer(
            onPlaybackStarted = { startedCount++ },
            drainTimeoutGraceMs = 150L,
            nowMs = { clock.get() },
            sleepMs = { ms ->
                clock.addAndGet(ms)
                if (totalWritten.get() >= requiredBytesToStart) {
                    head.addAndGet(50L)
                }
                true
            },
            trackFactory = { _, _ -> observedTrack },
        )
        try {
            player.start(24_000, 1f)
            // Short 100-frame reply (200 bytes), well below API 28 AudioTrack capacity.
            player.enqueue(ByteArray(200) { 21 })
            player.drainAndFinish()

            assertTrue(thresholdRejected.get())
            assertEquals(1, startedCount)
            assertTrue(player.hasPlaybackStarted())
            assertEquals(requiredBytesToStart, totalWritten.get())
            assertTrue(paddedChunks.isNotEmpty())
            assertTrue(paddedChunks.all { chunk -> chunk.all { it == 0.toByte() } })
            assertEquals(100L, head.get())
        } finally {
            player.stopNow()
        }
    }

    @Test
    @Config(sdk = [31])
    fun api31AudioTrackInitializesWithStartThresholdSupport() {
        val track = PcmStreamPlayer.createAudioTrack(24_000, AudioAttributes.USAGE_MEDIA)
        assertNotNull("AudioTrack must initialize on API 31", track)
        try {
            assertTrue(track!!.bufferCapacityInFrames > 0)
            // Calling setStartThresholdInFrames on API 31 must not throw.
            track.setStartThresholdInFrames(minOf(track.bufferCapacityInFrames, 1200))
        } finally {
            track?.release()
        }
    }
}
