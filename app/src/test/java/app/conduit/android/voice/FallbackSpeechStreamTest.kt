package app.conduit.android.voice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

class FallbackSpeechStreamTest {
    private fun collector(collected: MutableList<String>): ((Int) -> Unit, (ByteArray, Int) -> Unit) -> VoiceSpeechStream =
        { _, _ ->
            object : VoiceSpeechStream {
                override suspend fun append(text: String) { collected += text }
                override suspend fun finish(): Boolean = true
                override fun cancel() {}
            }
        }

    private fun scripted(
        appendError: Throwable? = null,
        finishError: Throwable? = null,
    ) = object : VoiceSpeechStream {
        val appended = mutableListOf<String>()
        var finished = false
        var cancelled = false
        override suspend fun append(text: String) {
            appendError?.let { throw it }
            appended += text
        }
        override suspend fun finish(): Boolean {
            finishError?.let { throw it }
            finished = true
            return true
        }
        override fun cancel() { cancelled = true }
    }

    @Test fun failureDuringOpenFallsBackWithAllText() = runBlocking {
        val collected = mutableListOf<String>()
        var fallbackCount = 0
        val stream = FallbackSpeechStream.open(
            primary = { _, _, _ -> throw IOException("no ticket") },
            onDevice = collector(collected),
            onStart = { },
            onPcm16 = { _, _ -> },
            onEncodedAudio = { },
            onFallback = { fallbackCount++ },
        )
        stream.append("Hello ")
        stream.append("there.")
        assertTrue(stream.finish())
        assertEquals(1, fallbackCount)
        assertEquals(listOf("Hello there."), collected)
    }

    @Test fun failureDuringAppendFallsBackBeforeAudio() = runBlocking {
        val collected = mutableListOf<String>()
        var fallbackCount = 0
        val primary = scripted(appendError = IOException("dropped"))
        val stream = FallbackSpeechStream.open(
            primary = { _, _, _ -> primary },
            onDevice = collector(collected),
            onStart = { },
            onPcm16 = { _, _ -> },
            onEncodedAudio = { },
            onFallback = { fallbackCount++ },
        )
        stream.append("Hello ")
        stream.append("world")
        assertTrue(stream.finish())
        assertEquals(1, fallbackCount)
        assertEquals(listOf("Hello world"), collected)
        assertTrue(primary.cancelled)
    }

    @Test fun failureDuringFinishFallsBackBeforeAudio() = runBlocking {
        val collected = mutableListOf<String>()
        val primary = scripted(finishError = IOException("dropped"))
        val stream = FallbackSpeechStream.open(
            primary = { _, _, _ -> primary },
            onDevice = collector(collected),
            onStart = { },
            onPcm16 = { _, _ -> },
            onEncodedAudio = { },
        )
        stream.append("Hi.")
        assertTrue(stream.finish())
        assertEquals(listOf("Hi."), collected)
    }

    @Test fun failureAfterAudioStartedPropagatesWithoutReplay() = runBlocking {
        val collected = mutableListOf<String>()
        var fallbackCount = 0
        val stream = FallbackSpeechStream.open(
            primary = { _, pcm, _ ->
                object : VoiceSpeechStream {
                    override suspend fun append(text: String) {}
                    override suspend fun finish(): Boolean {
                        pcm(byteArrayOf(1, 0), 24_000)
                        throw IOException("dropped")
                    }
                    override fun cancel() {}
                }
            },
            onDevice = collector(collected),
            onStart = { },
            onPcm16 = { _, _ -> },
            onEncodedAudio = { },
            onFallback = { fallbackCount++ },
        )
        stream.append("Hello.")
        try {
            stream.finish()
            fail("failure after audio must propagate")
        } catch (_: IOException) {
        }
        assertEquals(0, fallbackCount)
        assertTrue(collected.isEmpty())
    }

    @Test fun failureBeforeEncodedPlaybackStartsFallsBackOnDevice() = runBlocking {
        val collected = mutableListOf<String>()
        var fallbackCount = 0
        var discarded = 0
        val stream = FallbackSpeechStream.open(
            primary = { _, _, encoded ->
                object : VoiceSpeechStream {
                    override suspend fun append(text: String) {}
                    override suspend fun finish(): Boolean {
                        encoded(byteArrayOf(1, 2))
                        return true
                    }
                    override fun cancel() {}
                }
            },
            onDevice = collector(collected),
            onStart = { },
            onPcm16 = { _, _ -> },
            onEncodedAudio = { throw IOException("setup failed before start") },
            onFallback = { fallbackCount++ },
            hasStartedPlayback = { false },
            onDiscardPendingAudio = { discarded++; false },
        )
        stream.append("Hello.")
        assertTrue(stream.finish())
        assertEquals(1, fallbackCount)
        assertEquals(1, discarded)
        assertEquals(listOf("Hello."), collected)
    }

