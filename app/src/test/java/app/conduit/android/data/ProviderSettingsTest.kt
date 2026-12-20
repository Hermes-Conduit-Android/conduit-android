package app.conduit.android.data

import app.conduit.android.net.AuthMode
import app.conduit.android.net.DashboardHttp
import app.conduit.android.net.DashboardHttpException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/** Settings > Models & providers wire/data layer, after iOS ProviderSettings.swift. */
class ProviderSettingsTest {

    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
    }

    private val httpClient = OkHttpClient()

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
        runCatching {
            httpClient.dispatcher.executorService.shutdown()
            httpClient.connectionPool.evictAll()
        }
    }

    private fun api(): ProviderSettingsApi {
        val http = DashboardHttp(server.url("/").toString().trimEnd('/'), AuthMode.Token("tok"), httpClient)
        return ProviderSettingsApi(http, ProfileConfigApi(http))
    }

    // ---- pure helpers ----

    @Test
    fun `key order reads wire values and rejects blank or dotted provider keys`() {
        assertEquals(KeyOrder.FILL_FIRST, KeyOrder.fromWire("fill_first"))
        assertEquals(KeyOrder.ROUND_ROBIN, KeyOrder.fromWire(" ROUND_ROBIN "))
        assertEquals(KeyOrder.LEAST_USED, KeyOrder.fromWire("least_used"))
        assertNull(KeyOrder.fromWire("nope"))
        assertNull(KeyOrder.fromWire(null))
        assertEquals("Random", KeyOrder.RANDOM.title)
        assertEquals("credential_pool_strategies.anthropic", KeyOrder.settingKey("anthropic"))
        assertNull(KeyOrder.settingKey(""))
        assertNull(KeyOrder.settingKey("  "))
        assertNull(KeyOrder.settingKey(" anthropic"))
        assertNull(KeyOrder.settingKey("anthropic "))
        assertNull(KeyOrder.settingKey("custom.foo"))
    }

    @Test
    fun `a provider check blocks save only when it failed against a reachable server`() {
        assertTrue(ProviderCheck(ok = false, reachable = true, message = "Bad key").blocksSave)
        assertFalse(ProviderCheck(ok = true, reachable = true, message = "").blocksSave)
        assertFalse(ProviderCheck(ok = false, reachable = false, message = "Offline").blocksSave)
        assertFalse(ProviderCheck(ok = true, reachable = false, message = "").blocksSave)
    }

    @Test
    fun `an endpoint check blocks save only when it failed against a reachable server`() {
        assertTrue(EndpointCheck(ok = false, reachable = true, message = "Bad key", models = emptyList()).blocksSave)
        assertFalse(EndpointCheck(ok = true, reachable = true, message = "", models = emptyList()).blocksSave)
        assertFalse(EndpointCheck(ok = false, reachable = false, message = "Offline", models = emptyList()).blocksSave)
        assertFalse(EndpointCheck(ok = true, reachable = false, message = "", models = emptyList()).blocksSave)
    }

    @Test
    fun `custom endpoint ids slugify and avoid taken ids including prefixed ones`() {
        assertEquals("my-server-v2", CustomEndpointDraft.endpointID("My Server!! v2", emptyList()))
        assertEquals("endpoint", CustomEndpointDraft.endpointID("   ", emptyList()))
        assertEquals(
            "my-server-3",
            CustomEndpointDraft.endpointID("My Server", listOf("CUSTOM:MY-SERVER", "endpoint:my-server-2")),
        )
        assertEquals(
            "endpoint-2",
            CustomEndpointDraft.endpointID("!!!", listOf("endpoint:endpoint")),
        )
    }

    @Test
    fun `kept address drops path query fragment userinfo and default ports`() {
        assertEquals(
            "https://example.com:8443",
            keptAddress("https://user:pass@example.com:8443/v1/chat?key=secret#frag"),
        )
        assertEquals("http://example.com", keptAddress("http://example.com/some/path?token=x"))
        assertEquals("https://example.com", keptAddress("https://example.com:443/path"))
        assertEquals("http://example.com", keptAddress("http://example.com:80/path"))
        assertEquals("http://[::1]:11434", keptAddress("http://[::1]:11434/v1"))
        assertEquals(
            "https://api.example.com:8443",
            keptAddress("https://user:pass@api.example.com:8443/v1/chat?api_key=secret#frag"),
        )
        assertEquals("host:8000/v1", keptAddress("user:pass@host:8000/v1?api_key=secret"))
        assertEquals("http://host:8000", keptAddress("http://host:8000/"))
        assertEquals("not a url", keptAddress("  not a url  "))
    }

    @Test
    fun `draft and sign-in toString redact secrets`() {
        val draft = CustomEndpointDraft(
            name = "Local",
            baseURL = "https://user:pass@api.example.com:8443/v1",
            apiKey = "sk-secret",
        )
        val draftText = draft.toString()
        assertFalse("sk-secret" in draftText)
        assertTrue("apiKey=***" in draftText)
        assertTrue("https://api.example.com:8443" in draftText)
        val blankKeyDraft = CustomEndpointDraft(name = "Local", baseURL = "http://localhost", apiKey = "")
        val blankText = blankKeyDraft.toString()
        assertTrue("apiKey=" in blankText)
        assertFalse("apiKey=***" in blankText)

        val signIn = ProviderSignIn(
            sessionId = "sess-secret",
            userCode = "CODE-SECRET",
            verificationUrl = "https://example.test/device",
            pollIntervalMs = 5000L,
        )
        val signInText = signIn.toString()
        assertFalse("sess-secret" in signInText)
        assertFalse("CODE-SECRET" in signInText)
        assertTrue("sessionId=***" in signInText)
        assertTrue("userCode=***" in signInText)
        assertTrue("verificationUrl=https://example.test/device" in signInText)
        assertTrue("pollIntervalMs=5000" in signInText)
    }

    @Test
    fun `env parsing sorts variables and drops malformed rows`() {
        val rows = parseEnv(
            obj(
                """{
                  "ZED_API_KEY":{"category":"provider","is_set":true,"is_password":true,"provider":"zed","provider_label":"Zed","provider_primary":true,"url":"https://zed.example","description":"Zed key"},
                  "ALPHA_BASE_URL":{"category":"provider","is_set":false,"is_password":false,"provider":"alpha","provider_label":null,"provider_primary":false,"url":null,"description":"Base","provider_profiles":[{"provider":"alpha","provider_label":"Alpha","url":"https://alpha.example","primary":true},{"provider_label":"broken"},{"provider":"beta","primary":false}]},
                  "NOT_OBJECT":"nope",
                  "MALFORMED":[1,2]
                }""",
            ),
        )
        assertEquals(listOf("ALPHA_BASE_URL", "ZED_API_KEY"), rows.map { it.variable })
        val alpha = rows[0]
        assertFalse(alpha.isSet)
        assertEquals("Base", alpha.description)
        assertNull(alpha.providerLabel)
        assertEquals(2, alpha.providerProfiles.size)
        assertEquals("alpha", alpha.providerProfiles[0].provider)
        assertEquals("https://alpha.example", alpha.providerProfiles[0].url)
        assertTrue(alpha.providerProfiles[0].primary)
        assertEquals("beta", alpha.providerProfiles[1].provider)
        assertNull(alpha.providerProfiles[1].providerLabel)
        assertFalse(alpha.providerProfiles[1].primary)
        val zed = rows[1]
        assertTrue(zed.isSet && zed.isPassword && zed.providerPrimary)
        assertEquals("provider", zed.category)
        assertEquals("Zed", zed.providerLabel)
        assertEquals("https://zed.example", zed.url)
        assertEquals("Zed key", zed.description)
    }

    @Test
    fun `oauth provider parsing drops rows without id`() {
        val rows = parseOAuthProviders(
            obj(
                """{"providers":[
                  {"id":"anthropic","name":"Anthropic","flow":"device_code","status":{"logged_in":true},"cli_command":null},
                  {"id":"openai","name":"OpenAI","flow":"external","status":{"logged_in":false},"cli_command":"openai login","docs_url":"https://docs.test","disconnectable":true},
                  {"name":"No id","flow":"external"},
                  {"id":"","name":"Blank id"},
                  "junk"
                ]}""",
            ),
        )
        assertEquals(listOf("anthropic", "openai"), rows.map { it.id })
        assertTrue(rows[0].loggedIn)
        assertEquals("device_code", rows[0].flow)
        assertNull(rows[0].cliCommand)
        assertNull(rows[0].docsUrl)
        assertFalse(rows[0].disconnectable)
        assertFalse(rows[1].loggedIn)
        assertEquals("external", rows[1].flow)
        assertEquals("openai login", rows[1].cliCommand)
        assertEquals("https://docs.test", rows[1].docsUrl)
        assertTrue(rows[1].disconnectable)
    }

    @Test
    fun `custom endpoint parsing drops rows without id and malformed models`() {
        val rows = parseCustomEndpoints(
            obj(
                """{"endpoints":[
                  {"id":"local","name":"Local","base_url":"http://localhost:11434/v1","model":"llama3","models":["llama3","qwen",{"bad":1}],"api_mode":"chat_completions","has_api_key":true,"is_current":true},
                  {"name":"No id"},
                  {"id":"bare"}
                ]}""",
            ),
        )
        assertEquals(listOf("local", "bare"), rows.map { it.id })
        val local = rows[0]
        assertEquals("Local", local.name)
        assertEquals("http://localhost:11434/v1", local.baseURL)
        assertEquals("llama3", local.model)
        assertEquals(listOf("llama3", "qwen"), local.models)
        assertEquals("chat_completions", local.apiMode)
        assertTrue(local.hasAPIKey)
        assertTrue(local.isCurrent)
        val bare = rows[1]
        assertEquals("", bare.name)
        assertEquals("", bare.baseURL)
        assertNull(bare.model)
        assertTrue(bare.models.isEmpty())
        assertEquals("", bare.apiMode)
        assertFalse(bare.hasAPIKey)
        assertFalse(bare.isCurrent)
    }

    @Test
    fun `pool parsing reads provider entries and drops malformed rows`() {
        val pools = parsePool(
            obj(
                """{"providers":[
                  {"provider":"anthropic","entries":[
                    {"id":"row-1","index":1,"label":"Conduit (all profiles)","source":"config","auth_type":"api_key"},
                    {"id":"bad-index","label":"x"},
                    {"id":"row-2","index":2,"label":"Conduit (this profile)","source":"config","auth_type":"oauth"}
                  ]},
                  {"entries":[]},
                  "junk"
                ]}""",
            ),
        )
        assertEquals(listOf("anthropic"), pools.map { it.provider })
        val rows = pools.single().rows
        assertEquals(listOf("row-1", "row-2"), rows.map { it.id })
        assertEquals(listOf(1, 2), rows.map { it.index })
        assertEquals("Conduit (all profiles)", rows[0].label)
        assertEquals("config", rows[0].source)
        assertEquals("api_key", rows[0].authType)
        assertEquals("Conduit (this profile)", rows[1].label)
        assertEquals("oauth", rows[1].authType)
    }

    // ---- routes ----

    @Test
    fun `env reads the profile query only for non-default profiles`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"OPENAI_API_KEY":{"category":"provider","is_set":true}}"""))
        server.enqueue(MockResponse().setBody("""{"OPENAI_API_KEY":{"category":"provider","is_set":false}}"""))
        val api = api()
        assertTrue(api.env("default").single().isSet)
        assertEquals("/api/env", server.takeRequest().path)
        assertFalse(api.env("work").single().isSet)
        assertEquals("/api/env?profile=work", server.takeRequest().path)
    }

    @Test
    fun `optional routes treat 404 405 and 410 as empty`() = runBlocking {
        val api = api()
        for (status in listOf(404, 405, 410)) {
            server.enqueue(MockResponse().setResponseCode(status).setBody("nope"))
            assertTrue(api.oauthProviders().isEmpty())
            val req = server.takeRequest()
            assertEquals("GET", req.method)
            assertEquals("/api/providers/oauth?profile=default", req.path)
        }
        for (status in listOf(404, 405, 410)) {
            server.enqueue(MockResponse().setResponseCode(status).setBody("nope"))
            assertTrue(api.customEndpoints("work").isEmpty())
            assertEquals("/api/providers/custom-endpoints?profile=work", server.takeRequest().path)
        }
        for (status in listOf(404, 405, 410)) {
            server.enqueue(MockResponse().setResponseCode(status).setBody("nope"))
            assertTrue(api.pool("work").isEmpty())
            assertEquals("/api/credentials/pool?profile=work", server.takeRequest().path)
        }
    }

    @Test
    fun `optional routes rethrow server errors`() = runBlocking {
        val api = api()
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
        val oauthError = try {
            api.oauthProviders()
            null
        } catch (e: DashboardHttpException) {
            e
        }
        assertEquals(500, oauthError?.status)
        server.takeRequest()

        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
        val customError = try {
            api.customEndpoints("work")
            null
        } catch (e: DashboardHttpException) {
            e
        }
        assertEquals(500, customError?.status)
        server.takeRequest()

        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
        val poolError = try {
            api.pool("work")
            null
        } catch (e: DashboardHttpException) {
            e
        }
        assertEquals(500, poolError?.status)
    }

    @Test
    fun `check key posts variable and value and defaults missing fields`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ok":false,"reachable":true,"message":"Bad key"}"""))
        val check = api().checkKey("ANTHROPIC_API_KEY", "sk-test")
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/api/providers/validate", req.path)
        val body = obj(req.body.readUtf8())
        assertEquals("ANTHROPIC_API_KEY", body["key"]!!.jsonPrimitive.content)
        assertEquals("sk-test", body["value"]!!.jsonPrimitive.content)
        assertFalse(check.ok)
        assertTrue(check.reachable)
        assertEquals("Bad key", check.message)
        assertTrue(check.blocksSave)

        server.enqueue(MockResponse().setBody("""{"ok":true,"reachable":true}"""))
        val ok = api().checkKey("KEY", "v")
        assertTrue(ok.ok)
        assertEquals("", ok.message)
        assertFalse(ok.blocksSave)

        server.enqueue(MockResponse().setBody("{}"))
        val empty = api().checkKey("KEY", "v")
        assertFalse(empty.ok)
        assertFalse(empty.reachable)
        assertFalse(empty.blocksSave)
    }

    @Test
    fun `add pool key uses explicit default for shared and profile query for own`() = runBlocking {
        server.enqueue(MockResponse().setBody("{}"))
        server.enqueue(MockResponse().setBody("{}"))
        server.enqueue(MockResponse().setBody("{}"))
        val api = api()

        api.addPoolKey("work", "anthropic", "sk-shared", "Conduit (all profiles)", shared = true)
        val shared = server.takeRequest()
        assertEquals("POST", shared.method)
        assertEquals("/api/credentials/pool?profile=default", shared.path)
        val sharedBody = obj(shared.body.readUtf8())
        assertEquals("anthropic", sharedBody["provider"]!!.jsonPrimitive.content)
        assertEquals("sk-shared", sharedBody["api_key"]!!.jsonPrimitive.content)
        assertEquals("Conduit (all profiles)", sharedBody["label"]!!.jsonPrimitive.content)

        api.addPoolKey("work", "anthropic", "sk-own", "Conduit (this profile)", shared = false)
        val own = server.takeRequest()
        assertEquals("/api/credentials/pool?profile=work", own.path)
        val ownBody = obj(own.body.readUtf8())
        assertEquals("sk-own", ownBody["api_key"]!!.jsonPrimitive.content)
        assertEquals("Conduit (this profile)", ownBody["label"]!!.jsonPrimitive.content)

        api.addPoolKey("default", "anthropic", "sk-main", "Conduit (this profile)", shared = false)
        assertEquals("/api/credentials/pool?profile=default", server.takeRequest().path)
    }

    @Test
    fun `delete pool row uses explicit profile and plain provider segment`() = runBlocking {
        server.enqueue(MockResponse().setBody("{}"))
        api().deletePoolRow("work", "my provider", 2, shared = false)
        val req = server.takeRequest()
        assertEquals("DELETE", req.method)
        // DashboardUrl.endpoint percent-encodes the path segment itself.
        assertEquals(
            "/api/credentials/pool/my%20provider/2?profile=work",
            req.path,
        )
    }

    @Test
    fun `delete pool row and remove endpoint reject unsafe path segments without a request`() = runBlocking {
        val api = api()
        for (bad in listOf("my/provider", "..", ".", "..\\..\\env", "a\\b", "", "a\u0000b")) {
            val poolError = try {
                api.deletePoolRow("work", bad, 1, shared = false)
                null
            } catch (e: IOException) {
                e
            }
            assertTrue("deletePoolRow accepted \"$bad\"", poolError != null)
            val endpointError = try {
                api.removeEndpoint("work", bad)
                null
            } catch (e: IOException) {
                e
            }
            assertTrue("removeEndpoint accepted \"$bad\"", endpointError != null)
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `delete pool rows rereads the pool and deletes matching ids by descending index`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"providers":[
                  {"provider":"anthropic","entries":[
                    {"id":"a","index":1,"label":"L","source":"s","auth_type":"api_key"},
                    {"id":"b","index":2,"label":"L","source":"s","auth_type":"api_key"},
                    {"id":"c","index":3,"label":"L","source":"s","auth_type":"api_key"},
                    {"id":"other","index":4,"label":"L","source":"s","auth_type":"api_key"}
                  ]},
                  {"provider":"openai","entries":[
                    {"id":"c","index":1,"label":"L","source":"s","auth_type":"api_key"}
                  ]}
                ]}""",
            ),
        )
        repeat(3) { server.enqueue(MockResponse().setBody("{}")) }
        val failed = api().deletePoolRows("default", "anthropic", listOf("a", "c", "missing"), shared = true)
        assertTrue(failed.isEmpty())

        val read = server.takeRequest()
        assertEquals("GET", read.method)
        assertEquals("/api/credentials/pool?profile=default", read.path)
        val firstDelete = server.takeRequest()
        assertEquals("DELETE", firstDelete.method)
        assertEquals("/api/credentials/pool/anthropic/3?profile=default", firstDelete.path)
        val secondDelete = server.takeRequest()
        assertEquals("DELETE", secondDelete.method)
        assertEquals("/api/credentials/pool/anthropic/1?profile=default", secondDelete.path)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `delete pool rows reports only rows whose delete failed`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"providers":[{"provider":"anthropic","entries":[
                  {"id":"a","index":1,"label":"L","source":"s","auth_type":"api_key"},
                  {"id":"b","index":2,"label":"L","source":"s","auth_type":"api_key"}
                ]}]}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
        server.enqueue(MockResponse().setBody("{}"))
        val failed = api().deletePoolRows("work", "anthropic", listOf("a", "b"), shared = false)
        assertEquals(listOf("b"), failed)
        assertEquals("/api/credentials/pool?profile=work", server.takeRequest().path)
        assertEquals("/api/credentials/pool/anthropic/2?profile=work", server.takeRequest().path)
        assertEquals("/api/credentials/pool/anthropic/1?profile=work", server.takeRequest().path)
    }

    @Test
    fun `delete pool rows treats a not-found delete as already removed and reports 500`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"providers":[{"provider":"anthropic","entries":[
                  {"id":"a","index":1,"label":"L","source":"s","auth_type":"api_key"},
                  {"id":"b","index":2,"label":"L","source":"s","auth_type":"api_key"}
                ]}]}""",
            ),
        )
        server.enqueue(MockResponse().setResponseCode(404).setBody("nope"))
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
        val failed = api().deletePoolRows("work", "anthropic", listOf("a", "b"), shared = false)
        assertEquals(listOf("a"), failed)
        assertEquals("/api/credentials/pool?profile=work", server.takeRequest().path)
        assertEquals("/api/credentials/pool/anthropic/2?profile=work", server.takeRequest().path)
        assertEquals("/api/credentials/pool/anthropic/1?profile=work", server.takeRequest().path)
    }

    @Test
    fun `delete pool rows rejects unsafe provider before rereading the pool`() = runBlocking {
        val error = try {
            api().deletePoolRows("work", "bad/provider", listOf("a"), shared = false)
            null
        } catch (e: IOException) {
            e
        }
        assertTrue(error != null)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `shared deletes from a non-default profile target the default profile`() = runBlocking {
        server.enqueue(MockResponse().setBody("{}"))
        server.enqueue(
            MockResponse().setBody(
                """{"providers":[{"provider":"anthropic","entries":[
                  {"id":"a","index":2,"label":"L","source":"s","auth_type":"api_key"}
                ]}]}""",
            ),
        )
        server.enqueue(MockResponse().setBody("{}"))
        val api = api()

        api.deletePoolRow(profile = "work", provider = "anthropic", index = 2, shared = true)
        val direct = server.takeRequest()
        assertEquals("DELETE", direct.method)
        assertEquals("/api/credentials/pool/anthropic/2?profile=default", direct.path)

        val failed = api.deletePoolRows(profile = "work", provider = "anthropic", ids = listOf("a"), shared = true)
        assertTrue(failed.isEmpty())
        val read = server.takeRequest()
        assertEquals("GET", read.method)
        assertEquals("/api/credentials/pool?profile=default", read.path)
        val delete = server.takeRequest()
        assertEquals("DELETE", delete.method)
        assertEquals("/api/credentials/pool/anthropic/2?profile=default", delete.path)
    }

    @Test
    fun `non-shared deletes from a non-default profile target that profile`() = runBlocking {
        server.enqueue(MockResponse().setBody("{}"))
        server.enqueue(
            MockResponse().setBody(
                """{"providers":[{"provider":"anthropic","entries":[
                  {"id":"a","index":2,"label":"L","source":"s","auth_type":"api_key"}
                ]}]}""",
            ),
        )
        server.enqueue(MockResponse().setBody("{}"))
        val api = api()

        api.deletePoolRow(profile = "work", provider = "anthropic", index = 2, shared = false)
        val direct = server.takeRequest()
        assertEquals("DELETE", direct.method)
        assertEquals("/api/credentials/pool/anthropic/2?profile=work", direct.path)

        val failed = api.deletePoolRows(profile = "work", provider = "anthropic", ids = listOf("a"), shared = false)
        assertTrue(failed.isEmpty())
        val read = server.takeRequest()
        assertEquals("GET", read.method)
        assertEquals("/api/credentials/pool?profile=work", read.path)
        val delete = server.takeRequest()
        assertEquals("DELETE", delete.method)
        assertEquals("/api/credentials/pool/anthropic/2?profile=work", delete.path)
    }

    @Test
    fun `save env setting puts key value profile and provider setup`() = runBlocking {
        server.enqueue(MockResponse().setBody("{}"))
        api().saveEnvSetting("work", "OPENAI_BASE_URL", "https://proxy.test/v1")
        val req = server.takeRequest()
        assertEquals("PUT", req.method)
        assertEquals("/api/env?profile=work", req.path)
        val body = obj(req.body.readUtf8())
        assertEquals("OPENAI_BASE_URL", body["key"]!!.jsonPrimitive.content)
        assertEquals("https://proxy.test/v1", body["value"]!!.jsonPrimitive.content)
        assertEquals("work", body["profile"]!!.jsonPrimitive.content)
        assertEquals("true", body["provider_setup"]!!.jsonPrimitive.content)
    }

    @Test
    fun `remove env variables continues after not-found and returns real failures`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(404).setBody("nope"))
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
        server.enqueue(MockResponse().setResponseCode(405).setBody("nope"))
        server.enqueue(MockResponse().setResponseCode(410).setBody("nope"))
        server.enqueue(MockResponse().setBody("{}"))
        val keys = listOf("A", "B", "C", "D", "E")
        val failed = api().removeEnvVariables("work", keys)
        assertEquals(listOf("B"), failed)
        repeat(5) { i ->
            val req = server.takeRequest()
            assertEquals("DELETE", req.method)
            assertEquals("/api/env?profile=work", req.path)
            val body = obj(req.body.readUtf8())
            assertEquals(keys[i], body["key"]!!.jsonPrimitive.content)
            assertEquals("work", body["profile"]!!.jsonPrimitive.content)
        }
    }

    @Test
    fun `start sign-in parses poll interval with min one second default five and missing fields`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"session_id":"s1","user_code":"CODE-1","verification_url":"https://example.test/device","poll_interval":0}"""))
        server.enqueue(MockResponse().setBody("""{"session_id":"s2","user_code":"CODE-2"}"""))
        server.enqueue(MockResponse().setBody("""{"session_id":"s3","user_code":"CODE-3","poll_interval":12}"""))
        server.enqueue(MockResponse().setBody("""{"session_id":"s4"}"""))
        server.enqueue(MockResponse().setBody("""{"session_id":"s5","user_code":"CODE-5","poll_interval":"NaN"}"""))
        server.enqueue(MockResponse().setBody("""{"session_id":"s6","user_code":"CODE-6","poll_interval":"Infinity"}"""))
        server.enqueue(MockResponse().setBody("""{"session_id":"s7","user_code":"CODE-7","poll_interval":-3}"""))
        server.enqueue(MockResponse().setBody("""{"session_id":"s8","user_code":"CODE-8","poll_interval":600}"""))
        val api = api()

        val first = api.startSignIn("anthropic")!!
        assertEquals("s1", first.sessionId)
        assertEquals("CODE-1", first.userCode)
        assertEquals("https://example.test/device", first.verificationUrl)
        assertEquals(1000L, first.pollIntervalMs)
        val req1 = server.takeRequest()
        assertEquals("POST", req1.method)
        assertEquals("/api/providers/oauth/anthropic/start?profile=default", req1.path)
        assertEquals("{}", req1.body.readUtf8())

        val second = api.startSignIn("anthropic")!!
        assertNull(second.verificationUrl)
        assertEquals(5000L, second.pollIntervalMs)

        val third = api.startSignIn("anthropic")!!
        assertEquals(12000L, third.pollIntervalMs)

        assertNull(api.startSignIn("anthropic"))

        assertEquals(5000L, api.startSignIn("anthropic")!!.pollIntervalMs)
        assertEquals(5000L, api.startSignIn("anthropic")!!.pollIntervalMs)
        assertEquals(1000L, api.startSignIn("anthropic")!!.pollIntervalMs)
        assertEquals(300000L, api.startSignIn("anthropic")!!.pollIntervalMs)
    }

    @Test
    fun `poll sign-in maps statuses and unknown status fails with error message`() = runBlocking {
        val cases = listOf(
            "pending" to SignInOutcome.PENDING,
            "approved" to SignInOutcome.APPROVED,
            "denied" to SignInOutcome.DENIED,
            "expired" to SignInOutcome.EXPIRED,
            "cancelled" to SignInOutcome.CANCELLED,
        )
        val api = api()
        for ((wire, expected) in cases) {
            server.enqueue(MockResponse().setBody("""{"status":"$wire"}"""))
            val poll = api.pollSignIn("anthropic", "sess-1")
            assertEquals(expected, poll.outcome)
            assertNull(poll.errorMessage)
            val req = server.takeRequest()
            assertEquals("GET", req.method)
            assertEquals("/api/providers/oauth/anthropic/poll/sess-1?profile=default&wait=20", req.path)
        }
        server.enqueue(MockResponse().setBody("""{"status":"surprise","error_message":"Server exploded"}"""))
        val failed = api.pollSignIn("anthropic", "sess-1")
        assertEquals(SignInOutcome.FAILED, failed.outcome)
        assertEquals("Server exploded", failed.errorMessage)
    }

    @Test
    fun `cancel sign-in is best effort and swallows failures`() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(500).setBody("boom"))
        server.enqueue(MockResponse().setBody("{}"))
        val api = api()
        api.cancelSignIn("sess-1")
        api.cancelSignIn("sess-1")
        repeat(2) {
            val req = server.takeRequest()
            assertEquals("DELETE", req.method)
            assertEquals("/api/providers/oauth/sessions/sess-1?profile=default", req.path)
        }
    }

    @Test
    fun `sign out oauth deletes provider for the default profile`() = runBlocking {
        server.enqueue(MockResponse().setBody("{}"))
        api().signOutOAuth("anthropic")
        val req = server.takeRequest()
        assertEquals("DELETE", req.method)
        assertEquals("/api/providers/oauth/anthropic?profile=default", req.path)
    }

    @Test
    fun `validate endpoint sends discover models and key only when set`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ok":true,"reachable":true,"message":"answered","models":["m1","m2",{"bad":1}]}"""))
        server.enqueue(MockResponse().setBody("""{"ok":false,"reachable":true,"message":"bad key","models":[]}"""))
        server.enqueue(MockResponse().setBody("""{"ok":true,"reachable":true,"message":"answered","models":[]}"""))
        val api = api()

        val check = api.validateEndpoint(
            CustomEndpointDraft(
                name = "Local",
                baseURL = "http://localhost:11434/v1",
                apiMode = "chat_completions",
                model = "",
            ),
        )
        val first = server.takeRequest()
        assertEquals("POST", first.method)
        assertEquals("/api/providers/custom-endpoints/validate", first.path)
        val body = obj(first.body.readUtf8())
        assertEquals("Local", body["name"]!!.jsonPrimitive.content)
        assertEquals("http://localhost:11434/v1", body["base_url"]!!.jsonPrimitive.content)
        assertEquals("", body["model"]!!.jsonPrimitive.content)
        assertEquals("chat_completions", body["api_mode"]!!.jsonPrimitive.content)
        assertEquals("true", body["discover_models"]!!.jsonPrimitive.content)
        assertFalse("api_key" in body)
        assertFalse("make_default" in body)
        assertTrue(check.ok)
        assertEquals("answered", check.message)
        assertEquals(listOf("m1", "m2"), check.models)

        val withKey = api.validateEndpoint(
            CustomEndpointDraft(name = "Local", baseURL = "http://localhost", apiKey = "sk-live"),
        )
        val secondBody = obj(server.takeRequest().body.readUtf8())
        assertEquals("sk-live", secondBody["api_key"]!!.jsonPrimitive.content)
        assertEquals("true", secondBody["discover_models"]!!.jsonPrimitive.content)
        assertFalse(withKey.ok)
        assertTrue(withKey.reachable)

        api.validateEndpoint(
            CustomEndpointDraft(
                name = "Local",
                baseURL = "http://localhost",
                discoverModels = false,
            ),
        )
        val thirdBody = obj(server.takeRequest().body.readUtf8())
        assertEquals("false", thirdBody["discover_models"]!!.jsonPrimitive.content)
    }

    @Test
    fun `save endpoint sends make default without discover models and omits blank key`() = runBlocking {
        server.enqueue(MockResponse().setBody("{}"))
        server.enqueue(MockResponse().setBody("{}"))
        val api = api()

        api.saveEndpoint(
            "work",
            CustomEndpointDraft(
                name = "Local",
                baseURL = "http://localhost:11434/v1",
                apiMode = "chat_completions",
                model = "llama3",
                useAsDefault = true,
            ),
        )
        val first = server.takeRequest()
        assertEquals("POST", first.method)
        assertEquals("/api/providers/custom-endpoints?profile=work", first.path)
        val body = obj(first.body.readUtf8())
        assertEquals("true", body["make_default"]!!.jsonPrimitive.content)
        assertFalse("discover_models" in body)
        assertFalse("api_key" in body)
        assertEquals("Local", body["name"]!!.jsonPrimitive.content)
        assertEquals("llama3", body["model"]!!.jsonPrimitive.content)

        api.saveEndpoint("default", CustomEndpointDraft(name = "D", baseURL = "http://x", apiKey = "sk-1"))
        val second = server.takeRequest()
        assertEquals("/api/providers/custom-endpoints", second.path)
        val secondBody = obj(second.body.readUtf8())
        assertEquals("sk-1", secondBody["api_key"]!!.jsonPrimitive.content)
        assertEquals("false", secondBody["make_default"]!!.jsonPrimitive.content)
        assertFalse("discover_models" in secondBody)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `remove endpoint deletes the endpoint in the profile`() = runBlocking {
        server.enqueue(MockResponse().setBody("{}"))
        api().removeEndpoint("work", "ep-1")
        val req = server.takeRequest()
        assertEquals("DELETE", req.method)
        assertEquals("/api/providers/custom-endpoints/ep-1?profile=work", req.path)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `set key order preserves sibling providers and rejects dotted providers`() = runBlocking {
        server.enqueue(
            MockResponse().setBody(
                """{"credential_pool_strategies":{"openai":"random","anthropic":"round_robin"},"other":1}""",
            ),
        )
        server.enqueue(MockResponse().setBody("{}"))
        val api = api()
        api.setKeyOrder("work", "anthropic", KeyOrder.LEAST_USED)

        val read = server.takeRequest()
        assertEquals("GET", read.method)
        assertEquals("/api/config?profile=work", read.path)
        val write = server.takeRequest()
        assertEquals("PUT", write.method)
        assertEquals("/api/config?profile=work", write.path)
        val body = obj(write.body.readUtf8())
        assertEquals("work", body["profile"]!!.jsonPrimitive.content)
        val config = body["config"]!!.jsonObject
        val strategies = config["credential_pool_strategies"]!!.jsonObject
        assertEquals("least_used", strategies["anthropic"]!!.jsonPrimitive.content)
        assertEquals("random", strategies["openai"]!!.jsonPrimitive.content)
        assertEquals("1", config["other"]!!.jsonPrimitive.content)

        val before = server.requestCount
        val dotted = try {
            api.setKeyOrder("work", "my.provider", KeyOrder.RANDOM)
            null
        } catch (e: IllegalArgumentException) {
            e
        }
        assertTrue(dotted != null)
        assertEquals(before, server.requestCount)
    }

    @Test
    fun `set key order writes a fresh strategies object when missing or not an object`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"other":1}"""))
        server.enqueue(MockResponse().setBody("{}"))
        server.enqueue(MockResponse().setBody("""{"credential_pool_strategies":"weird","other":1}"""))
        server.enqueue(MockResponse().setBody("{}"))
        val api = api()

        api.setKeyOrder("work", "anthropic", KeyOrder.RANDOM)
        server.takeRequest()
        val missingWrite = server.takeRequest()
        val missingConfig = obj(missingWrite.body.readUtf8())["config"]!!.jsonObject
        assertEquals("random", missingConfig["credential_pool_strategies"]!!.jsonObject["anthropic"]!!.jsonPrimitive.content)
        assertEquals("1", missingConfig["other"]!!.jsonPrimitive.content)

        api.setKeyOrder("work", "anthropic", KeyOrder.LEAST_USED)
        server.takeRequest()
        val nonObjectWrite = server.takeRequest()
        val nonObjectConfig = obj(nonObjectWrite.body.readUtf8())["config"]!!.jsonObject
        assertEquals(
            "least_used",
            nonObjectConfig["credential_pool_strategies"]!!.jsonObject["anthropic"]!!.jsonPrimitive.content,
        )
        assertEquals("1", nonObjectConfig["other"]!!.jsonPrimitive.content)
    }
}
