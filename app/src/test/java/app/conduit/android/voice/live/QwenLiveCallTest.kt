package app.conduit.android.voice.live

import android.app.Application
import android.os.Looper
import app.conduit.android.proto.ChatMessage
import app.conduit.android.push.DashboardRequest
import app.conduit.android.voice.VoiceChatPort
import app.conduit.android.voice.VoicePrefs
import app.conduit.android.voice.VoiceState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/** A Qwen Live call running over WebRTC with a fake peer, through the shared live controller. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class QwenLiveCallTest {
    private class Host : DashboardRequest {
        var manual = false
        override suspend fun request(
            method: String,
            path: String,
            profile: String,
            query: List<Pair<String, String>>,
            body: JsonObject?,
        ): JsonObject = when {
            path.endsWith("/status") -> obj(
                if (manual) {
                    """{"ok":true,"available":true,"model":"qwen3.8-omni-flash-realtime","turn_detection":"manual"}"""
                } else {
                    """{"ok":true,"available":true,"model":"qwen3.8-omni-flash-realtime"}"""
                },
            )
            path.endsWith("/token") -> obj(
                """{"ok":true,"provider":"qwen","model":"qwen3.8-omni-flash-realtime","token":"st-x","websocket_url":"wss://w.ap-southeast-1.maas.aliyuncs.com/api-ws/v1/realtime","voice":"Serena"}""",
            )
            path.endsWith("/webrtc") -> obj("""{"ok":true,"sdp":"v=0 answer"}""")
            else -> obj("{}")
        }

        fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject
    }

    private class FakePeer(val listener: QwenLivePeer.Listener) : QwenLivePeer {
        val sent = mutableListOf<JsonObject>()
        var attached = false
        var closed = false
        var microphone = true
        var speaker = true
        override val inputLevel = 0f
        override val outputLevel = 0f
        override suspend fun makeOffer() = "v=0 offer"
        override suspend fun acceptAnswer(sdp: String) = Unit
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
    }

    private val host = Host()
    private val chatUpdates = MutableStateFlow(emptyList<ChatMessage>() to false)
    private lateinit var peer: FakePeer
    private lateinit var controller: GeminiLiveConversationController

    @Before fun setUp() {
        controller = GeminiLiveConversationController(
            prefs = VoicePrefs(RuntimeEnvironment.getApplication()),
            tokens = GeminiLiveTokenClient(host, DirectLiveProvider.Qwen) { "default" },
            chat = object : VoiceChatPort {
                override val updates = chatUpdates
                override fun send(text: String) = Unit
                override fun stop() = Unit
            },
            hasConsent = { true },
            http = OkHttpClient(),
            provider = DirectLiveProvider.Qwen,
            makeQwenPeer = { listener -> FakePeer(listener).also { peer = it } },
        )
    }

    @After fun tearDown() {
        controller.release()
    }

    private fun waitFor(
        what: String,
        state: () -> VoiceState = { controller.state },
        met: () -> Boolean,
    ) {
        val end = System.nanoTime() + 10_000_000_000L
        while (!met()) {
            assertTrue("timed out waiting for $what; state=${state()}", System.nanoTime() < end)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
    }

    private fun JsonObject.type() = this["type"]!!.jsonPrimitive.content

    @Test fun webrtcCallUsesPeerAudioAndKeepsPhotosWithHermes() {
        controller.start()
        waitFor("the WebRTC offer") { ::peer.isInitialized }
        peer.created()
        waitFor("session.update") { peer.sent.any { it.type() == "session.update" } }
        assertTrue(controller.isConnecting)
        assertFalse(peer.attached)

        peer.updated()
        waitFor("the call") { controller.isActive && !controller.isConnecting }
        assertTrue(peer.attached)
        assertTrue(peer.microphone)
        assertTrue(peer.speaker)
        assertEquals(VoiceState.Listening, controller.state)

        peer.listener.onMessage("""{"type":"response.audio_transcript.delta","delta":"Hi there"}""")
        waitFor("the reply") { controller.lastReply == "Hi there" }
        assertEquals(VoiceState.Speaking, controller.state)
        // WebRTC audio plays on the peer's track, so Interrupt is disabled and leaves the state alone.
        assertFalse(controller.interruptAvailable)
        controller.interrupt()
        assertEquals(VoiceState.Speaking, controller.state)
        peer.listener.onMessage("""{"type":"response.done","response":{"status":"completed"}}""")
        waitFor("the turn end") { controller.state == VoiceState.Listening }

        controller.pauseMicrophone()
        assertFalse(peer.microphone)
        controller.listen()
        assertTrue(peer.microphone)
        controller.muteOutput(true)
        assertFalse(peer.speaker)
        controller.muteOutput(false)
        assertTrue(peer.speaker)

        controller.sharePhoto(byteArrayOf(1, 2, 3))
        waitFor("the photo note") { peer.sent.any { frame -> frame.type() == "conversation.item.create" } }
        assertTrue(peer.sent.none { it.type() == "input_image_buffer.append" })
        assertTrue(
            peer.sent.filter { it.type() == "conversation.item.create" }.any { frame ->
                frame["item"]!!.jsonObject["content"]!!.jsonArray.any { part ->
                    part.jsonObject["type"]?.jsonPrimitive?.content == "input_text"
                }
            },
        )
    }

    @Test fun controllerManualTurnDetectionStaysOnWebSocket() {
        host.manual = true
        var peersMade = 0
        val server = MockWebServer()
        val frames = CopyOnWriteArrayList<JsonObject>()
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val frame = Json.parseToJsonElement(text).jsonObject
                        frames += frame
                        if (frame["type"]?.jsonPrimitive?.content == "session.update") {
                            webSocket.send("""{"type":"session.updated","session":{}}""")
                        }
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, null)
                    }
                },
            ),
        )
        val manualController = GeminiLiveConversationController(
            prefs = VoicePrefs(RuntimeEnvironment.getApplication()),
            tokens = GeminiLiveTokenClient(host, DirectLiveProvider.Qwen) { "default" },
            chat = object : VoiceChatPort {
                override val updates = chatUpdates
                override fun send(text: String) = Unit
                override fun stop() = Unit
            },
            hasConsent = { true },
            http = OkHttpClient.Builder().addInterceptor { chain ->
                chain.proceed(chain.request().newBuilder().url(server.url("/ws")).build())
            }.build(),
            provider = DirectLiveProvider.Qwen,
            makeQwenPeer = { listener ->
                peersMade++
                FakePeer(listener)
            },
        )
        try {
            manualController.start()
            waitFor("the manual WebSocket call", state = { manualController.state }) {
                manualController.isActive && !manualController.isConnecting
            }
            assertEquals(0, peersMade)
            val update = frames.single { it["type"]?.jsonPrimitive?.content == "session.update" }
            assertEquals(JsonNull, update["session"]!!.jsonObject["turn_detection"])
            assertTrue(server.requestCount >= 1)
        } finally {
            manualController.release()
            server.shutdown()
        }
    }
}
