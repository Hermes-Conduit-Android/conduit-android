package app.conduit.android.voice.live

import android.app.Application
import android.os.Looper
import app.conduit.android.launch.SharedPictureKind
import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.HermesCallOpening
import app.conduit.android.proto.HermesCallRequest
import app.conduit.android.proto.Role
import app.conduit.android.push.DashboardRequest
import app.conduit.android.voice.VoiceChatPort
import app.conduit.android.voice.VoicePrefs
import app.conduit.android.voice.VoiceState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.Json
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
import org.robolectric.shadows.ShadowAudioRecord
import java.util.concurrent.CopyOnWriteArrayList

/** A live call against a local WebSocket standing in for the provider. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class GeminiLiveCallTest {
    private val server = MockWebServer()
    private val frames = CopyOnWriteArrayList<JsonObject>()
    private val hostPaths = mutableListOf<String>()
    private val sockets = CopyOnWriteArrayList<WebSocket>()
    private var consent = true
    private var hostHeld: CompletableDeferred<Unit>? = null
    private var opening: HermesCallOpening? = null
    private val chatUpdates = MutableStateFlow(emptyList<ChatMessage>() to false)
    private val asked = mutableListOf<String>()

    private val host = DashboardRequest { _, path, _, _, _ ->
        hostPaths += path
        hostHeld?.await()
        val answer = when (path) {
            GeminiLiveTokenClient.STATUS_PATH -> """{"ok":true,"available":true}"""
            GeminiLiveTokenClient.TOKEN_PATH -> """{"ok":true,"token":"t","websocket_url":"wss://live.example/ws"}"""
            else -> "{}"
        }
        Json.parseToJsonElement(answer).jsonObject
    }

    private val controller by lazy {
        GeminiLiveConversationController(
            prefs = VoicePrefs(RuntimeEnvironment.getApplication()),
            tokens = GeminiLiveTokenClient(host) { "default" },
            chat = object : VoiceChatPort {
                override val updates = chatUpdates
                override fun send(text: String) { asked += text }
                override fun stop() = Unit
            },
            hasConsent = { consent },
            callOpening = opening,
            http = OkHttpClient.Builder().addInterceptor { chain ->
                chain.proceed(chain.request().newBuilder().url(server.url("/ws")).build())
            }.build(),
        )
    }

    @Before fun setUp() {
        // No microphone audio: only the frames under test reach the socket.
        ShadowAudioRecord.setSourceProvider {
            object : ShadowAudioRecord.AudioRecordSource {
                override fun readInByteArray(audioData: ByteArray, offsetInBytes: Int, sizeInBytes: Int, isBlocking: Boolean) = 0
            }
        }
        val provider = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = Json.parseToJsonElement(text).jsonObject
                if ("setup" in frame) {
                    webSocket.send("""{"setupComplete":{}}""")
                    sockets += webSocket
                }
                frames += frame
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
            }
        }
        repeat(2) { server.enqueue(MockResponse().withWebSocketUpgrade(provider)) }
    }

    @After fun tearDown() {
        controller.release()
        server.shutdown()
        ShadowAudioRecord.clearSource()
    }

    private fun waitFor(what: String, met: () -> Boolean) {
        val end = System.nanoTime() + 10_000_000_000L
        while (!met()) {
            assertTrue("timed out waiting for $what; frames=${frames.map { it.keys }}, state=${controller.state}", System.nanoTime() < end)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
    }

    private fun startCall() {
        controller.start()
        waitFor("the call") { controller.isActive && !controller.isConnecting }
        assertEquals(VoiceState.Listening, controller.state)
    }

    private fun JsonObject.note() = this["clientContent"]?.jsonObject?.get("turns")?.jsonArray?.single()?.jsonObject
        ?.get("parts")?.jsonArray?.single()?.jsonObject?.get("text")?.jsonPrimitive?.content

    @Test fun `nothing reaches the provider or asks for its credential without consent`() {
        consent = false
        controller.start()
        controller.listen()
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(controller.isActive)
        assertEquals(VoiceState.Idle, controller.state)
        assertEquals(emptyList<String>(), hostPaths)
        assertEquals(0, server.requestCount)

        consent = true
        startCall()
        assertEquals(1, server.requestCount)
    }

    @Test fun `a call closed while it connects never reaches the provider`() {
        val held = CompletableDeferred<Unit>().also { hostHeld = it }
        controller.start()
        controller.close()
        held.complete(Unit)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(GeminiLiveTokenClient.STATUS_PATH), hostPaths)
        assertEquals(0, server.requestCount)
    }

    private fun instructions(frame: JsonObject) = frame["setup"]!!.jsonObject["systemInstruction"]!!.jsonObject["parts"]!!
        .jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content

    private fun move(to: Int) {
        sockets[to - 2].send("""{"goAway":{"timeLeft":"1s"}}""")
        waitFor("the new connection") { sockets.size == to && !controller.isConnecting }
    }

    private fun loseConnection() {
        sockets[0].close(1011, "gone")
        waitFor("the loss") { controller.isConnecting }
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1))
        waitFor("the new connection") { sockets.size == 2 && !controller.isConnecting }
    }

    @Test fun `an answered call opens once with why it rang`() {
        val call = HermesCallOpening(HermesCallRequest.Kind.Done, "Check the server", "All green.", null).also { opening = it }
        startCall()
        waitFor("the opening") { frames.any { it.note() == call.openingTurn } }
        assertTrue(call.instructionBlock in instructions(frames[0]))
        sockets[0].send("""{"serverContent":{"outputTranscription":{"text":"Your check finished."}}}""")
        waitFor("the model") { controller.lastReply.isNotEmpty() }
        move(to = 2)
        controller.sharePhoto(null)
        sockets[1].send("""{"serverContent":{"turnComplete":true}}""")
        waitFor("the note") { frames.count { it.note() != null } >= 2 }
        assertEquals(1, frames.count { it.note() == call.openingTurn })
        val again = instructions(frames.last { "setup" in it })
        assertTrue("Check the server" in again && "don't open with it again" in again)
        assertFalse("Your first words" in again)
    }

    @Test fun `a silent opening doesn't hold back later notes`() {
        val call = HermesCallOpening(HermesCallRequest.Kind.Done, null, null, null).also { opening = it }
        startCall()
        waitFor("the opening") { frames.any { it.note() == call.openingTurn } }
        controller.sharePhoto(null)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(6))
        waitFor("the note") { frames.count { it.note() != null } == 2 }
    }

    @Test fun `an opening the connection lost is said on the next one`() {
        val call = HermesCallOpening(HermesCallRequest.Kind.Done, null, null, null).also { opening = it }
        startCall()
        waitFor("the opening") { frames.any { it.note() == call.openingTurn } }
        move(to = 2)
        waitFor("the opening again") { frames.count { it.note() == call.openingTurn } == 2 }
        assertTrue("Your first words" in instructions(frames.last { "setup" in it }))
    }

    @Test fun `a turn lost with the connection doesn't hold back later notes`() {
        val call = HermesCallOpening(HermesCallRequest.Kind.Done, null, null, null).also { opening = it }
        startCall()
        waitFor("the opening") { frames.any { it.note() == call.openingTurn } }
        sockets[0].send("""{"serverContent":{"outputTranscription":{"text":"Your job"}}}""")
        waitFor("the model") { controller.lastReply.isNotEmpty() }
        loseConnection()
        controller.sharePhoto(null)
        waitFor("the note") { frames.count { it.note() != null } == 2 }
        assertEquals(1, frames.count { it.note() == call.openingTurn })
    }

    @Test fun `the user's turn lost with the connection doesn't hold back later notes`() {
        startCall()
        sockets[0].send("""{"serverContent":{"inputTranscription":{"text":"look"}}}""")
        waitFor("the user's words") { controller.lastHeard == "look" }
        loseConnection()
        controller.sharePhoto(null)
        waitFor("the note") { frames.any { it.note() != null } }
    }

    @Test fun `empty output isn't the opening`() {
        val call = HermesCallOpening(HermesCallRequest.Kind.Done, null, null, null).also { opening = it }
        startCall()
        waitFor("the opening") { frames.any { it.note() == call.openingTurn } }
        sockets[0].send("""{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":""}}]}}}""")
        sockets[0].send("""{"serverContent":{"outputTranscription":{"text":" "}}}""")
        waitFor("the empty output") { controller.lastReply == " " }
        assertEquals(VoiceState.Listening, controller.state)
        controller.sharePhoto(null)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(6))
        waitFor("the note") { frames.count { it.note() != null } == 2 }
        move(to = 2)
        waitFor("the opening again") { frames.count { it.note() == call.openingTurn } == 2 }
    }

    @Test fun `an answer to Hermes' reply isn't the opening`() {
        val call = HermesCallOpening(HermesCallRequest.Kind.Done, null, null, null).also { opening = it }
        startCall()
        waitFor("the opening") { frames.any { it.note() == call.openingTurn } }
        sockets[0].send("""{"toolCall":{"functionCalls":[{"id":"a","name":"ask_thread","args":{"request":"look"}}]}}""")
        waitFor("the request") { asked == listOf("look") }
        chatUpdates.value = listOf(ChatMessage("reply", Role.Assistant, "Done")) to false
        sockets[0].send("""{"serverContent":{"turnComplete":true}}""")
        waitFor("Hermes' reply") { frames.any { it.note() == GeminiLiveInstructions.replyNotice("Done") } }
        sockets[0].send("""{"serverContent":{"outputTranscription":{"text":"It's done."}}}""")
        waitFor("the model") { controller.lastReply.isNotEmpty() }
        move(to = 2)
        waitFor("the opening again") { frames.count { it.note() == call.openingTurn } == 2 }
    }

    @Test fun `a call the user starts has no opening`() {
        startCall()
        controller.sharePhoto(null)
        waitFor("the note") { frames.size >= 2 }
        assertFalse("About this call" in instructions(frames[0]))
        assertEquals(1, frames.count { it.note() != null })
    }

    @Test fun `a connection that never got the photo isn't told it saw it`() {
        startCall()
        // The user is talking, so the note waits, and the provider moves the call to a new connection.
        sockets[0].send("""{"serverContent":{"inputTranscription":{"text":"look"}}}""")
        waitFor("the user's words") { controller.lastHeard == "look" }
        controller.sharePhoto(byteArrayOf(1))
        sockets[0].send("""{"goAway":{"timeLeft":"1s"}}""")
        waitFor("the new connection") { sockets.size == 2 }
        sockets[1].send("""{"serverContent":{"turnComplete":true}}""")
        waitFor("the note") { frames.any { it.note() != null } }
        assertEquals(GeminiLiveInstructions.pendingPictureNotice(SharedPictureKind.PHOTO), frames.firstNotNullOf { it.note() })
    }

    @Test fun `a photo is shown to the model with a quiet note that it can see it`() {
        startCall()
        controller.sharePhoto(byteArrayOf(1, 2, 3))
        waitFor("the photo and its note") { frames.size >= 3 }
        assertEquals("AQID", frames[1]["realtimeInput"]!!.jsonObject["video"]!!.jsonObject["data"]!!.jsonPrimitive.content)
        assertEquals(GeminiLiveInstructions.PHOTO_SEEN_NOTICE, frames[2].note())
        assertEquals("false", frames[2]["clientContent"]!!.jsonObject["turnComplete"]!!.jsonPrimitive.content)
    }

    @Test fun `a photo with no copy for the model is announced as one only Hermes sees`() {
        startCall()
        controller.sharePhoto(null)
        waitFor("the note") { frames.size >= 2 }
        assertEquals(GeminiLiveInstructions.pendingPictureNotice(SharedPictureKind.PHOTO), frames[1].note())
    }
}
