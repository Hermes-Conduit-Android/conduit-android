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
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/** Provider key-sharing write flows (shared pool vs per-profile pool). */
class ProviderKeySharingTest {

    private data class Sent(val method: String, val path: String, val body: String)

    private lateinit var server: MockWebServer
    private val sent = CopyOnWriteArrayList<Sent>()
    private val lock = Any()
    private val poolBodies = mutableMapOf<String, MutableList<String>>()
    private val failures = mutableSetOf<String>()
    private val failAfter = mutableMapOf<String, Int>()

    @Before
    fun setUp() {
        sent.clear()
        synchronized(lock) {
            poolBodies.clear()
            failures.clear()
            failAfter.clear()
        }
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val method = request.method.orEmpty()
                val path = request.path.orEmpty()
                sent += Sent(method, path, request.body.readUtf8())
                val url = request.requestUrl
                val basePath = url?.encodedPath.orEmpty()
                val profile = url?.queryParameter("profile") ?: "default"
                return synchronized(lock) {
                    val key = "$method $path"
                    val remaining = failAfter[key]
                    if (remaining != null) {
                        if (remaining <= 0) {
                            failAfter.remove(key)
                            return@synchronized MockResponse().setResponseCode(500).setBody("boom")
                        }
                        failAfter[key] = remaining - 1
                    }
                    if ("$method $path" in failures) {
                        return@synchronized MockResponse().setResponseCode(500).setBody("boom")
                    }
                    when {
                    method == "GET" && basePath == "/api/credentials/pool" -> {
                        val bodies = poolBodies[profile]
                        val body = when {
                            bodies.isNullOrEmpty() -> EMPTY_POOL
                            bodies.size > 1 -> bodies.removeAt(0)
                            else -> bodies.first()
                        }
                        MockResponse().setBody(body)
                    }
                    method == "POST" && basePath == "/api/credentials/pool" -> MockResponse().setBody("{}")
                    method == "DELETE" && basePath.startsWith("/api/credentials/pool/") -> MockResponse().setBody("{}")
                    method == "DELETE" && basePath == "/api/env" -> MockResponse().setBody("{}")
                    else -> MockResponse().setResponseCode(404).setBody("unexpected $method $path")
                    }
                }
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    private fun row(
        id: String,
        index: Int,
        authType: String = "api_key",
        label: String = "L",
        source: String = "config",
    ) = PoolRow(id = id, index = index, label = label, source = source, authType = authType)

    private fun poolBody(vararg entries: PoolRow): String =
        """{"providers":[{"provider":"anthropic","entries":[${
            entries.joinToString(",") { entry ->
                """{"id":"${entry.id}","index":${entry.index},"label":"${entry.label}","source":"${entry.source}","auth_type":"${entry.authType}"}"""
            }
        }]}]}"""

    private fun setPool(profile: String, vararg bodies: String) {
        synchronized(lock) { poolBodies[profile] = bodies.toMutableList() }
    }

    private fun fail(method: String, path: String) {
        synchronized(lock) { failures += "$method $path" }
    }

    private fun failAfter(method: String, path: String, successes: Int) {
        synchronized(lock) { failAfter["$method $path"] = successes }
    }

    private fun sharing(
        envVars: suspend (String, String) -> List<String> = { _, _ -> emptyList() },
        profiles: suspend () -> List<String> = { listOf("default") },
    ): ProviderKeySharing {
        val http = DashboardHttp(server.url("/").toString().trimEnd('/'), AuthMode.Token("t"), OkHttpClient())
        return ProviderKeySharing(
            api = ProviderSettingsApi(http, ProfileConfigApi(http)),
            envRemovableVars = envVars,
            profiles = profiles,
        )
    }

    private fun sentLines(): List<String> = sent.map { "${it.method} ${it.path}" }

    @Test
    fun `shareKey from main saves shared key and cleans old rows on default and work`() = runBlocking {
        setPool(
            "default",
            poolBody(row("a", 1), row("b", 2)),
            poolBody(row("a", 1), row("b", 2), row("new", 3)),
        )
        setPool("work", poolBody(row("a", 1), row("b", 2)))
        val sharing = sharing(
            envVars = { _, _ -> listOf("ANTHROPIC_API_KEY") },
            profiles = { listOf("default", "work") },
        )

        val ok = sharing.shareKey(
            profile = "default",
            provider = "anthropic",
            sharedRows = listOf(row("a", 1), row("b", 2)),
            profileRows = emptyList(),
            apiKey = "sk-new",
        )

        assertTrue(ok)
        assertEquals(
            listOf(
                "GET /api/credentials/pool?profile=default",
                "POST /api/credentials/pool?profile=default",
                "GET /api/credentials/pool?profile=default",
                "GET /api/credentials/pool?profile=default",
                "DELETE /api/credentials/pool/anthropic/2?profile=default",
                "DELETE /api/credentials/pool/anthropic/1?profile=default",
                "GET /api/credentials/pool?profile=work",
                "DELETE /api/env",
            ),
            sentLines(),
        )
        val post = obj(sent[1].body)
        assertEquals("anthropic", post["provider"]!!.jsonPrimitive.content)
        assertEquals("sk-new", post["api_key"]!!.jsonPrimitive.content)
        assertEquals(ProviderKeySharing.SHARED_KEY_LABEL, post["label"]!!.jsonPrimitive.content)
        assertEquals("Conduit (all profiles)", post["label"]!!.jsonPrimitive.content)
        val env = obj(sent.last().body)
        assertEquals("ANTHROPIC_API_KEY", env["key"]!!.jsonPrimitive.content)
        assertEquals("default", env["profile"]!!.jsonPrimitive.content)
        assertFalse(sent.any { it.path.startsWith("/api/credentials/pool/anthropic/3") })
    }

    @Test
    fun `shareKey skips env delete when no removable vars`() = runBlocking {
        setPool(
            "default",
            poolBody(row("a", 1)),
            poolBody(row("a", 1), row("new", 2)),
        )
        val sharing = sharing(envVars = { _, _ -> emptyList() })

        val ok = sharing.shareKey(
            profile = "default",
            provider = "anthropic",
            sharedRows = listOf(row("a", 1)),
            profileRows = emptyList(),
            apiKey = "sk-new",
        )

        assertTrue(ok)
        assertFalse(sent.any { it.path.startsWith("/api/env") })
        assertEquals(
            listOf(
                "GET /api/credentials/pool?profile=default",
                "POST /api/credentials/pool?profile=default",
                "GET /api/credentials/pool?profile=default",
                "GET /api/credentials/pool?profile=default",
                "DELETE /api/credentials/pool/anthropic/1?profile=default",
            ),
            sentLines(),
        )
    }

    @Test
    fun `shareKey from a non-default profile removes own env and cleans invoking pool once`() = runBlocking {
        setPool("default", poolBody(row("a", 1), row("b", 2)))
        setPool("work", poolBody(row("w1", 1), row("w2", 2)))
        setPool("personal", poolBody(row("a", 1)))
        val sharing = sharing(
            envVars = { profile, _ ->
                when (profile) {
                    "default" -> listOf("ANTHROPIC_API_KEY")
                    "work" -> listOf("WORK_ANTHROPIC_API_KEY")
                    else -> emptyList()
                }
            },
            profiles = { listOf("default", "work", "work", "personal", " ") },
        )

        val ok = sharing.shareKey(
            profile = "work",
            provider = "anthropic",
            sharedRows = listOf(row("a", 1), row("b", 2)),
            profileRows = listOf(row("w1", 1), row("w2", 2)),
            apiKey = "sk-new",
        )

        assertTrue(ok)
        assertEquals(
            listOf(
                "GET /api/credentials/pool?profile=default",
                "POST /api/credentials/pool?profile=default",
                "GET /api/credentials/pool?profile=default",
                "GET /api/credentials/pool?profile=default",
                "DELETE /api/credentials/pool/anthropic/2?profile=default",
                "DELETE /api/credentials/pool/anthropic/1?profile=default",
                "GET /api/credentials/pool?profile=work",
                "DELETE /api/credentials/pool/anthropic/2?profile=work",
                "DELETE /api/credentials/pool/anthropic/1?profile=work",
                "GET /api/credentials/pool?profile=personal",
                "DELETE /api/env",
                "DELETE /api/env?profile=work",
            ),
            sentLines(),
        )
        assertEquals(1, sent.count { it.path == "/api/credentials/pool?profile=work" })
        val mainEnv = obj(sent[10].body)
        assertEquals("ANTHROPIC_API_KEY", mainEnv["key"]!!.jsonPrimitive.content)
        assertEquals("default", mainEnv["profile"]!!.jsonPrimitive.content)
        val ownEnv = obj(sent[11].body)
        assertEquals("WORK_ANTHROPIC_API_KEY", ownEnv["key"]!!.jsonPrimitive.content)
        assertEquals("work", ownEnv["profile"]!!.jsonPrimitive.content)
    }

    @Test
    fun `shareKey partial cleanup failure returns false continues cleanup and keeps new row`() = runBlocking {
        setPool(
            "default",
            poolBody(row("a", 1), row("b", 2)),
            poolBody(row("a", 1), row("b", 2), row("new", 3)),
        )
        setPool("work", poolBody(row("w-old", 1, label = ProviderKeySharing.SHARED_KEY_LABEL)))
        fail("DELETE", "/api/credentials/pool/anthropic/2?profile=default")
        val sharing = sharing(
            envVars = { _, _ -> listOf("ANTHROPIC_API_KEY") },
            profiles = { listOf("default", "work") },
        )

        val ok = sharing.shareKey(
            profile = "default",
            provider = "anthropic",
            sharedRows = listOf(row("a", 1), row("b", 2)),
            profileRows = emptyList(),
            apiKey = "sk-new",
        )

        assertFalse(ok)
        assertTrue(sent.any { it.method == "POST" && it.path == "/api/credentials/pool?profile=default" })
        assertTrue(sent.any { it.method == "DELETE" && it.path == "/api/env" })
        assertTrue(sent.any { it.path == "/api/credentials/pool/anthropic/1?profile=work" })
        assertFalse(sent.any { it.path.startsWith("/api/credentials/pool/anthropic/3") })
    }

    @Test
    fun `shareKey add failure throws and makes no deletes`() = runBlocking {
        setPool("default", poolBody(row("a", 1)))
        fail("POST", "/api/credentials/pool?profile=default")
        val sharing = sharing(envVars = { _, _ -> listOf("ANTHROPIC_API_KEY") })

        val error = try {
            sharing.shareKey(
                profile = "default",
                provider = "anthropic",
                sharedRows = listOf(row("a", 1)),
                profileRows = emptyList(),
                apiKey = "sk-new",
            )
            null
        } catch (e: Exception) {
            e
        }

        assertTrue(error is DashboardHttpException || error is IOException)
        assertTrue(sent.any { it.method == "POST" })
        assertTrue(sent.none { it.method == "DELETE" })
    }

    @Test
    fun `overrideKey on work adds own key and cleans old own rows and env only`() = runBlocking {
        setPool("work", poolBody(row("s1", 1), row("o1", 2), row("o2", 3)))
        val sharing = sharing(
            envVars = { profile, _ -> if (profile == "work") listOf("WORK_ANTHROPIC_API_KEY") else emptyList() },
        )

        val ok = sharing.overrideKey(
            profile = "work",
            provider = "anthropic",
            sharedRows = listOf(row("s1", 1)),
            profileRows = listOf(row("s1", 1), row("o1", 2), row("o2", 3)),
            apiKey = "sk-own",
        )

        assertTrue(ok)
        assertEquals(
            listOf(
                "POST /api/credentials/pool?profile=work",
                "GET /api/credentials/pool?profile=work",
                "DELETE /api/credentials/pool/anthropic/3?profile=work",
                "DELETE /api/credentials/pool/anthropic/2?profile=work",
                "DELETE /api/env?profile=work",
            ),
            sentLines(),
        )
        val post = obj(sent[0].body)
        assertEquals("anthropic", post["provider"]!!.jsonPrimitive.content)
        assertEquals("sk-own", post["api_key"]!!.jsonPrimitive.content)
        assertEquals(ProviderKeySharing.OWN_KEY_LABEL, post["label"]!!.jsonPrimitive.content)
        assertEquals("Conduit (this profile)", post["label"]!!.jsonPrimitive.content)
        val env = obj(sent[4].body)
        assertEquals("WORK_ANTHROPIC_API_KEY", env["key"]!!.jsonPrimitive.content)
        assertEquals("work", env["profile"]!!.jsonPrimitive.content)
        assertFalse(sent.any { it.path.startsWith("/api/credentials/pool/anthropic/1?") })
    }

    @Test
    fun `overrideKey on default delegates to shared flow`() = runBlocking {
        setPool(
            "default",
            poolBody(row("a", 1)),
            poolBody(row("a", 1), row("new", 2)),
        )
        val sharing = sharing()

        val ok = sharing.overrideKey(
            profile = "default",
            provider = "anthropic",
            sharedRows = listOf(row("a", 1)),
            profileRows = emptyList(),
            apiKey = "sk-new",
        )

        assertTrue(ok)
        assertEquals(
            listOf(
                "GET /api/credentials/pool?profile=default",
                "POST /api/credentials/pool?profile=default",
                "GET /api/credentials/pool?profile=default",
                "GET /api/credentials/pool?profile=default",
                "DELETE /api/credentials/pool/anthropic/1?profile=default",
            ),
            sentLines(),
        )
        val post = obj(sent[1].body)
        assertEquals(ProviderKeySharing.SHARED_KEY_LABEL, post["label"]!!.jsonPrimitive.content)
        assertFalse(sent.any { "profile=work" in it.path })
    }

    @Test
    fun `overrideKey cleanup failure returns false after the add`() = runBlocking {
        setPool("work", poolBody(row("o1", 1)))
        fail("DELETE", "/api/credentials/pool/anthropic/1?profile=work")
        val sharing = sharing(
            envVars = { profile, _ -> if (profile == "work") listOf("WORK_ANTHROPIC_API_KEY") else emptyList() },
        )

        val ok = sharing.overrideKey(
            profile = "work",
            provider = "anthropic",
            sharedRows = emptyList(),
            profileRows = listOf(row("o1", 1)),
            apiKey = "sk-own",
        )

        assertFalse(ok)
        assertTrue(sent.any { it.method == "POST" && it.path == "/api/credentials/pool?profile=work" })
        assertTrue(sent.any { it.method == "DELETE" && it.path == "/api/env?profile=work" })
    }

    @Test
    fun `unshareKey on work removes own rows and env and on default does nothing`() = runBlocking {
        setPool("work", poolBody(row("s1", 1), row("o1", 2)))
        val sharing = sharing(
            envVars = { profile, _ -> if (profile == "work") listOf("WORK_ANTHROPIC_API_KEY") else emptyList() },
        )
        val sharedRows = listOf(row("s1", 1))
        val profileRows = listOf(row("o1", 2), row("s1", 1))

        val ok = sharing.unshareKey("work", "anthropic", sharedRows, profileRows)

        assertTrue(ok)
        assertEquals(
            listOf(
                "GET /api/credentials/pool?profile=work",
                "DELETE /api/credentials/pool/anthropic/2?profile=work",
                "DELETE /api/env?profile=work",
            ),
            sentLines(),
        )
        assertFalse(sent.any { it.path.startsWith("/api/credentials/pool/anthropic/1?") })
        assertTrue(sharing.unshareKey("default", "anthropic", sharedRows, profileRows))
        assertEquals(3, sent.size)
    }

    @Test
    fun `removeOwnKey removes this profiles rows and env like unshareKey`() = runBlocking {
        setPool("work", poolBody(row("s", 1), row("own", 2)))
        val sharing = sharing(
            envVars = { profile, _ -> if (profile == "work") listOf("WORK_ANTHROPIC_API_KEY") else emptyList() },
        )

        val ok = sharing.removeOwnKey(
            profile = "work",
            provider = "anthropic",
            sharedRows = listOf(row("s", 1)),
            profileRows = listOf(row("s", 1), row("own", 2)),
        )

        assertTrue(ok)
        assertEquals(
            listOf(
                "GET /api/credentials/pool?profile=work",
                "DELETE /api/credentials/pool/anthropic/2?profile=work",
                "DELETE /api/env?profile=work",
            ),
            sentLines(),
        )
    }

    @Test
    fun `removeSharedKey deletes shared rows on default and skips pool read when empty`() = runBlocking {
        setPool("default", poolBody(row("a", 1), row("b", 2), row("c", 3)))
        val sharing = sharing(envVars = { _, _ -> listOf("ANTHROPIC_API_KEY") })

        val ok = sharing.removeSharedKey("anthropic", listOf(row("a", 1), row("b", 2)))

        assertTrue(ok)
        assertEquals(
            listOf(
                "GET /api/credentials/pool?profile=default",
                "DELETE /api/credentials/pool/anthropic/2?profile=default",
                "DELETE /api/credentials/pool/anthropic/1?profile=default",
                "DELETE /api/env",
            ),
            sentLines(),
        )
        val env = obj(sent.last().body)
        assertEquals("ANTHROPIC_API_KEY", env["key"]!!.jsonPrimitive.content)
        assertEquals("default", env["profile"]!!.jsonPrimitive.content)

        val beforeEmpty = sent.size
        val emptyOk = sharing.removeSharedKey("anthropic", emptyList())

        assertTrue(emptyOk)
        assertEquals(beforeEmpty + 1, sent.size)
        assertEquals("DELETE /api/env", "${sent.last().method} ${sent.last().path}")
    }

    @Test
    fun `failed pool row deletes make shareKey and removeSharedKey return false`() = runBlocking {
        setPool(
            "default",
            poolBody(row("a", 1), row("b", 2)),
            poolBody(row("a", 1), row("b", 2), row("new", 3)),
        )
        fail("DELETE", "/api/credentials/pool/anthropic/2?profile=default")
        fail("DELETE", "/api/credentials/pool/anthropic/1?profile=default")
        val sharing = sharing(envVars = { _, _ -> emptyList() })

        val sharedOk = sharing.shareKey(
            profile = "default",
            provider = "anthropic",
            sharedRows = listOf(row("a", 1), row("b", 2)),
            profileRows = emptyList(),
            apiKey = "sk-new",
        )
        assertFalse(sharedOk)
        assertTrue(sent.any { it.method == "POST" && it.path == "/api/credentials/pool?profile=default" })

        val removeOk = sharing.removeSharedKey("anthropic", listOf(row("a", 1)))
        assertFalse(removeOk)
    }


    @Test
    fun `shareKey deletes stale shared-label copies on other profiles only`() = runBlocking {
        setPool("default", poolBody(row("a", 1)), poolBody(row("a", 1), row("new", 2)))
        setPool(
            "work",
            poolBody(
                row("stale", 1, label = ProviderKeySharing.SHARED_KEY_LABEL),
                row("keep", 2, label = "Other"),
            ),
        )
        val sharing = sharing(profiles = { listOf("default", "work") })

        val ok = sharing.shareKey(
            profile = "default",
            provider = "anthropic",
            sharedRows = listOf(row("a", 1)),
            profileRows = emptyList(),
            apiKey = "sk-new",
        )

        assertTrue(ok)
        assertEquals(
            listOf(
                "GET /api/credentials/pool?profile=default",
                "POST /api/credentials/pool?profile=default",
                "GET /api/credentials/pool?profile=default",
                "GET /api/credentials/pool?profile=default",
                "DELETE /api/credentials/pool/anthropic/1?profile=default",
                "GET /api/credentials/pool?profile=work",
                "GET /api/credentials/pool?profile=work",
                "DELETE /api/credentials/pool/anthropic/1?profile=work",
            ),
            sentLines(),
        )
    }

    @Test
    fun `shareKey post-add pool read failure still cleans shared rows and env and returns false`() = runBlocking {
        setPool("default", poolBody(row("a", 1)), poolBody(row("a", 1), row("new", 2)))
        failAfter("GET", "/api/credentials/pool?profile=default", successes = 1)
        val sharing = sharing(envVars = { _, _ -> listOf("ANTHROPIC_API_KEY") })

        val ok = sharing.shareKey(
            profile = "default",
            provider = "anthropic",
            sharedRows = listOf(row("a", 1)),
            profileRows = emptyList(),
            apiKey = "sk-new",
        )

        assertFalse(ok)
        assertTrue(sent.any { it.method == "POST" && it.path == "/api/credentials/pool?profile=default" })
        assertTrue(sent.any { it.method == "DELETE" && it.path == "/api/credentials/pool/anthropic/1?profile=default" })
        assertTrue(sent.any { it.method == "DELETE" && it.path == "/api/env" })
    }

    @Test
    fun `shareKey profiles failure returns false and still removes env`() = runBlocking {
        setPool("default", poolBody(row("a", 1)), poolBody(row("a", 1), row("new", 2)))
        val sharing = sharing(
            envVars = { profile, _ -> if (profile == "default") listOf("ANTHROPIC_API_KEY") else emptyList() },
            profiles = { throw IOException("profiles unavailable") },
        )

        val ok = sharing.shareKey(
            profile = "default",
            provider = "anthropic",
            sharedRows = listOf(row("a", 1)),
            profileRows = emptyList(),
            apiKey = "sk-new",
        )

        assertFalse(ok)
        assertTrue(sent.any { it.method == "DELETE" && it.path == "/api/env" })
    }

    @Test
    fun `shareKey ignores env mirror rows and api_key case differences`() = runBlocking {
        setPool(
            "default",
            """{"providers":[{"provider":"anthropic","entries":[
                {"id":"a","index":1,"label":"L","source":"config","auth_type":"API_KEY"},
                {"id":"env1","index":2,"label":"ANTHROPIC_API_KEY","source":"env:ANTHROPIC_API_KEY","auth_type":"api_key"}
            ]}]}""",
            """{"providers":[{"provider":"anthropic","entries":[
                {"id":"a","index":1,"label":"L","source":"config","auth_type":"API_KEY"},
                {"id":"env1","index":2,"label":"ANTHROPIC_API_KEY","source":"env:ANTHROPIC_API_KEY","auth_type":"api_key"},
                {"id":"new","index":3,"label":"Conduit (all profiles)","source":"config","auth_type":"api_key"}
            ]}]}""",
        )
        val sharing = sharing()

        val ok = sharing.shareKey(
            profile = "default",
            provider = "anthropic",
            sharedRows = listOf(row("a", 1, authType = "API_KEY")),
            profileRows = emptyList(),
            apiKey = "sk-new",
        )

        assertTrue(ok)
        assertFalse(sent.any { it.path.startsWith("/api/credentials/pool/anthropic/2") })
        assertFalse(sent.any { it.path.startsWith("/api/credentials/pool/anthropic/3") })
        assertEquals(
            listOf(
                "GET /api/credentials/pool?profile=default",
                "POST /api/credentials/pool?profile=default",
                "GET /api/credentials/pool?profile=default",
                "GET /api/credentials/pool?profile=default",
                "DELETE /api/credentials/pool/anthropic/1?profile=default",
            ),
            sentLines(),
        )
    }

    @Test
    fun `overrideKey leaves env mirror rows alone`() = runBlocking {
        setPool(
            "work",
            """{"providers":[{"provider":"anthropic","entries":[
                {"id":"env1","index":1,"label":"ANTHROPIC_API_KEY","source":"env:ANTHROPIC_API_KEY","auth_type":"api_key"},
                {"id":"o1","index":2,"label":"L","source":"config","auth_type":"api_key"}
            ]}]}""",
        )
        val sharing = sharing()

        val ok = sharing.overrideKey(
            profile = "work",
            provider = "anthropic",
            sharedRows = emptyList(),
            profileRows = listOf(
                row("env1", 1, source = "env:ANTHROPIC_API_KEY"),
                row("o1", 2),
            ),
            apiKey = "sk-own",
        )

        assertTrue(ok)
        assertTrue(sent.any { it.method == "DELETE" && it.path == "/api/credentials/pool/anthropic/2?profile=work" })
        assertFalse(sent.any { it.path.startsWith("/api/credentials/pool/anthropic/1") })
    }

    @Test
    fun `shareKey normalizes profile names and deduplicates others`() = runBlocking {
        setPool("default", poolBody(row("a", 1)), poolBody(row("a", 1), row("new", 2)))
        setPool("work", poolBody(row("w1", 1)))
        setPool("personal", EMPTY_POOL)
        val sharing = sharing(
            envVars = { profile, _ ->
                when (profile) {
                    "default" -> listOf("ANTHROPIC_API_KEY")
                    "work" -> listOf("WORK_ANTHROPIC_API_KEY")
                    else -> emptyList()
                }
            },
            profiles = { listOf(" DEFAULT ", "WORK", "", " personal ", "Personal") },
        )

        val ok = sharing.shareKey(
            profile = " work ",
            provider = "anthropic",
            sharedRows = listOf(row("a", 1)),
            profileRows = listOf(row("w1", 1)),
            apiKey = "sk-new",
        )

        assertTrue(ok)
        assertEquals(1, sent.count { it.path == "/api/credentials/pool?profile=work" })
        assertEquals(1, sent.count { it.path == "/api/credentials/pool?profile=personal" })
        assertEquals(1, sent.count { it.path == "/api/env" })
        assertEquals(1, sent.count { it.path == "/api/env?profile=work" })
    }

    private companion object {
        const val EMPTY_POOL = """{"providers":[]}"""
    }
}
