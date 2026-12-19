package app.conduit.android.voice

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The microphone fallback decided in [MicInputPolicy] (issue #220): a source
 * that opens but delivers only zeros must be abandoned for the next one, and
 * the last source failing must be a failure rather than another retry.
 */
class MicInputPolicyTest {

    @Test
    fun `a working source is kept`() {
        assertEquals(
            MicInputPolicy.Step.KEEP,
            MicInputPolicy.step(index = 0, elapsedMillis = 5_000, sawAudio = true, lastReadPositive = true),
        )
    }

    @Test
    fun `a quiet source is given time before it counts as dead`() {
        assertEquals(
            MicInputPolicy.Step.KEEP,
            MicInputPolicy.step(index = 0, elapsedMillis = 500, sawAudio = false, lastReadPositive = true),
        )
    }

    @Test
    fun `a source silent for the whole window moves to the next one`() {
        assertEquals(
            MicInputPolicy.Step.NEXT_SOURCE,
            MicInputPolicy.step(
                index = 0,
                elapsedMillis = MicInputPolicy.DEAD_INPUT_MILLIS,
                sawAudio = false,
                lastReadPositive = true,
            ),
        )
    }

    @Test
    fun `a failed read moves on immediately`() {
        assertEquals(
            MicInputPolicy.Step.NEXT_SOURCE,
            MicInputPolicy.step(index = 1, elapsedMillis = 0, sawAudio = false, lastReadPositive = false),
        )
    }

    @Test
    fun `the last silent source fails instead of retrying`() {
        assertEquals(
            MicInputPolicy.Step.FAIL,
            MicInputPolicy.step(
                index = MicInputPolicy.SOURCES.lastIndex,
                elapsedMillis = MicInputPolicy.DEAD_INPUT_MILLIS,
                sawAudio = false,
                lastReadPositive = true,
            ),
        )
    }

    @Test
    fun `audio seen after a quiet start keeps the source`() {
        assertEquals(
            MicInputPolicy.Step.KEEP,
            MicInputPolicy.step(
                index = 0,
                elapsedMillis = MicInputPolicy.DEAD_INPUT_MILLIS * 3,
                sawAudio = true,
                lastReadPositive = true,
            ),
        )
    }

    @Test
    fun `the fallback order is recognition then communication then mic`() {
        assertEquals(
            listOf(
                android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION,
                android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                android.media.MediaRecorder.AudioSource.MIC,
            ),
            MicInputPolicy.SOURCES,
        )
    }

    @Test
    fun `each source is tried once - no source after the last`() {
        val steps = MicInputPolicy.SOURCES.indices.map { index ->
            MicInputPolicy.step(
                index = index,
                elapsedMillis = MicInputPolicy.DEAD_INPUT_MILLIS,
                sawAudio = false,
                lastReadPositive = true,
            )
        }
        assertEquals(MicInputPolicy.Step.NEXT_SOURCE, steps[0])
        assertEquals(MicInputPolicy.Step.NEXT_SOURCE, steps[1])
        assertEquals(MicInputPolicy.Step.FAIL, steps[2])
        assertTrue(steps.dropLast(1).all { it == MicInputPolicy.Step.NEXT_SOURCE })
    }

    @Test
    fun `source switch paused across stop releases the replacement exactly once`() {
        val releases = ConcurrentHashMap<String, AtomicInteger>()
        fun count(name: String) = releases.computeIfAbsent(name) { AtomicInteger(0) }
        val capture = ActiveCapture<String> { name -> count(name).incrementAndGet() }
        capture.begin("initial")

        val replacementOpened = CountDownLatch(1)
        val stopFinished = CountDownLatch(1)
        val published = AtomicBoolean(true)

        val reader = Thread {
            capture.releaseCurrent()
            val replacement = "replacement"
            replacementOpened.countDown()
            assertTrue(stopFinished.await(2, TimeUnit.SECONDS))
            published.set(capture.publish(replacement))
        }.also { it.start() }

        assertTrue(replacementOpened.await(2, TimeUnit.SECONDS))
        // Simulate stop() timing out on join(500) while the reader is between openNext and publish.
        capture.markStopped()
        capture.releaseCurrent()
        stopFinished.countDown()
        reader.join(2_000)

        assertFalse(published.get())
        assertNull(capture.current())
        assertEquals(1, count("initial").get())
        assertEquals(1, count("replacement").get())
    }

    @Test
    fun `published replacement is released once on stop`() {
        val released = AtomicInteger(0)
        val capture = ActiveCapture<String> { released.incrementAndGet() }
        capture.begin("initial")
        capture.releaseCurrent()
        assertTrue(capture.publish("replacement"))
        assertEquals("replacement", capture.current())

        capture.markStopped()
        capture.releaseCurrent()
        capture.releaseCurrent()
        assertNull(capture.current())
        assertEquals(2, released.get())
    }

    @Test
    fun `active call source order prefers voice communication first`() {
        assertEquals(
            listOf(
                android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                android.media.MediaRecorder.AudioSource.MIC,
                android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION,
            ),
            MicInputPolicy.sources(preferCommunication = true),
        )
        assertEquals(MicInputPolicy.SOURCES, MicInputPolicy.sources(preferCommunication = false))
    }

    @Test
    fun `single LSB noise stays below active mic threshold while speech exceeds it`() {
        val oneLsb = ByteArray(3200)
        oneLsb[0] = 1
        oneLsb[1] = 0
        assertTrue(PcmRecorder.rmsLevel(oneLsb, oneLsb.size) < MicInputPolicy.MIN_ACTIVE_LEVEL)

        val speech = ByteArray(3200)
        for (i in speech.indices step 2) {
            val sample = if ((i / 2) % 2 == 0) 3000 else -3000
            speech[i] = (sample and 0xFF).toByte()
            speech[i + 1] = (sample shr 8).toByte()
        }
        assertTrue(PcmRecorder.rmsLevel(speech, speech.size) >= MicInputPolicy.MIN_ACTIVE_LEVEL)
    }
}
