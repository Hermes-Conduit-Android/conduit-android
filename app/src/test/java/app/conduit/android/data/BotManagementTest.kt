package app.conduit.android.data

import app.conduit.android.proto.BotProfile
import app.conduit.android.proto.BotRosterParse
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

class BotManagementTest {

    // --- profile id ---

    @Test
    fun `a plain name slugs to lowercase with dashes`() {
        assertEquals("research-buddy", BotProfileSlug.slug("Research Buddy"))
        assertEquals("a-b", BotProfileSlug.slug("  a   b  "))
        assertEquals("cafe", BotProfileSlug.slug("Café"))
    }

    @Test
    fun `a CJK name never slugs to empty`() {
        val slug = BotProfileSlug.slug("樂洋")
        assertTrue(slug.isNotEmpty())
        assertTrue(BotProfileSlug.isValid(slug))
        assertEquals("u6a02-u6d0b", slug)
    }

    @Test
    fun `the slug is cut at a token boundary within 64`() {
        val slug = BotProfileSlug.slug("word ".repeat(30))
        assertTrue(slug.length <= 64)
        assertFalse(slug.endsWith("-"))
        assertTrue(BotProfileSlug.isValid(slug))
    }

    @Test
    fun `validity follows the profile id rule`() {
        assertTrue(BotProfileSlug.isValid("a"))
        assertTrue(BotProfileSlug.isValid("a_b-9"))
        assertFalse(BotProfileSlug.isValid(""))
        assertFalse(BotProfileSlug.isValid("-a"))
        assertFalse(BotProfileSlug.isValid("A"))
        assertFalse(BotProfileSlug.isValid("a".repeat(65)))
    }

    @Test
    fun `the title is empty when the name already reads as the id`() {
        assertEquals("", BotProfileSlug.title("research"))
        assertEquals("Research Buddy", BotProfileSlug.title(" Research Buddy "))
    }

    // --- color ---

    @Test
    fun `swatches are twelve evenly spaced hues`() {
        assertEquals(12, BotAvatarColor.swatches.size)
        assertEquals("hsl(0 68% 58%)", BotAvatarColor.swatches.first())
        assertEquals("hsl(330 68% 58%)", BotAvatarColor.swatches.last())
    }

    @Test
    fun `hsl and hex colors parse`() {
        val red = BotAvatarColor.rgb("hsl(0 100% 50%)")!!
        assertEquals(1.0, red.red, 1e-9)
        assertEquals(0.0, red.green, 1e-9)
        val hex = BotAvatarColor.rgb("#8b5cf6")!!
        assertEquals(0x8b / 255.0, hex.red, 1e-9)
        assertEquals(BotAvatarColor.rgb("#fff"), BotAvatarColor.rgb("#ffffff"))
        assertNull(BotAvatarColor.rgb("tomato"))
        assertNotNull(BotAvatarColor.rgb("hsla(120, 50%, 50%, 0.5)"))
    }

    @Test
    fun `the fallback color is Desktop's name hash and violet for default`() {
        assertEquals(BotAvatarColor.rgb("#8b5cf6"), BotAvatarColor.fallbackRgb("default"))
        // hash("a") = 97, 97 % 360 = 97
        assertEquals(BotAvatarColor.hslToRgb(97.0, 0.68, 0.58), BotAvatarColor.fallbackRgb("a"))
    }

    // --- ui_meta ---

    @Test
    fun `a merge keeps other clients' fields, applies the patch and strips dead keys`() {
        val existing = json("""{"title":"Old","sections":["x"],"image":"data:...","chat":"abc","pinned":true}""")
        val merged = BotMetaPatch.merged(
            existing,
            mapOf("title" to JsonPrimitive("New"), "pinned" to null, "color" to JsonPrimitive("#fff")),
        )
        assertEquals("New", merged["title"]!!.let { (it as JsonPrimitive).content })
        assertNotNull(merged["sections"])
        assertNull(merged["image"])
        assertNull(merged["chat"])
        assertNull(merged["pinned"])
        assertEquals("#fff", (merged["color"] as JsonPrimitive).content)
    }

    @Test
    fun `a duplicate takes the first free number and cuts the base to fit`() {
        assertEquals("bot-2", BotDuplicate.name("bot", listOf("bot")))
        assertEquals("bot-3", BotDuplicate.name("bot", listOf("bot", "Bot-2")))
        val long = "x".repeat(64)
        assertEquals("x".repeat(62) + "-2", BotDuplicate.name(long, listOf(long)))
        assertNull(BotDuplicate.name("b", (2..99).map { "b-$it" }))
    }

