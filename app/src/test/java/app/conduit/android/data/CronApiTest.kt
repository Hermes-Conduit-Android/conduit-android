package app.conduit.android.data

import app.conduit.android.net.AuthMode
import app.conduit.android.net.DashboardHttp
import app.conduit.android.net.DashboardHttpException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/** The scheduled-job routes, after iOS AppState+ScheduledJobs.swift. */
class CronApiTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    private fun api() = CronApi(
        DashboardHttp(server.url("/").toString().trimEnd('/'), AuthMode.Token("tok"), OkHttpClient()),
    )

    @Test
    fun `the job list is a bare array read for the profile`() = runBlocking {
        server.enqueue(MockResponse().setBody("""[{"id":"j1","name":"Brief","enabled":true}]"""))
        val jobs = api().jobs("work")
        assertEquals("/api/cron/jobs?profile=work", server.takeRequest().path)
        assertEquals("j1", jobs.single().id)
    }

    @Test
    fun `silent job reads fail and can be retried`() = runBlocking {
        for (protocol in listOf(Protocol.HTTP_1_1, Protocol.H2_PRIOR_KNOWLEDGE)) {
            val host = MockWebServer().apply { protocols = listOf(protocol) }
            // The app's shared client has no read timeout, for its socket.
            val client = OkHttpClient.Builder().protocols(listOf(protocol)).readTimeout(0, TimeUnit.MILLISECONDS).build()
            val api = CronApi(DashboardHttp(host.url("/").toString(), AuthMode.Token("tok"), client), readTimeoutMs = 1_000)
            for (read in listOf<suspend () -> List<Any>>({ api.jobs("work") }, { api.runs("j1", "work") })) {
                host.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
                host.enqueue(MockResponse().setBody("[]").setHeadersDelay(100, TimeUnit.MILLISECONDS))
                val failure = withTimeout(5_000) { runCatching { read() }.exceptionOrNull() }
                assertEquals(0, (failure as DashboardHttpException).status)
                assertEquals(emptyList<Any>(), withTimeout(5_000) { read() })
            }
            host.shutdown()
        }
    }

    @Test
    fun `an action posts the profile and returns the job`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"id":"j1","enabled":false}"""))
        val job = api().perform(CronJobAction.PAUSE, "j1", "default")
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/api/cron/jobs/j1/pause?profile=default", req.path)
        assertEquals("""{"profile":"default"}""", req.body.readUtf8())
        assertEquals(false, job?.enabled)
    }

    @Test
    fun `an action answered without the job returns null so the list is read again`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"ok":true}"""))
        assertNull(api().perform(CronJobAction.TRIGGER, "j1", "default"))
    }

    @Test
    fun `an edit puts only the updates`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"job":{"id":"j1","name":"New"}}"""))
        val updates = buildJsonObject { put("name", "New") }
        val job = api().update("j1", updates, "default")
        val req = server.takeRequest()
        assertEquals("PUT", req.method)
        assertEquals("/api/cron/jobs/j1?profile=default", req.path)
        assertEquals("""{"updates":{"name":"New"}}""", req.body.readUtf8())
        assertEquals("New", job?.name)
    }

    @Test
    fun `delete, create and runs use the iOS routes`() = runBlocking {
        server.enqueue(MockResponse().setBody("{}"))
        api().delete("j1", "default")
        val del = server.takeRequest()
        assertEquals("DELETE", del.method)
        assertEquals("/api/cron/jobs/j1?profile=default", del.path)

        server.enqueue(MockResponse().setBody("""{"job":{"id":"n1"}}"""))
        val created = api().create(buildJsonObject { put("name", "x") }, "default")
        val post = server.takeRequest()
        assertEquals("POST", post.method)
        assertEquals("/api/cron/jobs?profile=default", post.path)
        assertEquals("n1", created?.id)

        server.enqueue(MockResponse().setBody("""{"runs":[{"id":"cron_j1_20261208_080000","profile":"other"},{"id":"cron_j1_20261207_080000"}]}"""))
        val runs = api().runs("j1", "default")
        assertEquals("/api/cron/jobs/j1/runs?profile=default&limit=20", server.takeRequest().path)
        // A run that names another profile is not this one's.
        assertEquals(listOf("cron_j1_20261207_080000"), runs.map { it.id })
    }

    @Test
    fun `push outcomes are one read for the job, naming the profile as iOS does`() = runBlocking {
        val path = "/api/plugins/conduit_push/cron/push-outcomes"
        server.enqueue(MockResponse().setBody("""{"ok":true,"runs":[{"session_id":"s1","outcome":"delivered"}]}"""))
        assertEquals("s1", api().pushOutcomes("a b&c", "work").single().sessionId)
        val req = server.takeRequest()
        assertEquals("GET", req.method)
        assertEquals("$path?job_id=a%20b%26c&limit=100&profile=work", req.path)

        server.enqueue(MockResponse().setBody("""{"ok":true,"runs":[]}"""))
        api().pushOutcomes("j1", "default")
        assertEquals("$path?job_id=j1&limit=100", server.takeRequest().path)
    }

    @Test
    fun `delivery targets are read`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"targets":[{"id":"local","name":"Local"},{"id":"telegram","home_target_set":false}]}"""))
        val targets = api().deliveryTargets("default")
        assertEquals("/api/cron/delivery-targets?profile=default", server.takeRequest().path)
        assertEquals(listOf("local", "telegram"), targets.map { it.id })
        assertEquals(false, targets[1].homeTargetSet)
    }

    @Test
    fun `blueprints are read for the profile`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"blueprints":[{"key":"morning","title":"Morning brief"}]}"""))
        val blueprints = api().blueprints("work")
        assertEquals("/api/cron/blueprints?profile=work", server.takeRequest().path)
        assertEquals("morning", blueprints.single().key)
    }

    @Test
    fun `a blueprint is instantiated with its filled values`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"job":{"id":"n1"}}"""))
        val job = api().instantiateBlueprint("morning", mapOf("time" to "08:00"), "default")
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/api/cron/blueprints/instantiate?profile=default", req.path)
        assertEquals("""{"blueprint":"morning","values":{"time":"08:00"}}""", req.body.readUtf8())
        assertEquals("n1", job?.id)
    }

    @Test
    fun `change monitors are offered only from health 0 dot 21 dot 6`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"version":"0.21.6"}"""))
        assertTrue(api().supportsAdvancedRun())
        assertEquals("/api/health", server.takeRequest().path)

        server.enqueue(MockResponse().setBody("""{"version":"0.21.5"}"""))
        assertFalse(api().supportsAdvancedRun())

        // A health read that fails counts as no.
        server.enqueue(MockResponse().setResponseCode(500).setBody("""{"detail":"boom"}"""))
        assertFalse(api().supportsAdvancedRun())
    }

    @Test
    fun `a script run's output is read from the document in its profile's home`() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"profiles":[{"name":"default","path":"/home/me/.hermes"},{"name":"work","path":"/home/me/.hermes/profiles/work"}]}"""))
        server.enqueue(MockResponse().setBody("""{"text":"# Cron Job: w\n\n**Mode:** no_agent (script)\n\n---\n\n73.2\n","binary":false}"""))
        val run = CronParse.run(Json.parseToJsonElement("""{"id":"cron_output:j1:2026-12-23_07-00-17","source":"cron_output"}"""))!!
        assertEquals("73.2", api().run { scriptDocument(run, profileHome("work"), "work") }?.let(CronParse::scriptOutput))
        assertEquals("/api/profiles", server.takeRequest().path)
        assertEquals(
            "/home/me/.hermes/profiles/work/cron/output/j1/2026-12-23_07-00-17.md",
            server.takeRequest().requestUrl?.queryParameter("path"),
        )
    }

    @Test
    fun `a script run without a document is not looked for`() = runBlocking {
        for (id in listOf("cron_output:j1:latest", "cron_output:j1:exec:3", "cron_output:../x:2026-12-23_07-00-17")) {
            assertNull(api().scriptDocument(CronParse.run(Json.parseToJsonElement("""{"id":"$id"}"""))!!, "/home/me/.hermes", "work"))
        }
        assertEquals(0, server.requestCount)
    }
}
