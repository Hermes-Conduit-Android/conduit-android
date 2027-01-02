package app.conduit.android.ui

import app.conduit.android.data.Connection
import app.conduit.android.data.Credentials
import app.conduit.android.data.InMemoryCredentialStore
import app.conduit.android.data.NeedsYouItem
import app.conduit.android.data.NotifierPluginCapabilities
import app.conduit.android.net.AuthMode
import app.conduit.android.proto.Approval
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Whether the host's waiting list can say an approval ended, as the Chat asks it (`waitingApprovalStands`). */
class ConnectionWaitingApprovalTest {

    private val server = MockWebServer()
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val connection = Connection(InMemoryCredentialStore(), OkHttpClient(), scope, delays = { 10L })
    private val adapter = ConnectionAdapter(connection)
    private val approval = Approval(sessionId = "s1", requestId = "req-1", command = "ls", description = null)

    @After fun tearDown() {
        runCatching { connection.signOut() }
        scope.cancel()
        runCatching { server.shutdown() }
    }

    private val socket = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
            webSocket.send("""{"method":"event","params":{"type":"gateway.ready"}}""")
        }
    }

    @Volatile private var waiting = """{"waiting":[]}"""

    private suspend fun signIn(capabilities: String) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                return when {
                    path == "/api/auth/providers" ->
                        MockResponse().setBody("""{"providers":[{"name":"basic","supports_password":true}]}""")
                    path == "/auth/password-login" -> MockResponse().setHeader("Set-Cookie", "session=1; Path=/").setBody("{}")
                    path == "/api/auth/ws-ticket" -> MockResponse().setBody("""{"ticket":"t"}""")
                    path.startsWith("/api/ws") -> MockResponse().withWebSocketUpgrade(socket)
                    path.startsWith(NeedsYouItem.PATH) -> MockResponse().setBody(waiting)
                    path.startsWith(NotifierPluginCapabilities.PATH) ->
                        MockResponse().setBody("""{"ok":true,"version":"0.343.0","capabilities":[$capabilities]}""")
                    else -> MockResponse().setBody("""{"ok":true}""")
                }
            }
        }
        server.start()
        connection.signIn(Credentials(server.url("/").toString().trimEnd('/'), AuthMode.Password("alice", "secret"), "default"))
        connection.refreshPluginCapabilities()
    }

    @Test fun `capabilities that aren't known yet are not taken for a host without the list`() = runTest {
        val failure = runCatching { adapter.waitingApprovalStands(approval, "default") }.exceptionOrNull()

        assertTrue("it throws, so the watch asks again", failure is IllegalStateException)
    }

    @Test fun `a host that reported no waiting list has none to ask`() = runBlocking {
        signIn(""""conduit-prefs"""")

        assertNull(adapter.waitingApprovalStands(approval, "default"))
    }

    @Test fun `a host that reports the waiting list says whether the chat's approval is on it`() = runBlocking {
        signIn(""""${NotifierPluginCapabilities.CAPABILITY_WAITING_LIST}"""")
        waiting = """{"waiting":[{"id":"w1","kind":"approval","session_ids":["s1"],"at":1700000000.0}]}"""
        assertEquals(true, adapter.waitingApprovalStands(approval, "default"))

        waiting = """{"waiting":[]}"""
        assertEquals(false, adapter.waitingApprovalStands(approval, "default"))
    }
}
