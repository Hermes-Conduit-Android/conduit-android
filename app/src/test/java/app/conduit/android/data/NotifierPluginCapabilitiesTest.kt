package app.conduit.android.data

import app.conduit.android.net.AuthMode
import app.conduit.android.net.DashboardHttp
import app.conduit.android.net.DashboardHttpException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class NotifierPluginCapabilitiesTest {

    private fun json(raw: String): JsonObject =
        Json.parseToJsonElement(raw) as JsonObject

    @Test
    fun `parse extracts all workstream capabilities and runtime metadata`() {
        val parsed = NotifierPluginCapabilities.parse(
            json(
                """
                {
                  "ok": true,
                  "version": "0.235.0",
                  "loaded_version": "0.234.0",
                  "restart_needed": true,
                  "boot_id": "boot-42",
                  "name": "  Atlas  ",
                  "degraded": ["workstream-recovery", "workspace-files", "workstream-recovery"],
                  "capabilities": [
                    "bot-workstreams",
                    "bot-work-settings",
                    "dashboard-profiles",
                    "waiting-list",
                    "hermes-calls",
                    "pulse",
                    "bot-directory",
                    "work-adopt",
                    "work-call-ended"
                  ]
                }
                """.trimIndent(),
            ),
        )

        assertTrue(parsed.state is NotifierPluginCapabilities.State.Reported)
        assertEquals("0.235.0", parsed.version)
        assertEquals("0.234.0", parsed.loadedVersion)
        assertEquals("0.234.0", parsed.runningVersion)
        assertTrue(parsed.restartNeeded)
        assertEquals("boot-42", parsed.bootId)
        assertEquals("Atlas", parsed.hermesName)
        assertEquals(listOf("workstream-recovery", "workspace-files"), parsed.degraded)

        assertTrue(parsed.servesBotWorkstreams)
        assertTrue(parsed.servesBotWorkSettings)
        assertTrue(parsed.usesConduitProfileParam)
        assertTrue(parsed.servesWaitingList)
        assertTrue(parsed.mayServe(NotifierPluginCapabilities.CAPABILITY_HERMES_CALLS))
        assertTrue(parsed.mayServe(NotifierPluginCapabilities.CAPABILITY_PULSE))
        assertTrue(parsed.mayServe(NotifierPluginCapabilities.CAPABILITY_BOT_DIRECTORY))
        assertTrue(parsed.servesWorkAdopt)
        assertTrue(parsed.servesWorkCallEnded)
        assertEquals("conduit_profile", parsed.dashboardProfileParameter)
    }

    @Test
    fun `missing capabilities default false and profile param falls back to profile`() {
        val parsed = NotifierPluginCapabilities.parse(
            json("""{"ok": true, "version": "0.10.0", "capabilities": ["waiting-list"]}"""),
        )

        assertFalse(parsed.servesBotWorkstreams)
        assertFalse(parsed.servesBotWorkSettings)
        assertFalse(parsed.usesConduitProfileParam)
        assertTrue(parsed.servesWaitingList)
        assertFalse(parsed.servesWorkAdopt)
        assertFalse(parsed.servesWorkCallEnded)
        assertEquals("profile", parsed.dashboardProfileParameter)
        assertFalse(parsed.mightSupport("bot-workstreams"))
        assertFalse(parsed.mayServe("bot-workstreams"))
        assertFalse(parsed.mayServe(NotifierPluginCapabilities.CAPABILITY_PULSE))
        assertFalse(parsed.mayServe(NotifierPluginCapabilities.CAPABILITY_BOT_DIRECTORY))
        assertTrue(parsed.mayServe("waiting-list"))
    }

    @Test
    fun `unknown and predatesCapabilities states obey reports mightSupport and mayServe semantics`() {
        val unknown = NotifierPluginCapabilities(state = NotifierPluginCapabilities.State.Unknown)
        assertFalse(unknown.reports("bot-workstreams"))
        assertTrue(unknown.mightSupport("bot-workstreams"))
        assertTrue(unknown.mayServe("bot-workstreams"))
        assertEquals("profile", unknown.dashboardProfileParameter)

        val predates = NotifierPluginCapabilities(state = NotifierPluginCapabilities.State.PredatesCapabilities)
        assertFalse(predates.reports("bot-workstreams"))
        assertTrue(predates.mightSupport("bot-workstreams"))
        assertFalse(predates.mayServe("bot-workstreams"))

        assertEquals(
            NotifierPluginCapabilities.State.PredatesCapabilities,
            NotifierPluginCapabilities.stateFromError(DashboardHttpException(404, "Not found")),
        )
        assertEquals(
            NotifierPluginCapabilities.State.PredatesCapabilities,
            NotifierPluginCapabilities.stateFromError(DashboardHttpException(405, "Method not allowed")),
        )
        assertEquals(
            NotifierPluginCapabilities.State.Unknown,
            NotifierPluginCapabilities.stateFromError(DashboardHttpException(500, "Server error")),
        )
        assertEquals(
            NotifierPluginCapabilities.State.Unknown,
            NotifierPluginCapabilities.stateFromError(IOException("timeout")),
        )
    }

    @Test
    fun `parse returns unknown when ok is false or capabilities missing`() {
        assertEquals(
            NotifierPluginCapabilities.State.Unknown,
            NotifierPluginCapabilities.parse(json("""{"ok": false, "capabilities": ["bot-workstreams"]}""")).state,
        )
        assertEquals(
            NotifierPluginCapabilities.State.Unknown,
            NotifierPluginCapabilities.parse(json("""{"ok": true}""")).state,
        )
    }

    @Test
    fun `voiceJobAdoptVia gates on work-adopt capability and non-empty session id`() {
        val withoutAdopt = NotifierPluginCapabilities.reported(setOf("bot-workstreams"))
        val withAdopt = NotifierPluginCapabilities.reported(setOf("work-adopt"))

        assertNull(Connection.voiceJobAdoptVia(withoutAdopt, "sess-1", fromWatch = false))
        assertNull(Connection.voiceJobAdoptVia(withAdopt, "", fromWatch = false))
        assertEquals("phone", Connection.voiceJobAdoptVia(withAdopt, "sess-1", fromWatch = false))
        assertEquals("watch", Connection.voiceJobAdoptVia(withAdopt, "sess-1", fromWatch = true))
    }

    @Test
    fun `BotWorkApi switches between conduit_profile and profile dynamically and omits default`() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val emptyWork = """{"ok": true, "policy": "open", "work": []}"""
            server.enqueue(MockResponse().setBody(emptyWork))
            server.enqueue(MockResponse().setBody(emptyWork))
            server.enqueue(MockResponse().setBody(emptyWork))

            var caps = NotifierPluginCapabilities.reported(setOf("bot-workstreams"))
            val http = DashboardHttp(server.url("/").toString().trimEnd('/'), AuthMode.Token("test-token"), OkHttpClient())
            val api = BotWorkApi(
                transport = BotWorkTransport.fromDashboardHttp(http),
                usesConduitProfileParam = { caps.usesConduitProfileParam },
            )

            // 1. Without dashboard-profiles -> ?profile=furina
            api.fetchSnapshot("furina")
            assertEquals("/api/plugins/conduit_push/workstreams?profile=furina", server.takeRequest().path)

            // 2. With dashboard-profiles -> ?conduit_profile=furina
            caps = NotifierPluginCapabilities.reported(setOf("bot-workstreams", "dashboard-profiles"))
            api.fetchSnapshot("furina")
            assertEquals("/api/plugins/conduit_push/workstreams?conduit_profile=furina", server.takeRequest().path)

            // 3. Default profile -> omits query parameter completely
            api.fetchSnapshot("default")
            assertEquals("/api/plugins/conduit_push/workstreams", server.takeRequest().path)
        } finally {
            server.shutdown()
        }
    }
}