    @Test
    fun `a duplicate's look drops created, hidden and pinned and says copy`() {
        val source = BotProfile(
            name = "ada",
            botTitle = "Ada",
            botMeta = json("""{"title":"Ada","created":5,"hidden":true,"pinned":true,"imageKind":"photo","color":"#123456"}"""),
        )
        val meta = BotDuplicate.meta(source)
        assertEquals("Ada (copy)", (meta["title"] as JsonPrimitive).content)
        assertNull(meta["created"]); assertNull(meta["hidden"]); assertNull(meta["pinned"])
        assertEquals("photo", (meta["imageKind"] as JsonPrimitive).content)
        assertNull(BotDuplicate.meta(source, photoCopied = false)["imageKind"])
        val params = BotDuplicate.createParams("ada-2", source.copy(profileDescription = "helps"))
        assertEquals("ada", (params["clone_from"] as JsonPrimitive).content)
        assertEquals("helps", (params["description"] as JsonPrimitive).content)
    }

    @Test
    fun `a configure answer reads as persisted, conflict, failed or unsupported`() {
        assertEquals(BotMetaWriteOutcome.Persisted, BotMetaWriteOutcome.of(json("""{"applied":{"ui_meta":true}}""")))
        assertEquals(
            BotMetaWriteOutcome.Conflict,
            BotMetaWriteOutcome.of(json("""{"applied":{"ui_meta":false,"ui_meta_conflicts":{"hermes-bots":3}}}""")),
        )
        assertEquals(BotMetaWriteOutcome.Failed, BotMetaWriteOutcome.of(json("""{"applied":{"ui_meta":false}}""")))
        assertEquals(BotMetaWriteOutcome.Unsupported, BotMetaWriteOutcome.of(json("""{"ok":true}""")))
        assertEquals(
            listOf("soul"),
            BotConfigureSections.failed(json("""{"applied":{"soul":false,"description":true}}"""), listOf("description", "soul")),
        )
    }

    // --- SOUL ---

    @Test
    fun `a new bot's SOUL is its identity, with the protocol only when the server does not inject it`() {
        val roster = listOf(BotProfile(name = "ada", profileDescription = "math"), BotProfile(name = "hid", isHiddenByMeta = true))
        val injected = BotSoul.compose("kai", "Kai", "does things", "", true, roster)
        assertTrue(injected.startsWith("# Kai\n\n**Mission:** does things\n\nYou are Kai, a persistent named agent (profile `kai`)"))
        assertFalse(injected.contains(BotSoul.PROTOCOL_HEADING))
        val plain = BotSoul.compose("kai", "", "", "", false, roster)
        assertTrue(plain.startsWith("# kai\n\nYou are kai"))
        assertTrue(plain.contains(BotSoul.PROTOCOL_HEADING))
        assertTrue(plain.contains("- `ada` — math"))
        assertFalse(plain.contains("`hid`"))
        // A custom SOUL stays as written when the server injects, or already has the section.
        assertEquals("mine", BotSoul.compose("kai", "", "", " mine ", true, roster))
        assertTrue(BotSoul.compose("kai", "", "", "mine", false, roster).endsWith("- `ada` — math"))
    }

    // --- pictures ---

    @Test
    fun `a get_asset answer decodes its data URL`() {
        val bytes = byteArrayOf(1, 2, 3, 4)
        val result = buildJsonObject {
            put("found", true)
            put("data", BotAvatarImage.dataUrl(bytes))
        }
        assertTrue(bytes.contentEquals(BotAvatarImage.imageData(result)!!))
        assertNull(BotAvatarImage.imageData(json("""{"found":false}""")))
        assertNull(BotAvatarImage.imageData(json("""{"found":true,"data":"data:image/png,abc"}""")))
        assertNull(BotAvatarImage.imageData(json("""{"found":true}""")))
    }

    @Test
    fun `a picture is cropped to its center square`() {
        assertEquals(Triple(100, 0, 200), BotAvatarImage.centerCrop(400, 200))
        assertEquals(Triple(0, 50, 100), BotAvatarImage.centerCrop(100, 200))
        assertNull(BotAvatarImage.centerCrop(0, 10))
    }

    // --- capabilities ---

