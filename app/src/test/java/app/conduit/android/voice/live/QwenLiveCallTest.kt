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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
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

/** A Qwen Live call running over WebRTC with a fake peer, through the shared live controller. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class QwenLiveCallTest {
    private class Host : DashboardRequest {
        override suspend fun request(
            method: String,
            path: String,
            profile: String,
            query: List<Pair<String, String>>,
            body: JsonObject?,
        ): JsonObject = when {
            path.endsWith("/status") -> obj("""{"ok":true,"available":true,"model":"qwen3.8-omni-flash-realtime"}""")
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

    private fun waitFor(what: String, met: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000L
        while (!met()) {
            assertTrue("timed out waiting for $what; state=${controller.state}", System.nanoTime() < end)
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
}
