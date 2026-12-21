package app.conduit.android.voice

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class HermesSpeechStreamTest {
    private class FakeSocket : SpeechSocket {
        val texts = mutableListOf<String>()
        val binary = mutableListOf<ByteArray>()
        var closed = 0
        var accepts = true
        override fun send(text: String): Boolean { texts += text; return accepts }
        override fun send(bytes: ByteArray): Boolean { binary += bytes; return accepts }
        override fun close() { closed++ }
    }

    private fun stream(
        socket: FakeSocket,
        fallbackText: MutableList<String> = mutableListOf(),
        encoded: MutableList<ByteArray> = mutableListOf(),
        started: MutableList<Int> = mutableListOf(),
        pcm: MutableList<ByteArray> = mutableListOf(),
        idleMs: Long = 20_000L,
        afterAudioIdleMs: Long = 60_000L,
    ) = HermesSpeechStream(
        socket = socket,
        fallback = { text -> fallbackText += text; byteArrayOf(7, 8) },
        onStart = { started += it },
        onPcm16 = { data, _ -> pcm += data },
        onEncodedAudio = { encoded += it },
        finishIdleTimeoutMs = idleMs,
        afterAudioIdleTimeoutMs = afterAudioIdleMs,
    )

    @Test fun happyPathStreamsPcmAndEnds() = runBlocking {
        val socket = FakeSocket()
        val started = mutableListOf<Int>()
        val pcm = mutableListOf<ByteArray>()
        val s = stream(socket, started = started, pcm = pcm)
        s.append("Hello ")
        s.append("world.")
        s.onText("""{"type":"start","sample_rate":24000}""")
        s.onBinary(byteArrayOf(1, 0, 2, 0))
        s.onBinary(byteArrayOf(3, 0))
        val finishing = async(SupervisorJob(), start = CoroutineStart.UNDISPATCHED) { s.finish() }
        s.onText("""{"type":"end"}""")
        assertTrue(finishing.await())
        assertEquals(listOf(24_000), started)
        assertEquals(2, pcm.size)
        assertEquals(
            listOf("""{"text":"Hello "}""", """{"text":"world."}""", """{"done":true}"""),
            socket.texts,
        )
        assertTrue(socket.closed > 0)
    }

    @Test fun startDefaultsTo24kAndBinaryBeforeStartStartsIt() = runBlocking {
        val socket = FakeSocket()
        val started = mutableListOf<Int>()
        val pcm = mutableListOf<ByteArray>()
        val s = stream(socket, started = started, pcm = pcm)
        s.onBinary(byteArrayOf(1, 0))
        val finishing = async(SupervisorJob(), start = CoroutineStart.UNDISPATCHED) { s.finish() }
        s.onText("""{"type":"end"}""")
        assertTrue(finishing.await())
        assertEquals(listOf(24_000), started)
        assertEquals(1, pcm.size)
    }

    @Test fun fallbackFrameUsesOneShotAudio() = runBlocking {
        val socket = FakeSocket()
        val fallbackText = mutableListOf<String>()
        val encoded = mutableListOf<ByteArray>()
        val s = stream(socket, fallbackText = fallbackText, encoded = encoded)
        s.append("Hello")
        s.onText("""{"type":"fallback"}""")
        val result = s.finish()
        assertFalse(result)
        assertEquals(listOf("Hello"), fallbackText)
        assertEquals(listOf(byteArrayOf(7, 8).toList()), encoded.map { it.toList() })
        assertTrue(socket.closed > 0)
    }

    @Test fun socketFailureBeforePcmFallsBackOnFinish() = runBlocking {
        val socket = FakeSocket()
        val fallbackText = mutableListOf<String>()
        val encoded = mutableListOf<ByteArray>()
        val s = stream(socket, fallbackText = fallbackText, encoded = encoded)
        s.append("Hello there.")
        s.onTransportFailure()
        assertFalse(s.finish())
        assertEquals("Hello there.", fallbackText.single())
        assertEquals(1, encoded.size)
    }

    @Test fun socketFailureAfterPcmFailsAtFinishWithoutReplaying() = runBlocking {
        val socket = FakeSocket()
        val fallbackText = mutableListOf<String>()
        val encoded = mutableListOf<ByteArray>()
        val s = stream(socket, fallbackText = fallbackText, encoded = encoded)
        s.append("Hello.")
        s.onBinary(byteArrayOf(1, 0))
        s.onTransportFailure()
        try {
            s.finish()
            fail("lost path must fail")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("Lost the connection to Hermes speech"))
        }
        assertTrue(fallbackText.isEmpty())
        assertTrue(encoded.isEmpty())
    }

    @Test fun fallbackFrameAfterPcmFailsWithoutReplaying() = runBlocking {
        val socket = FakeSocket()
        val fallbackText = mutableListOf<String>()
        val encoded = mutableListOf<ByteArray>()
        val pcm = mutableListOf<ByteArray>()
        val s = stream(socket, fallbackText = fallbackText, encoded = encoded, pcm = pcm)
        s.append("Hello.")
        s.onBinary(byteArrayOf(1, 0))
        s.onText("""{"type":"fallback"}""")
        try {
            s.finish()
            fail("fallback after audio must fail")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("Lost the connection to Hermes speech"))
        }
        assertEquals(1, pcm.size)
        assertTrue(fallbackText.isEmpty())
        assertTrue(encoded.isEmpty())
    }

    @Test fun pathComingBackBeforeFinishClearsLostPath() = runBlocking {
        val s = stream(FakeSocket())
        s.append("Hello.")
        s.onBinary(byteArrayOf(1, 0))
        s.onTransportFailure()
        s.onBinary(byteArrayOf(2, 0))
        val finishing = async(SupervisorJob(), start = CoroutineStart.UNDISPATCHED) { s.finish() }
        s.onText("""{"type":"end"}""")
        assertTrue(finishing.await())
    }

    @Test fun sendFailureBeforeAudioFallsBackAndAfterAudioFails() = runBlocking {
        val failing = FakeSocket().apply { accepts = false }
        val fallbackText = mutableListOf<String>()
        val s1 = stream(failing, fallbackText = fallbackText)
        s1.append("Hello")
        s1.append(" world")
        assertFalse(s1.finish())
        assertEquals("Hello world", fallbackText.single())

        val socket = FakeSocket()
        val s2 = stream(socket)
        s2.onBinary(byteArrayOf(1, 0))
        socket.accepts = false
        try {
            s2.append("more")
            fail("send failure after audio must surface")
        } catch (_: IOException) {
        }
        s2.cancel()
    }

    @Test fun errorFrameUsesSanitizedMessage() = runBlocking {
        val s = stream(FakeSocket())
        s.onText("""{"type":"error","message":"boom at https://host/x?token=abc"}""")
        try {
            s.finish()
            fail("error frame must fail")
        } catch (e: IOException) {
            assertEquals("boom at", e.message)
        }
    }

    @Test fun edgeTtsRefusalTellsHowToUpdateWithoutUrls() {
        val raw = "TTS chunk 1 failed (edge): 403, message='Invalid response status', url='wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1?TrustedClientToken=secret&ConnectionId=x'"
        val message = HermesSpeech.failureMessage(raw)
        assertTrue(message.contains("pip install -U edge-tts"))
        assertFalse(message.contains("TrustedClientToken"))
        assertFalse(message.contains("bing.com"))
        assertEquals(
            "TTS generation failed (openai): 500, message='Server error'",
            HermesSpeech.failureMessage("TTS generation failed (openai): 500, message='Server error', url='https://api.example.com/v1/audio?key=secret'"),
        )
        assertEquals("Fetch failed", HermesSpeech.failureMessage("Fetch https://host/x?token=abc failed"))
    }

    @Test fun postFinishIdleTimeoutFallsBackWithoutPcm() = runBlocking {
        val fallbackText = mutableListOf<String>()
        val encoded = mutableListOf<ByteArray>()
        val s = stream(FakeSocket(), fallbackText = fallbackText, encoded = encoded, idleMs = 80L)
        s.append("Hello")
        assertFalse(s.finish())
        assertEquals("Hello", fallbackText.single())
        assertEquals(1, encoded.size)
    }

    @Test fun postFinishIdleTimeoutAfterPcmFails() = runBlocking {
        val s = stream(FakeSocket(), idleMs = 80L, afterAudioIdleMs = 160L)
        s.append("Hello")
        s.onBinary(byteArrayOf(1, 0))
        try {
            s.finish()
            fail("silent stream after audio must time out")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("Hermes speech streaming timed out"))
        }
    }

    @Test fun pauseAfterAudioLongerThanFirstWindowStillCompletes() = runBlocking {
        val pcm = mutableListOf<ByteArray>()
        val s = stream(FakeSocket(), pcm = pcm, idleMs = 80L, afterAudioIdleMs = 5_000L)
        s.append("First. Second.")
        val finishing = async(SupervisorJob(), start = CoroutineStart.UNDISPATCHED) { s.finish() }
        s.onBinary(byteArrayOf(1, 0))
        delay(200)
        s.onBinary(byteArrayOf(2, 0))
        s.onText("""{"type":"end"}""")
        assertTrue(finishing.await())
        assertEquals(2, pcm.size)
    }

    @Test fun idleTimeoutResetsOnEveryPcmFrame() = runBlocking {
        val socket = FakeSocket()
        val s = stream(socket, idleMs = 200L, afterAudioIdleMs = 200L)
        s.append("A long reply")
        val finishing = async(SupervisorJob(), start = CoroutineStart.UNDISPATCHED) { s.finish() }
        repeat(6) {
            delay(50)
            s.onBinary(byteArrayOf(1, 0))
        }
        s.onText("""{"type":"end"}""")
        assertTrue(finishing.await())
    }

    @Test fun lateControlFramesAfterFallbackDoNotEndWithSilence() = runBlocking {
        val socket = FakeSocket()
        val fallbackText = mutableListOf<String>()
        val encoded = mutableListOf<ByteArray>()
        val s = stream(socket, fallbackText = fallbackText, encoded = encoded)
        s.append("Hello")
        s.onText("""{"type":"fallback"}""")
        s.onText("""{"type":"end"}""")
        s.onText("""{"type":"error","message":"late"}""")
        assertFalse(s.finish())
        assertEquals("Hello", fallbackText.single())
        assertEquals(1, encoded.size)
    }

    @Test fun binaryPcmStartingWithBraceIsNotParsedAsControl() = runBlocking {
        val socket = FakeSocket()
        val pcm = mutableListOf<ByteArray>()
        val s = stream(socket, pcm = pcm)
        val chunk = byteArrayOf('{'.code.toByte(), 0, 1, 0)
        s.onBinary(chunk)
        val finishing = async(SupervisorJob(), start = CoroutineStart.UNDISPATCHED) { s.finish() }
        s.onText("""{"type":"end"}""")
        assertTrue(finishing.await())
        assertEquals(listOf(chunk.toList()), pcm.map { it.toList() })
    }

    @Test fun cancelStopsAppendingAndClosesSocket() = runBlocking {
        val socket = FakeSocket()
        val s = stream(socket)
        s.cancel()
        try {
            s.append("late")
            fail("append after cancel must throw")
        } catch (_: kotlinx.coroutines.CancellationException) {
        }
        assertTrue(socket.texts.isEmpty())
        assertTrue(socket.closed > 0)
    }

    @Test fun silentEndForNonEmptyReplyTriggersOneShotFallback() = runBlocking {
        val socket = FakeSocket()
        val fallbackText = mutableListOf<String>()
        val encoded = mutableListOf<ByteArray>()
        val s = stream(socket, fallbackText = fallbackText, encoded = encoded)
        s.append("Hello.")
        val finishing = async(SupervisorJob(), start = CoroutineStart.UNDISPATCHED) { s.finish() }
        s.onText("""{"type":"end"}""")
        assertFalse(finishing.await())
        assertEquals(listOf("Hello."), fallbackText)
        assertEquals(1, encoded.size)
    }

    @Test fun silentEndForEmptyReplyCompletesNormallyWithoutFallback() = runBlocking {
        val socket = FakeSocket()
        val fallbackText = mutableListOf<String>()
        val encoded = mutableListOf<ByteArray>()
        val s = stream(socket, fallbackText = fallbackText, encoded = encoded)
        val finishing = async(SupervisorJob(), start = CoroutineStart.UNDISPATCHED) { s.finish() }
        s.onText("""{"type":"end"}""")
        assertFalse(finishing.await())
        assertTrue(fallbackText.isEmpty())
        assertTrue(encoded.isEmpty())
    }

    @Test fun discardReportingPlaybackStartedAbortsOneShotFallback() = runBlocking {
        val socket = FakeSocket()
        val fallbackText = mutableListOf<String>()
        val encoded = mutableListOf<ByteArray>()
        val s = HermesSpeechStream(
            socket = socket,
            fallback = { text -> fallbackText += text; byteArrayOf(7, 8) },
            onStart = {},
            onPcm16 = { _, _ -> },
            onEncodedAudio = { encoded += it },
            hasStartedPlayback = { false },
            onDiscardPendingAudio = { true },
        )
        s.append("Hello.")
        s.onBinary(byteArrayOf(1, 0))
        s.onText("""{"type":"fallback"}""")
        try {
            s.finish()
            fail("playback started at discard must fail instead of falling back")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("Lost the connection to Hermes speech"))
        }
        assertTrue(fallbackText.isEmpty())
        assertTrue(encoded.isEmpty())
    }

    @Test fun latePcmAfterFallbackTransitionIsRejected() = runBlocking {
        val socket = FakeSocket()
        val pcm = mutableListOf<ByteArray>()
        val started = mutableListOf<Int>()
        val fallbackText = mutableListOf<String>()
        val encoded = mutableListOf<ByteArray>()
        val s = HermesSpeechStream(
            socket = socket,
            fallback = { text -> fallbackText += text; byteArrayOf(7, 8) },
            onStart = { started += it },
            onPcm16 = { data, _ -> pcm += data },
            onEncodedAudio = { encoded += it },
            hasStartedPlayback = { false },
            onDiscardPendingAudio = { false },
        )
        s.append("Hello.")
        s.onTransportFailure()
        s.onText("""{"type":"start","sample_rate":24000}""")
        s.onBinary(byteArrayOf(1, 0, 2, 0))
        assertFalse(s.finish())
        assertTrue(started.isEmpty())
        assertTrue(pcm.isEmpty())
        assertEquals(listOf("Hello."), fallbackText)
        assertEquals(1, encoded.size)
    }
}