    private val describe = json(
        """{"description":"d","soul":"s","model":{"provider":"p","default":"m"},
        "skills":[{"name":"zed","enabled":true},{"name":"Alpha","enabled":false,"label":"A"}],
        "toolsets":[{"name":"web","enabled":true,"tool_count":3},{"name":"files","enabled":true}],
        "mcp_servers":[{"name":"gh"}],"toolsets_pinned":false}""",
    )

    @Test
    fun `describe reads the editor snapshot`() {
        val details = BotProfileDetails.parse(describe)!!
        assertEquals("s", details.soul)
        assertEquals("p", details.provider)
        assertEquals("m", details.model)
        assertEquals(listOf("Alpha", "zed"), details.capabilities.skills.map { it.name })
        assertEquals(3, details.capabilities.toolsets.first().toolCount)
        // An MCP entry without the flag is on.
        assertTrue(details.capabilities.mcpServers.single().enabled)
        assertEquals("1 of 2 on", BotCapabilities.onSummary(details.capabilities.skills))
        assertNull(BotCapabilities.onSummary(emptyList()))
    }

    @Test
    fun `only changed sections are written, and all toolsets on clear the pin`() {
        val original = BotProfileDetails.parse(describe)!!.capabilities
        assertTrue(BotCapabilities.configureParams(original, original).isEmpty())

        val skillOff = original.setEnabled(BotCapabilities.Kind.Skills, "zed", false)
        val params = BotCapabilities.configureParams(original, skillOff)
        assertEquals(listOf("skills"), BotCapabilities.appliedSections(params))
        assertEquals(listOf("Alpha", "zed"), (params["disabled_skills"] as kotlinx.serialization.json.JsonArray).map { (it as JsonPrimitive).content })

        // Turning one tool off lists the ones left on; the last one on stays on.
        val oneTool = original.setEnabled(BotCapabilities.Kind.Toolsets, "web", false)
        assertEquals(listOf("files"), (BotCapabilities.configureParams(original, oneTool)["enabled_toolsets"] as kotlinx.serialization.json.JsonArray).map { (it as JsonPrimitive).content })
        assertEquals(oneTool, oneTool.setEnabled(BotCapabilities.Kind.Toolsets, "files", false))

        // Everything back on from an unpinned profile writes an empty list (the default).
        val back = oneTool.setEnabled(BotCapabilities.Kind.Toolsets, "web", true)
        assertEquals(original.toolsets, back.toolsets)
        val fromOff = oneTool
        val unpinned = BotCapabilities.configureParams(fromOff.copy(toolsetsPinned = false), back)
        assertTrue((unpinned["enabled_toolsets"] as kotlinx.serialization.json.JsonArray).isEmpty())
        val pinned = BotCapabilities.configureParams(fromOff.copy(toolsetsPinned = true), back)
        assertEquals(2, (pinned["enabled_toolsets"] as kotlinx.serialization.json.JsonArray).size)

        val mcpOff = original.setEnabled(BotCapabilities.Kind.McpServers, "gh", false)
        assertTrue((BotCapabilities.configureParams(original, mcpOff)["enabled_mcp_servers"] as kotlinx.serialization.json.JsonArray).isEmpty())
    }

    @Test
    fun `taking applied sections keeps the rest as they were`() {
        val original = BotProfileDetails.parse(describe)!!.capabilities
        val edited = original.setEnabled(BotCapabilities.Kind.Skills, "zed", false)
            .setEnabled(BotCapabilities.Kind.McpServers, "gh", false)
        val taken = original.taking(listOf("skills"), edited)
        assertFalse(taken.skills.first { it.name == "zed" }.enabled)
        assertTrue(taken.mcpServers.single().enabled)
    }

    // --- create request ---

    @Test
    fun `a create sends the name, SOUL, clone source and a model only with both halves`() {
        val draft = BotEditorDraft(cloneFrom = "default", provider = "p", model = "m", shareAuth = false, noSkills = true)
        val params = BotCreateRequest.params("kai", "does", "# Kai", draft)
        assertEquals("kai", (params["name"] as JsonPrimitive).content)
        assertEquals("default", (params["clone_from"] as JsonPrimitive).content)
        assertEquals(false, (params["share_auth"] as JsonPrimitive).booleanOrNull)
        assertEquals(true, (params["no_skills"] as JsonPrimitive).booleanOrNull)
        assertEquals("m", (params["model"] as JsonPrimitive).content)
        val fresh = BotCreateRequest.params("kai", "", "", BotEditorDraft(cloneFrom = "", provider = "p"))
        assertNull(fresh["clone_from"]); assertNull(fresh["model"]); assertNull(fresh["provider"])

        assertTrue(BotCreateRequest.modelPinned(fresh, json("""{"model_set":false}""")))
        assertFalse(BotCreateRequest.modelPinned(params, json("""{"model_set":false}""")))
        assertTrue(BotCreateRequest.modelPinned(params, json("""{}""")))
    }

