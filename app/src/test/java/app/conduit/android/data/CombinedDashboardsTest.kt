package app.conduit.android.data

import app.conduit.android.clientFor
import app.conduit.android.net.AuthError
import app.conduit.android.net.AuthMode
import app.conduit.android.net.CloudflareAccessCell
import app.conduit.android.net.CloudflareAccessHolder
import app.conduit.android.net.CloudflareAccessInterceptor
import app.conduit.android.net.CloudflareAccessToken
import app.conduit.android.net.CustomHeader
import app.conduit.android.net.CustomHeaderStore
import app.conduit.android.net.SocketState
import app.conduit.android.ui.FakeConnection
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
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

    @Test fun `a late renewal never replaces a newer sign-in`() {
        val r = registry()
        r.upsert(credentials("https://a.example"))
        val kept = KeptCredentialStore(r, "id1")
        r.upsert(credentials("https://a.example", token = "signed in again"))
        kept.save(credentials("https://a.example", token = "late"))
        kept.saveLate(AuthMode.Token("t"), credentials("https://a.example", token = "later"))
        assertEquals("signed in again", r.entry("id1")!!.token)
    }

    @Test fun `a late renewal keeps the profile chosen since`() {
        val r = registry()
        r.upsert(credentials("https://a.example"))
        val kept = KeptCredentialStore(r, "id1")
        // The user moved this dashboard to another profile while the kept request was in flight.
        r.upsert(credentials("https://a.example").copy(profile = "work"))
        kept.saveLate(AuthMode.Token("t"), credentials("https://a.example", token = "renewed"))
        assertEquals("work", r.entry("id1")!!.profile)
        assertEquals("renewed", r.entry("id1")!!.token)
    }

    @Test fun `a kept connection that drops its expired Access cookie clears the saved one`() {
        val r = registry()
        val signedIn = credentials("https://a.example").copy(cfCookieHeader = "CF_Authorization=expired")
        r.upsert(signedIn)
        assertEquals("CF_Authorization=expired", r.entry("id1")!!.cfCookieHeader)
        KeptCredentialStore(r, "id1").save(signedIn.copy(cfCookieHeader = ""))
        assertEquals("", r.entry("id1")!!.cfCookieHeader)
    }

    /** A dashboard whose sign-in has run out, and whose answer to its renewal waits for [release]. */
    private class Renewal {
        val asked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path != "/auth/native/refresh") return MockResponse().setBody("""{"profiles":[]}""")
                    asked.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    return MockResponse().setBody(
                        """{"access_token":"new","refresh_token":"next","expires_at":4100000000,"provider":"p","user_id":"u"}""",
                    )
                }
            }
            start()
        }
        val old = Credentials(server.url("/").toString().trimEnd('/'), AuthMode.Bearer("old", "refresh", 1L, "p", "u"))
    }

    private fun renewedAfter(letGo: (DashboardRegistry, Connection, KeptCredentialStore) -> Unit): DashboardRegistry = runBlocking {
        val renewal = Renewal().also { servers += it.server }
        val r = registry().apply { upsert(renewal.old) }
        val store = KeptCredentialStore(r, "id1")
        val connection = Connection(store, OkHttpClient(), scope, access = CloudflareAccessCell())
        val request = scope.async { runCatching { connection.dashboardPluginRequest("GET", "/api/x", "default") } }
        assertTrue(renewal.asked.await(5, TimeUnit.SECONDS))
        letGo(r, connection, store)
        renewal.release.countDown()
        withTimeout(5_000) { request.await() }
        r
    }

    private fun DashboardRegistry.grant() = (entry("id1")!!.credentials()!!.mode as AuthMode.Bearer).refreshToken

    @Test fun `a token renewed while the connection pauses is kept for its return`() {
        val r = renewedAfter { _, connection, _ -> connection.release() }
        assertEquals("next", r.grant())
    }

    @Test fun `a token renewed while the dashboard comes on screen reaches the connection that took over`() {
        lateinit var onScreen: Connection
        val r = renewedAfter { r, connection, store ->
            connection.release()
            store.released = true
            onScreen = Connection(KeptCredentialStore(r, "id1"), OkHttpClient(), scope, access = CloudflareAccessCell())
            r.onRenewedLate = { _, from, renewed -> onScreen.adoptRenewal(from, renewed) }
            onScreen.resumeSaved(r.entry("id1")!!.credentials()!!)
        }
        assertEquals("next", r.grant())
        assertEquals("next", (onScreen.savedCredentials()!!.mode as AuthMode.Bearer).refreshToken)
    }

    @Test fun `a kept connection that takes over a late renewal saves its own next one`() = runBlocking {
        val renewal = Renewal().also { servers += it.server }
        renewal.release.countDown()
        val r = registry().apply { upsert(renewal.old) }
        val letGo = KeptCredentialStore(r, "id1")
        val kept = Connection(KeptCredentialStore(r, "id1"), OkHttpClient(), scope, access = CloudflareAccessCell())
        r.onRenewedLate = { _, from, renewed -> kept.adoptRenewal(from, renewed) }
        // Offline, or its reconnect would renew the old grant by itself.
        kept.networkChanged(available = false)
        kept.resumeSaved(renewal.old)
        letGo.saveLate(renewal.old.mode, renewal.old.copy(mode = AuthMode.Bearer("late", "spent", 1L, "p", "u")))
        // The grant it took over has run out too, so this request renews it. (`savedCredentials` would read the
        // saved sign-in again and hide a store that still holds the old grant.)
        withTimeout(5_000) { runCatching { kept.dashboardPluginRequest("GET", "/api/x", "default") } }
        assertEquals("next", r.grant())
    }

    @Test fun `a token renewed while the dashboard comes on screen is saved for the next launch`() {
        val inner = InMemoryCredentialStore()
        val r = renewedAfter { r, connection, store ->
            connection.release()
            store.released = true
            val primary = RegistryCredentialStore(inner, r)
            primary.save(r.entry("id1")!!.credentials()!!)
            val onScreen = Connection(primary, OkHttpClient(), scope, access = CloudflareAccessCell())
            r.onRenewedLate = { _, from, renewed -> onScreen.adoptRenewal(from, renewed) }
            // Offline, or its own renewal would save the token too.
            onScreen.networkChanged(available = false)
            onScreen.resumeSaved(primary.load()!!)
        }
        assertEquals("next", r.grant())
        assertEquals(
            "a launch before the next renewal reads the renewed grant",
            "next",
            (RegistryCredentialStore(inner, r).load()!!.mode as AuthMode.Bearer).refreshToken,
        )
    }

    @Test fun `a token renewed while the dashboard switches over is taken by the sign-in that resumes`() {
        val inner = InMemoryCredentialStore()
        lateinit var onScreen: Connection
        lateinit var retired: Credentials
        val r = renewedAfter { r, connection, store ->
            connection.release()
            store.released = true
            val primary = RegistryCredentialStore(inner, r)
            primary.save(r.entry("id1")!!.credentials()!!)
            onScreen = Connection(primary, OkHttpClient(), scope, access = CloudflareAccessCell())
            // The switch closes the dashboard on screen and takes its sign-in before the renewal lands.
            r.setActive(null)
            onScreen.signOut()
            retired = r.entry("id1")!!.credentials()!!
            r.setActive("id1")
            r.onRenewedLate = { _, from, renewed -> onScreen.adoptRenewal(from, renewed) }
        }
        // One of a third dashboard lands in the same moment and takes nothing from it.
        onScreen.adoptRenewal(AuthMode.Token("t"), credentials("https://third.example", token = "renewed"))
        onScreen.resumeSaved(retired)
        assertEquals("next", (onScreen.savedCredentials()!!.mode as AuthMode.Bearer).refreshToken)
        assertEquals("and the retired grant never goes back over it", "next", r.grant())
    }

    @Test fun `a token renewed just before a switch saves the retired one is put back everywhere`() {
        val inner = InMemoryCredentialStore()
        val r = renewedAfter { r, connection, store ->
            connection.release()
            store.released = true
            val primary = RegistryCredentialStore(inner, r)
            val onScreen = Connection(primary, OkHttpClient(), scope, access = CloudflareAccessCell())
            onScreen.networkChanged(available = false)
            val retired = r.entry("id1")!!.credentials()!!
            r.onRenewedLate = { _, from, renewed ->
                onScreen.resumeSaved(retired)
                onScreen.adoptRenewal(from, renewed)
            }
        }
        assertEquals("next", (inner.load()!!.mode as AuthMode.Bearer).refreshToken)
        assertEquals("a switch back reads the renewed grant too", "next", r.grant())
    }

    @Test fun `a token renewed after biometric unlock was turned on leaves it on`() {
        val inner = InMemoryCredentialStore()
        val r = renewedAfter { r, connection, store ->
            connection.release()
            store.released = true
            val primary = RegistryCredentialStore(inner, r)
            val onScreen = Connection(primary, OkHttpClient(), scope, access = CloudflareAccessCell())
            r.onRenewedLate = { _, from, renewed -> onScreen.adoptRenewal(from, renewed) }
            onScreen.networkChanged(available = false)
            onScreen.resumeSaved(r.entry("id1")!!.credentials()!!)
            // Settings saves it past the connection (`SessionsViewModel.setRequireBiometric`).
            primary.save(primary.load()!!.copy(requireBiometric = true))
        }
        assertEquals("next", (inner.load()!!.mode as AuthMode.Bearer).refreshToken)
        assertTrue("the next launch asks for the unlock", inner.load()!!.requireBiometric)
        assertTrue(r.entry("id1")!!.requireBiometric)
    }

    @Test fun `a token renewed while its dashboard is being left doesn't sign it out`() {
        val r = renewedAfter { r, connection, store ->
            connection.release()
            store.released = true
            val primary = RegistryCredentialStore(InMemoryCredentialStore(), r)
            primary.save(r.entry("id1")!!.credentials()!!)
            val onScreen = Connection(primary, OkHttpClient(), scope, access = CloudflareAccessCell())
            onScreen.networkChanged(available = false)
            onScreen.resumeSaved(primary.load()!!)
            // The renewal lands between the two steps of a switch.
            r.onRenewedLate = { _, from, renewed ->
                r.setActive(null)
                onScreen.adoptRenewal(from, renewed)
                onScreen.signOut()
            }
        }
        assertTrue("left, not signed out", r.entry("id1")!!.signedIn)
        assertEquals("next", r.grant())
    }

    @Test fun `a renewed grant clears a session-expired failure and connects again`() = runBlocking {
        var expired = true
        val host = MockWebServer().also { servers += it }
        host.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path.orEmpty().startsWith("/api/ws") -> MockResponse().withWebSocketUpgrade(Gateway())
                !request.path.orEmpty().startsWith("/auth/native/refresh") -> MockResponse().setBody("""{"ok":true,"ticket":"T"}""")
                expired -> MockResponse().setResponseCode(401)
                else -> MockResponse().setBody(
                    """{"access_token":"fresh","refresh_token":"next","expires_at":4100000000,"provider":"p","user_id":"u"}""",
                )
            }
        }
        host.start()
        val old = Credentials(host.url("/").toString().trimEnd('/'), AuthMode.Bearer("old", "refresh", 1L, "p", "u"))
        val r = registry().apply { upsert(old) }
        val conn = Connection(RegistryCredentialStore(InMemoryCredentialStore(), r), OkHttpClient(), scope, access = CloudflareAccessCell())
        conn.resumeSaved(old)
        withTimeout(5_000) { while (conn.lastError.value != AuthError.SessionExpired) delay(10) }
        assertTrue("stopped on the spent grant", conn.hasTerminalAuthError)

        // The kept request's renewal arrives after the failure: the connection takes it and goes on.
        expired = false
        r.setActive(null)
        conn.adoptRenewal(old.mode, old.copy(mode = AuthMode.Bearer("new", "next", 4100000000L, "p", "u")))
        withTimeout(5_000) { conn.state.first { it == SocketState.Open } }
        assertFalse(conn.hasTerminalAuthError)
        assertNull("a dashboard being left isn't made active again", r.activeId())
        assertEquals("next", (conn.savedCredentials()!!.mode as AuthMode.Bearer).refreshToken)
    }

    @Test fun `a late renewal of the expired dashboard doesn't stop a sign-in to another one`() = runBlocking {
        fun host(answer: () -> MockResponse) = MockWebServer().also { servers += it }.apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.path.orEmpty().startsWith("/api/ws")) MockResponse().withWebSocketUpgrade(Gateway()) else answer()
            }
            start()
        }.url("/").toString().trimEnd('/')
        val asked = CountDownLatch(1)
        val go = CountDownLatch(1)
        val expired = host { MockResponse().setResponseCode(401) }
        val wanted = host {
            asked.countDown()
            go.await(5, TimeUnit.SECONDS)
            MockResponse().setBody("""{"ok":true,"ticket":"T"}""")
        }
        val old = Credentials(expired, AuthMode.Bearer("old", "refresh", 1L, "p", "u"))
        val r = registry().apply { upsert(old) }
        val conn = Connection(RegistryCredentialStore(InMemoryCredentialStore(), r), OkHttpClient(), scope, access = CloudflareAccessCell())
        val letGo = KeptCredentialStore(r, "id1")
        r.onRenewedLate = { _, from, renewed -> conn.adoptRenewal(from, renewed) }
        conn.resumeSaved(old)
        withTimeout(5_000) { while (conn.lastError.value != AuthError.SessionExpired) delay(10) }

        val signIn = async(Dispatchers.IO) {
            runCatching { conn.signIn(Credentials(wanted, AuthMode.Bearer("mine", "r", 4100000000L, "p", "u"))) }
        }
        assertTrue("the new host is being asked", asked.await(5, TimeUnit.SECONDS))
        letGo.saveLate(old.mode, old.copy(mode = AuthMode.Bearer("new", "next", 4100000000L, "p", "u")))
        // A queued message asks for a connection at that moment.
        conn.ensureConnecting()
        go.countDown()
        assertNull(signIn.await().exceptionOrNull())
        assertEquals(wanted, conn.savedCredentials()!!.baseUrl)
        assertEquals("the renewal is kept for the way back", "next", r.grant())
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
        onScreen: FakeConnection = FakeConnection(),
    ) = CombinedDashboards(r, onScreen, scope, locked, needsUnlock, backgroundGraceMs = 50) { entry ->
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
        val onScreen = FakeConnection()
        val dashboards = combined(combinedRegistry(server(), "https://on.screen"), onScreen = onScreen)
        delay(100)
        assertTrue("a process started by a notification connects no group", opened.isEmpty())
        dashboards.onForegroundChanged(true)
        val kept = dashboards.awaitIds("id1", "id2")[0].kept!!
        kept.awaitStatus(KeptStatus.Live)

        dashboards.onForegroundChanged(false)
        kept.connection.state.await { it != SocketState.Open }
        delay(200)
        assertEquals("it doesn't reconnect behind the home screen", SocketState.Closed, kept.connection.state.value)

        onScreen.state.value = SocketState.Connecting
        dashboards.onForegroundChanged(true)
        delay(300)
        assertEquals("the dashboard on screen goes first", KeptStatus.Connecting, kept.status.value)
        assertEquals(SocketState.Closed, kept.connection.state.value)
        onScreen.state.value = SocketState.Open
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

    @Test fun `every kept client sends its dashboard's proxy headers beside its Cloudflare token`() {
        val url = "https://kept.example"
        val store = CustomHeaderStore.shared
        CustomHeaderStore.shared = CustomHeaderStore { InMemoryRegistryStorage() }
        try {
            CustomHeaderStore.shared.setHeaders(url, listOf(CustomHeader("X-Proxy-Key", "open"), CustomHeader("CF-Access-Client-Id", "typed")))
            val access = CloudflareAccessCell().apply { current = CloudflareAccessToken.ofAny(url, "id", "secret", "") }
            lateinit var sent: Request
            clientFor(OkHttpClient(), access).newBuilder()
                .addInterceptor { chain ->
                    sent = chain.request()
                    Response.Builder().request(sent).protocol(Protocol.HTTP_1_1).code(200).message("OK").body("".toResponseBody()).build()
                }
                .build().newCall(Request.Builder().url("$url/api/x").build()).execute().close()
            assertEquals("open", sent.header("X-Proxy-Key"))
            assertEquals("Cloudflare's own pair wins", listOf("id"), sent.headers("CF-Access-Client-Id"))
        } finally {
            CustomHeaderStore.shared = store
        }
    }

    // --- Needs you ---

    private fun question(profile: String, chat: String, id: String = "asked-P1") = NeedsYouItem(
        waitId = id, profile = profile, kind = NeedsYouKind.QUESTION, sessionIds = listOf(chat), title = "$profile in $chat", since = 5.0,
    )

    @Test fun `questions numbered alike in two profiles are both listed`() = runBlocking {
        val dashboards = combined(combinedRegistry("https://a.example", "https://on.screen"))
        dashboards.onForegroundChanged(true)
        val kept = dashboards.awaitIds("id1", "id2")[0].kept!!
        kept.needsYou.apply(listOf(question("default", "s1")), "default", kept.id)
        kept.needsYou.apply(listOf(question("research", "s2")), "research", kept.id)
        val shown = dashboards.waits.await { it.size == 2 }
        assertEquals(setOf("default in s1", "research in s2"), shown.mapTo(HashSet()) { it.item.title })
    }

    @Test fun `only a wait of the same Hermes is listed once`() {
        val (work, copy) = listOf("work", "copy").map { DashboardMark(it, it, "X", 0) }
        val waits = listOf(
            CombinedWait(work, question("default", "s1")),
            CombinedWait(copy, question("default", "s1")),
            CombinedWait(copy, question("default", "another Hermes' chat")),
        )
        assertEquals(listOf("work", "copy"), distinctWaits(waits).map { it.mark.dashboardId })
        assertEquals(
            "the dashboard on screen lists it already",
            listOf("default in another Hermes' chat"),
            distinctWaits(waits, here = listOf(question("default", "s1"))).map { it.item.title },
        )
    }

    @Test fun `a restored copy of a Hermes keeps its own wait of the same chat`() {
        val (work, copy) = listOf("work", "copy").map { DashboardMark(it, it, "X", 0) }
        fun paired(gateway: String?) = question("default", "s1").copy(relayGatewayId = gateway)
        fun shown(a: String?, b: String?) = distinctWaits(listOf(CombinedWait(work, paired(a)), CombinedWait(copy, paired(b)))).size
        assertEquals(2, shown("gw-1", "gw-2"))
        assertEquals("one Hermes at two addresses", 1, shown("gw-1", "gw-1"))
        assertEquals("not paired there", 1, shown("gw-1", null))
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
