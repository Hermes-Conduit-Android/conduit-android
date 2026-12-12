package app.conduit.android.data

import app.conduit.android.net.AuthMode
import app.conduit.android.net.DashboardHttp
import app.conduit.android.net.DashboardHttpException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException

class BotWorkApiTest {
    private lateinit var server: MockWebServer
    private lateinit var http: DashboardHttp

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        http = DashboardHttp(
            baseUrl = server.url("/").toString(),
            mode = AuthMode.Token("test-token"),
            client = OkHttpClient(),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `encodedQueryComponent matches RFC 3986 unreserved set and UTF-8 percent encoding`() {
        assertEquals("AZaz09-._~", BotWorkApi.encodedQueryComponent("AZaz09-._~"))
        assertEquals("W%201%2F2%3F%26%3D%2B", BotWorkApi.encodedQueryComponent("W 1/2?&=+"))
        assertEquals("%E4%B8%AD%E6%96%87", BotWorkApi.encodedQueryComponent("中文"))
    }

    @Test
    fun `profileQuery and withProfile honor dashboard-profiles capability and omit default`() {
        assertEquals(emptyList<Pair<String, String>>(), BotWorkApi.profileQuery("default", useConduitProfileParam = true))
        assertEquals(emptyList<Pair<String, String>>(), BotWorkApi.profileQuery("default", useConduitProfileParam = false))
        assertEquals(emptyList<Pair<String, String>>(), BotWorkApi.profileQuery("", useConduitProfileParam = true))
        assertEquals(listOf("conduit_profile" to "furina"), BotWorkApi.profileQuery("furina", useConduitProfileParam = true))
        assertEquals(listOf("profile" to "furina"), BotWorkApi.profileQuery("furina", useConduitProfileParam = false))

        assertEquals("/api/x", BotWorkApi.withProfile("/api/x", "default", useConduitProfileParam = true))
        assertEquals("/api/x?conduit_profile=furina", BotWorkApi.withProfile("/api/x", "furina", useConduitProfileParam = true))
        assertEquals("/api/x?resolved=1&profile=furina", BotWorkApi.withProfile("/api/x?resolved=1", "furina", useConduitProfileParam = false))
        assertEquals("/api/x?conduit_profile=my%20bot", BotWorkApi.withProfile("/api/x", "my bot", useConduitProfileParam = true))
    }

    @Test
    fun `fetchSnapshot uses conduit_profile when capable, profile otherwise, and omits default`() = runTest {
        val body = """{"ok":true,"policy":"strict","bot":"Furina","counts":{"working":1,"needs_you":0,"ready":0},"work":[]}"""

        server.enqueue(MockResponse().setResponseCode(200).setBody(body))
        val conduitApi = BotWorkApi(BotWorkTransport.fromDashboardHttp(http), usesConduitProfileParam = true)
        val res1 = conduitApi.fetchSnapshot("furina")
        val req1 = server.takeRequest()
        assertEquals("GET", req1.method)
        assertEquals("/api/plugins/conduit_push/workstreams?conduit_profile=furina", req1.path)
        assertEquals("Furina", res1.snapshot.botName)
        assertEquals("furina", res1.snapshot.profile)
        assertTrue(res1.rawJson.contains("\"Furina\""))

        server.enqueue(MockResponse().setResponseCode(200).setBody(body))
        val legacyApi = BotWorkApi(BotWorkTransport.fromDashboardHttp(http), usesConduitProfileParam = false)
        legacyApi.fetchSnapshot("furina")
        val req2 = server.takeRequest()
        assertEquals("/api/plugins/conduit_push/workstreams?profile=furina", req2.path)

        server.enqueue(MockResponse().setResponseCode(200).setBody(body))
        conduitApi.fetchSnapshot("default")
        val req3 = server.takeRequest()
        assertEquals("/api/plugins/conduit_push/workstreams", req3.path)
    }

    @Test
    fun `fetchResolved sends resolved=1 and optional before cursor`() = runTest {
        val body = """{"ok":true,"more":true,"work":[{"ref":"W9","kind":"workstream","status":"done","closed":true,"closed_at":1800000000.0}]}"""
        server.enqueue(MockResponse().setResponseCode(200).setBody(body))
        server.enqueue(MockResponse().setResponseCode(200).setBody(body))

        val api = BotWorkApi(BotWorkTransport.fromDashboardHttp(http), usesConduitProfileParam = true)
        val page1 = api.fetchResolved("furina")
        val req1 = server.takeRequest()
        assertEquals("/api/plugins/conduit_push/workstreams?conduit_profile=furina&resolved=1", req1.path)
        assertTrue(page1.hasMore)
        assertEquals(listOf("W9"), page1.items.map { it.ref })

        api.fetchResolved("furina", before = 1800000000.0)
        val req2 = server.takeRequest()
        assertEquals("/api/plugins/conduit_push/workstreams?conduit_profile=furina&resolved=1&before=1800000000", req2.path)
    }

    @Test
    fun `act posts to encoded ref and action with optional text and request_id`() = runTest {
        val row = """{"ok":true,"work":{"ref":"W1","kind":"workstream","status":"stopped","actions":["continue"]}}"""
        server.enqueue(MockResponse().setResponseCode(200).setBody(row))
        server.enqueue(MockResponse().setResponseCode(200).setBody(row))
        server.enqueue(MockResponse().setResponseCode(200).setBody(row))

        val api = BotWorkApi(BotWorkTransport.fromDashboardHttp(http), usesConduitProfileParam = true)
        val stopped = api.act("furina", "W1", BotWorkAction.STOP)
        val req1 = server.takeRequest()
        assertEquals("POST", req1.method)
        assertEquals("/api/plugins/conduit_push/workstreams/W1/stop?conduit_profile=furina", req1.path)
        assertEquals("{}", req1.body.readUtf8())
        assertEquals("stopped", stopped?.status)

        api.act("furina", "W1", BotWorkAction.SEND, text = "check logs")
        val req2 = server.takeRequest()
        assertEquals("/api/plugins/conduit_push/workstreams/W1/send?conduit_profile=furina", req2.path)
        val body2 = Json.parseToJsonElement(req2.body.readUtf8()) as JsonObject
        assertEquals("check logs", body2["text"]?.jsonPrimitive?.content)

        api.act("furina", "W1", BotWorkAction.APPROVE, requestId = "appr-9")
        val req3 = server.takeRequest()
        assertEquals("/api/plugins/conduit_push/workstreams/W1/approve?conduit_profile=furina", req3.path)
        val body3 = Json.parseToJsonElement(req3.body.readUtf8()) as JsonObject
        assertEquals("appr-9", body3["request_id"]?.jsonPrimitive?.content)
    }

    @Test
    fun `act encodes special characters in ref via encodedQueryComponent`() = runTest {
        var capturedPath = ""
        val api = BotWorkApi(
            transport = { _, path, _, _, _, _ ->
                capturedPath = path
                buildJsonObject { put("ok", true) }
            },
            usesConduitProfileParam = true,
        )
        api.act("furina", "W/1 2", BotWorkManageAction.PIN)
        assertEquals("/api/plugins/conduit_push/workstreams/W%2F1%202/pin", capturedPath)
    }

    @Test
    fun `answerQuestion posts approve, decline, dismiss, and choice payloads`() = runTest {
        repeat(4) { server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}""")) }
        val api = BotWorkApi(BotWorkTransport.fromDashboardHttp(http), usesConduitProfileParam = true)

        api.answerQuestion("furina", "P1", BotQuestionAnswer.Approve)
        assertEquals("/api/plugins/conduit_push/workstreams/P1/approve?conduit_profile=furina", server.takeRequest().path)

        api.answerQuestion("furina", "P1", BotQuestionAnswer.Decline)
        assertEquals("/api/plugins/conduit_push/workstreams/P1/decline?conduit_profile=furina", server.takeRequest().path)

        api.answerQuestion("furina", "P1", BotQuestionAnswer.Dismiss)
        assertEquals("/api/plugins/conduit_push/workstreams/P1/dismiss?conduit_profile=furina", server.takeRequest().path)

        api.answerQuestion("furina", "P1", BotQuestionAnswer.Choice("Roll back"))
        val req = server.takeRequest()
        assertEquals("/api/plugins/conduit_push/workstreams/P1/answer?conduit_profile=furina", req.path)
        val body = Json.parseToJsonElement(req.body.readUtf8()) as JsonObject
        assertEquals("Roll back", body["choice"]?.jsonPrimitive?.content)
    }

    @Test
    fun `fetchSettings and saveSettings talk to workstreams settings endpoint`() = runTest {
        val resp = """{"ok":true,"policy":"lookups","max_running":4,"max_running_limit":6,"after_restart":"continue","workstream_approvals":"chats"}"""
        server.enqueue(MockResponse().setResponseCode(200).setBody(resp))
        server.enqueue(MockResponse().setResponseCode(200).setBody(resp.replace("lookups", "strict")))

        val api = BotWorkApi(BotWorkTransport.fromDashboardHttp(http), usesConduitProfileParam = true)
        val loaded = api.fetchSettings("furina")
        assertEquals("/api/plugins/conduit_push/workstreams/settings?conduit_profile=furina", server.takeRequest().path)
        assertEquals(BotWorkPolicy.LOOKUPS, loaded.policy)

        val diff = loaded.copy(policy = BotWorkPolicy.STRICT).change(from = loaded)
        val saved = api.saveSettings("furina", diff)
        val postReq = server.takeRequest()
        assertEquals("POST", postReq.method)
        assertEquals("/api/plugins/conduit_push/workstreams/settings?conduit_profile=furina", postReq.path)
        assertEquals("""{"policy":"strict"}""", postReq.body.readUtf8())
        assertEquals(BotWorkPolicy.STRICT, saved.policy)
    }

    @Test
    fun `adoptVoiceJob truncates goal and result and callEnded posts chat and optional call`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true,"work":{"ref":"W5","kind":"workstream","from_call":"phone"}}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))

        val api = BotWorkApi(BotWorkTransport.fromDashboardHttp(http), usesConduitProfileParam = true)
        val adopted = api.adoptVoiceJob(
            profile = "furina",
            sessionId = "s1",
            title = "Check disk",
            via = "phone",
            goal = "g".repeat(2_500),
            chat = "botchat",
            result = "r".repeat(9_000),
            call = "call-42",
        )
        assertEquals("W5", adopted?.ref)
        val req1 = server.takeRequest()
        assertEquals("/api/plugins/conduit_push/workstreams/adopt?conduit_profile=furina", req1.path)
        val adoptBody = Json.parseToJsonElement(req1.body.readUtf8()) as JsonObject
        assertEquals(2_000, adoptBody["goal"]?.jsonPrimitive?.content?.length)
        assertEquals(8_000, adoptBody["result"]?.jsonPrimitive?.content?.length)
        assertEquals("botchat", adoptBody["chat"]?.jsonPrimitive?.content)
        assertEquals("call-42", adoptBody["call"]?.jsonPrimitive?.content)

        api.callEnded("furina", chat = "botchat", call = "call-42")
        val req2 = server.takeRequest()
        assertEquals("/api/plugins/conduit_push/workstreams/call-ended?conduit_profile=furina", req2.path)
        val endedBody = Json.parseToJsonElement(req2.body.readUtf8()) as JsonObject
        assertEquals("botchat", endedBody["chat"]?.jsonPrimitive?.content)
        assertEquals("call-42", endedBody["call"]?.jsonPrimitive?.content)
    }

    @Test
    fun `malformed responses throw BotWorkMalformedResponseException`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":false}"""))
        val api = BotWorkApi(BotWorkTransport.fromDashboardHttp(http), usesConduitProfileParam = true)
        try {
            api.fetchSnapshot("furina")
            fail("expected BotWorkMalformedResponseException")
        } catch (_: BotWorkMalformedResponseException) {
            // expected
        }