    @Test
    fun `reasoning is written only when picked or changed`() {
        assertNull(BotEditorDraft().reasoningToSave)
        assertEquals("high", BotEditorDraft(reasoning = " high ").reasoningToSave)
        assertNull(BotEditorDraft(reasoning = "high", reasoningBaseline = "high").reasoningToSave)
        assertEquals("low", BotEditorDraft(reasoning = "low", reasoningBaseline = "high").reasoningToSave)
    }

    @Test
    fun `a runtime check and a model confirmation read their answers`() {
        assertTrue(BotRuntimeCheck.needsModel(json("""{"ok":false}""")))
        assertFalse(BotRuntimeCheck.needsModel(json("""{"ok":true}""")))
        assertFalse(BotRuntimeCheck.needsModel(null))
        assertEquals("pricey", BotModelConfirmation.message(json("""{"confirm_required":true,"confirm_message":"pricey"}""")))
        assertEquals("old", BotModelConfirmation.message(json("""{"confirm_required":true,"warning":"old"}""")))
        assertNull(BotModelConfirmation.message(json("""{"confirm_required":false}""")))
    }

    @Test
    fun `two drafts with the same fields and picture are equal`() {
        val a = BotEditorDraft(name = "Ada", face = 2, newAvatarPng = byteArrayOf(1, 2), category = "Work")
        val b = BotEditorDraft(name = "Ada", face = 2, newAvatarPng = byteArrayOf(1, 2), category = "Work")
        // A recursion in equals would swallow the assertion with a StackOverflowError.
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertEquals(a, a.copy())
    }

    @Test
    fun `a different picture or field makes drafts unequal`() {
        val draft = BotEditorDraft(name = "Ada", newAvatarPng = byteArrayOf(1))
        assertNotEquals(draft, draft.copy(newAvatarPng = byteArrayOf(2)))
        assertNotEquals(draft, draft.copy(newAvatarPng = null))
        assertNotEquals(draft, draft.copy(name = "Grace"))
        assertNotEquals(draft, draft.copy(capabilities = BotCapabilities(toolsetsPinned = true)))
        assertFalse(draft == null)
    }

    // --- the roster's revision ---

    @Test
    fun `the roster carries the ui_meta revision`() {
        val roster = BotRosterParse.roster(
            json(
                """{"profiles":[{"name":"a","ui_meta_revisions":{"hermes-bots":4}},{"name":"b","ui_meta_revisions":{}},{"name":"c"}]}""",
            ),
        )!!
        assertEquals(listOf(4, 0, null), roster.bots.map { it.botMetaRevision })
    }

    // --- the manager, against a scripted gateway ---

    private class Gateway(val answers: Map<String, (JsonObject?) -> JsonElement> = emptyMap()) : BotRpc {
        val calls = mutableListOf<Pair<String, JsonObject?>>()
        val timeouts = mutableListOf<Long>()
        override suspend fun call(method: String, params: JsonObject?, timeoutMs: Long): JsonElement {
            calls += method to params
            timeouts += timeoutMs
            return (answers[method] ?: { buildJsonObject { } })(params)
        }
    }

    @Test
    fun `creating a bot writes the profile, then picture and look in order, and asks the runtime check`() = runBlocking {
        val gateway = Gateway(
            mapOf(
                "profiles.configure" to { _ -> json("""{"applied":{"ui_meta":true}}""") },
                "setup.runtime_check" to { _ -> json("""{"ok":true}""") },
            ),
        )
        val manager = BotManager(BotProfilesApi(gateway), clock = { 1234L })
        val draft = BotEditorDraft(name = "Research Buddy", description = "reads", newAvatarPng = byteArrayOf(9), face = 3)
        val result = manager.createBot(draft, emptyList(), emptyList(), serverInjectsProtocol = true)
        assertEquals(BotSaveResult.Saved(null, false), result)
        assertEquals(
            listOf("profiles.create", "profiles.set_asset", "profiles.configure", "setup.runtime_check"),
            gateway.calls.map { it.first },
        )
        val meta = gateway.calls[2].second!!["ui_meta"]!!.jsonObject["hermes-bots"]!!.jsonObject
        assertEquals("Research Buddy", (meta["title"] as JsonPrimitive).content)
        assertEquals(1234L, (meta["created"] as JsonPrimitive).content.toLong())
        assertEquals("photo", (meta["imageKind"] as JsonPrimitive).content)
        assertEquals(3, (meta["face"] as JsonPrimitive).content.toInt())
        assertEquals("research-buddy", (gateway.calls[0].second!!["name"] as JsonPrimitive).content)
    }

