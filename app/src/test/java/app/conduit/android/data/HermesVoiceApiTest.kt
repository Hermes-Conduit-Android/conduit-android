package app.conduit.android.data

import app.conduit.android.net.DashboardHttpException
import app.conduit.android.push.DashboardRequest
import app.conduit.android.voice.VoiceSpeechOutput
import app.conduit.android.voice.VoiceSpeechStream
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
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
    private class Fake(val answer: JsonObject, val failure: (Int) -> Int? = { null }) : DashboardRequest {
        var phone: RecordingStream? = null
        var calls = 0
        var method = ""; var path = ""; var profile = ""; var body: JsonObject? = null
        override suspend fun request(method: String, path: String, profile: String, query: List<Pair<String, String>>, body: JsonObject?): JsonObject {
            calls++
            this.method = method; this.path = path; this.profile = profile; this.body = body
            failure(calls)?.let { throw DashboardHttpException(it, "Offline") }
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

    @Test fun aTranscriptionThatTakesTooLongFailsInsteadOfCountingAsCancelled() = runTest {
        val silent = object : DashboardRequest {
            override suspend fun request(method: String, path: String, profile: String, query: List<Pair<String, String>>, body: JsonObject?): JsonObject =
                awaitCancellation()
        }
        val error = runCatching { HermesVoiceApi(silent, { "p" }).transcribe("x") }.exceptionOrNull()
        assertTrue("$error", error is IOException)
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

    private suspend fun Fake.read(play: (ByteArray) -> Unit = { fail() }): VoiceSpeechStream =
        HermesVoiceApi(this, { "work" }).openSpeechStream(
            output = VoiceSpeechOutput.Hermes,
            fallsBackToOnDevice = true,
            onStart = {},
            onPcm16 = { _, _ -> },
            onEncodedAudio = { play(it) },
            openOnDevice = { RecordingStream().also { phone = it } },
        ).also { it.append("Hello.") }

    @Test fun hermesReturnsBeforeThePhoneStarts() = runTest {
        val fake = Fake(buildJsonObject { put("data_url", "data:audio/mpeg;base64,AQID") }) { if (it == 1) 0 else null }
        val played = mutableListOf<List<Byte>>()
        fake.read { played += it.toList() }.finish()
        assertEquals(2, fake.calls)
        assertEquals(1_000L, testScheduler.currentTime)
        assertEquals(listOf(byteArrayOf(1, 2, 3).toList()), played)
        assertEquals(null, fake.phone)
    }

    @Test fun anAnsweredErrorEndsTheWait() = runTest {
        val fake = Fake(buildJsonObject {}) { if (it == 1) 0 else 503 }
        fake.read().finish()
        assertEquals(2, fake.calls)
        assertEquals(1_000L, testScheduler.currentTime)
        assertEquals(listOf("Hello."), fake.phone?.appended)
    }

    @Test fun unreachableHermesGivesWayToThePhoneAfterFifteenSeconds() = runTest {
        val fake = Fake(buildJsonObject {}) { 0 }
        fake.read().finish()
        assertTrue(testScheduler.currentTime in 15_000L..16_000L)
        assertEquals(listOf("Hello."), fake.phone?.appended)
    }

    @Test fun requestsThatHangDoNotStretchTheWait() = runTest {
        val api = HermesVoiceApi({ _, _, _, _, _ -> delay(10_000L); throw DashboardHttpException(0, "timeout") }, { "work" })
        val phone = RecordingStream()
        val stream = api.openSpeechStream(
            output = VoiceSpeechOutput.Hermes,
            fallsBackToOnDevice = true,
            onStart = {},
            onPcm16 = { _, _ -> },
            onEncodedAudio = {},
            openOnDevice = { phone },
        )
        stream.append("Hello.")
        stream.finish()
        assertEquals(21_000L, testScheduler.currentTime)
        assertEquals(listOf("Hello."), phone.appended)
    }

    @Test fun aSlowAnswerAfterTheWaitIsStillHeard() = runTest {
        var calls = 0
        val api = HermesVoiceApi({ _, _, _, _, _ ->
            if (++calls < 15) throw DashboardHttpException(0, "Offline")
            delay(30_000L)
            buildJsonObject { put("data_url", "data:audio/mpeg;base64,AQID") }
        }, { "work" })
        var played = 0
        val stream = api.openSpeechStream(
            output = VoiceSpeechOutput.Hermes,
            fallsBackToOnDevice = true,
            onStart = {},
            onPcm16 = { _, _ -> },
            onEncodedAudio = { played++ },
            openOnDevice = { error("Hermes came back") },
        )
        stream.append("Hello.")
        stream.finish()
        assertEquals(1, played)
    }

    @Test fun cancellingWhileOfflineStopsRetries() = runTest {
        val fake = Fake(buildJsonObject {}) { 0 }
        val stream = fake.read()
        val reading = launch(start = CoroutineStart.UNDISPATCHED) { stream.finish() }
        reading.cancel()
        reading.join()
        assertTrue(reading.isCancelled)
        assertEquals(1, fake.calls)
        assertEquals(0L, testScheduler.currentTime)
        assertEquals(null, fake.phone)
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
            openSocket = { _, _, _, _, _, _ -> null },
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
            openSocket = { _, _, _, _, _, _ -> throw kotlinx.coroutines.CancellationException("cancelled") },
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
            openSocket = { _, _, _, _, _, listener ->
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

    @Test fun delayedOneShotSpeechRefusesToSendAfterDashboardOrProfileChange() = runBlocking {
        val audio = byteArrayOf(5, 6, 7)
        val url = "data:audio/mpeg;base64," + Base64.getEncoder().encodeToString(audio)
        val fake = Fake(buildJsonObject { put("data_url", url) })
        var activeProfile = "work"
        var activeDashboard = "https://dash-a.example"
        var capturedListener: okhttp3.WebSocketListener? = null
        val fakeSocket = object : okhttp3.WebSocket {
            override fun request() = okhttp3.Request.Builder().url("https://dash-a.example").build()
            override fun queueSize() = 0L
            override fun send(text: String) = true
            override fun send(bytes: okio.ByteString) = true
            override fun close(code: Int, reason: String?) = true
            override fun cancel() {}
        }

        // 1. openSocket == null path
        val noSocketApi = HermesVoiceApi(
            request = fake,
            profile = { activeProfile },
            dashboardScope = { activeDashboard },
        )
        val s1 = noSocketApi.openSpeechStream(
            output = VoiceSpeechOutput.Hermes,
            fallsBackToOnDevice = false,
            onStart = {},
            onPcm16 = { _, _ -> },
            onEncodedAudio = {},
            openOnDevice = { RecordingStream() },
        )
        s1.append("Secret from dashboard A.")
        activeDashboard = "https://dash-b.example"
        try {
            s1.finish()
            fail("delayed speak after dashboard switch must cancel")
        } catch (_: kotlinx.coroutines.CancellationException) {
        }
        assertEquals(0, fake.calls)

        // 2. openSocket returns null path (profile switch)
        activeDashboard = "https://dash-a.example"
        val nullSocketApi = HermesVoiceApi(
            request = fake,
            profile = { activeProfile },
            openSocket = { _, _, _, _, _, _ -> null },
            dashboardScope = { activeDashboard },
        )
        val s2 = nullSocketApi.openSpeechStream(
            output = VoiceSpeechOutput.Hermes,
            fallsBackToOnDevice = true,
            onStart = {},
            onPcm16 = { _, _ -> },
            onEncodedAudio = {},
            openOnDevice = { RecordingStream() },
        )
        s2.append("Secret from work profile.")
        activeProfile = "personal"
        try {
            s2.finish()
            fail("delayed speak after profile switch must cancel")
        } catch (_: kotlinx.coroutines.CancellationException) {
        }
        assertEquals(0, fake.calls)

        // 3. HermesSpeechStream fallback path after onDestinationChanged (even returning to same name)
        activeProfile = "work"
        val streamApi = HermesVoiceApi(
            request = fake,
            profile = { activeProfile },
            openSocket = { _, _, _, _, _, listener ->
                capturedListener = listener
                fakeSocket
            },
            dashboardScope = { activeDashboard },
        )
        val s3 = streamApi.openSpeechStream(
            output = VoiceSpeechOutput.Hermes,
            fallsBackToOnDevice = true,
            onStart = {},
            onPcm16 = { _, _ -> },
            onEncodedAudio = {},
            openOnDevice = { RecordingStream() },
        )
        s3.append("Secret from first session.")
        streamApi.onDestinationChanged()
        capturedListener!!.onClosed(fakeSocket, 1000, "closed")
        try {
            s3.finish()
            fail("delayed HermesSpeechStream fallback after destination change must cancel")
        } catch (_: kotlinx.coroutines.CancellationException) {
        }
        assertEquals(0, fake.calls)
    }

    @Test fun speechStreamsRequireSecureSocketsWhileLiveTranscriptionPreservesConfiguredScheme() = runBlocking {
        val observed = mutableListOf<Pair<String, Boolean>>()
        val api = HermesVoiceApi(
            request = Fake(buildJsonObject { }),
            profile = { "work" },
            openSocket = { path, _, _, _, requireSecure, _ ->
                observed += path to requireSecure
                null
            },
        )
        api.openLiveTranscription(16_000) {}
        api.openSpeechStream(
            output = VoiceSpeechOutput.Hermes,
            fallsBackToOnDevice = false,
            onStart = {},
            onPcm16 = { _, _ -> },
            onEncodedAudio = {},
            openOnDevice = { RecordingStream() },
        ).cancel()
        api.openSpeechStream(
            output = VoiceSpeechOutput.SpeechServer,
            fallsBackToOnDevice = true,
            onStart = {},
            onPcm16 = { _, _ -> },
            onEncodedAudio = {},
            openOnDevice = { RecordingStream() },
        ).cancel()
        assertEquals(
            listOf(
                "/api/audio/transcribe-stream" to false,
                "/api/audio/speak-stream" to true,
                "/api/plugins/conduit_push/local-live/socket" to true,
            ),
            observed,
        )
    }

}
