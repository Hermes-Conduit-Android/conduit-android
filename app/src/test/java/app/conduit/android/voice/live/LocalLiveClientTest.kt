package app.conduit.android.voice.live

import app.conduit.android.net.DashboardHttpException
import app.conduit.android.push.DashboardRequest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class LocalLiveClientTest {

    private class FakeRequest(
        private val handler: (method: String, path: String, profile: String, body: JsonObject?) -> JsonObject,
    ) : DashboardRequest {
        var lastMethod = ""
        var lastPath = ""
        var lastProfile = ""

        override suspend fun request(
            method: String,
            path: String,
            profile: String,
            query: List<Pair<String, String>>,
            body: JsonObject?,
        ): JsonObject {
            lastMethod = method
            lastPath = path
            lastProfile = profile
            return handler(method, path, profile, body)
        }
    }

    @Test
    fun statusQueriesLocalLiveRouteAndMapsMissingAndDisabledPlugin() = runBlocking {
        val req = FakeRequest { _, _, _, _ ->
            buildJsonObject {
                put("available", true)
                put("model_name", "hermes-local")
                put("api_key", "secret-123")
                put("speech_server_url", "wss://speech.example/v1/realtime")
                put("drives_turns", true)
            }
        }
        val client = LocalLiveClient(req, { "bot-a" }) { "https://hermes.example" }
        val status = client.status()
        assertTrue(status.available)
        assertFalse(status.pluginMissing)
        assertFalse(status.pluginOff)
        assertEquals("GET", req.lastMethod)
        assertEquals(LocalLiveProtocol.STATUS_PATH, req.lastPath)
        assertEquals("bot-a", req.lastProfile)

        val missingClient = LocalLiveClient(
            FakeRequest { _, _, _, _ -> throw DashboardHttpException(404, "Not Found") },
            { "default" },
        )
        assertTrue(missingClient.status().pluginMissing)

        val offDetail = "The conduit_push plugin is turned off in this profile."
        val offClient = LocalLiveClient(
            FakeRequest { _, _, _, _ -> throw DashboardHttpException(404, offDetail) },
            { "default" },
        )
        val off = offClient.status()
        assertTrue(off.pluginOff)
        assertEquals(offDetail, off.reason)

        val errorClient = LocalLiveClient(
            FakeRequest { _, _, _, _ -> throw DashboardHttpException(502, "Bad Gateway") },
            { "default" },
        )
        try {
            errorClient.status()
            fail("Expected DashboardHttpException")
        } catch (e: DashboardHttpException) {
            assertEquals(502, e.status)
        }
    }

    @Test
    fun rotateKeyReturnsApiKeyAndRejectsEmptyOrFailedResponses() = runBlocking {
        val okReq = FakeRequest { _, _, _, _ ->
            buildJsonObject { put("api_key", "new-key-xyz") }
        }
        val okClient = LocalLiveClient(okReq, { "work" })
        assertEquals("new-key-xyz", okClient.rotateKey())
        assertEquals("POST", okReq.lastMethod)
        assertEquals(LocalLiveClient.KEY_PATH, okReq.lastPath)
        assertEquals("work", okReq.lastProfile)

        val emptyClient = LocalLiveClient(
            FakeRequest { _, _, _, _ -> buildJsonObject { put("api_key", "") } },
            { "work" },
        )
        try {
            emptyClient.rotateKey()
            fail("Expected LocalLiveClientException for empty key")
        } catch (e: LocalLiveClientException) {
            assertEquals("Your Hermes host didn't send a key.", e.message)
        }

        val httpErrorClient = LocalLiveClient(
            FakeRequest { _, _, _, _ -> throw DashboardHttpException(403, "Forbidden by policy") },
            { "work" },
        )
        try {
            httpErrorClient.rotateKey()
            fail("Expected LocalLiveClientException for HTTP error")
        } catch (e: LocalLiveClientException) {
            assertEquals("Could not make a new key: ${DashboardHttpException(403, "Forbidden by policy").userMessage}", e.message)
        }
    }
}