    @Test
    fun `a picture gets an upload's time, longer for a large one, and removing it doesn't`() = runBlocking {
        val gateway = Gateway()
        val api = BotProfilesApi(gateway)
        listOf(ByteArray(3), ByteArray(12_000_000), null).forEach { api.setAvatar("ada", it) }
        assertEquals(listOf(120_000L, 250_000L, 30_000L), gateway.timeouts)
    }

    @Test
    fun `a taken or empty name never reaches the gateway`() = runBlocking {
        val gateway = Gateway()
        val manager = BotManager(BotProfilesApi(gateway))
        val taken = manager.createBot(BotEditorDraft(name = "Ada"), listOf(BotProfile(name = "ada")), emptyList(), true)
        assertEquals(BotSaveResult.Failed("A profile named ada already exists."), taken)
        val empty = manager.createBot(BotEditorDraft(name = "  "), emptyList(), emptyList(), true)
        assertTrue(empty is BotSaveResult.Failed)
        assertTrue(gateway.calls.isEmpty())
    }

    @Test
    fun `a failed look still leaves the bot created, with a warning`() = runBlocking {
        val gateway = Gateway(
            mapOf(
                "profiles.configure" to { _ -> json("""{"applied":{"ui_meta":false}}""") },
                "setup.runtime_check" to { _ -> json("""{"ok":false}""") },
            ),
        )
        val result = BotManager(BotProfilesApi(gateway)).createBot(BotEditorDraft(name = "kai"), emptyList(), emptyList(), true)
        val saved = result as BotSaveResult.Saved
        assertTrue(saved.needsModel)
        assertTrue(saved.warning!!.contains("picture or look was not saved"))
        assertTrue(saved.warning!!.contains("No model is ready"))
    }

    @Test
    fun `an edit writes only what changed and uploads a picture before claiming it`() = runBlocking {
        val gateway = Gateway(mapOf("profiles.configure" to { _ -> json("""{"applied":{"ui_meta":true,"description":true}}""") }))
        val bot = BotProfile(
            name = "ada",
            botTitle = "Ada",
            profileDescription = "old",
            botMeta = json("""{"title":"Ada","sections":["keep"]}"""),
            botMetaRevision = 7,
        )
        val draft = BotEditorDraft(name = "Ada L", description = "new", newAvatarPng = byteArrayOf(1))
        val result = BotManager(BotProfilesApi(gateway)).updateBot(bot, draft, null)
        assertEquals(BotSaveResult.Saved(null, false), result)
        assertEquals(listOf("profiles.set_asset", "profiles.configure"), gateway.calls.map { it.first })
        val params = gateway.calls[1].second!!
        assertEquals("new", (params["description"] as JsonPrimitive).content)
        assertEquals(7, params["ui_meta_expected_revisions"]!!.jsonObject["hermes-bots"].let { (it as JsonPrimitive).content.toInt() })
        val meta = params["ui_meta"]!!.jsonObject["hermes-bots"]!!.jsonObject
        assertEquals("Ada L", (meta["title"] as JsonPrimitive).content)
        assertEquals("photo", (meta["imageKind"] as JsonPrimitive).content)
        assertNotNull(meta["sections"])
        // SOUL is never written while the editor holds no loaded details.
        assertNull(params["soul"])
    }

    @Test
    fun `a removed picture is deleted only after the shape is confirmed`() = runBlocking {
        val gateway = Gateway(mapOf("profiles.configure" to { _ -> json("""{"applied":{"ui_meta":true}}""") }))
        val bot = BotProfile(name = "ada", hasAvatar = true, botMeta = json("""{"imageKind":"photo"}"""))
        BotManager(BotProfilesApi(gateway)).updateBot(bot, BotEditorDraft(removesAvatar = true), null)
        assertEquals(listOf("profiles.configure", "profiles.set_asset"), gateway.calls.map { it.first })
        assertEquals(true, (gateway.calls[1].second!!["clear"] as JsonPrimitive).booleanOrNull)
    }

