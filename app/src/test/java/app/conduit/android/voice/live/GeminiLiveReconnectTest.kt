package app.conduit.android.voice.live

import app.conduit.android.net.DashboardHttpException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** Direct Live reconnect behaviour against a local socket standing in for Qwen Live. */
class GeminiLiveReconnectTest {
    private val server = MockWebServer()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sockets = CopyOnWriteArrayList<WebSocket>()
    private val logs = CopyOnWriteArrayList<String>()
    private val tokenLock = Any()
    private var tokenCalls = 0
    private var onToken: (Int) -> GeminiLiveToken = { qwenToken }
    private var session: GeminiLiveSession? = null

    private val qwenToken = GeminiLiveToken(
        token = "st-test",
        model = "qwen3.8-omni-flash-realtime",
        webSocketUrl = "wss://work.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime",
        voice = "Cherry",
        provider = DirectLiveProvider.Qwen,
    )

    private class Recorder : GeminiLiveSession.Listener {
        @Volatile var ready = 0
        @Volatile var reconnecting = 0
        @Volatile var failed: String? = null

        override fun onEvent(event: GeminiLiveProtocol.ServerEvent) = Unit
        override fun onReady() { ready++ }
        override fun onReconnecting() { reconnecting++ }
        override fun onFailed(message: String) { failed = message }
    }

    @Before fun setUp() {
        server.start()
    }

    @After fun tearDown() {
        session?.stop()
        scope.cancel()
        server.shutdown()
    }

    private fun freshToken(): GeminiLiveToken {
        val call = synchronized(tokenLock) { ++tokenCalls }
        return onToken(call)
    }

    private fun newSession(listener: Recorder): GeminiLiveSession = GeminiLiveSession(
        client = OkHttpClient.Builder().addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().url(server.url("/ws")).build())
        }.build(),
        scope = scope,
        freshToken = { freshToken() },
        setup = { token, handle ->
            GeminiLiveProtocol.setupMessage(
                model = token.model,
                systemInstruction = "Be brief.",
                functions = emptyList(),
                googleSearch = false,
                voice = token.voice,
                resumptionHandle = handle,
            )
        },
        listener = listener,
        provider = DirectLiveProvider.Qwen,
        reconnectDelayMs = { 0L },
        log = { logs += it },
    ).also { session = it }

    private fun enqueueUpgrade() {
        val provider = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                sockets += webSocket
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if ("session.update" in text) webSocket.send("""{"type":"session.updated","session":{}}""")
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
            }
        }
        server.enqueue(MockResponse().withWebSocketUpgrade(provider))
    }

    private fun waitFor(what: String, met: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000L
        while (!met()) {
            if (System.nanoTime() >= end) fail("timed out waiting for $what; logs=$logs")
            Thread.sleep(5)
        }
    }

    private fun startCall(listener: Recorder, session: GeminiLiveSession) {
        session.start()
        waitFor("the call") { listener.ready == 1 }
        assertEquals(1, sockets.size)
    }

    private fun dropCall() = sockets[0].close(1011, "gone")

    @Test fun `a transient token failure during reconnect retries and resumes`() {
        val listener = Recorder()
        onToken = { call -> if (call == 2) throw DashboardHttpException(0, "offline") else qwenToken }
        enqueueUpgrade()
        enqueueUpgrade()
        startCall(listener, newSession(listener))
        dropCall()
        waitFor("the reconnected call") { listener.ready == 2 }
        assertNull(listener.failed)
        assertEquals(3, tokenCalls)
        assertTrue(listener.reconnecting >= 1)
        assertTrue(logs.toString(), logs.any { "live reconnect" in it && "attempt=1" in it && "kind=socket:1011" in it })
        assertTrue(logs.toString(), logs.any { "live reconnect" in it && "attempt=2" in it && "kind=token:offline" in it })
    }

    @Test fun `a token timeout during reconnect retries and resumes`() {
        val listener = Recorder()
        val timeout = runBlocking {
            try {
                withTimeout(1) { delay(10_000) }
                error("expected timeout")
            } catch (e: TimeoutCancellationException) {
                e
            }
        }
        onToken = { call -> if (call == 2) throw timeout else qwenToken }
        enqueueUpgrade()
        enqueueUpgrade()
        startCall(listener, newSession(listener))
        dropCall()
        waitFor("the reconnected call") { listener.ready == 2 }
        assertNull(listener.failed)
        assertEquals(3, tokenCalls)
        assertTrue(logs.toString(), logs.any { "live reconnect" in it && "attempt=2" in it && "kind=token:timeout" in it })
    }

    @Test fun `a dial failure during reconnect retries and resumes`() {
        val listener = Recorder()
        enqueueUpgrade()
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        enqueueUpgrade()
        startCall(listener, newSession(listener))
        dropCall()
        waitFor("the reconnected call") { listener.ready == 2 }
        assertNull(listener.failed)
        assertEquals(3, tokenCalls)
        assertTrue(logs.toString(), logs.any { "live reconnect" in it && "kind=dial" in it })
    }

    @Test fun `exhausting the reconnect budget fails the call`() {
        val listener = Recorder()
        onToken = { call -> if (call == 1) qwenToken else throw DashboardHttpException(0, "offline") }
        enqueueUpgrade()
        val session = newSession(listener)
        startCall(listener, session)
        dropCall()
        waitFor("the failed call") { listener.failed != null }
        assertEquals(1 + GeminiLiveSession.MAX_RECONNECTS, tokenCalls)
        assertEquals(DashboardHttpException.NETWORK_MESSAGE, listener.failed)
        assertEquals(1, listener.reconnecting)
        Thread.sleep(50)
        assertEquals(1 + GeminiLiveSession.MAX_RECONNECTS, tokenCalls)
        assertTrue(logs.toString(), logs.any { "reason=exhausted" in it })
    }

    @Test fun `an invalid credential during reconnect fails fast`() {
        val listener = Recorder()
        onToken = { call ->
            if (call == 1) qwenToken else throw GeminiLiveTokenException("Invalid Qwen Live credential.")
        }
        enqueueUpgrade()
        val session = newSession(listener)
        startCall(listener, session)
        dropCall()
        waitFor("the failed call") { listener.failed != null }
        assertEquals("Invalid Qwen Live credential.", listener.failed)
        assertEquals(2, tokenCalls)
        Thread.sleep(50)
        assertEquals(2, tokenCalls)
        assertTrue(logs.toString(), logs.any { "reason=terminal" in it })
    }

    @Test fun `a server refusal during reconnect fails fast`() {
        val listener = Recorder()
        enqueueUpgrade()
        server.enqueue(MockResponse().setResponseCode(403))
        val session = newSession(listener)
        startCall(listener, session)
        dropCall()
        waitFor("the failed call") { listener.failed != null }
        assertEquals(2, tokenCalls)
        assertTrue(listener.failed.orEmpty(), "Qwen Live refused the connection" in listener.failed.orEmpty())
        Thread.sleep(50)
        assertEquals(2, tokenCalls)
        assertTrue(logs.toString(), logs.any { "reason=refusal" in it && "code=403" in it })
    }
}
