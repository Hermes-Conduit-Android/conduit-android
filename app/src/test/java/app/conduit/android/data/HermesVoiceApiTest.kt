package app.conduit.android.data

import app.conduit.android.push.DashboardRequest
import app.conduit.android.voice.VoiceSpeechOutput
import app.conduit.android.voice.VoiceSpeechStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.Base64

class HermesVoiceApiTest {
    private class Fake(val answer: JsonObject) : DashboardRequest {
        var method = ""; var path = ""; var profile = ""; var body: JsonObject? = null
        override suspend fun request(method: String, path: String, profile: String, query: List<Pair<String, String>>, body: JsonObject?): JsonObject {
            this.method = method; this.path = path; this.profile = profile; this.body = body
            return answer
        }
    }

    @Test fun transcribePostsTheClipAndTrimsTheWords() = runBlocking {
        val fake = Fake(buildJsonObject { put("transcript", "  hello there \n") })
        val text = HermesVoiceApi(fake, { "work" }).transcribe("data:audio/wav;base64,AAAA")
        assertEquals("hello there", text)
        assertEquals("POST", fake.method)
        assertEquals("/api/audio/transcribe", fake.path)
        assertEquals("work", fake.profile)
        assertEquals("data:audio/wav;base64,AAAA", (fake.body!!["data_url"] as JsonPrimitive).content)
        assertEquals("audio/wav", (fake.body!!["mime_type"] as JsonPrimitive).content)
    }

    @Test fun transcribeAcceptsTextAndQuietAudioIsEmpty() = runBlocking {
        assertEquals("hi", HermesVoiceApi(Fake(buildJsonObject { put("text", "hi") }), { "p" }).transcribe("x"))
        assertEquals("", HermesVoiceApi(Fake(buildJsonObject { put("transcript", "") }), { "p" }).transcribe("x"))
    }

    @Test fun transcribeFailuresReadWell() = runBlocking {
        try {
            HermesVoiceApi(Fake(buildJsonObject { put("error", "boom at https://x.example/a") }), { "p" }).transcribe("x")
            fail()
        } catch (e: IOException) { assertEquals("boom at", e.message) }
        try {
            HermesVoiceApi(Fake(buildJsonObject { }), { "p" }).transcribe("x")
            fail()
        } catch (e: IOException) { assertEquals("Hermes didn't send back what you said. Try again.", e.message) }
    }

    @Test fun speakDecodesTheAudio() = runBlocking {
        val audio = byteArrayOf(1, 2, 3, 4)
        val url = "data:audio/mpeg;base64," + Base64.getEncoder().encodeToString(audio)
        val fake = Fake(buildJsonObject { put("data_url", url) })
        assertTrue(HermesVoiceApi(fake, { "p" }).speak("Hi").contentEquals(audio))
        assertEquals("/api/audio/speak", fake.path)
        assertEquals("Hi", (fake.body!!["text"] as JsonPrimitive).content)
        try {
            HermesVoiceApi(Fake(buildJsonObject { put("dataUrl", "nope") }), { "p" }).speak("Hi")
            fail()
        } catch (e: IOException) { assertEquals("Hermes returned invalid fallback audio.", e.message) }
    }
    @Test fun openSpeechStreamOnDeviceReturnsThePhoneStream() = runBlocking {
        val api = HermesVoiceApi(Fake(buildJsonObject { }), { "p" })
        val device = object : VoiceSpeechStream {
            override suspend fun append(text: String) {}
            override suspend fun finish() = true
            override fun cancel() {}
        }
        var onDeviceOpened = 0
        val stream = api.openSpeechStream(
            output = VoiceSpeechOutput.OnDevice,
            fallsBackToOnDevice = true,
            onStart = {},
            onPcm16 = { _, _ -> },
            onEncodedAudio = {},
            openOnDevice = { onDeviceOpened++; device },
        )
        assertTrue(stream === device)
        assertEquals(1, onDeviceOpened)
    }

    @Test fun defaultSpeechStreamUsesTheOneShotSpeakRoute() = runBlocking {
        var spoken = ""
        var encoded: ByteArray? = null
        val backend = object : VoiceBackend {
            override suspend fun transcribe(dataUrl: String) = ""
            override suspend fun speak(text: String): ByteArray {
                spoken = text
                return byteArrayOf(1, 2, 3)
            }
        }
        val stream = backend.openSpeechStream(
            output = VoiceSpeechOutput.Hermes,
            fallsBackToOnDevice = false,
            onStart = {},
            onPcm16 = { _, _ -> },
            onEncodedAudio = { encoded = it },
            openOnDevice = { error("should not open the phone voice") },
        )
        stream.append("Hi ")
        stream.append("there")
        assertFalse(stream.finish())
        assertEquals("Hi there", spoken)
        assertTrue(encoded!!.contentEquals(byteArrayOf(1, 2, 3)))
    }

    private class RecordingStream(val appended: MutableList<String> = mutableListOf()) : VoiceSpeechStream {
        override suspend fun append(text: String) { appended += text }
        override suspend fun finish() = true
        override fun cancel() {}
    }