    @Test
    fun `a ui_meta conflict is built again on a fresh roster`() = runBlocking {
        var writes = 0
        val gateway = Gateway(
            mapOf(
                "profiles.configure" to { _ ->
                    writes += 1
                    if (writes == 1) json("""{"applied":{"ui_meta":false,"ui_meta_conflicts":{"hermes-bots":9}}}""")
                    else json("""{"applied":{"ui_meta":true}}""")
                },
                "profiles.list" to { _ ->
                    json("""{"profiles":[{"name":"ada","ui_meta":{"hermes-bots":{"other":1}},"ui_meta_revisions":{"hermes-bots":9}}]}""")
                },
            ),
        )
        val bot = BotProfile(name = "ada", botMetaRevision = 3)
        assertEquals(null, BotManager(BotProfilesApi(gateway)).setPinned(bot, true))
        assertEquals(listOf("profiles.configure", "profiles.list", "profiles.configure"), gateway.calls.map { it.first })
        val retry = gateway.calls[2].second!!
        assertEquals(9, retry["ui_meta_expected_revisions"]!!.jsonObject["hermes-bots"].let { (it as JsonPrimitive).content.toInt() })
        val meta = retry["ui_meta"]!!.jsonObject["hermes-bots"]!!.jsonObject
        assertEquals(true, (meta["pinned"] as JsonPrimitive).booleanOrNull)
        assertNotNull(meta["other"])
    }

    @Test
    fun `a guarded model pick asks first and is not written twice`() = runBlocking {
        val gateway = Gateway(mapOf("profiles.configure" to { p ->
            if (p?.get("confirm_expensive_model") == null) json("""{"confirm_required":true,"confirm_message":"costs"}""")
            else json("""{}""")
        }))
        val manager = BotManager(BotProfilesApi(gateway))
        assertEquals(BotSaveResult.ConfirmModel("costs"), manager.saveModel("ada", "p", "m", confirmed = false))
        assertEquals(BotSaveResult.Saved(), manager.saveModel("ada", "p", "m", confirmed = true))
    }

    @Test
    fun `a duplicate copies the picture first and says what it could not copy`() = runBlocking {
        val png = byteArrayOf(5, 6)
        val gateway = Gateway(
            mapOf(
                "profiles.get_asset" to { _ -> buildJsonObject { put("found", true); put("data", BotAvatarImage.dataUrl(png)) } },
                "profiles.configure" to { _ -> json("""{"applied":{"ui_meta":true}}""") },
            ),
        )
        val bot = BotProfile(name = "ada", botTitle = "Ada", hasAvatar = true)
        val message = BotManager(BotProfilesApi(gateway)).duplicate(bot, listOf("ada"))
        assertEquals("Made ada-2, a full copy of Ada.", message)
        assertEquals(
            listOf("profiles.create", "profiles.get_asset", "profiles.set_asset", "profiles.configure"),
            gateway.calls.map { it.first },
        )
        assertEquals("No free name for the copy of Ada.", BotManager(BotProfilesApi(gateway)).duplicate(bot, (2..99).map { "ada-$it" } + "ada"))
    }

    @Test
    fun `the main profile and the working profile can't be deleted`() {
        val manager = BotManager(BotProfilesApi(Gateway()))
        assertFalse(manager.canDelete(BotProfile(name = "default", isDefault = true), "x"))
        assertFalse(manager.canDelete(BotProfile(name = "Ada"), "ada"))
        assertTrue(manager.canDelete(BotProfile(name = "ada"), "default"))
    }

    @Test
    fun `the next starter face is the first none of the bots wear`() {
        val manager = BotManager(BotProfilesApi(Gateway()))
        val bots = listOf(
            BotProfile(name = "a", botMeta = json("""{"face":0}""")),
            BotProfile(name = "b", starterFace = 1),
            BotProfile(name = "c", botMeta = json("""{"face":3}""")),
        )
        assertEquals(2, manager.nextStarterFace(bots))
        assertEquals(0, manager.nextStarterFace(emptyList()))
    }
}

