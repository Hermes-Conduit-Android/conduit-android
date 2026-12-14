package app.conduit.android.voice

import org.junit.Assert.assertEquals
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
}
