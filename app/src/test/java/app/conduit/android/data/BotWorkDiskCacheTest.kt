package app.conduit.android.data

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class BotWorkDiskCacheTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("bot-work-disk-cache-test").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun sampleWorkstreamsJson(
        bot: String = "Furina",
        sessionId: String = "ws-session-1",
        callSessionId: String = "voice-job-1",
    ): String = """
        {
          "ok": true,
          "policy": "lookups",
          "bot": "$bot",
          "counts": {"working": 1, "needs_you": 0, "questions": 0, "ready": 0, "background": 0},
          "workstream_sessions": ["$sessionId", "resolved-ws-9"],
          "work": [
            {
              "ref": "W1",
              "kind": "workstream",
              "status": "running",
              "title": "Build index",
              "session_id": "$sessionId",
              "updated_at": 1700000100.0
            },
            {
              "ref": "W2",
              "kind": "workstream",
              "status": "running",
              "title": "Voice job",
              "session_id": "$callSessionId",
              "from_call": "phone",
              "updated_at": 1700000200.0
            }
          ]
        }
    """.trimIndent()

    @Test
    fun `stores and reads raw JSON isolated by dashboard and profile`() {
        var activeDashboard = "https://Host-A.example/"
        val cache = BotWorkDiskCache(tempDir) { activeDashboard }

        val rawFurina = sampleWorkstreamsJson(bot = "Furina", sessionId = "ws-a1")
        val rawDefault = sampleWorkstreamsJson(bot = "Main", sessionId = "ws-a0")
        cache.write("furina", rawFurina)
        cache.write("default", rawDefault)

        // Trailing slash / case differences normalize to the same dashboard scope.
        activeDashboard = "https://host-a.example"
        assertEquals(rawFurina, cache.read("furina"))
        assertEquals(rawDefault, cache.read("default"))
        assertNull(cache.read("nahida"))

        // Switching dashboards isolates snapshots completely.
        activeDashboard = "https://host-b.example"
        assertNull(cache.read("furina"))
        val rawOther = sampleWorkstreamsJson(bot = "Furina B", sessionId = "ws-b1")
        cache.write("furina", rawOther)
        assertEquals(rawOther, cache.read("furina"))

        // Switching back preserves host A's cached data.
        activeDashboard = "https://host-a.example"
        assertEquals(rawFurina, cache.read("furina"))
    }

    @Test
    fun `corrupt file is deleted and reads as null`() {
        val cache = BotWorkDiskCache(tempDir) { "dash-1" }
        cache.write("default", sampleWorkstreamsJson())

        val jsonFiles = tempDir.walkTopDown().filter { it.isFile && it.name.endsWith(".json") }.toList()
        assertEquals(1, jsonFiles.size)
        jsonFiles.single().writeText("{not valid json")

        assertNull(cache.read("default"))
        assertFalse(jsonFiles.single().exists())
    }

    @Test
    fun `blank dashboard id is a safe no-op`() {
        val cache = BotWorkDiskCache(tempDir) { "   " }
        cache.write("default", sampleWorkstreamsJson())
        assertNull(cache.read("default"))
        assertTrue(tempDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `remove, wipeDashboard, and wipeAll clear expected scopes`() {
        var activeDashboard = "dash-a"
        val cache = BotWorkDiskCache(tempDir) { activeDashboard }

        cache.write("default", sampleWorkstreamsJson(bot = "A-default"))
        cache.write("furina", sampleWorkstreamsJson(bot = "A-furina"))
        activeDashboard = "dash-b"
        cache.write("furina", sampleWorkstreamsJson(bot = "B-furina"))

        activeDashboard = "dash-a"
        cache.remove("default")
        assertNull(cache.read("default"))
        assertNotNull(cache.read("furina"))

        cache.wipeDashboard("dash-a")
        assertNull(cache.read("furina"))

        activeDashboard = "dash-b"
        assertNotNull(cache.read("furina"))

        cache.wipeAll()
        assertNull(cache.read("furina"))
    }

    @Test
    fun `BotWorkStore hydrateFromCache restores isKept snapshot and live refresh updates cache`() = runBlocking {
        val cache = BotWorkDiskCache(tempDir) { "dash-live" }
        cache.write("furina", sampleWorkstreamsJson(bot = "Furina Cached", sessionId = "ws-cached-1"))

        val liveRaw = sampleWorkstreamsJson(bot = "Furina Live", sessionId = "ws-live-2")
        val liveJson = Json.parseToJsonElement(liveRaw) as JsonObject
        val api = BotWorkApi(
            transport = BotWorkTransport { _, _, _, _, _, _ -> liveJson },
        )

        val store = BotWorkStore(
            api = api,
            cache = cache,
            isConnected = { true },
            servesWorkstreams = { true },
        )

        val hydrated = store.hydrateFromCache("furina")
        assertNotNull(hydrated)
        assertTrue(hydrated!!.isKept)
        assertEquals("Furina Cached", hydrated.botName)
        assertTrue(store.isWorkstreamSession("ws-cached-1"))
        assertTrue(store.isWorkstreamSession("resolved-ws-9"))
        // Voice call jobs (from_call) must remain excluded from unlisted workstream IDs.
        assertFalse(store.isWorkstreamSession("voice-job-1"))

        store.refresh("furina")
        val fresh = store.snapshot("furina")
        assertNotNull(fresh)
        assertFalse(fresh!!.isKept)
        assertEquals("Furina Live", fresh.botName)
        assertTrue(store.isWorkstreamSession("ws-live-2"))

        // Subsequent cold-start store hydrates the updated snapshot from disk.
        val coldStore = BotWorkStore(cache = cache)
        val rehydrated = coldStore.hydrateFromCache("furina")
        assertNotNull(rehydrated)
        assertTrue(rehydrated!!.isKept)
        assertEquals("Furina Live", rehydrated.botName)
        assertTrue(coldStore.isWorkstreamSession("ws-live-2"))
    }
}
