package app.conduit.android.data

import app.conduit.android.net.AuthMode
import app.conduit.android.net.DashboardHttp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The `GET`/`PUT /api/config` write path, after iOS AppState+ProfileConfig.swift. */
class ProfileConfigApiTest {

    private lateinit var server: MockWebServer
    private val client = OkHttpClient()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
        runCatching {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    private fun api(): ProfileConfigApi =
        ProfileConfigApi(DashboardHttp(server.url("/").toString().trimEnd('/'), AuthMode.Token("tok"), client))

    private fun json(body: String): JsonObject = Json.parseToJsonElement(body) as JsonObject

    @Test
    fun `a whole number is written without a decimal point`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"agent":{"max_turns":5}}"""))
        server.enqueue(MockResponse().setBody("{}"))

        api().save("default", "agent.max_turns", ProfileSettingValue.Number(300.0))

        server.takeRequest()
        val sent = server.takeRequest().body.readUtf8()
        assertTrue(sent, sent.contains(""""max_turns":300}"""))
    }

    @Test
    fun `a config that did not come back as JSON is never written over`() = runBlocking {
        server.enqueue(MockResponse().setBody("<html>sign in</html>"))
        server.enqueue(MockResponse().setBody("{}"))

        val result = runCatching { api().save("default", "approvals.mode", ProfileSettingValue.Text("off")) }

        assertTrue(result.exceptionOrNull() is java.io.IOException)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `save reads a fresh config and puts one key with the profile`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"model":"m","memory":{"provider":"old","user_profile_enabled":true}}""",
            ),
        )
        server.enqueue(MockResponse().setBody("{}"))

        val ok = api().save("work", "memory.provider", ProfileSettingValue.Text("new"))

        assertTrue(ok)
        val get = server.takeRequest()
        assertEquals("GET", get.method)
        assertEquals("/api/config?profile=work", get.path)
        assertEquals("tok", get.getHeader(DashboardHttp.HEADER_SESSION_TOKEN))

        val put = server.takeRequest()
        assertEquals("PUT", put.method)
        assertEquals("/api/config?profile=work", put.path)
        val body = json(put.body.readUtf8())
        assertEquals("work", (body["profile"] as JsonPrimitive).content)
        val config = body["config"] as JsonObject
        val memory = config["memory"] as JsonObject
        assertEquals("new", (memory["provider"] as JsonPrimitive).content)
        assertTrue((memory["user_profile_enabled"] as JsonPrimitive).boolean)
        assertEquals("m", (config["model"] as JsonPrimitive).content)
    }

    @Test
    fun `the default profile sends no query but keeps the profile in the body`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"approvals":{"mode":"smart"}}"""))
        server.enqueue(MockResponse().setBody("{}"))

        api().save("default", "approvals.mode", ProfileSettingValue.Text("off"))

        val get = server.takeRequest()
        assertEquals("/api/config", get.path)
        val put = server.takeRequest()
        assertEquals("/api/config", put.path)
        val body = json(put.body.readUtf8())
        assertEquals("default", (body["profile"] as JsonPrimitive).content)
        assertEquals(
            "off",
            (((body["config"] as JsonObject)["approvals"] as JsonObject)["mode"] as JsonPrimitive).content,
        )
    }

    @Test
    fun `the default profile's memory provider goes through the plugin providers route`() = runBlocking {
        server.enqueue(MockResponse().setBody("{}"))

        val ok = api().save("default", "memory.provider", ProfileSettingValue.Text("zep"))

        assertTrue(ok)
        val put = server.takeRequest()
        assertEquals("PUT", put.method)
        assertEquals("/api/dashboard/plugin-providers", put.path)
        assertEquals("""{"memory_provider":"zep"}""", put.body.readUtf8())
    }

    @Test
    fun `the default profile's context engine goes through the plugin providers route`() = runBlocking {
        server.enqueue(MockResponse().setBody("{}"))

        api().save("default", "context.engine", ProfileSettingValue.Text("compressor"))

        val put = server.takeRequest()
        assertEquals("/api/dashboard/plugin-providers", put.path)
        assertEquals("""{"context_engine":"compressor"}""", put.body.readUtf8())
    }

    @Test
    fun `a named profile writes its memory provider as a config key`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"memory":{"provider":"old"}}"""))
        server.enqueue(MockResponse().setBody("{}"))

        api().save("work", "memory.provider", ProfileSettingValue.Text("zep"))

        assertEquals("/api/config?profile=work", server.takeRequest().path)
        val put = server.takeRequest()
        assertEquals("/api/config?profile=work", put.path)
        val body = json(put.body.readUtf8())
        assertEquals(
            "zep",
            (((body["config"] as JsonObject)["memory"] as JsonObject)["provider"] as JsonPrimitive).content,
        )
    }

    @Test
    fun `an invalid thinking choice is refused without a request`() = runBlocking {
        val ok = api().save(
            "work",
            ProfileSettings.REASONING_DISPLAY_KEY,
            ProfileSettingValue.Text("sometimes"),
        )

        assertFalse(ok)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `thinking is written into the display block`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"display":{"show_reasoning":true}}"""))
        server.enqueue(MockResponse().setBody("{}"))

        api().save(
            "work",
            ProfileSettings.REASONING_DISPLAY_KEY,
            ProfileSettingValue.Text(ProfileSettings.REASONING_OFF),
        )

        server.takeRequest()
        val body = json(server.takeRequest().body.readUtf8())
        val display = (body["config"] as JsonObject)["display"] as JsonObject
        assertEquals(false, (display["show_reasoning"] as JsonPrimitive).boolean)
        assertEquals(false, (display["conduit_thinking_on_request"] as JsonPrimitive).boolean)
    }

    @Test
    fun `concurrent writes are serialized and none is lost`() = runBlocking {
        var config = JsonObject(
            mapOf("alpha" to JsonPrimitive(1), "beta" to JsonPrimitive(1)),
        )
        val lock = Any()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = synchronized(lock) {
                when (request.method) {
                    "GET" -> MockResponse().setBody(config.toString())
                    "PUT" -> {
                        val body = json(request.body.readUtf8())
                        config = body["config"] as JsonObject
                        MockResponse().setBody("{}")
                    }
                    else -> MockResponse().setResponseCode(405)
                }
            }
        }

        val api = api()
        val results = listOf("alpha" to 2.0, "beta" to 3.0).map { (key, value) ->
            async(Dispatchers.IO) { api.save("work", key, ProfileSettingValue.Number(value)) }
        }.awaitAll()

        assertTrue(results.all { it })
        assertEquals(2.0, (config["alpha"] as JsonPrimitive).double, 0.0)
        assertEquals(3.0, (config["beta"] as JsonPrimitive).double, 0.0)
    }

    @Test
    fun `readValues reads the config once and leaves unset keys out`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"memory":{"provider":"zep","memory_enabled":false},"display":{"show_reasoning":false,"conduit_thinking_on_request":false}}""",
            ),
        )

        val values = api().readValues(
            "work",
            listOf(
                "memory.provider",
                "memory.memory_enabled",
                "memory.missing",
                ProfileSettings.REASONING_DISPLAY_KEY,
            ),
        )

        assertEquals(1, server.requestCount)
        assertEquals("/api/config?profile=work", server.takeRequest().path)
        assertEquals(mapOf(
            "memory.provider" to ProfileSettingValue.Text("zep"),
            "memory.memory_enabled" to ProfileSettingValue.Bool(false),
            ProfileSettings.REASONING_DISPLAY_KEY to ProfileSettingValue.Text(ProfileSettings.REASONING_OFF),
        ), values)
    }

    @Test
    fun `schema is read from its own route with the profile`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"fields":{"sessions.auto_archive":{"type":"boolean"}}}""",
            ),
        )

        val schema = api().schema("work")

        assertEquals("/api/config/schema?profile=work", server.takeRequest().path)
        assertEquals("boolean", schema["sessions.auto_archive"]?.type)
    }

    @Test
    fun `options come from the config and the plugin hub`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"agent":{"personalities":{"noir":{}}}}"""))
        server.enqueue(
            MockResponse().setBody(
                """{"providers":{"memory_options":[{"name":"zep","status":"ready"}],"context_options":[{"name":"smart"}]}}""",
            ),
        )

        val options = api().options("work")

        assertEquals("/api/config?profile=work", server.takeRequest().path)
        assertEquals("/api/dashboard/plugins/hub?profile=work", server.takeRequest().path)
        assertEquals(listOf("noir"), options.personalities)
        assertEquals(listOf("zep"), options.memoryProviders)
        assertEquals(listOf("compressor", "smart"), options.contextEngines)
    }
}
