package app.conduit.android.voice.live

import app.conduit.android.data.DiagLog
import app.conduit.android.push.DashboardRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class QwenLiveSessionTest {
    private class Host : DashboardRequest {
        val calls = mutableListOf<Pair<String, String>>()
        val bodies = mutableListOf<JsonObject?>()
        var webrtcFailure: Exception? = null
        var webrtcCalls = 0
        var hangToken = false
        var hangWebRtc = false

        override suspend fun request(
            method: String,
            path: String,
            profile: String,
            query: List<Pair<String, String>>,
            body: JsonObject?,
        ): JsonObject {
            calls += method to path
            bodies += body
            return when {
                path.endsWith("/token") -> {
                    if (hangToken) awaitCancellation()
                    obj(
                        """{"ok":true,"provider":"qwen","model":"qwen3.8-omni-flash-realtime","token":"st-secret-token","websocket_url":"wss://w.ap-southeast-1.maas.aliyuncs.com/api-ws/v1/realtime","voice":"Serena"}""",
                    )
                }
                path.endsWith("/webrtc") -> {
                    webrtcCalls++
                    if (hangWebRtc) awaitCancellation()
                    webrtcFailure?.let { throw it }
                    obj("""{"ok":true,"sdp":"v=0 answer"}""")
                }
                else -> obj("{}")
            }
        }

        fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject
    }

    private class Listener : GeminiLiveSession.Listener {
        val events = mutableListOf<GeminiLiveProtocol.ServerEvent>()
        var ready = 0
        var reconnecting = 0
        val failures = mutableListOf<String>()
        override fun onEvent(event: GeminiLiveProtocol.ServerEvent) { events += event }
        override fun onReady() { ready++ }
        override fun onReconnecting() { reconnecting++ }
        override fun onFailed(message: String) { failures += message }
    }

    private class FakeQwenLivePeer(val listener: QwenLivePeer.Listener) : QwenLivePeer {
        val sent = mutableListOf<JsonObject>()
        var offer = "v=0 offer"
        var answer: String? = null
        var attached = false
        var closed = false
        var microphone = true
        var speaker = true
        var failOffer = false
        override val inputLevel = 0f
        override val outputLevel = 0f
        override suspend fun makeOffer(): String { if (failOffer) throw IllegalStateException("offer"); return offer }
        override suspend fun acceptAnswer(sdp: String) { answer = sdp }
        override fun attachMicrophone() { attached = true }
        override fun send(text: String): Boolean {
            sent += Json.parseToJsonElement(text).jsonObject
            return true
        }
        override fun setMicrophoneEnabled(enabled: Boolean) { microphone = enabled }
        override fun setSpeakerEnabled(enabled: Boolean) { speaker = enabled }
        override fun close() { closed = true }
        fun created() = listener.onMessage("""{"type":"session.created"}""")
        fun updated() = listener.onMessage("""{"type":"session.updated"}""")
        fun brokenChannel() = listener.onDisconnected()
        fun error() = listener.onMessage("""{"type":"error"}""")
        fun interrupted(value: Boolean) = listener.onInterrupted(value)
        fun microphoneFailed() = listener.onMicrophoneFailed()
    }

    private class FakeDirectSession : DirectLiveSession {
        val sent = mutableListOf<JsonObject>()
        var started = false
        var stopped = false
        override val isOpen get() = started && !stopped
        override fun start() { started = true }
        override fun send(message: JsonObject) { sent += message }
        override fun sendAudio(pcm16: ByteArray) = Unit
        override fun sendPhoto(jpeg: ByteArray): Boolean = false
        override fun stop() { stopped = true }
    }

    private val host = Host()
    private val listener = Listener()
    private val peers = mutableListOf<FakeQwenLivePeer>()
    private lateinit var session: QwenLiveSession
    private var webSocket: FakeDirectSession? = null
    private var seenManual = false

    @Before fun setUp() = DiagLog.clear()
    @After fun tearDown() = DiagLog.clear()

    private fun withSession(
        makePeer: ((QwenLivePeer.Listener) -> QwenLivePeer)? = { listener -> FakeQwenLivePeer(listener).also { peers += it } },
        manual: Boolean = false,
        webrtcFailure: Exception? = null,
        hangToken: Boolean = false,
        hangWebRtc: Boolean = false,
        block: suspend TestScope.() -> Unit,
    ) = runTest {
        host.webrtcFailure = webrtcFailure
        host.hangToken = hangToken
        host.hangWebRtc = hangWebRtc
        val scope = CoroutineScope(UnconfinedTestDispatcher(testScheduler) + SupervisorJob())
        val client = GeminiLiveTokenClient(host, DirectLiveProvider.Qwen) { "default" }
        val setup: (GeminiLiveToken, String?) -> JsonObject = { token, _ ->
            GeminiLiveProtocol.setupMessage(
                model = token.model,
                systemInstruction = "Be brief.",
                functions = emptyList(),
                googleSearch = false,
                voice = token.voice,
            )
        }
        val makeWs: (GeminiLiveSession.Listener, (GeminiLiveToken, String?) -> JsonObject, Boolean) -> DirectLiveSession =
            { _, _, manualSeen ->
                seenManual = manualSeen
                FakeDirectSession().also { webSocket = it }
            }
        session = QwenLiveSession(
            http = OkHttpClient(),
            scope = scope,
            tokens = client,
            setup = setup,
            listener = listener,
            makePeer = makePeer,
            manualTurnDetection = manual,
            makeWebSocket = makeWs,
        )
        try {
            session.start()
            block()
        } finally {
            session.stop()
            scope.cancel()
        }
    }

    private fun JsonObject.type() = this["type"]!!.jsonPrimitive.content

    @Test fun webrtcGatesTheMicrophoneUntilSessionUpdatedAndReusesTheAdapter() = withSession {
        val peer = peers.single()
        assertEquals(
            listOf("POST" to "/api/plugins/conduit_push/qwen-live/token", "POST" to "/api/plugins/conduit_push/qwen-live/webrtc"),
            host.calls,
        )
        assertEquals("v=0 offer", host.bodies[1]!!["sdp"]!!.jsonPrimitive.content)
        assertEquals("v=0 answer", peer.answer)
        assertFalse(peer.attached)
        assertFalse(session.isOpen)

        peer.created()
        val update = peer.sent.single()
        assertEquals("session.update", update.type())
        assertEquals("server_vad", update["session"]!!.jsonObject["turn_detection"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("Serena", update["session"]!!.jsonObject["audio"]!!.jsonObject["output"]!!.jsonObject["voice"]!!.jsonPrimitive.content)
        assertFalse(peer.attached)
        assertEquals(0, listener.ready)

        peer.updated()
        assertTrue(peer.attached)
        assertEquals(1, listener.ready)
        assertTrue(session.isOpen)
        assertTrue(session.usesWebRtcAudio)

        session.send(GeminiLiveProtocol.textTurnMessage("hello"))
        assertEquals(listOf("conversation.item.create", "response.create"), peer.sent.takeLast(2).map { it.type() })

        val beforeAudio = peer.sent.size
        session.sendAudio(byteArrayOf(1, 2, 3, 4))
        assertEquals(beforeAudio, peer.sent.size)

        assertFalse(session.sendPhoto(byteArrayOf(1, 2, 3)))
        assertTrue(peer.sent.none { it.type() == "input_image_buffer.append" })

        peer.listener.onMessage("""{"type":"response.audio.delta","delta":"AQID"}""")
        assertTrue(listener.events.isEmpty())
        peer.listener.onMessage("""{"type":"response.audio_transcript.delta","delta":"Hi"}""")
        assertEquals(listOf(GeminiLiveProtocol.ServerEvent.OutputTranscription("Hi")), listener.events)
        peer.listener.onMessage("""{"type":"input_audio_buffer.speech_started"}""")
        assertEquals(GeminiLiveProtocol.ServerEvent.Interrupted, listener.events.last())

        val log = DiagLog.entries.value.joinToString("\n") { it.message }
        assertTrue(log.contains("transport=webrtc"))
        assertTrue(log.contains("webrtc ready"))
        assertTrue(log.contains("speech started"))
        assertFalse(log.contains("v=0"))
        assertFalse(log.contains("st-secret-token"))
        assertFalse(log.contains("AQID"))
    }

    @Test fun webRtcFailureFallsBackToWebSocketAndClosesThePeer() =
        withSession(webrtcFailure = QwenSdpException("unavailable")) {
            assertTrue(peers.single().closed)
            assertTrue(webSocket?.started == true)
            assertFalse(session.usesWebRtcAudio)
            assertTrue(session.isOpen)
            val log = DiagLog.entries.value.joinToString("\n") { it.message }
            assertTrue(log.contains("fallback=websocket"))
            assertFalse(log.contains("v=0"))
        }

    @Test fun aWebRtcProxyTimeoutFallsBackToWebSocketInsteadOfCancellingTheCall() =
        withSession(hangWebRtc = true) {
            val peer = peers.single()
            advanceTimeBy(GeminiLiveTokenClient.WEBRTC_TIMEOUT_MS + 1)
            assertTrue(peer.closed)
            assertTrue(webSocket?.started == true)
            assertTrue(session.isOpen)
            assertFalse(session.usesWebRtcAudio)
            val log = DiagLog.entries.value.joinToString("\n") { it.message }
            assertTrue(log.contains("webrtc unavailable: timeout"))
            assertTrue(log.contains("fallback=websocket"))
            assertFalse(log.contains("v=0"))
        }

    @Test fun aTokenTimeoutFallsBackToWebSocketInsteadOfCancellingTheCall() =
        withSession(hangToken = true) {
            advanceTimeBy(GeminiLiveTokenClient.TOKEN_TIMEOUT_MS + 1)
            assertTrue(peers.isEmpty())
            assertTrue(webSocket?.started == true)
            assertTrue(session.isOpen)
            assertFalse(session.usesWebRtcAudio)
            val log = DiagLog.entries.value.joinToString("\n") { it.message }
            assertTrue(log.contains("webrtc unavailable: token timeout"))
            assertTrue(log.contains("fallback=websocket"))
        }

    @Test fun manualTurnDetectionSkipsWebRtcAndUsesWebSocket() {
        var peersMade = 0
        withSession(
            makePeer = { listener -> peersMade++; FakeQwenLivePeer(listener) },
            manual = true,
        ) {
            assertEquals(0, peersMade)
            assertEquals(0, host.calls.size)
            assertTrue(seenManual)
            assertTrue(webSocket?.started == true)
            assertFalse(session.usesWebRtcAudio)
            val log = DiagLog.entries.value.joinToString("\n") { it.message }
            assertTrue(log.contains("transport=websocket manual"))
        }
    }

    @Test fun aDroppedWebRtcCallReconnectsFreshAndFallsBackIfThatFails() = withSession {
        val first = peers.single()
        first.created()
        first.updated()
        assertEquals(1, listener.ready)
        host.webrtcFailure = QwenSdpException("http_503")
        first.brokenChannel()
        assertTrue(first.closed)
        assertEquals(1, listener.reconnecting)
        advanceTimeBy(QwenLiveSession.RECONNECT_DELAY_MS + 1)
        assertEquals(2, peers.size)
        val second = peers.last()
        assertTrue(second.closed)
        assertTrue(webSocket?.started == true)
        assertFalse(session.usesWebRtcAudio)
        assertTrue(listener.failures.isEmpty())
    }

    @Test fun aWebRtcCallThatNeverBecomesReadyFallsBackAfterTheTimeout() = withSession {
        val peer = peers.single()
        // Never sends session.created/updated.
        advanceTimeBy(QwenLiveSession.WEBRTC_READY_TIMEOUT_MS + 1)
        assertTrue(peer.closed)
        assertTrue(webSocket?.started == true)
    }

    @Test fun aPeerThatCannotBeCreatedFallsBackToWebSocket() = withSession(
        makePeer = { throw IllegalStateException("boom") },
    ) {
        assertTrue(peers.isEmpty())
        assertTrue(webSocket?.started == true)
        assertFalse(session.usesWebRtcAudio)
        val log = DiagLog.entries.value.joinToString("\n") { it.message }
        assertTrue(log.contains("webrtc unavailable: IllegalStateException"))
        assertTrue(log.contains("fallback=websocket"))
    }

    @Test fun aBrokenWebRtcEventChannelAfterReadyFallsBackToWebSocket() = withSession {
        val peer = peers.single()
        peer.created()
        peer.updated()
        assertEquals(1, listener.ready)

        peer.error()
        assertTrue(peer.closed)
        assertEquals(1, listener.reconnecting)
        assertFalse(session.usesWebRtcAudio)
        advanceTimeBy(QwenLiveSession.RECONNECT_DELAY_MS + 1)
        assertEquals(1, peers.size)
        assertTrue(webSocket?.started == true)
        assertTrue(listener.failures.isEmpty())
        val log = DiagLog.entries.value.joinToString("\n") { it.message }
        assertTrue(log.contains("webrtc wire failure: providerfailure"))
    }

    @Test fun anInterruptedConnectionDropsAfterTheGraceAndRecoveryCancelsIt() = withSession {
        val peer = peers.single()
        peer.created()
        peer.updated()

        peer.interrupted(true)
        advanceTimeBy(QwenLiveSession.RECONNECT_GRACE_MS - 1)
        assertFalse(peer.closed)
        peer.interrupted(false)
        advanceTimeBy(10)
        assertFalse(peer.closed)
        assertTrue(session.isOpen)

        peer.interrupted(true)
        advanceTimeBy(QwenLiveSession.RECONNECT_GRACE_MS + 1)
        assertTrue(peer.closed)
        assertEquals(1, listener.reconnecting)
        advanceTimeBy(QwenLiveSession.RECONNECT_DELAY_MS + 1)
        assertEquals(2, peers.size)
    }

    @Test fun aMicrophoneFailureStopsTheCallAndTellsTheUser() = withSession {
        val peer = peers.single()
        peer.created()
        peer.updated()
        peer.microphoneFailed()
        assertTrue(peer.closed)
        assertFalse(session.isOpen)
        assertEquals(listOf("The microphone is not available right now."), listener.failures)
        val log = DiagLog.entries.value.joinToString("\n") { it.message }
        assertTrue(log.contains("microphone failed"))
    }
}
