package app.conduit.android.data

import app.conduit.android.net.AuthMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * A chat picture kept on the gateway: its bytes are read through the
 * signed-in dashboard's file route, as iOS reads a gateway picture
 * (`GatewayMediaDataURLResolver.swift:206-223`).
 */
class ConnectionPictureTest {

    private lateinit var server: MockWebServer
    private lateinit var scope: CoroutineScope
    private lateinit var store: InMemoryCredentialStore
    private lateinit var connection: Connection

    /** The eight bytes of a PNG's signature. */
    private val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    private val pngUrl = "data:image/png;base64,iVBORw0KGgo="

    @Before fun setUp() {
        server = MockWebServer()
        server.start()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        store = InMemoryCredentialStore()
        store.save(Credentials(server.url("/").toString().trimEnd('/'), AuthMode.Token("tok"), profile = "default"))
        connection = Connection(store, OkHttpClient(), scope)
    }

    @After fun tearDown() {
        scope.cancel()
        runCatching { server.shutdown() }
    }

    @Test
    fun `a gateway path's picture is read as the dashboard's data URL`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"dataUrl":"$pngUrl"}"""))

        val bytes = connection.readPicture("/home/me/upload one.png")

        assertArrayEquals(pngBytes, bytes)
        val recorded = server.takeRequest()
        assertEquals("GET", recorded.method)
        assertEquals(
            "/api/fs/read-data-url?path=%2Fhome%2Fme%2Fupload%20one.png",
            recorded.path,
        )
        assertEquals("tok", recorded.getHeader(app.conduit.android.net.DashboardHttp.HEADER_SESSION_TOKEN))
    }

    @Test
    fun `a file the dashboard can't give reads as no picture`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"detail":"no file"}"""))

        assertNull(connection.readPicture("/home/me/gone.png"))
    }

    @Test
    fun `a gateway file is downloaded as the chat's profile, else the signed-in one`() = runBlocking {
        val file = java.io.File.createTempFile("reply", ".pdf").apply { deleteOnExit() }
        val saved = store.load()!!
        store.save(saved.copy(profile = "other"))
        for ((profile, sent) in listOf("mira" to "mira", null to "other", "default" to null)) {
            server.enqueue(MockResponse().setBody("file"))
            assertEquals(true, connection.downloadGatewayFile("/tmp/a.pdf", file, profile = profile))
            assertEquals(sent, server.takeRequest().requestUrl!!.queryParameter("profile"))
        }
    }

    @Test
    fun `a data URL is decoded without asking the dashboard`() = runBlocking {
        assertArrayEquals(pngBytes, connection.readPicture(pngUrl))
        assertEquals(0, server.requestCount)
    }
}