        try {
            api.act("furina", "", BotWorkAction.STOP)
            fail("expected BotWorkMalformedResponseException for empty ref")
        } catch (_: BotWorkMalformedResponseException) {
            // expected
        }
    }

    @Test
    fun `workstreamActMayHaveLanded and workstreamActRefusal match iOS verbatim`() {
        assertTrue(BotWorkApi.workstreamActMayHaveLanded(CancellationException("cancelled")))
        assertTrue(BotWorkApi.workstreamActMayHaveLanded(DashboardHttpException(0, "network")))
        assertTrue(BotWorkApi.workstreamActMayHaveLanded(DashboardHttpException(408, "timeout")))
        assertTrue(BotWorkApi.workstreamActMayHaveLanded(DashboardHttpException(502, "bad gateway")))
        assertTrue(BotWorkApi.workstreamActMayHaveLanded(DashboardHttpException(504, "gateway timeout")))
        assertTrue(BotWorkApi.workstreamActMayHaveLanded(SocketTimeoutException("timed out")))
        assertTrue(BotWorkApi.workstreamActMayHaveLanded(EOFException("eof")))
        assertTrue(BotWorkApi.workstreamActMayHaveLanded(SocketException("connection reset")))

        assertFalse(BotWorkApi.workstreamActMayHaveLanded(ConnectException("refused")))
        assertFalse(BotWorkApi.workstreamActMayHaveLanded(DashboardHttpException(400, "W1 is not running")))
        assertFalse(BotWorkApi.workstreamActMayHaveLanded(DashboardHttpException(409, "busy")))
        assertFalse(BotWorkApi.workstreamActMayHaveLanded(IOException("other")))

        assertEquals(
            "No answer from this bot's work. Its chat shows whether it went in.",
            BotWorkApi.workstreamActRefusal(DashboardHttpException(504, "Gateway Timeout")),
        )
        assertEquals(
            "W1 can't continue while it's running.",
            BotWorkApi.workstreamActRefusal(DashboardHttpException(409, "W1 can't continue while it's running.")),
        )
        assertEquals(
            "Couldn't reach this bot's work. Try again in a moment.",
            BotWorkApi.workstreamActRefusal(DashboardHttpException(500, "")),
        )
        assertEquals(
            "Couldn't reach this bot's work. Try again in a moment.",
            BotWorkApi.workstreamActRefusal(IOException("boom")),
        )
        assertEquals(
            "Already answered.",
            BotWorkApi.questionAnswerRefusal(DashboardHttpException(409, "Already answered.")),
        )
        assertEquals(
            "Couldn't reach this bot's work. Try again in a moment.",
            BotWorkApi.questionAnswerRefusal(IOException("boom")),
        )
    }

    @Test
    fun `act returns null when plugin answers ok true without work object`() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"ok":true}"""))
        val api = BotWorkApi(BotWorkTransport.fromDashboardHttp(http), usesConduitProfileParam = true)
        assertNull(api.act("furina", "W1", BotWorkAction.STOP))
    }
}
