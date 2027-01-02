package app.conduit.android.data

import app.conduit.android.net.AuthMode
import app.conduit.android.net.DashboardHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * The capability report Hermes hears from this app: `POST
 * /api/plugins/conduit_push/present/exchange` with the cards Android draws
 * (iOS `PresentedScreensSync.syncOnce`, `PresentedScreens.swift:697-710`;
 * route `dashboard/api/notifications.py:480`, body read by
 * `present_store.py:205-236`).
 */
class PresentedExchangeTest {

    private lateinit var server: MockWebServer
    private lateinit var scope: CoroutineScope
    private lateinit var store: InMemoryCredentialStore
    private lateinit var connection: Connection

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        store = InMemoryCredentialStore()
        store.save(Credentials(server.url("/").toString().trimEnd('/'), AuthMode.Token("tok")))
        connection = Connection(
            store, OkHttpClient(), scope,
            installationId = "install-1",
            deviceName = "Pixel 8",
            appVersion = "0.1.0",
        )
    }

    @After
    fun tearDown() {
        scope.cancel()
        runCatching { server.shutdown() }
    }

    @Test
    fun `the report names what this app really draws`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ok":true,"prompts":[],"cards":[]}"""))

        connection.reportPresentedCapabilities()

        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/api/plugins/conduit_push/present/exchange", recorded.path)
        assertEquals("tok", recorded.getHeader(DashboardHttp.HEADER_SESSION_TOKEN))
        val body = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        assertEquals("install-1", body["installation_id"]?.jsonPrimitive?.content)
        assertEquals("Pixel 8", body["device"]?.jsonPrimitive?.content)
        assertEquals("0.1.0", body["app_version"]?.jsonPrimitive?.content)
        assertEquals(emptyList<String>(), strings(body["results"]))
        // Only the cards this app draws: no show-cards (no call screen), no
        // maps-navigate,
        // room-*, link-asks, pc-asks, placed-boards, reply-html or pulse-*.
        // text-drafts is left out on purpose: this build advertises only the
        // card shapes it draws.
        assertEquals(
            listOf(
                "chat-cards", "info-cards", "media-cards", "live-cards",
                "board-cards", "diff-cards", "review-cards", "composed-cards",
                "card-code",
                "card-charts", "card-pages",
            ),
            strings(body["features"]),
        )
    }

    @Test
    fun `a non-default profile rides the report`() = runBlocking {
        store.save(
            Credentials(server.url("/").toString().trimEnd('/'), AuthMode.Token("tok"), profile = "work"),
        )
        server.enqueue(MockResponse().setBody("""{"ok":true}"""))

        connection.reportPresentedCapabilities()

        assertEquals(
            "/api/plugins/conduit_push/present/exchange?profile=work",
            server.takeRequest().path,
        )
    }

    @Test
    fun `what the host answers is not kept`() = runBlocking {
        // Prompts and cards come back; this app shows neither from here.
        server.enqueue(
            MockResponse().setBody(
                """{"ok":true,"prompts":[{"id":"p1","title":"Send it?"}],"cards":[{"id":"c1","title":"Hi"}]}""",
            ),
        )

        connection.reportPresentedCapabilities()

        assertEquals(1, server.requestCount)
    }

    @Test
    fun `a host without the plugin is silently ignored`() = runBlocking {
        // A host with no relay pairing answers 409 (notifications.py:466-468);
        // an older plugin 404; a host in trouble 500.
        for (status in listOf(404, 409, 500)) {
            server.enqueue(MockResponse().setResponseCode(status).setBody("""{"detail":"no"}"""))
            connection.reportPresentedCapabilities()
        }
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `a failed reach is silently ignored`() = runBlocking {
        server.shutdown()

        // Returns instead of throwing: the next exchange carries on.
        connection.reportPresentedCapabilities()
    }

    @Test
    fun `a build with no installation id says nothing`() = runBlocking {
        val anonymous = Connection(store, OkHttpClient(), scope)

        anonymous.reportPresentedCapabilities()

        assertEquals(0, server.requestCount)
    }

    private fun strings(element: JsonElement?): List<String> =
        element?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
}
