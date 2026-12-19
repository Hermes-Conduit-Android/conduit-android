package app.conduit.android.voice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.Base64

class SpeechServerSpeechStreamTest {
    private class FakeSocket : SpeechSocket {
        val texts = mutableListOf<String>()
        var accepts = true
        var closed = 0
        override fun send(text: String): Boolean { texts += text; return accepts }
        override fun send(bytes: ByteArray): Boolean = accepts
        override fun close() { closed++ }
        fun types(): List<String> = texts.map { Json.parseToJsonElement(it).jsonObject["type"]!!.jsonPrimitive.content }
        fun objects(): List<JsonObject> = texts.map { Json.parseToJsonElement(it).jsonObject }
    }

    private fun pcmBase64(vararg bytes: Byte) = Base64.getEncoder().encodeToString(bytes)

    private fun stream(socket: FakeSocket, idleMs: Long = 20_000L) = SpeechServerSpeechStream(
        socket = socket,
        onStart = { },
        onPcm16 = { _, _ -> },
        idleTimeoutMs = idleMs,
    )

    @Test fun splitsSentencesLikeIos() {
        assertEquals("One.", SpeechServerSpeechStream.splitSentences("One. Two").ready)
        assertEquals(" Two", SpeechServerSpeechStream.splitSentences("One. Two").rest)
        assertEquals("", SpeechServerSpeechStream.splitSentences("Version 1.5 is").ready)
        assertEquals("Line\n", SpeechServerSpeechStream.splitSentences("Line\nNext").ready)
        assertEquals("今天很好。", SpeechServerSpeechStream.splitSentences("今天很好。明天").ready)
        assertEquals(280, SpeechServerSpeechStream.splitSentences("字".repeat(300)).ready.length)
        assertTrue(SpeechServerSpeechStream.splitSentences("word ".repeat(400)).ready.length <= 280)
        assertTrue(SpeechServerSpeechStream.splitSentences("word ".repeat(80)).ready.isNotEmpty())
        assertEquals("One.", SpeechServerSpeechStream.splitSentences("One. Two. Three").ready)
    }

    @Test fun comparesTranscriptsLoosely() {
        assertTrue(SpeechServerSpeechStream.isReadingBack("it's 5", "It's 5 o'clock."))
        assertTrue(SpeechServerSpeechStream.isReadingBack("", "Anything"))
        assertEquals(SpeechServerSpeechStream.comparable("Café"), SpeechServerSpeechStream.comparable("cafe"))
        assertEquals(SpeechServerSpeechStream.comparable("ＡＢＣ１２３"), SpeechServerSpeechStream.comparable("abc123"))
        assertFalse(SpeechServerSpeechStream.isReadingBack("Of course", "It's 5 o'clock."))
        assertFalse(SpeechServerSpeechStream.isReadingBack("It's 5 o'clock. Anything else?", "It's 5 o'clock."))
    }

