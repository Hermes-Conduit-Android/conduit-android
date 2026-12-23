package app.conduit.android.data

import app.conduit.android.net.AuthMode
import app.conduit.android.net.SocketState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class ProfileSwitchConnectionTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient
    private lateinit var scope: CoroutineScope
    private lateinit var store: InMemoryCredentialStore
    private lateinit var conn: Connection
    private val serverSockets = CopyOnWriteArrayList<WebSocket>()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OkHttpClient()
        scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        store = InMemoryCredentialStore()
        conn = Connection(store, client, scope, delays = { 10L })
    }

    @After
    fun tearDown() {
        runCatching { conn.signOut() }
        serverSockets.forEach { runCatching { it.close(1000, null) } }
        scope.cancel()
        runCatching { server.shutdown() }
        runCatching {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    private fun baseUrl(): String = server.url("/").toString().trimEnd('/')

    @Test
    fun `switchProfile reuses open socket and cookies without re-logging in and sends profiles list unscoped`() = runBlocking {
        val loginCalls = AtomicInteger(0)
        val ticketCalls = AtomicInteger(0)
        val wsUpgrades = AtomicInteger(0)
        val rpcFrames = CopyOnWriteArrayList<JsonObject>()

        val wsListener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                serverSockets += webSocket
                webSocket.send("""{"method":"event","params":{"type":"gateway.ready"}}""")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val obj = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return
                rpcFrames += obj
                val id = obj["id"]?.jsonPrimitive?.int ?: return
                val method = obj["method"]?.jsonPrimitive?.contentOrNull ?: return
                val result = when (method) {
                    "profiles.list" -> """{"profiles":[{"name":"default","display_name":"photon","is_default":true},{"name":"alpha"}]}"""
                    "profiles.get_asset" -> """{"found":true,"data":"data:image/png;base64,iVBORw0KGgo="}"""
                    "projects.tree" -> """{"projects":[]}"""
                    else -> """{"ok":true}"""
                }
                webSocket.send("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
            }
        }

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/api/auth/providers" ->
                        MockResponse().setBody("""{"providers":[{"name":"basic","supports_password":true}]}""")
                    path == "/auth/password-login" -> {
                        loginCalls.incrementAndGet()
                        MockResponse().setHeader("Set-Cookie", "session=cookie1; Path=/").setBody("{}")
                    }
                    path == "/api/auth/ws-ticket" -> {
                        ticketCalls.incrementAndGet()
                        MockResponse().setBody("""{"ticket":"tkt-1"}""")
                    }
                    path.startsWith("/api/ws") -> {
                        wsUpgrades.incrementAndGet()
                        MockResponse().withWebSocketUpgrade(wsListener)
                    }
                    path.startsWith("/api/profiles/sessions") ->
                        MockResponse().setBody("""{"sessions":[]}""")
                    else -> MockResponse().setBody("""{"ok":true}""")
                }
            }
        }

        val initial = Credentials(baseUrl(), AuthMode.Password("alice", "secret"), profile = "default")
        conn.signIn(initial)
        assertEquals(SocketState.Open, conn.state.value)
        // Warm up REST cookies once via sessions()
        conn.sessions()
        val loginsAfterSignIn = loginCalls.get()
        val ticketsAfterSignIn = ticketCalls.get()
        val upgradesAfterSignIn = wsUpgrades.get()

        // Switch across profiles multiple times while the socket is open.
        conn.switchProfile(initial.copy(profile = "alpha"))
        conn.switchProfile(initial.copy(profile = "beta"))
        conn.switchProfile(initial.copy(profile = "alpha"))
        conn.sessions()

        assertEquals("alpha", conn.savedCredentials()?.profile)
        assertEquals(SocketState.Open, conn.state.value)
        assertEquals("switchProfile must not trigger password-login", loginsAfterSignIn, loginCalls.get())
        assertEquals("switchProfile must not trigger ws-ticket", ticketsAfterSignIn, ticketCalls.get())
        assertEquals("switchProfile must keep existing WebSocket", upgradesAfterSignIn, wsUpgrades.get())

        // profiles() and botRoster() must call profiles.list unscoped even when active profile is "alpha".
        rpcFrames.clear()
        val observedRosterScopes = CopyOnWriteArrayList<String>()
        val observedAvatarScopes = CopyOnWriteArrayList<String>()
        conn.onBotRosterLoaded = { _, scope -> observedRosterScopes += scope }
        conn.onBotAvatarLoaded = { _, _, scope -> observedAvatarScopes += scope }
        val names = conn.profiles()
        val roster = conn.botRoster()
        conn.botAvatar("default")
        assertEquals(listOf("default", "alpha"), names)
        assertEquals("photon", roster?.bots?.first { it.name == "default" }?.displayName)
        assertEquals(listOf(normalizeDashboardScope(baseUrl())), observedRosterScopes)
        assertEquals(listOf(normalizeDashboardScope(baseUrl())), observedAvatarScopes)

        val profilesCalls = rpcFrames.filter { it["method"]?.jsonPrimitive?.contentOrNull == "profiles.list" }
        assertEquals(2, profilesCalls.size)
        profilesCalls.forEach { frame ->
            val profileParam = frame["params"]?.jsonObject?.get("profile")
            assertNull("profiles.list must be sent unscoped", profileParam)
        }
    }
}
