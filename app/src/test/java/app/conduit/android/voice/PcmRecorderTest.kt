package app.conduit.android.voice

import android.app.Application
import app.conduit.android.data.VoiceBackend
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAudioRecord

/** How long a recording for Hermes may be, and the parts it is uploaded in. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PcmRecorderTest {
    private val second = PcmRecorder.SAMPLE_RATE * 2
    private val slice = second / 10

    /** `_MAX_TRANSCRIPTION_UPLOAD_BYTES` in Hermes' `audio.py`. */
    private val hermesLimit = 25 * 1024 * 1024

    @Test
    @Suppress("DEPRECATION")
    fun `a recording stops after half an hour and keeps all of it in parts Hermes takes`() {
        ShadowAudioRecord.setSource(object : ShadowAudioRecord.AudioRecordSource {
            override fun readInByteArray(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int, isBlocking: Boolean): Int {
                audioData.fill(0x20, offsetInBytes, offsetInBytes + sizeInBytes)
                return sizeInBytes
            }
        })
        try {
            val stopped = CountDownLatch(1)
            val recorder = PcmRecorder()
            assertTrue(recorder.start(onLimit = stopped::countDown))
            assertTrue(stopped.await(60, TimeUnit.SECONDS))
            val parts = recorder.stop()
            assertEquals(30 * 60, parts.sumOf { it.size } / second)
            assertTrue(parts.all { HermesSpeech.wav(it, PcmRecorder.SAMPLE_RATE).size <= hermesLimit })
        } finally {
            ShadowAudioRecord.clearSource()
        }
    }

    @Test fun `a part ends in the pause before it is full`() {
        val parts = PcmParts()
        val loud = ByteArray(slice) { 0x20 }
        val quiet = ByteArray(slice)
        val pauseAt = 10 * 60 * 10 - 120
        val slices = List(10 * 60 * 10 + 50) { if (it in pauseAt until pauseAt + 6) quiet else loud }
        slices.forEach { parts.write(it, slice) }

        val (first, rest) = parts.toList()
        assertTrue("cut at ${first.size / slice}", first.size / slice in pauseAt until pauseAt + 6)
        assertEquals(slices.size * slice, parts.size)
        val whole = ByteArray(parts.size)
        slices.forEachIndexed { index, bytes -> bytes.copyInto(whole, index * slice) }
        assertArrayEquals(whole, first + rest)
    }

    @Test fun `ten minutes stay one upload and a pause at the very end is no cut`() {
        val parts = PcmParts()
        val loud = ByteArray(slice) { 0x20 }
        repeat(10 * 60 * 10 - 5) { parts.write(loud, slice) }
        repeat(5) { parts.write(ByteArray(slice), slice) }
        assertEquals(1, parts.toList().size)
        parts.write(loud, slice)
        assertTrue(parts.toList().last().size >= second)
    }

    @Test fun `the words of all parts come back in order without the silent ones`() = runBlocking {
        val answers = ArrayDeque(listOf("one two", "", "three"))
        val uploads = mutableListOf<Int>()
        val hermes = object : VoiceBackend {
            override suspend fun transcribe(dataUrl: String): String {
                uploads += HermesSpeech.decodeDataUrl(dataUrl)!!.size - 44
                return answers.removeFirst()
            }
            override suspend fun speak(text: String) = byteArrayOf()
        }
        assertEquals("one two three", hermes.transcribe(listOf(ByteArray(2), ByteArray(4), ByteArray(6))))
        assertEquals(listOf(2, 4, 6), uploads)
    }
}