    @Test fun readsEachSentenceBackInOrder() = runBlocking {
        val socket = FakeSocket()
        val started = mutableListOf<Int>()
        val audio = mutableListOf<Byte>()
        val out = SpeechServerSpeechStream(socket, { started += it }, { pcm, _ -> audio += pcm.toList() })
        out.append("Hello there. How are")
        assertEquals(listOf("session.update", "conversation.item.create", "response.create"), socket.types())
        val session = socket.objects()[0]["session"]!!.jsonObject
        assertEquals("audio", session["output_modalities"]!!.jsonArray.single().jsonPrimitive.content)
        val item = socket.objects()[1]["item"]!!.jsonObject
        val content = item["content"]!!.jsonArray.single().jsonObject
        assertEquals("Hello there.", content["text"]!!.jsonPrimitive.content)

        out.append(" you?")
        val finishing = async(SupervisorJob(), start = CoroutineStart.UNDISPATCHED) { out.finish() }
        val pcm = pcmBase64(1, 0, 2, 0)
        out.onText("""{"type":"response.output_audio_transcript.delta","delta":"Hello"}""")
        out.onText("""{"type":"response.output_audio.delta","delta":"$pcm"}""")
        out.onText("""{"type":"response.output_audio_transcript.delta","delta":" there."}""")
        out.onText("""{"type":"response.done"}""")
        assertEquals(5, socket.texts.size)
        val second = socket.objects()[3]["item"]!!.jsonObject
        assertEquals("How are you?", second["content"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content)
        out.onText("""{"type":"response.output_audio.delta","delta":"$pcm"}""")
        out.onText("""{"type":"response.output_audio_transcript.delta","delta":"how are you"}""")
        out.onText("""{"type":"response.done"}""")
        assertTrue(finishing.await())
        assertEquals(listOf(24_000), started)
        assertEquals(listOf(1, 0, 2, 0, 1, 0, 2, 0).map { it.toByte() }, audio)
    }

    @Test fun removesMarkdownBeforeSending() = runBlocking {
        val socket = FakeSocket()
        val out = SpeechServerSpeechStream(socket, { }, { _, _ -> })
        out.append("The capital is **Québec**. More")
        val content = socket.objects()[1]["item"]!!.jsonObject["content"]!!.jsonArray.single().jsonObject
        assertEquals("The capital is Québec.", content["text"]!!.jsonPrimitive.content)
        out.cancel()
    }

    @Test fun mismatchCancelsAndFails() = runBlocking {
        val socket = FakeSocket()
        val out = SpeechServerSpeechStream(socket, { }, { _, _ -> })
        out.append("The lights are on.")
        val finishing = async(SupervisorJob(), start = CoroutineStart.UNDISPATCHED) { out.finish() }
        assertEquals("response.create", socket.types().last())
        out.onText("""{"type":"response.output_audio_transcript.delta","delta":"Sure, I can help"}""")
        try {
            finishing.await()
            fail("answering server must fail")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("model address"))
        }
        assertEquals("response.cancel", socket.types().last())
        assertTrue(socket.closed > 0)
    }