class BotMentionsTest {
    private val ada = BotProfile(name = "ada", botTitle = "Ada Lovelace", displayName = "Ada")
    private val bob = BotProfile(name = "bob", botTitle = "Research Buddy")
    private val default = BotProfile(name = "default", isDefault = true)
    private val roster = listOf(ada, bob, default)

    @Test
    fun `tags resolve by name, friendly slug and collapsed form, in tag order`() {
        assertEquals(listOf("bob", "ada"), BotMentions.resolve("hi @research-buddy and @Ada", roster, null).map { it.name })
        assertEquals(listOf("bob"), BotMentions.resolve("@researchbuddy", roster, null).map { it.name })
        assertEquals(listOf("default"), BotMentions.resolve("@hermes please", roster, null).map { it.name })
    }

    @Test
    fun `an email, code, a quote of someone else and the listener stay plain text`() {
        assertTrue(BotMentions.resolve("mail me at x@ada.com", roster, null).isEmpty())
        assertTrue(BotMentions.resolve("`@ada` and\n```\n@bob\n```", roster, null).isEmpty())
        assertTrue(BotMentions.resolve("@ada", roster, "ADA").isEmpty())
        assertNull(BotMentions.middlewareAnnotation("> @ada said\nhello", roster, null))
        assertTrue(BotMentions.resolve("@ada@elsewhere", roster, null).isEmpty())
    }

    @Test
    fun `two bots claiming a handle make it ambiguous`() {
        val twin = BotProfile(name = "ada2", botTitle = "ada")
        // Both claim "ada": a shared handle resolves for neither.
        assertTrue(BotMentions.resolve("@ada", listOf(ada, twin), null).isEmpty())
        val a = BotProfile(name = "x", botTitle = "Same Name")
        val b = BotProfile(name = "y", botTitle = "Same Name")
        assertTrue(BotMentions.resolve("@same-name", listOf(a, b), null).isEmpty())
    }

    @Test
    fun `a renamed bot still resolves by a previous name unless a live name outranks it`() {
        val renamed = BotProfile(name = "ada", previousNames = listOf("old-ada"))
        assertEquals(listOf("ada"), BotMentions.resolve("@old-ada", listOf(renamed), null).map { it.name })
        val taker = BotProfile(name = "old-ada")
        assertEquals(listOf("old-ada"), BotMentions.resolve("@old-ada", listOf(renamed, taker), null).map { it.name })
    }

    @Test
    fun `the note names each bot and can be taken off again`() {
        val text = "ask @ada"
        val sent = BotMentions.middlewareAnnotation(text, roster, null)!!
        assertTrue(sent.startsWith("ask @ada\n\n[@mentions resolved from the Bot Mode roster — the user is referring to: @ada = agent profile \"ada\" (\"Ada Lovelace\")."))
        assertTrue(sent.endsWith("say so.]"))
        assertEquals(text, BotMentions.strippingAnnotation(sent))
        assertEquals("plain", BotMentions.strippingAnnotation("plain"))
        assertNull(BotMentions.middlewareAnnotation("no tags", roster, null))
        assertNull(BotMentions.middlewareAnnotation("@nobody", roster, null))
    }

    @Test
    fun `friendly names drop reserved tokens and bad charsets`() {
        assertEquals(listOf("research-buddy", "researchbuddy"), BotMentions.mentionNameForms("Research Buddy"))
        assertEquals(emptyList<String>(), BotMentions.mentionNameForms("Hermes"))
        assertEquals(listOf("a-b", "ab"), BotMentions.mentionNameForms("a!!b"))
        assertEquals("research-buddy", BotMentions.mentionTag(bob))
        assertEquals("hermes", BotMentions.handle(default))
    }

    @Test
    fun `every bot tagged in one message is named in the note`() {
        val team = (1..20).map { BotProfile(name = "bot$it") }
        val text = team.joinToString(" ") { "@${it.name}" }
        assertEquals(team, BotMentions.resolve(text, team, "default"))
        // Tagging one twice doesn't name it twice.
        assertEquals(team, BotMentions.resolve("$text $text", team, "default"))
    }

    @Test
    fun `a mention in CJK prose and full-width punctuation resolves`() {
        assertEquals(listOf("ada"), BotMentions.resolve("你好，@ada 你看", roster, null).map { it.name })
        assertEquals(listOf("ada"), BotMentions.resolve("所以@ada 是對的", roster, null).map { it.name })
        assertEquals(listOf("ada"), BotMentions.resolve("（@ada）", roster, null).map { it.name })
        assertEquals(listOf("ada"), BotMentions.resolve("我是@ada", roster, null).map { it.name })
        assertEquals(listOf("ada"), BotMentions.resolve("請 @ada 接手", roster, null).map { it.name })
    }

