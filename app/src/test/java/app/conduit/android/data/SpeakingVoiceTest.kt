package app.conduit.android.data

import app.conduit.android.net.AuthMode
import app.conduit.android.net.DashboardHttp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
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

/** Settings > Voice's per-bot speaking voice (Hermes `tts` config), after iOS HermesVoiceConfigurationService. */
@OptIn(ExperimentalCoroutinesApi::class)
class SpeakingVoiceTest {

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

    private fun api(): SpeakingVoiceApi = SpeakingVoiceApi(
        ProfileConfigApi(DashboardHttp(server.url("/").toString().trimEnd('/'), AuthMode.Token("tok"), client)),
    )

    private fun obj(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    // -- config parse -------------------------------------------------------

    @Test
    fun `an edge config reads provider and voice`() {
        val config = SpeakingVoiceConfig.parse(
            obj("""{"tts":{"provider":"edge","edge":{"voice":"zh-TW-HsiaoChenNeural"}}}"""),
        )
        assertEquals("edge", config.provider)
        assertEquals("zh-TW-HsiaoChenNeural", config.edgeVoice)
        assertNull(config.providerVoice)
        assertTrue(config.isEdgeProvider)
        assertEquals("zh-TW-HsiaoChenNeural", config.edgeSelectionId)
    }

    @Test
    fun `a missing tts section reads as Hermess Edge default voice`() {
        val config = SpeakingVoiceConfig.parse(obj("""{"model":"m"}"""))
        assertNull(config.provider)
        assertNull(config.edgeVoice)
        assertTrue(config.isEdgeProvider)
        assertEquals("en-US-AriaNeural", config.edgeSelectionId)
    }

    @Test
    fun `blank and non-string values read as unset`() {
        val config = SpeakingVoiceConfig.parse(
            obj("""{"tts":{"provider":"  ","edge":{"voice":7}}}"""),
        )
        assertNull(config.provider)
        assertNull(config.edgeVoice)
        assertTrue(config.isEdgeProvider)
    }

    @Test
    fun `a tts section that is not an object reads as unset`() {
        val config = SpeakingVoiceConfig.parse(obj("""{"tts":"edge"}"""))
        assertNull(config.provider)
        assertTrue(config.isEdgeProvider)
    }

    @Test
    fun `an unset provider keeps a configured edge voice`() {
        val config = SpeakingVoiceConfig.parse(
            obj("""{"tts":{"edge":{"voice":"en-US-GuyNeural"}}}"""),
        )
        assertTrue(config.isEdgeProvider)
        assertEquals("en-US-GuyNeural", config.edgeSelectionId)
    }

    @Test
    fun `a non-edge provider reads its own voice and disables edge`() {
        val config = SpeakingVoiceConfig.parse(
            obj("""{"tts":{"provider":"gemini","gemini":{"voice":"Kore"},"edge":{"voice":"en-US-AriaNeural"}}}"""),
        )
        assertEquals("gemini", config.provider)
        assertEquals("Kore", config.providerVoice)
        assertFalse(config.isEdgeProvider)
    }

    // -- write shape --------------------------------------------------------

    @Test
    fun `withEdgeVoice sets provider and voice and keeps everything else`() {
        val updated = SpeakingVoiceConfig.withEdgeVoice(
            obj("""{"model":"m","tts":{"enabled":true,"gemini":{"voice":"Kore"},"edge":{"speed":1}}}"""),
            "zh-CN-YunxiNeural",
        )
        assertEquals("m", updated["model"]!!.jsonPrimitive.content)
        val tts = updated["tts"]!!.jsonObject
        assertEquals("edge", tts["provider"]!!.jsonPrimitive.content)
        assertEquals(true, tts["enabled"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("Kore", tts["gemini"]!!.jsonObject["voice"]!!.jsonPrimitive.content)
        val edge = tts["edge"]!!.jsonObject
        assertEquals("zh-CN-YunxiNeural", edge["voice"]!!.jsonPrimitive.content)
        assertEquals(1, edge["speed"]!!.jsonPrimitive.content.toInt())
    }

    @Test
    fun `withEdgeVoice creates the tts section when missing`() {
        val updated = SpeakingVoiceConfig.withEdgeVoice(obj("""{"model":"m"}"""), "en-US-GuyNeural")
        val tts = updated["tts"]!!.jsonObject
        assertEquals("edge", tts["provider"]!!.jsonPrimitive.content)
        assertEquals("en-US-GuyNeural", tts["edge"]!!.jsonObject["voice"]!!.jsonPrimitive.content)
    }

    @Test
    fun `pick reads fresh, puts the config for the profile, and re-reads what landed`() = kotlinx.coroutines.runBlocking {
        server.enqueue(MockResponse().setBody("""{"tts":{"provider":"edge","edge":{"voice":"zh-TW-HsiaoChenNeural"}},"model":"m"}"""))
        server.enqueue(MockResponse().setBody("{}"))
        server.enqueue(MockResponse().setBody("""{"tts":{"provider":"edge","edge":{"voice":"zh-CN-YunxiNeural"}}}"""))

        val confirmed = api().pick("conduit-chan", "zh-CN-YunxiNeural")

        assertEquals("zh-CN-YunxiNeural", confirmed.edgeSelectionId)
        val get = server.takeRequest()
        assertEquals("GET", get.method)
        assertEquals("/api/config?profile=conduit-chan", get.path)
        val put = server.takeRequest()
        assertEquals("PUT", put.method)
        assertEquals("/api/config?profile=conduit-chan", put.path)
        val body = Json.parseToJsonElement(put.body.readUtf8()).jsonObject
        assertEquals("conduit-chan", body["profile"]!!.jsonPrimitive.content)
        val tts = body["config"]!!.jsonObject["tts"]!!.jsonObject
        assertEquals("edge", tts["provider"]!!.jsonPrimitive.content)
        assertEquals("zh-CN-YunxiNeural", tts["edge"]!!.jsonObject["voice"]!!.jsonPrimitive.content)
        assertEquals("m", body["config"]!!.jsonObject["model"]!!.jsonPrimitive.content)
        val reread = server.takeRequest()
        assertEquals("GET", reread.method)
        assertEquals("/api/config?profile=conduit-chan", reread.path)
    }

    @Test
    fun `pick for the default profile sends no query but keeps the profile in the body`() = kotlinx.coroutines.runBlocking {
        server.enqueue(MockResponse().setBody("""{"tts":{"provider":"edge"}}"""))
        server.enqueue(MockResponse().setBody("{}"))
        server.enqueue(MockResponse().setBody("""{"tts":{"provider":"edge","edge":{"voice":"en-US-AriaNeural"}}}"""))

        api().pick("default", "en-US-AriaNeural")

        assertEquals("/api/config", server.takeRequest().path)
        val put = server.takeRequest()
        assertEquals("/api/config", put.path)
        val body = Json.parseToJsonElement(put.body.readUtf8()).jsonObject
        assertEquals("default", body["profile"]!!.jsonPrimitive.content)
    }

    @Test
    fun `pick never writes over a config that did not come back as JSON`() = kotlinx.coroutines.runBlocking {
        server.enqueue(MockResponse().setBody("<html>sign in</html>"))

        val result = runCatching { api().pick("conduit-chan", "en-US-AriaNeural") }

        assertTrue(result.exceptionOrNull() is IOException)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `load reads the named profile config`() = kotlinx.coroutines.runBlocking {
        server.enqueue(MockResponse().setBody("""{"tts":{"provider":"edge","edge":{"voice":"ja-JP-NanamiNeural"}}}"""))

        val loaded = api().load("conduit-chan")

        assertEquals("ja-JP-NanamiNeural", loaded.edgeSelectionId)
        assertEquals("/api/config?profile=conduit-chan", server.takeRequest().path)
    }

    // -- catalog ------------------------------------------------------------

    @Test
    fun `the catalog ids are unique and hold the host and Hermes default voices`() {
        val ids = EdgeSpeakingVoices.catalog.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertTrue("zh-TW-HsiaoChenNeural" in ids)
        assertTrue("en-US-AriaNeural" in ids)
        // Synthesis-verified on the host 2026-12-12: YunJhe is listed by
        // edge_tts but fails every synth (NoAudioReceived) — never re-add.
        assertTrue("zh-CN-YunxiNeural" in ids)
        assertFalse("zh-TW-YunJheNeural" in ids)
        assertEquals("en-US-AriaNeural", EdgeSpeakingVoices.DEFAULT_VOICE_ID)
        assertEquals(EdgeSpeakingVoices.DEFAULT_VOICE_ID, EdgeSpeakingVoices.byId("en-US-AriaNeural")?.id)
        assertNull(EdgeSpeakingVoices.byId("xx-YY-NopeNeural"))
    }

    @Test
    fun `every catalog voice has a sample in its own language`() {
        for (voice in EdgeSpeakingVoices.catalog) {
            assertTrue("${voice.id} sample is blank", voice.sample.isNotBlank())
            if (voice.id.startsWith("zh-")) {
                assertFalse(
                    "${voice.id} sample has Latin letters: ${voice.sample}",
                    voice.sample.any { it in 'A'..'Z' || it in 'a'..'z' },
                )
            }
        }
    }

    // -- model (per bot) ----------------------------------------------------

    private fun edgeConfig(voice: String) = SpeakingVoiceConfig(
        provider = "edge",
        edgeVoice = voice,
        providerVoice = null,
    )

    private class FakeBackend(
        var loadedByProfile: Map<String, SpeakingVoiceConfig> = mapOf(
            "default" to SpeakingVoiceConfig("edge", "zh-TW-HsiaoChenNeural", null),
            "conduit-chan" to SpeakingVoiceConfig("edge", "en-GB-SoniaNeural", null),
            "mira" to SpeakingVoiceConfig(null, null, null),
        ),
    ) : SpeakingVoiceBackend {
        val loads = mutableListOf<String>()
        val picks = mutableListOf<Pair<String, String>>()
        var confirmed: SpeakingVoiceConfig? = null
        var failLoadProfiles: Set<String> = emptySet()
        var failPick = false
        var pickGate: CompletableDeferred<Unit>? = null

        override suspend fun load(profile: String): SpeakingVoiceConfig {
            loads += profile
            if (profile in failLoadProfiles) throw IOException("down")
            return loadedByProfile[profile]
                ?: throw IOException("unknown profile $profile")
        }

        override suspend fun pick(profile: String, voiceId: String): SpeakingVoiceConfig {
            picks += profile to voiceId
            pickGate?.await()
            if (failPick) throw IOException("refused")
            return confirmed ?: (loadedByProfile[profile] ?: edgeConfigFallback(profile))
                .copy(provider = "edge", edgeVoice = voiceId)
        }

        private fun edgeConfigFallback(profile: String) = SpeakingVoiceConfig("edge", "en-US-AriaNeural", null)
    }

    private class FakePreviewer : VoicePreviewer {
        val calls = mutableListOf<Pair<String, String>>()
        val completed = mutableListOf<Pair<String, String>>()
        var fail = false
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun preview(profile: String, text: String) {
            calls += profile to text
            if (fail) throw IOException("no audio")
            gate?.await()
            completed += profile to text
        }
    }

    private fun TestScope.model(
        fake: FakeBackend,
        initial: String = "default",
        roster: List<String> = listOf("default", "conduit-chan", "mira"),
        previewer: FakePreviewer = FakePreviewer(),
    ) = SpeakingVoiceModel(this, fake, previewer, initial) { roster }

    @Test
    fun `load reads the roster and opens on the active bot with its own voice`() = runTest {
        val fake = FakeBackend()
        val model = model(fake, initial = "conduit-chan")
        model.load()
        advanceUntilIdle()

        val state = model.state.value
        assertEquals(listOf("default", "conduit-chan", "mira"), state.profiles)
        assertFalse(state.rosterFallback)
        assertEquals("conduit-chan", state.selectedProfile)
        assertEquals(listOf("conduit-chan"), fake.loads)
        assertFalse(state.profileState.loading)
        assertFalse(state.profileState.loadFailed)
        assertTrue(state.canPick)
        assertEquals("en-GB-SoniaNeural", state.selectedVoiceId)
    }

    @Test
    fun `switching the selector re-reads that bot and shows no other bots voice`() = runTest {
        val fake = FakeBackend()
        val model = model(fake)
        model.load()
        advanceUntilIdle()
        assertEquals("zh-TW-HsiaoChenNeural", model.state.value.selectedVoiceId)

        model.select("conduit-chan")
        advanceUntilIdle()

        val state = model.state.value
        assertEquals("conduit-chan", state.selectedProfile)
        assertEquals(listOf("default", "conduit-chan"), fake.loads)
        assertEquals("en-GB-SoniaNeural", state.selectedVoiceId)
        assertEquals("zh-TW-HsiaoChenNeural", state.byProfile["default"]?.selectedVoiceId)
    }

    @Test
    fun `picking for one bot writes only that bot`() = runTest {
        val fake = FakeBackend()
        val model = model(fake)
        model.load()
        advanceUntilIdle()
        model.select("conduit-chan")
        advanceUntilIdle()

        model.pick("zh-CN-YunxiNeural")
        advanceUntilIdle()

        assertEquals(listOf("conduit-chan" to "zh-CN-YunxiNeural"), fake.picks)
        val state = model.state.value
        assertEquals("zh-CN-YunxiNeural", state.byProfile["conduit-chan"]?.selectedVoiceId)
        assertEquals("zh-TW-HsiaoChenNeural", state.byProfile["default"]?.selectedVoiceId)
        assertFalse(state.byProfile["default"]?.saveFailed ?: true)
    }

    @Test
    fun `a pick in flight lands on its own bot after switching`() = runTest {
        val fake = FakeBackend()
        val model = model(fake)
        model.load()
        advanceUntilIdle()

        model.pick("zh-CN-YunxiNeural")
        model.select("conduit-chan")
        advanceUntilIdle()

        val state = model.state.value
        assertEquals(listOf("default" to "zh-CN-YunxiNeural"), fake.picks)
        assertEquals("zh-CN-YunxiNeural", state.byProfile["default"]?.selectedVoiceId)
        assertEquals("en-GB-SoniaNeural", state.byProfile["conduit-chan"]?.selectedVoiceId)
        assertFalse(state.byProfile["conduit-chan"]?.saveFailed ?: true)
    }

    @Test
    fun `a pick the host refuses leaves that bots previous voice shown`() = runTest {
        val fake = FakeBackend().apply { failPick = true }
        val model = model(fake)
        model.load()
        advanceUntilIdle()
        model.select("conduit-chan")
        advanceUntilIdle()

        model.pick("zh-CN-YunxiNeural")
        advanceUntilIdle()

        val state = model.state.value
        assertEquals(listOf("conduit-chan" to "zh-CN-YunxiNeural"), fake.picks)
        assertEquals("en-GB-SoniaNeural", state.selectedVoiceId)
        assertTrue(state.profileState.saveFailed)
        assertNull(state.profileState.savingVoiceId)
        assertFalse(state.byProfile["default"]?.saveFailed ?: true)
        assertEquals("zh-TW-HsiaoChenNeural", state.byProfile["default"]?.selectedVoiceId)
    }

    @Test
    fun `a pick confirmed by the re-read becomes the selection`() = runTest {
        val fake = FakeBackend()
        val model = model(fake)
        model.load()
        advanceUntilIdle()

        model.pick("en-US-GuyNeural")
        advanceUntilIdle()

        assertEquals("en-US-GuyNeural", model.state.value.selectedVoiceId)
        assertFalse(model.state.value.profileState.saveFailed)
        assertNull(model.state.value.profileState.savingVoiceId)
    }

    @Test
    fun `a re-read with a different voice is a failed pick, reverting the selection`() = runTest {
        val fake = FakeBackend().apply {
            confirmed = SpeakingVoiceConfig("edge", "en-US-AriaNeural", null)
        }
        val model = model(fake)
        model.load()
        advanceUntilIdle()

        model.pick("en-US-GuyNeural")
        advanceUntilIdle()

        assertEquals("zh-TW-HsiaoChenNeural", model.state.value.selectedVoiceId)
        assertTrue(model.state.value.profileState.saveFailed)
    }

    @Test
    fun `a non-edge provider never picks`() = runTest {
        val fake = FakeBackend(
            loadedByProfile = mapOf(
                "default" to SpeakingVoiceConfig.parse(
                    obj("""{"tts":{"provider":"gemini","gemini":{"voice":"Kore"}}}"""),
                ),
            ),
        )
        val model = model(fake)
        model.load()
        advanceUntilIdle()

        assertFalse(model.state.value.canPick)
        assertNull(model.state.value.selectedVoiceId)
        model.pick("en-US-AriaNeural")
        advanceUntilIdle()
        assertTrue(fake.picks.isEmpty())
        assertFalse(model.state.value.profileState.saveFailed)
    }

    @Test
    fun `a host that cannot be read for a bot disables its picks only`() = runTest {
        val fake = FakeBackend().apply { failLoadProfiles = setOf("conduit-chan") }
        val model = model(fake)
        model.load()
        advanceUntilIdle()

        model.select("conduit-chan")
        advanceUntilIdle()

        assertTrue(model.state.value.profileState.loadFailed)
        assertFalse(model.state.value.canPick)
        model.pick("en-US-AriaNeural")
        advanceUntilIdle()
        assertTrue(fake.picks.isEmpty())
        assertFalse(model.state.value.byProfile["default"]?.loadFailed ?: true)
    }

    @Test
    fun `a roster that cannot be read falls back to the active bot alone`() = runTest {
        val fake = FakeBackend()
        val model = SpeakingVoiceModel(this, fake, FakePreviewer(), "conduit-chan") { throw IOException("down") }
        model.load()
        advanceUntilIdle()

        val state = model.state.value
        assertEquals(listOf("conduit-chan"), state.profiles)
        assertTrue(state.rosterFallback)
        assertEquals("en-GB-SoniaNeural", state.selectedVoiceId)
        assertTrue(state.canPick)
    }

    @Test
    fun `an unset voice selects nothing and picking the Hermes default writes it`() = runTest {
        val fake = FakeBackend()
        val model = model(fake, initial = "mira")
        model.load()
        advanceUntilIdle()

        val state = model.state.value
        assertNull(state.profileState.config?.edgeVoice)
        assertNull(state.selectedVoiceId)
        assertTrue(state.canPick)

        model.pick("en-US-AriaNeural")
        advanceUntilIdle()

        assertEquals(listOf("mira" to "en-US-AriaNeural"), fake.picks)
        val picked = model.state.value
        assertEquals("en-US-AriaNeural", picked.selectedVoiceId)
        assertEquals("en-US-AriaNeural", picked.profileState.config?.edgeVoice)
        assertFalse(picked.profileState.saveFailed)
    }

    @Test
    fun `picking the voice already in force writes nothing`() = runTest {
        val fake = FakeBackend()
        val model = model(fake)
        model.load()
        advanceUntilIdle()

        model.pick("zh-TW-HsiaoChenNeural")
        advanceUntilIdle()
        assertTrue(fake.picks.isEmpty())
    }

    // -- preview ------------------------------------------------------------

    @Test
    fun `a confirmed pick previews the sample exactly once, in that bots voice`() = runTest {
        val fake = FakeBackend()
        val previewer = FakePreviewer()
        val model = model(fake, previewer = previewer)
        model.load()
        advanceUntilIdle()

        model.pick("zh-CN-YunxiNeural")
        advanceUntilIdle()

        assertEquals(1, previewer.calls.size)
        assertEquals("default", previewer.calls.single().first)
        assertEquals(
            EdgeSpeakingVoices.byId("zh-CN-YunxiNeural")?.sample,
            previewer.calls.single().second,
        )
        assertEquals(previewer.calls, previewer.completed)
        assertNull(model.state.value.profileState.previewingVoiceId)
        assertFalse(model.state.value.profileState.previewFailed)
        assertEquals("zh-CN-YunxiNeural", model.state.value.selectedVoiceId)
    }

    @Test
    fun `a refused pick never previews`() = runTest {
        val fake = FakeBackend().apply { failPick = true }
        val previewer = FakePreviewer()
        val model = model(fake, previewer = previewer)
        model.load()
        advanceUntilIdle()

        model.pick("zh-CN-YunxiNeural")
        advanceUntilIdle()

        assertTrue(previewer.calls.isEmpty())
        assertTrue(model.state.value.profileState.saveFailed)
        assertFalse(model.state.value.profileState.previewFailed)
    }

    @Test
    fun `a mismatched re-read never previews`() = runTest {
        val fake = FakeBackend().apply {
            confirmed = SpeakingVoiceConfig("edge", "en-US-AriaNeural", null)
        }
        val previewer = FakePreviewer()
        val model = model(fake, previewer = previewer)
        model.load()
        advanceUntilIdle()

        model.pick("en-US-GuyNeural")
        advanceUntilIdle()

        assertTrue(previewer.calls.isEmpty())
        assertTrue(model.state.value.profileState.saveFailed)
        assertFalse(model.state.value.profileState.previewFailed)
    }

    @Test
    fun `a failed preview keeps the saved selection and flags only the preview`() = runTest {
        val fake = FakeBackend()
        val previewer = FakePreviewer().apply { fail = true }
        val model = model(fake, previewer = previewer)
        model.load()
        advanceUntilIdle()

        model.pick("zh-CN-YunxiNeural")
        advanceUntilIdle()

        val slice = model.state.value.profileState
        assertEquals("zh-CN-YunxiNeural", slice.selectedVoiceId)
        assertFalse(slice.saveFailed)
        assertTrue(slice.previewFailed)
        assertNull(slice.previewingVoiceId)
    }

    @Test
    fun `tapping the saved voice replays its sample without writing`() = runTest {
        val fake = FakeBackend()
        val previewer = FakePreviewer()
        val model = model(fake, previewer = previewer)
        model.load()
        advanceUntilIdle()

        model.pick("zh-TW-HsiaoChenNeural")
        advanceUntilIdle()
        model.pick("zh-TW-HsiaoChenNeural")
        advanceUntilIdle()

        assertTrue(fake.picks.isEmpty())
        assertEquals(2, previewer.calls.size)
        assertTrue(previewer.calls.all { it.first == "default" })
    }

    @Test
    fun `switching bots mid-preview drops the old bots sample`() = runTest {
        val fake = FakeBackend()
        val previewer = FakePreviewer().apply { gate = CompletableDeferred() }
        val model = model(fake, previewer = previewer)
        model.load()
        advanceUntilIdle()

        model.pick("zh-CN-YunxiNeural")
        advanceUntilIdle()
        assertEquals("zh-CN-YunxiNeural", model.state.value.profileState.previewingVoiceId)

        model.select("conduit-chan")
        advanceUntilIdle()
        previewer.gate?.complete(Unit)
        advanceUntilIdle()

        val state = model.state.value
        assertTrue(previewer.completed.isEmpty())
        assertNull(state.byProfile["default"]?.previewingVoiceId)
        assertFalse(state.byProfile["default"]?.previewFailed ?: true)
        assertEquals("zh-CN-YunxiNeural", state.byProfile["default"]?.selectedVoiceId)
        assertEquals("en-GB-SoniaNeural", state.byProfile["conduit-chan"]?.selectedVoiceId)
        assertNull(state.byProfile["conduit-chan"]?.previewingVoiceId)
    }

    @Test
    fun `a pick confirmed after a bot switch lands without previewing`() = runTest {
        val fake = FakeBackend().apply { pickGate = CompletableDeferred() }
        val previewer = FakePreviewer()
        val model = model(fake, previewer = previewer)
        model.load()
        advanceUntilIdle()

        model.pick("zh-CN-YunxiNeural")
        model.select("conduit-chan")
        fake.pickGate?.complete(Unit)
        advanceUntilIdle()

        val state = model.state.value
        assertEquals("zh-CN-YunxiNeural", state.byProfile["default"]?.selectedVoiceId)
        assertTrue(previewer.calls.isEmpty())
        assertEquals("en-GB-SoniaNeural", state.byProfile["conduit-chan"]?.selectedVoiceId)
        assertNull(state.byProfile["conduit-chan"]?.previewingVoiceId)
    }

    @Test
    fun `stopping previews clears the playing row and plays nothing more`() = runTest {
        val fake = FakeBackend()
        val previewer = FakePreviewer().apply { gate = CompletableDeferred() }
        val model = model(fake, previewer = previewer)
        model.load()
        advanceUntilIdle()

        model.pick("zh-TW-HsiaoChenNeural")
        advanceUntilIdle()
        assertEquals("zh-TW-HsiaoChenNeural", model.state.value.profileState.previewingVoiceId)

        model.stopPreview()
        assertNull(model.state.value.profileState.previewingVoiceId)
        previewer.gate?.complete(Unit)
        advanceUntilIdle()
        assertTrue(previewer.completed.isEmpty())
        assertFalse(model.state.value.profileState.previewFailed)
    }
}