    @Test fun silentResponseDoneFails() = runBlocking {
        val socket = FakeSocket()
        val out = SpeechServerSpeechStream(socket, { }, { _, _ -> })
        out.append("Hello.")
        val finishing = async(SupervisorJob(), start = CoroutineStart.UNDISPATCHED) { out.finish() }
        out.onText("""{"type":"response.done"}""")
        try {
            finishing.await()
            fail("silent response must fail")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("couldn't speak"))
        }
        assertEquals("response.cancel", socket.types().last())
    }

    @Test fun silentResponseBeforeFinishFailsImmediately() = runBlocking {
        val socket = FakeSocket()
        val out = SpeechServerSpeechStream(socket, { }, { _, _ -> })
        out.append("Hello. ")
        assertEquals("response.create", socket.types().last())
        out.onText("""{"type":"response.done"}""")
        assertEquals("response.cancel", socket.types().last())
        try {
            out.finish()
            fail("silent response must fail")
        } catch (_: IOException) {
        }
    }

    @Test fun halfReadSentenceFails() = runBlocking {
        val socket = FakeSocket()
        val out = SpeechServerSpeechStream(socket, { }, { _, _ -> })
        out.append("It's 5 o'clock.")
        val finishing = async(SupervisorJob(), start = CoroutineStart.UNDISPATCHED) { out.finish() }
        val pcm = pcmBase64(1, 0)
        out.onText("""{"type":"response.output_audio.delta","delta":"$pcm"}""")
        out.onText("""{"type":"response.output_audio_transcript.delta","delta":"It's 5"}""")
        out.onText("""{"type":"response.done"}""")
        try {
            finishing.await()
            fail("half-read sentence must fail")
        } catch (_: IOException) {
        }
    }

    @Test fun errorFrameSanitizesLinks() = runBlocking {
        val socket = FakeSocket()
        val out = SpeechServerSpeechStream(socket, { }, { _, _ -> })
        out.onText("""{"type":"error","error":{"message":"boom at https://host/x?token=abc"}}""")
        try {
            out.finish()
            fail("error frame must fail")
        } catch (e: IOException) {
            assertEquals("boom at", e.message)
        }
    }

    @Test fun idleTimeoutFailsAfterFinish() = runBlocking {
        val socket = FakeSocket()
        val out = SpeechServerSpeechStream(socket, { }, { _, _ -> }, idleTimeoutMs = 80L)
        out.append("Hello.")
        try {
            out.finish()
            fail("silent server must time out")
        } catch (e: IOException) {
            assertEquals("Your speech server stopped speaking.", e.message)
        }
    }

    @Test fun cancelSendsResponseCancelAndCloses() = runBlocking {
        val socket = FakeSocket()
        val out = SpeechServerSpeechStream(socket, { }, { _, _ -> })
        out.append("Hello. ")
        out.cancel()
        assertEquals("response.cancel", socket.types().last())
        assertTrue(socket.closed > 0)
        try {
            out.append("More. ")
            fail("append after cancel must throw")
        } catch (_: CancellationException) {
        }
    }

    @Test fun transportFailureFailsTheReply() = runBlocking {
        val out = SpeechServerSpeechStream(FakeSocket(), { }, { _, _ -> })
        out.onTransportFailure()
        try {
            out.finish()
            fail("lost connection must fail")
        } catch (_: IOException) {
        }
    }

    @Test fun audioBeforeMismatchedTranscriptIsNotPlayed() = runBlocking {
        val socket = FakeSocket()
        val started = mutableListOf<Int>()
        val audio = mutableListOf<Byte>()
        val out = SpeechServerSpeechStream(socket, { started += it }, { pcm, _ -> audio += pcm.toList() })
        out.append("The lights are on.")
        val finishing = async(SupervisorJob(), start = CoroutineStart.UNDISPATCHED) { out.finish() }
        val pcm = pcmBase64(1, 0, 2, 0)
        out.onText("""{"type":"response.output_audio.delta","delta":"$pcm"}""")
        out.onText("""{"type":"response.output_audio_transcript.delta","delta":"Sure, I can help"}""")
        try {
            finishing.await()
            fail("mismatched transcript must fail")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("model address"))
        }
        assertTrue(started.isEmpty())
        assertTrue(audio.isEmpty())
    }

    @Test fun audioBeforeValidTranscriptPlaysAfterResponseDone() = runBlocking {
        val socket = FakeSocket()
        val started = mutableListOf<Int>()
        val audio = mutableListOf<Byte>()
        val out = SpeechServerSpeechStream(socket, { started += it }, { pcm, _ -> audio += pcm.toList() })
        out.append("Good morning.")
        val finishing = async(SupervisorJob(), start = CoroutineStart.UNDISPATCHED) { out.finish() }
        val pcm = pcmBase64(3, 0, 4, 0)
        out.onText("""{"type":"response.output_audio.delta","delta":"$pcm"}""")
        assertTrue(started.isEmpty())
        assertTrue(audio.isEmpty())
        out.onText("""{"type":"response.output_audio_transcript.delta","delta":"Good morning."}""")
        assertTrue(audio.isEmpty())
        out.onText("""{"type":"response.done"}""")
        assertTrue(finishing.await())
        assertEquals(listOf(24_000), started)
        assertEquals(listOf<Byte>(3, 0, 4, 0), audio)
    }

    @Test fun finishQueuesFinalFragmentBeforeEarlierResponseDoneClosesStream() = runBlocking {
        val socket = FakeSocket()
        val out = SpeechServerSpeechStream(socket, { }, { _, _ -> })
        out.append("First. Second")
        val finishing = async(SupervisorJob(), start = CoroutineStart.UNDISPATCHED) { out.finish() }
        val pcm = pcmBase64(1, 0)
        out.onText("""{"type":"response.output_audio.delta","delta":"$pcm"}""")
        out.onText("""{"type":"response.output_audio_transcript.delta","delta":"First."}""")
        out.onText("""{"type":"response.done"}""")
        assertEquals("Second", socket.objects()[3]["item"]!!.jsonObject["content"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content)
        out.onText("""{"type":"response.output_audio.delta","delta":"$pcm"}""")
        out.onText("""{"type":"response.output_audio_transcript.delta","delta":"Second"}""")
        out.onText("""{"type":"response.done"}""")
        assertTrue(finishing.await())
    }

    @Test fun splitSentencesEnforcesLimitBeforeLatePunctuation() {
        val text = "字".repeat(300) + "。"
        val split = SpeechServerSpeechStream.splitSentences(text)
        assertEquals(280, split.ready.length)
        assertEquals(21, split.rest.length)
    }

    @Test fun splitSentencesKeepsSurrogatePairIntactAtHardBoundary() {
        val emoji = "\uD83D\uDE00"
        val text = "a".repeat(279) + emoji + "b".repeat(10)
        val split = SpeechServerSpeechStream.splitSentences(text)
        assertEquals(279, split.ready.length)
        assertFalse(Character.isHighSurrogate(split.ready.last()))
        assertTrue(split.rest.startsWith(emoji))
    }

    @Test fun finishWaitsForVerifiedPcmDeliveryOfLastSentence() = runBlocking {
        val socket = FakeSocket()
        val audio = mutableListOf<Byte>()
        val enteredDelivery = java.util.concurrent.CountDownLatch(1)
        val releaseDelivery = java.util.concurrent.CountDownLatch(1)
        val out = SpeechServerSpeechStream(
            socket = socket,
            onStart = {},
            onPcm16 = { pcm, _ ->
                if (audio.isEmpty()) {
                    enteredDelivery.countDown()
                    releaseDelivery.await(2, java.util.concurrent.TimeUnit.SECONDS)
                }
                audio += pcm.toList()
            },
        )
        out.append("Hello. ")
        val pcm1 = pcmBase64(1, 0)
        val pcm2 = pcmBase64(2, 0)
        out.onText("""{"type":"response.output_audio.delta","delta":"$pcm1"}""")
        out.onText("""{"type":"response.output_audio.delta","delta":"$pcm2"}""")
        out.onText("""{"type":"response.output_audio_transcript.delta","delta":"Hello."}""")

        val deliveryThread = Thread {
            out.onText("""{"type":"response.done"}""")
        }
        deliveryThread.start()
        assertTrue(enteredDelivery.await(2, java.util.concurrent.TimeUnit.SECONDS))

        // finish() arrives while verified PCM is still being delivered to the player.
        val finishing = async(SupervisorJob(), start = CoroutineStart.UNDISPATCHED) { out.finish() }
        assertFalse(finishing.isCompleted)
        releaseDelivery.countDown()
        deliveryThread.join(2_000)

        assertTrue(finishing.await())
        assertEquals(listOf<Byte>(1, 0, 2, 0), audio)
    }

    @Test fun responseAudioBudgetExceededFailsWithoutRetainingExcess() = runBlocking {
        val socket = FakeSocket()
        val audio = mutableListOf<Byte>()
        val out = SpeechServerSpeechStream(
            socket = socket,
            onStart = {},
            onPcm16 = { pcm, _ -> audio += pcm.toList() },
            maxResponseAudioBytes = 4,
        )
        out.append("Hello.")
        val finishing = async(SupervisorJob(), start = CoroutineStart.UNDISPATCHED) { out.finish() }
        val chunk = pcmBase64(1, 0, 2, 0) // 4 bytes: fits within budget
        out.onText("""{"type":"response.output_audio.delta","delta":"$chunk"}""")
        // Next chunk pushes past the 4-byte budget and must fail immediately.
        out.onText("""{"type":"response.output_audio.delta","delta":"${pcmBase64(3, 0)}"}""")
        try {
            finishing.await()
            fail("audio exceeding per-response budget must fail")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("couldn't speak"))
        }
        assertTrue(audio.isEmpty())
        assertEquals("response.cancel", socket.types().last())
        assertTrue(socket.closed > 0)
    }
}