    @Test fun failureAfterEncodedPlaybackStartsDoesNotReplayOnDevice() = runBlocking {
        val collected = mutableListOf<String>()
        var fallbackCount = 0
        var started = false
        val stream = FallbackSpeechStream.open(
            primary = { _, _, encoded ->
                object : VoiceSpeechStream {
                    override suspend fun append(text: String) {}
                    override suspend fun finish(): Boolean {
                        encoded(byteArrayOf(1, 2))
                        return true
                    }
                    override fun cancel() {}
                }
            },
            onDevice = collector(collected),
            onStart = { },
            onPcm16 = { _, _ -> },
            onEncodedAudio = {
                started = true
                throw IOException("play failed after start")
            },
            onFallback = { fallbackCount++ },
            hasStartedPlayback = { started },
        )
        stream.append("Hello.")
        try {
            stream.finish()
            fail("playback failure after start must propagate")
        } catch (_: IOException) {
        }
        assertEquals(0, fallbackCount)
        assertTrue(collected.isEmpty())
    }

    @Test fun failureAfterPcmQueuedBeforePlaybackStartsFallsBackAndDiscards() = runBlocking {
        val collected = mutableListOf<String>()
        var fallbackCount = 0
        var discarded = 0
        val stream = FallbackSpeechStream.open(
            primary = { _, pcm, _ ->
                object : VoiceSpeechStream {
                    override suspend fun append(text: String) {}
                    override suspend fun finish(): Boolean {
                        pcm(byteArrayOf(1, 0), 24_000)
                        throw IOException("dropped while paused")
                    }
                    override fun cancel() {}
                }
            },
            onDevice = collector(collected),
            onStart = { },
            onPcm16 = { _, _ -> },
            onEncodedAudio = { },
            onFallback = { fallbackCount++ },
            hasStartedPlayback = { false },
            onDiscardPendingAudio = { discarded++; false },
        )
        stream.append("Paused reply.")
        assertTrue(stream.finish())
        assertEquals(1, fallbackCount)
        assertEquals(1, discarded)
        assertEquals(listOf("Paused reply."), collected)
    }

    @Test fun playbackStartingBetweenAppendFailureAndFinishPreventsOnDeviceReplay() = runBlocking {
        val collected = mutableListOf<String>()
        var fallbackCount = 0
        var started = false
        var discarded = 0
        val primary = scripted(appendError = IOException("socket dropped"))
        val stream = FallbackSpeechStream.open(
            primary = { _, _, _ -> primary },
            onDevice = collector(collected),
            onStart = { },
            onPcm16 = { _, _ -> },
            onEncodedAudio = { },
            onFallback = { fallbackCount++ },
            hasStartedPlayback = { started },
            onDiscardPendingAudio = { discarded++; started },
        )
        stream.append("Hello ")
        // Queued PCM starts playing after primaryFailed recorded the error and before finish().
        started = true
        try {
            stream.finish()
            fail("playback started before fallback commit must propagate original error")
        } catch (e: IOException) {
            assertEquals("socket dropped", e.message)
        }
        assertEquals(0, fallbackCount)
        assertTrue(collected.isEmpty())
        assertTrue(primary.cancelled)
    }

    @Test fun discardReportingPlaybackStartedBlocksFallbackAtomically() = runBlocking {
        val collected = mutableListOf<String>()
        var fallbackCount = 0
        val primary = scripted(finishError = IOException("dropped"))
        val stream = FallbackSpeechStream.open(
            primary = { _, _, _ -> primary },
            onDevice = collector(collected),
            onStart = { },
            onPcm16 = { _, _ -> },
            onEncodedAudio = { },
            onFallback = { fallbackCount++ },
            hasStartedPlayback = { false },
            onDiscardPendingAudio = { true },
        )
        stream.append("Hello.")
        try {
            stream.finish()
            fail("atomic discard reporting started playback must block fallback")
        } catch (e: IOException) {
            assertEquals("dropped", e.message)
        }
        assertEquals(0, fallbackCount)
        assertTrue(collected.isEmpty())
    }

    @Test fun cancellationIsNotAFailureToFallBackFrom() = runBlocking {
        val collected = mutableListOf<String>()
        var fallbackCount = 0
        val stream = FallbackSpeechStream.open(
            primary = { start, _, _ ->
                object : VoiceSpeechStream {
                    override suspend fun append(text: String) {}
                    override suspend fun finish(): Boolean {
                        start(24_000)
                        throw CancellationException()
                    }
                    override fun cancel() {}
                }
            },
            onDevice = collector(collected),
            onStart = { throw CancellationException() },
            onPcm16 = { _, _ -> },
            onEncodedAudio = { },
            onFallback = { fallbackCount++ },
        )
        stream.append("Hello.")
        try {
            stream.finish()
            fail("cancellation must reach the caller")
        } catch (_: CancellationException) {
        }
        assertEquals(0, fallbackCount)
        assertTrue(collected.isEmpty())
    }
}