    @Test
    fun `email boundaries and qualifiers still keep a mention plain text`() {
        assertTrue(BotMentions.resolve("a@all", roster, null).isEmpty())
        assertTrue(BotMentions.resolve("mailto:a@all", roster, null).isEmpty())
        assertTrue(BotMentions.resolve("@ada@conn 連線", roster, null).isEmpty())
        assertEquals(listOf("ada"), BotMentions.resolve("@ada. 你看", roster, null).map { it.name })
    }

    @Test
    fun `suggestions accept CJK prose before the at sign but not an ASCII word`() {
        assertEquals(listOf("ada"), BotMentions.suggestions("你好@a", roster, null).map { it.name })
        assertEquals(listOf("ada"), BotMentions.suggestions("hi @a", roster, null).map { it.name })
        assertTrue(BotMentions.suggestions("a@a", roster, null).isEmpty())
    }

    @Test
    fun `middleware annotates a mention in CJK prose`() {
        assertNotNull(BotMentions.middlewareAnnotation("你好，@ada 你看", roster, null))
    }

    @Test
    fun `the composer suggests bots by what follows the last @`() {
        assertEquals(listOf("ada"), BotMentions.suggestions("hi @a", roster, null).map { it.name })
        assertTrue(BotMentions.suggestions("hi @a b", roster, null).isEmpty())
        assertTrue(BotMentions.suggestions("x@a", roster, null).isEmpty())
        assertEquals("hi @research-buddy ", BotMentions.inserting(bob, "hi @res"))
    }
}

class BotStatusTest {
    @Test
    fun `what needs the person comes first, then hand-offs, work, agents, rooms, replies and waits`() {
        val ask = BotWorkItem(BotWorkItem.Kind.AskIn, status = "running", otherBot = "Ada")
        val wait = BotWorkItem(BotWorkItem.Kind.AskOut, status = "waiting", otherBot = "Bob")
        assertEquals(BotPortraitStatus.NeedsYou(2), BotPortraitStatus.of(BotWorkSnapshot(isOn = true, needsYouCount = 1, workingCount = 3), chats = BotLiveChats(waiting = 1)))
        assertEquals(BotPortraitStatus.Helping("Ada"), BotPortraitStatus.of(BotWorkSnapshot(isOn = true, items = listOf(ask))))
        assertEquals(BotPortraitStatus.Working(2), BotPortraitStatus.of(BotWorkSnapshot(isOn = true, workingCount = 2)))
        assertEquals(BotPortraitStatus.Agents(1), BotPortraitStatus.of(BotWorkSnapshot(botChatAgentCount = 1)))
        assertEquals(BotPortraitStatus.InRooms(listOf("R")), BotPortraitStatus.of(null, talkingIn = listOf("R")))
        assertEquals(BotPortraitStatus.Replying("Reading"), BotPortraitStatus.of(null, chats = BotLiveChats(working = 1, step = "Reading")))
        assertEquals(BotPortraitStatus.WaitingOn("Bob"), BotPortraitStatus.of(BotWorkSnapshot(isOn = true, items = listOf(wait))))
        assertEquals(BotPortraitStatus.Idle, BotPortraitStatus.of(null))
        // Work that is off says nothing of its own.
        assertEquals(BotPortraitStatus.Idle, BotPortraitStatus.of(BotWorkSnapshot(isOn = false, needsYouCount = 4, workingCount = 2)))
    }

    @Test
    fun `the pill says its words`() {
        assertEquals("2 needs you", BotPortraitStatus.NeedsYou(2).title)
        assertEquals("Helping Ada", BotPortraitStatus.Helping("Ada").title)
        assertEquals("3 working", BotPortraitStatus.Working(3).title)
        assertEquals("1 agents running", BotPortraitStatus.Agents(1).title)
        assertEquals("In Lab", BotPortraitStatus.InRooms(listOf("Lab")).title)
        assertEquals("In 2 rooms", BotPortraitStatus.InRooms(listOf("a", "b")).title)
        assertEquals("Waiting on Bob", BotPortraitStatus.WaitingOn("Bob").title)
        assertEquals("Replying", BotPortraitStatus.Replying().title)
        assertEquals("", BotPortraitStatus.Idle.title)
    }
}
