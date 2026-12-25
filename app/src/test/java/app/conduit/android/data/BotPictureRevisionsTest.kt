package app.conduit.android.data

import app.conduit.android.net.AuthMode
import app.conduit.android.proto.BotRosterSnapshot
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Which picture each bot wears, as the plugin or Hermes' own roster names it (iOS `BotPictureRevisionsTests`). */
class BotPictureRevisionsTest {

    private val server = MockWebServer()
    private val client = OkHttpClient()
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val connection = Connection(InMemoryCredentialStore(), client, scope, delays = { 10L })
    private val rosters = CopyOnWriteArrayList<BotRosterSnapshot>()
    private val asked = CopyOnWriteArrayList<String>()

    @Volatile private var capabilities: String? = """"bot-picture-revisions""""
    @Volatile private var pictures: String? = """{"revisions":{"atlas":"png:1:10","nova":null}}"""
    @Volatile private var atlas = """"ui_meta":{"hermes-bots":{"title":"Atlas"}},"ui_meta_revisions":{"hermes-bots":4}"""

    @After fun tearDown() {
        runCatching { connection.signOut() }
        scope.cancel()
        runCatching { server.shutdown() }
    }

    private val socket = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
            webSocket.send("""{"method":"event","params":{"type":"gateway.ready"}}""")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            val call = Json.parseToJsonElement(text).jsonObject
            val id = call["id"]?.jsonPrimitive?.int ?: return
            val result = when (call["method"]?.jsonPrimitive?.contentOrNull) {
                "profiles.list" -> """{"profiles":[{"name":"atlas","has_avatar":true,$atlas},{"name":"nova"}]}"""
                else -> """{"ok":true}"""
            }
            webSocket.send("""{"jsonrpc":"2.0","id":$id,"result":$result}""")
        }
    }

    private suspend fun signIn(readsCapabilities: Boolean = true) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/api/auth/providers" ->
                        MockResponse().setBody("""{"providers":[{"name":"basic","supports_password":true}]}""")
                    path == "/auth/password-login" -> MockResponse().setHeader("Set-Cookie", "session=1; Path=/").setBody("{}")
                    path == "/api/auth/ws-ticket" -> MockResponse().setBody("""{"ticket":"t"}""")
                    path.startsWith("/api/ws") -> MockResponse().withWebSocketUpgrade(socket)
                    path.startsWith(NotifierPluginCapabilities.PATH) -> capabilities
                        ?.let { MockResponse().setBody("""{"ok":true,"version":"0.343.0","capabilities":[$it]}""") }
                        ?: MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                    path.startsWith(BotPictureRevisions.PATH) -> {
                        asked += path
                        pictures?.let { MockResponse().setBody(it) } ?: MockResponse().setResponseCode(500)
                    }
                    else -> MockResponse().setBody("""{"ok":true}""")
                }
            }
        }
        server.start()
        connection.onBotRosterLoaded = { snapshot, _ -> rosters += snapshot }
        connection.signIn(Credentials(server.url("/").toString().trimEnd('/'), AuthMode.Password("alice", "secret"), "default"))
        if (readsCapabilities) connection.refreshPluginCapabilities()
    }

    private suspend fun waitFor(what: String, done: () -> Boolean) = withTimeout(10_000) {
        while (!done()) delay(10)
    }.also { assertNotNull(what, it) }

    private fun revision() = rosters.last().bots.first { it.name == "atlas" }.pictureRevision

    @Test fun `a picture whose file changed gets a new revision with the next roster`() = runBlocking {
        signIn()
        connection.botRoster()
        waitFor("the first revision") { revision() != null }
        val first = revision()
        assertEquals("${BotPictureRevisions.PATH}?names=atlas%2Cnova", asked.first())
        assertNull("a bot without a picture has no revision", rosters.last().bots.first { it.name == "nova" }.pictureRevision)

        pictures = """{"revisions":{"atlas":"png:2:12","nova":null}}"""
        assertEquals("the roster never waits for the pictures", first, connection.botRoster()!!.bots.first().pictureRevision)
        waitFor("the moved revision") { revision() != first }
    }

    @Test fun `a failed ask keeps the picture known last`() = runBlocking {
        signIn()
        connection.botRoster()
        waitFor("the first revision") { revision() != null }
        val first = revision()

        pictures = null
        connection.botRoster()
        waitFor("the second ask") { asked.size == 2 }
        delay(200)
        assertEquals(first, revision())
    }

    @Test fun `a plugin without the route goes by the revision of the bot's look`() = runBlocking {
        capabilities = """"bot-workstreams""""
        signIn()
        connection.botRoster()
        waitFor("the first revision") { revision() != null }
        val first = revision()

        atlas = """"ui_meta":{"hermes-bots":{"title":"Renamed"}},"ui_meta_revisions":{"hermes-bots":5}"""
        assertEquals("Renamed", connection.botRoster()!!.bots.first().displayLabel)
        waitFor("the moved revision") { revision() != first }
        assertNotEquals(first, revision())
        assertEquals(emptyList<String>(), asked)
    }

    @Test fun `a check left waiting never sends its bots to the dashboard opened next`() = runBlocking {
        capabilities = null
        signIn(readsCapabilities = false)
        connection.botRoster()
        delay(100)

        val next = MockWebServer().apply { dispatcher = server.dispatcher; start() }
        try {
            capabilities = """"bot-picture-revisions""""
            connection.signIn(Credentials(next.url("/").toString().trimEnd('/'), AuthMode.Password("alice", "secret"), "default"))
            connection.refreshPluginCapabilities()
            delay(300)
            assertEquals(emptyList<String>(), asked)
        } finally {
            runCatching { connection.signOut() }
            runCatching { next.shutdown() }
        }
    }

    @Test fun `an answer without revisions is none`() {
        assertNull(BotPictureRevisions.read(Json.parseToJsonElement("""{"detail":"Not Found"}""") as JsonObject))
    }
}
