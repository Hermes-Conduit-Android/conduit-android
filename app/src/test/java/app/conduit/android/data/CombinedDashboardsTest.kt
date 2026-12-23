package app.conduit.android.data

import app.conduit.android.net.AuthError
import app.conduit.android.net.AuthMode
import app.conduit.android.net.CloudflareAccessCell
import app.conduit.android.net.CloudflareAccessHolder
import app.conduit.android.net.CloudflareAccessInterceptor
import app.conduit.android.net.CloudflareAccessToken
import app.conduit.android.net.SocketState
import app.conduit.android.ui.FakeConnection
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Combine Dashboards (#420): which dashboards are kept connected, and that one never holds up another. */
class CombinedDashboardsTest {
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val servers = mutableListOf<MockWebServer>()
    private val opened = CopyOnWriteArrayList<KeptDashboard>()

    @After fun tearDown() {
        opened.forEach { it.release() }
        scope.cancel()
        servers.forEach { runCatching { it.shutdown() } }
    }

    private fun registry(storage: RegistryStorage = InMemoryRegistryStorage()): DashboardRegistry {
        var n = 0
        return DashboardRegistry(storage) { "id${++n}" }
    }

    private fun credentials(url: String, token: String = "t") = Credentials(url, AuthMode.Token(token))

    private fun entries(vararg names: String, combined: Boolean = true) = names.mapIndexed { i, name ->
        SavedDashboardEntry(
            id = "id${i + 1}", baseUrl = "https://$i.example", name = name,
            signedIn = true, modeType = "token", token = "t", combined = combined,
        )
    }

    // --- the group's rules ---

    @Test fun `one dashboard switched on is no group`() {
        val (home, work) = entries("Home", "Work", combined = false)
        assertEquals(emptyList<SavedDashboardEntry>(), CombinedGroup.members(listOf(home.copy(combined = true), work)))
        assertEquals(2, CombinedGroup.members(listOf(home.copy(combined = true), work.copy(combined = true))).size)
    }

    @Test fun `four dashboards are connected at most, the one on screen included`() {
        val five = entries("A", "B", "C", "D", "E")
        assertEquals(listOf("id1", "id2", "id3"), CombinedGroup.kept(five, activeId = "id5").map { it.id })
    }

    @Test fun `nothing is kept while the dashboard on screen isn't in the group`() {
        val (a, b, c) = entries("A", "B", "C")
        assertEquals(emptyList<SavedDashboardEntry>(), CombinedGroup.kept(listOf(a, b, c.copy(combined = false)), "id3"))
        assertEquals(emptyList<SavedDashboardEntry>(), CombinedGroup.kept(listOf(a.copy(signedIn = false), b, c), "id1"))
    }

    @Test fun `a signed-out dashboard isn't kept`() {
        val (a, b, c) = entries("A", "B", "C")
        assertEquals(listOf("id3"), CombinedGroup.kept(listOf(a, b.copy(signedIn = false), c), "id1").map { it.id })
    }

    @Test fun `two names that start alike are marked by their place`() {
        assertEquals(listOf("1", "2", "W"), CombinedGroup.marks(entries("Home", "hermes", "Work")).map { it.letter })
    }

    // --- the registry ---

    @Test fun `a list saved before Combine Dashboards reads as switched off`() {
        val storage = InMemoryRegistryStorage()
        registry(storage).upsert(credentials("https://a.example"))
        storage.write(storage.read()!!.replace(Regex(",?\"combined\":(true|false)"), ""))
        assertFalse(registry(storage).dashboards().single().combined)
    }

    @Test fun `the switch is saved and a new sign-in keeps it`() {
        val storage = InMemoryRegistryStorage()
        val r = registry(storage)
        r.upsert(credentials("https://a.example"))
        r.setCombined("id1", true)
        r.upsert(credentials("https://a.example", token = "new"))
        assertTrue(registry(storage).dashboards().single().combined)
    }

    @Test fun `removing one of two ends the group`() {
        val r = registry()
        listOf("a", "b").forEach { r.upsert(credentials("https://$it.example")) }
        r.dashboards().forEach { r.setCombined(it.id, true) }
        r.remove("id1")
        assertFalse(r.dashboards().single().combined)
    }

    @Test fun `a kept connection's renewed sign-in is saved without making it active`() {
        val r = registry()
        r.upsert(credentials("https://a.example"))
        r.upsert(credentials("https://b.example"))
        KeptCredentialStore(r, "id1").save(credentials("https://a.example", token = "renewed"))
        assertEquals("id2", r.activeId())
        assertEquals("renewed", r.entry("id1")!!.token)
    }

    @Test fun `a late renewal never signs a signed-out dashboard back in`() {
        val r = registry()
        r.upsert(credentials("https://a.example"))
        r.signOutActive()
        KeptCredentialStore(r, "id1").save(credentials("https://a.example", token = "late"))
        assertNull(r.entry("id1")!!.credentials())
    }

    // --- kept connections ---

    private fun server(up: Boolean = true): String {
        val server = MockWebServer()
        servers += server
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                !up -> MockResponse().setResponseCode(503)
                request.path.orEmpty().startsWith("/api/ws") -> MockResponse().withWebSocketUpgrade(Gateway())
                else -> MockResponse().setBody("""{"ok":true,"features":[]}""")
            }
        }
        server.start()
        return server.url("/").toString().trimEnd('/')
    }

    private class Gateway : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            webSocket.send("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready"}}""")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val id = Regex("\"id\":(\\d+|\"[^\"]*\")").find(text)?.groupValues?.get(1) ?: return
            webSocket.send("""{"jsonrpc":"2.0","id":$id,"result":{}}""")
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }
    }

    private fun combined(
        r: DashboardRegistry,
        locked: MutableStateFlow<Boolean> = MutableStateFlow(false),
        needsUnlock: (Credentials) -> Boolean = { false },
    ) = CombinedDashboards(r, FakeConnection(), scope, locked, needsUnlock, backgroundGraceMs = 50) { entry ->
        val store = KeptCredentialStore(r, entry.id)
        val own = CoroutineScope(SupervisorJob(scope.coroutineContext[Job]) + Dispatchers.Default)
        val connection = Connection(store, OkHttpClient(), own, { 10 }, access = CloudflareAccessCell())
        KeptDashboard(
            id = entry.id,
            baseUrl = entry.baseUrl,
            connection = connection,
            botWork = BotWorkStore(api = connection::botWorkApi, isConnected = { false }, backgroundScope = own),
            store = store,
            scope = own,
        ).also { opened += it }
    }

    /** Dashboards at [urls], all combined, the last one on screen. */
    private fun combinedRegistry(vararg urls: String) = registry().apply {
        urls.forEach { upsert(credentials(it)) }
        dashboards().forEach { setCombined(it.id, true) }
    }

    private suspend fun <T> StateFlow<T>.await(want: (T) -> Boolean): T = withTimeout(10_000) { first(want) }

    private suspend fun CombinedDashboards.awaitIds(vararg ids: String) =
        group.await { members -> members.map { it.id } == ids.toList() }

    private suspend fun KeptDashboard.awaitStatus(want: KeptStatus) = status.await { it == want }

    @Test fun `a dashboard that is down holds no other up`() = runBlocking {
        val dashboards = combined(combinedRegistry(server(up = false), server(), "https://on.screen"))
        dashboards.onForegroundChanged(true)
        val group = dashboards.awaitIds("id1", "id2", "id3")
        group[1].kept!!.awaitStatus(KeptStatus.Live)
        assertTrue(group[0].kept!!.status.value != KeptStatus.Live)
        assertNull("the one on screen keeps its own connection", group[2].kept)
    }

    @Test fun `a dashboard that comes on screen lets its kept connection go first`() = runBlocking {
        val r = combinedRegistry(server(), server())
        val dashboards = combined(r)
        dashboards.onForegroundChanged(true)
        val first = dashboards.awaitIds("id1", "id2")[0].kept!!
        first.awaitStatus(KeptStatus.Live)

        // The switch's own order: nothing active, the old one signed out, the new one's sign-in taken.
        r.setActive(null)
        assertNotNull(r.takeSignIn("id1"))
        assertNull(dashboards.kept("id1"))
        assertNull("a released connection has no sign-in left to use", first.connection.savedCredentials())
        r.setActive("id1")

        val group = dashboards.group.await { it.getOrNull(1)?.kept != null && it[0].kept == null }
        group[1].kept!!.awaitStatus(KeptStatus.Live)
        assertTrue("its saved sign-in stays", r.entry("id1")!!.signedIn)
    }

    @Test fun `signing out or switching off lets the connection go`() = runBlocking {
        val r = combinedRegistry(server(), server(), "https://on.screen")
        val dashboards = combined(r)
        dashboards.onForegroundChanged(true)
        dashboards.awaitIds("id1", "id2", "id3")
        r.setCombined("id1", false)
        dashboards.awaitIds("id2", "id3")
        r.signOutActive()
        dashboards.awaitIds()
        assertNull(dashboards.kept("id2"))
    }

    @Test fun `connections close some time after Conduit leaves the screen and return with it`() = runBlocking {
        val dashboards = combined(combinedRegistry(server(), "https://on.screen"))
        delay(100)
        assertTrue("a process started by a notification connects no group", opened.isEmpty())
        dashboards.onForegroundChanged(true)
        val kept = dashboards.awaitIds("id1", "id2")[0].kept!!
        kept.awaitStatus(KeptStatus.Live)

        dashboards.onForegroundChanged(false)
        kept.connection.state.await { it != SocketState.Open }
        delay(200)
        assertEquals("it doesn't reconnect behind the home screen", SocketState.Closed, kept.connection.state.value)

        dashboards.onForegroundChanged(true)
        kept.awaitStatus(KeptStatus.Live)
        assertTrue("open screens keep their dashboard", dashboards.kept("id1") === kept)
    }

    @Test fun `nothing connects behind the app lock`() = runBlocking {
        val locked = MutableStateFlow(true)
        val dashboards = combined(combinedRegistry(server(), "https://on.screen"), locked)
        dashboards.onForegroundChanged(true)
        delay(200)
        assertTrue(opened.isEmpty())
        locked.value = false
        dashboards.awaitIds("id1", "id2")
        Unit
    }

    @Test fun `a sign-in that needs its unlock waits for it`() = runBlocking {
        var guarded = true
        val dashboards = combined(combinedRegistry(server(), "https://on.screen"), needsUnlock = { guarded })
        dashboards.onForegroundChanged(true)
        delay(200)
        assertTrue(opened.isEmpty())
        guarded = false
        dashboards.refresh()
        dashboards.awaitIds("id1", "id2")
        Unit
    }

    @Test fun `a refused sign-in asks for a new one and stays saved for it`() {
        assertEquals(KeptStatus.SignInNeeded, KeptStatus.of(true, ConnectionStatus(), AuthError.SessionExpired))
        assertEquals(KeptStatus.Connecting, KeptStatus.of(false, ConnectionStatus(), null))
        assertEquals(KeptStatus.Down, KeptStatus.of(true, ConnectionStatus(), AuthError.Server(503)))
    }

    @Test fun `each connection sends its own dashboard's Cloudflare token`() {
        val url = server()
        val kept = CloudflareAccessCell()
        CloudflareAccessHolder.current = CloudflareAccessToken(url, "screen", "s1")
        kept.current = CloudflareAccessToken(url, "kept", "s2")
        try {
            listOf(CloudflareAccessHolder, kept).forEach { cell ->
                OkHttpClient.Builder().addInterceptor(CloudflareAccessInterceptor { cell.current }).build()
                    .newCall(Request.Builder().url(url).build()).execute().close()
            }
        } finally {
            CloudflareAccessHolder.current = null
        }
        val sent = List(2) { servers.single().takeRequest(5, TimeUnit.SECONDS)!!.getHeader("CF-Access-Client-Id") }
        assertEquals(listOf("screen", "kept"), sent)
    }
}