    @Test fun hermesSpeechFailureLatchesPerProfileUntilReset() = runBlocking {
        val api = HermesVoiceApi(Fake(buildJsonObject { }), { "work" })
        val first = RecordingStream()
        var openings = 0
        val s1 = api.openSpeechStream(
            output = VoiceSpeechOutput.Hermes,
            fallsBackToOnDevice = true,
            onStart = {},
            onPcm16 = { _, _ -> },
            onEncodedAudio = {},
            openOnDevice = { openings++; first },
        )
        s1.append("Hello.")
        s1.finish()
        assertEquals(1, openings)
        assertEquals(listOf("Hello."), first.appended)

        val second = RecordingStream()
        val s2 = api.openSpeechStream(
            output = VoiceSpeechOutput.Hermes,
            fallsBackToOnDevice = true,
            onStart = {},
            onPcm16 = { _, _ -> },
            onEncodedAudio = {},
            openOnDevice = { openings++; second },
        )
        assertTrue(s2 === second)
        assertEquals(2, openings)
        s2.append("Next.")
        assertEquals(listOf("Next."), second.appended)

        api.resetSpeechFallback()
        val third = RecordingStream()
        val s3 = api.openSpeechStream(
            output = VoiceSpeechOutput.Hermes,
            fallsBackToOnDevice = true,
            onStart = {},
            onPcm16 = { _, _ -> },
            onEncodedAudio = {},
            openOnDevice = { openings++; third },
        )
        assertTrue(s3 !== third)
        assertEquals(2, openings)
        s3.cancel()
    }

    @Test fun speechServerFailureDoesNotLatchHermesFallback() = runBlocking {
        val api = HermesVoiceApi(Fake(buildJsonObject { }), { "work" })
        var openings = 0
        suspend fun openStream() = api.openSpeechStream(
            output = VoiceSpeechOutput.SpeechServer,
            fallsBackToOnDevice = true,
            onStart = {},
            onPcm16 = { _, _ -> },
            onEncodedAudio = {},
            openOnDevice = { openings++; RecordingStream() },
        )
        val first = openStream()
        first.append("Hello.")
        first.finish()
        assertEquals(1, openings)
        val second = openStream()
        assertTrue(second !is RecordingStream)
        assertEquals(1, openings)
        second.cancel()
    }

    @Test fun socketSetupFailureStillTriesOneShotSpeakBeforeOnDevice() = runBlocking {
        val audio = byteArrayOf(5, 6, 7)
        val url = "data:audio/mpeg;base64," + Base64.getEncoder().encodeToString(audio)
        val fake = Fake(buildJsonObject { put("data_url", url) })
        var onDeviceOpened = 0
        var encoded: ByteArray? = null
        val api = HermesVoiceApi(
            request = fake,
            profile = { "work" },
            openSocket = { _, _, _, _, _ -> null },
        )
        val stream = api.openSpeechStream(
            output = VoiceSpeechOutput.Hermes,
            fallsBackToOnDevice = true,
            onStart = {},
            onPcm16 = { _, _ -> },
            onEncodedAudio = { encoded = it },
            openOnDevice = { onDeviceOpened++; RecordingStream() },
        )
        stream.append("Hello ")
        stream.append("world.")
        assertFalse(stream.finish())
        assertEquals(0, onDeviceOpened)
        assertEquals("/api/audio/speak", fake.path)
        assertEquals("Hello world.", (fake.body!!["text"] as JsonPrimitive).content)
        assertTrue(encoded!!.contentEquals(audio))
    }

    @Test fun socketSetupCancellationPropagatesWithoutFallback() = runBlocking {
        var onDeviceOpened = 0
        val api = HermesVoiceApi(
            request = Fake(buildJsonObject { }),
            profile = { "work" },
            openSocket = { _, _, _, _, _ -> throw kotlinx.coroutines.CancellationException("cancelled") },
        )
        try {
            api.openSpeechStream(
                output = VoiceSpeechOutput.Hermes,
                fallsBackToOnDevice = true,
                onStart = {},
                onPcm16 = { _, _ -> },
                onEncodedAudio = {},
                openOnDevice = { onDeviceOpened++; RecordingStream() },
            )
            fail("cancellation must propagate")
        } catch (_: kotlinx.coroutines.CancellationException) {
        }
        assertEquals(0, onDeviceOpened)
    }

    @Test fun peerOnClosingBeforeAudioAcknowledgesCloseAndFallsBack() = runBlocking {
        val audio = byteArrayOf(9, 8)
        val url = "data:audio/mpeg;base64," + Base64.getEncoder().encodeToString(audio)
        var capturedListener: okhttp3.WebSocketListener? = null
        var closeCalls = 0
        val fakeSocket = object : okhttp3.WebSocket {
            override fun request() = okhttp3.Request.Builder().url("https://example.com").build()
            override fun queueSize() = 0L
            override fun send(text: String) = true
            override fun send(bytes: okio.ByteString) = true
            override fun close(code: Int, reason: String?): Boolean { closeCalls++; return true }
            override fun cancel() {}
        }
        var encoded: ByteArray? = null
        val api = HermesVoiceApi(
            request = Fake(buildJsonObject { put("data_url", url) }),
            profile = { "work" },
            openSocket = { _, _, _, _, listener ->
                capturedListener = listener
                fakeSocket
            },
        )
        val stream = api.openSpeechStream(
            output = VoiceSpeechOutput.Hermes,
            fallsBackToOnDevice = true,
            onStart = {},
            onPcm16 = { _, _ -> },
            onEncodedAudio = { encoded = it },
            openOnDevice = { RecordingStream() },
        )
        stream.append("Hi.")
        capturedListener!!.onClosing(fakeSocket, 1001, "bye")
        assertTrue(closeCalls > 0)
        assertFalse(stream.finish())
        assertTrue(encoded!!.contentEquals(audio))
    }

}
