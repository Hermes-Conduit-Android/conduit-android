package app.conduit.android.data

import app.conduit.android.net.AuthMode
import app.conduit.android.push.DashboardRequest
import app.conduit.android.voice.VoiceSpeechOutput
import app.conduit.android.voice.VoiceSpeechStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class HermesVoiceApiTest {
    private class Fake(val answer: JsonObject) : DashboardRequest {
        var calls = 0
        var method = ""; var path = ""; var profile = ""; var body: JsonObject? = null
        override suspend fun request(method: String, path: String, profile: String, query: List<Pair<String, String>>, body: JsonObject?): JsonObject {
            calls++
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

    @Test fun streamingFallbackPauseBetweenValidationAndClientSelectionNeverHitsNewDashboard() = runBlocking {
        val dashA = MockWebServer()
        val dashB = MockWebServer()
        dashA.start()
        dashB.start()
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val http = OkHttpClient()
        val store = InMemoryCredentialStore()
        val conn = Connection(store, http, scope, delays = { 10_000L })
        try {
            val urlA = dashA.url("/").toString().trimEnd('/')
            val urlB = dashB.url("/").toString().trimEnd('/')
            val credA = Credentials(urlA, AuthMode.Token("tok-a"), profile = "work")
            val credB = Credentials(urlB, AuthMode.Token("tok-b"), profile = "work")
            conn.resumeSaved(credA)

            var capturedListener: okhttp3.WebSocketListener? = null
            val fakeSocket = object : okhttp3.WebSocket {
                override fun request() = okhttp3.Request.Builder().url(urlA).build()
                override fun queueSize() = 0L
                override fun send(text: String) = true
                override fun send(bytes: okio.ByteString) = true
                override fun close(code: Int, reason: String?) = true
                override fun cancel() {}
            }
            val enteredSelection = CountDownLatch(1)
            val allowSelection = CountDownLatch(1)
            val api = HermesVoiceApi(
                request = DashboardRequest { method, path, profile, query, body ->
                    conn.dashboardPluginRequest(method, path, profile, query, body)
                },
                profile = { conn.activeProfile() },
                openSocket = { _, _, _, _, _, listener ->
                    capturedListener = listener
                    fakeSocket
                },
                dashboardScope = { conn.activeDashboardScope() },
                selectRequest = { expectedDashboard, expectedProfile ->
                    // Runs after HermesVoiceApi destination validation passed, before Connection selects restClient.
                    enteredSelection.countDown()
                    assertTrue(allowSelection.await(5, TimeUnit.SECONDS))
                    conn.boundDashboardPluginRequest(expectedDashboard, expectedProfile)
                },
            )
            conn.onDashboardChanged = { api.onDestinationChanged() }

            val stream = api.openSpeechStream(
                output = VoiceSpeechOutput.Hermes,
                fallsBackToOnDevice = true,
                onStart = {},
                onPcm16 = { _, _ -> },
                onEncodedAudio = {},
                openOnDevice = { RecordingStream() },
            )
            stream.append("Secret from dashboard A.")
            capturedListener!!.onClosed(fakeSocket, 1000, "closed")

            val finishing = async(Dispatchers.Default) { stream.finish() }
            assertTrue(enteredSelection.await(5, TimeUnit.SECONDS))

            // Switch Connection's active dashboard while fallback is paused between validation and client selection.
            val switcher = thread(name = "switch-dashboard") { conn.resumeSaved(credB) }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (conn.activeDashboardScope() != urlB.lowercase() && System.nanoTime() < deadline) {
                Thread.sleep(5)
            }
            assertEquals(urlB.lowercase(), conn.activeDashboardScope())
            allowSelection.countDown()

            try {
                finishing.await()
                fail("fallback paused across dashboard switch must cancel instead of hitting new dashboard")
            } catch (_: CancellationException) {
            }
            switcher.join(5_000)
            assertFalse(switcher.isAlive)
            assertEquals(0, dashA.requestCount)
            assertEquals(0, dashB.requestCount)
        } finally {
            conn.signOut()
            scope.cancel()
            dashA.shutdown()
            dashB.shutdown()
        }
    }

    @Test fun boundRequestSelectedBeforeDashboardSwitchStaysPinnedToOriginDashboard() = runBlocking {
        val dashA = MockWebServer()
        val dashB = MockWebServer()
        dashA.start()
        dashB.start()
        val audio = byteArrayOf(11, 22, 33)
        val audioUrl = "data:audio/mpeg;base64," + Base64.getEncoder().encodeToString(audio)
        dashA.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("""{"data_url":"$audioUrl"}"""),
        )
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val http = OkHttpClient()
        val store = InMemoryCredentialStore()
        val conn = Connection(store, http, scope, delays = { 10_000L })
        try {
            val urlA = dashA.url("/").toString().trimEnd('/')
            val urlB = dashB.url("/").toString().trimEnd('/')
            conn.resumeSaved(Credentials(urlA, AuthMode.Token("tok-a"), profile = "work"))

            var capturedListener: okhttp3.WebSocketListener? = null
            val fakeSocket = object : okhttp3.WebSocket {
                override fun request() = okhttp3.Request.Builder().url(urlA).build()
                override fun queueSize() = 0L
                override fun send(text: String) = true
                override fun send(bytes: okio.ByteString) = true
                override fun close(code: Int, reason: String?) = true
                override fun cancel() {}
            }
            val selected = CountDownLatch(1)
            val allowSend = CountDownLatch(1)
            var encoded: ByteArray? = null
            val api = HermesVoiceApi(
                request = DashboardRequest { method, path, profile, query, body ->
                    conn.dashboardPluginRequest(method, path, profile, query, body)
                },
                profile = { conn.activeProfile() },
                openSocket = { _, _, _, _, _, listener ->
                    capturedListener = listener
                    fakeSocket
                },
                dashboardScope = { conn.activeDashboardScope() },
                selectRequest = { expectedDashboard, expectedProfile ->
                    val bound = conn.boundDashboardPluginRequest(expectedDashboard, expectedProfile)
                    bound?.let { pinned ->
                        DashboardRequest { method, path, profile, query, body ->
                            selected.countDown()
                            assertTrue(allowSend.await(5, TimeUnit.SECONDS))
                            pinned.request(method, path, profile, query, body)
                        }
                    }
                },
            )
            conn.onDashboardChanged = { api.onDestinationChanged() }

            val stream = api.openSpeechStream(
                output = VoiceSpeechOutput.Hermes,
                fallsBackToOnDevice = true,
                onStart = {},
                onPcm16 = { _, _ -> },
                onEncodedAudio = { encoded = it },
                openOnDevice = { RecordingStream() },
            )
            stream.append("Origin dashboard text.")
            capturedListener!!.onClosed(fakeSocket, 1000, "closed")

            val finishing = async(Dispatchers.Default) { stream.finish() }
            assertTrue(selected.await(5, TimeUnit.SECONDS))

            // Complete a full switch to dashboard B before the already-selected request sends.
            conn.resumeSaved(Credentials(urlB, AuthMode.Token("tok-b"), profile = "work"))
            allowSend.countDown()

            assertFalse(finishing.await())
            assertEquals(1, dashA.requestCount)
            assertEquals(0, dashB.requestCount)
            assertTrue(encoded!!.contentEquals(audio))
        } finally {
            conn.signOut()
            scope.cancel()
            dashA.shutdown()
            dashB.shutdown()
        }
    }

    @Test fun streamingFallbackPauseCancelsOnSignOutAndProfileSwitch() = runBlocking {
        val dash = MockWebServer()
        dash.start()
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val http = OkHttpClient()
        val store = InMemoryCredentialStore()
        val conn = Connection(store, http, scope, delays = { 10_000L })
        try {
            val url = dash.url("/").toString().trimEnd('/')
            val fakeSocket = object : okhttp3.WebSocket {
                override fun request() = okhttp3.Request.Builder().url(url).build()
                override fun queueSize() = 0L
                override fun send(text: String) = true
                override fun send(bytes: okio.ByteString) = true
                override fun close(code: Int, reason: String?) = true
                override fun cancel() {}
            }

            // 1. Profile switch between validation and client selection.
            conn.resumeSaved(Credentials(url, AuthMode.Token("tok"), profile = "work"))
            var listener1: okhttp3.WebSocketListener? = null
            val entered1 = CountDownLatch(1)
            val allow1 = CountDownLatch(1)
            val api1 = HermesVoiceApi(
                request = DashboardRequest { m, p, pr, q, b -> conn.dashboardPluginRequest(m, p, pr, q, b) },
                profile = { conn.activeProfile() },
                openSocket = { _, _, _, _, _, l -> listener1 = l; fakeSocket },
                dashboardScope = { conn.activeDashboardScope() },
                selectRequest = { expectedDashboard, expectedProfile ->
                    entered1.countDown()
                    assertTrue(allow1.await(5, TimeUnit.SECONDS))
                    conn.boundDashboardPluginRequest(expectedDashboard, expectedProfile)
                },
            )
            conn.onProfileChanged = { api1.onDestinationChanged() }
            val s1 = api1.openSpeechStream(
                output = VoiceSpeechOutput.Hermes,
                fallsBackToOnDevice = true,
                onStart = {},
                onPcm16 = { _, _ -> },
                onEncodedAudio = {},
                openOnDevice = { RecordingStream() },
            )
            s1.append("Work secret.")
            listener1!!.onClosed(fakeSocket, 1000, "closed")
            val f1 = async(Dispatchers.Default) { s1.finish() }
            assertTrue(entered1.await(5, TimeUnit.SECONDS))
            val t1 = thread { conn.resumeSaved(Credentials(url, AuthMode.Token("tok"), profile = "personal")) }
            val deadline1 = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (conn.activeProfile() != "personal" && System.nanoTime() < deadline1) Thread.sleep(5)
            allow1.countDown()
            try {
                f1.await()
                fail("profile switch between validation and client selection must cancel")
            } catch (_: CancellationException) {
            }
            t1.join(5_000)

            // 2. Sign-out between validation and client selection.
            var listener2: okhttp3.WebSocketListener? = null
            val entered2 = CountDownLatch(1)
            val allow2 = CountDownLatch(1)
            val api2 = HermesVoiceApi(
                request = DashboardRequest { m, p, pr, q, b -> conn.dashboardPluginRequest(m, p, pr, q, b) },
                profile = { conn.activeProfile() },
                openSocket = { _, _, _, _, _, l -> listener2 = l; fakeSocket },
                dashboardScope = { conn.activeDashboardScope() },
                selectRequest = { expectedDashboard, expectedProfile ->
                    entered2.countDown()
                    assertTrue(allow2.await(5, TimeUnit.SECONDS))
                    conn.boundDashboardPluginRequest(expectedDashboard, expectedProfile)
                },
            )
            conn.onSignedOut = { api2.onDestinationChanged() }
            val s2 = api2.openSpeechStream(
                output = VoiceSpeechOutput.Hermes,
                fallsBackToOnDevice = true,
                onStart = {},
                onPcm16 = { _, _ -> },
                onEncodedAudio = {},
                openOnDevice = { RecordingStream() },
            )
            s2.append("Signed-out secret.")
            listener2!!.onClosed(fakeSocket, 1000, "closed")
            val f2 = async(Dispatchers.Default) { s2.finish() }
            assertTrue(entered2.await(5, TimeUnit.SECONDS))
            val t2 = thread { conn.signOut() }
            val deadline2 = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (conn.activeDashboardScope().isNotEmpty() && System.nanoTime() < deadline2) Thread.sleep(5)
            allow2.countDown()
            try {
                f2.await()
                fail("sign-out between validation and client selection must cancel")
            } catch (_: CancellationException) {
            }
            t2.join(5_000)

            assertEquals(0, dash.requestCount)
        } finally {
            conn.signOut()
            scope.cancel()
            dash.shutdown()
        }
    }

}
