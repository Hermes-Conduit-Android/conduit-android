package app.conduit.android.proto

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Plan 2 Task 2.1 parsers, against the recorded fixtures in `fixtures/plan2/`. */
class Plan2ParseTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResource("fixtures/plan2/$name")!!.readText()

    // --- reactions (message_react.json) ---

    @Test
    fun `reaction result from fixture reads row and reactions`() {
        val result = Parse.reactionResult(json.parseToJsonElement(fixture("message_react.json")))
        assertNotNull(result)
        assertEquals(7781L, result!!.rowId)
        assertEquals(1, result.reactions.size)
        assertEquals("👍", result.reactions.single().emoji)
        assertEquals(MessageReaction.USER_AUTHOR, result.reactions.single().author)
        assertTrue(result.reactions.single().isFromUser)
    }

    @Test
    fun `reaction result without a row is null`() {
        assertNull(Parse.reactionResult(json.parseToJsonElement("""{"reactions":[]}""")))
    }

    @Test
    fun `transcript reads reactions from object or string display metadata`() {
        val payload = json.parseToJsonElement(
            """
            {"messages":[
              {"role":"assistant","text":"pong","row_id":"7782",
               "display_metadata":{"reactions":[{"emoji":"😂","author":"agent","at":1.0}]}},
              {"role":"user","text":"hi","row_id":"7781",
               "display_metadata":"{\"reactions\":[{\"emoji\":\"👍\",\"author\":\"user\",\"at\":2.0}]}"}
            ]}
            """.trimIndent(),
        )
        val messages = Parse.transcript(payload)
        assertEquals(2, messages.size)
        assertEquals(7782L, messages[0].rowId)
        assertEquals("😂", messages[0].reactions.single().emoji)
        assertEquals(7781L, messages[1].rowId)
        assertEquals("👍", messages[1].reactions.single().emoji)
    }

    // --- session.redirect ---

    @Test
    fun `redirect outcome reads the gateway status`() {
        assertEquals(
            RedirectOutcome.Rejected,
            Parse.redirectOutcome(json.parseToJsonElement(fixture("session_redirect.json"))),
        )
        assertEquals(
            RedirectOutcome.Redirected,
            Parse.redirectOutcome(json.parseToJsonElement("""{"status":"redirected","text":"x"}""")),
        )
        assertEquals(
            RedirectOutcome.Queued,
            Parse.redirectOutcome(json.parseToJsonElement("""{"status":"queued"}""")),
        )
        assertEquals(
            RedirectOutcome.Rejected,
            Parse.redirectOutcome(json.parseToJsonElement("""{"status":"something-else"}""")),
        )
    }

    // --- slash commands (commands_catalog.json, slash_exec.json) ---

    @Test
    fun `slash catalog from fixture merges Hermes commands and Conduit built-ins`() {
        val catalog = Parse.slashCatalog(json.parseToJsonElement(fixture("commands_catalog.json")))
        val names = catalog.commands.map { it.name }

        // sorted by name, no duplicates
        assertEquals(names.sortedBy { it.lowercase() }, names)
        assertEquals(names.distinct(), names)

        val new = catalog.commands.first { it.name == "new" }
        assertEquals("Session", new.category)
        assertTrue(new.aliases.contains("reset"))
        // /clear is its own command in this catalog, as on iOS.
        assertTrue(catalog.commands.any { it.name == "clear" })

        val status = catalog.commands.first { it.name == "status" }
        assertEquals("Session", status.category)
        assertEquals("Show session, model, token, and context info", status.description)

        // A built-in Hermes doesn't list in this fixture still shows (English copy from iOS).
        val reloadMcp = catalog.commands.first { it.name == "reload-mcp" }
        assertEquals("Reload MCP servers from config", reloadMcp.description)
        assertTrue(reloadMcp.aliases.contains("reload_mcp"))
    }

    @Test
    fun `slash catalog drops commands Conduit has no route for`() {
        val catalog = Parse.slashCatalog(json.parseToJsonElement(fixture("commands_catalog.json")))
        val names = catalog.commands.map { it.name }.toSet()
        for (name in listOf("snapshot", "worktree", "save", "resume", "quit")) {
            assertFalse("$name should be hidden from suggestions", name in names)
        }
        // Commands Conduit does run stay.
        assertTrue("queue" in names)
        assertTrue("stop" in names)
        assertTrue("steer" in names)
    }

    @Test
    fun `slash subcommands come from the catalog and Conduit additions`() {
        val catalog = Parse.slashCatalog(json.parseToJsonElement(fixture("commands_catalog.json")))
        assertEquals(
            listOf("normal", "fast", "auto", "cold", "ultrafast", "ultra", "status", "on", "off", "--global"),
            catalog.subcommands["fast"],
        )
        // Conduit's own word for /reload-mcp, and /queue kept out (Hermes manages it).
        assertEquals(listOf("now", "always"), catalog.subcommands["reload-mcp"])
        assertFalse(catalog.subcommands.containsKey("queue"))
        assertFalse(catalog.subcommands.containsKey("worktree"))
    }

    @Test
    fun `slash exec output from fixture is the printed text`() {
        val output = Parse.slashOutput(json.parseToJsonElement(fixture("slash_exec.json")))
        assertEquals("  runtime_coordination_required", output)
    }

    @Test
    fun `slash output skips what would be sent and reads prefill notices`() {
        assertNull(Parse.slashOutput(json.parseToJsonElement("""{"type":"send","output":"hi"}""")))
        assertNull(Parse.slashOutput(json.parseToJsonElement("""{"type":"skill","output":"hi"}""")))
        assertEquals(
            "Type your answer",
            Parse.slashOutput(json.parseToJsonElement("""{"type":"prefill","notice":"Type your answer"}""")),
        )
        assertNull(Parse.slashOutput(json.parseToJsonElement("""{"type":"alias","target":"/status"}""")))
        assertEquals(
            "Status",
            Parse.slashOutput(json.parseToJsonElement("""{"type":"alias","output":"Status"}""")),
        )
        assertNull(Parse.slashOutput(json.parseToJsonElement("""{"output":""}""")))
    }

    @Test
    fun `slash exec result parses send, skill, prefill, alias, print, and empty`() {
        fun parse(raw: String) = Parse.slashExecResult(json.parseToJsonElement(raw))
        assertEquals(SlashExecResult.Print("  runtime_coordination_required"), parse(fixture("slash_exec.json")))
        assertEquals(SlashExecResult.Send("Work on abcxyz"), parse("""{"type":"send","message":"Work on abcxyz"}"""))
        assertEquals(SlashExecResult.Send("fallback output"), parse("""{"type":"skill","output":"fallback output"}"""))
        assertEquals(SlashExecResult.Prefill("Draft words", "Filled in."), parse("""{"type":"prefill","message":"Draft words","notice":"Filled in."}"""))
        assertEquals(SlashExecResult.Prefill(null, "Type your answer"), parse("""{"type":"prefill","notice":"Type your answer"}"""))
        assertEquals(SlashExecResult.Alias("status"), parse("""{"type":"alias","target":"/status"}"""))
        assertEquals(SlashExecResult.Alias("second"), parse("""{"type":"alias","command":"second"}"""))
        assertEquals(SlashExecResult.Alias("third"), parse("""{"type":"alias","target":"","command":"","name":"third"}"""))
        assertEquals(SlashExecResult.Print("Fallback"), parse("""{"type":"alias","target":"/","output":"Fallback"}"""))
        assertEquals(SlashExecResult.Print("Status"), parse("""{"type":"alias","output":"Status"}"""))
        assertEquals(SlashExecResult.Print("Plugin ok"), parse("""{"type":"plugin","output":"","message":"Plugin ok"}"""))
        assertEquals(SlashExecResult.Prefill("Draft", null), parse("""{"type":"prefill","message":"","output":"Draft"}"""))
        assertEquals(SlashExecResult.Send("Skill prompt"), parse("""{"type":"skill","message":"","output":"Skill prompt"}"""))
        assertEquals(SlashExecResult.Empty, parse("""{"type":"send","message":""}"""))
    }

    @Test
    fun `slash catalog keeps user quick commands even if they match hidden built-in names`() {
        val payload = json.parseToJsonElement(
            """
            {
              "categories": [
                {"name": "User commands", "pairs": [["/update", "My quick update"]]},
                {"name": "System", "pairs": [["/snapshot", "Built-in snapshot"]]}
              ]
            }
            """.trimIndent(),
        )
        val catalog = Parse.slashCatalog(payload)
        assertTrue(catalog.commands.any { it.name == "update" && it.description == "My quick update" })
        assertFalse(catalog.commands.any { it.name == "snapshot" })
    }

    @Test
    fun `parse slash command strips the slash and splits the argument`() {
        val title = Parse.parseSlashCommand("  /title Rename this chat ")
        assertNotNull(title)
        assertEquals("title", title!!.name)
        assertEquals("Rename this chat", title.argument)
        assertEquals("title Rename this chat", title.cleaned)

        val bare = Parse.parseSlashCommand("/status")
        assertEquals("status", bare!!.name)
        assertEquals("", bare.argument)

        val spaced = Parse.parseSlashCommand("/skill   foo   bar")
        assertEquals("skill", spaced!!.name)
        assertEquals("foo   bar", spaced.argument)

        val multiline = Parse.parseSlashCommand("/skill\nline two")
        assertEquals("skill", multiline!!.name)
        assertEquals("line two", multiline.argument)

        assertNull(Parse.parseSlashCommand("/"))
        assertNull(Parse.parseSlashCommand("hello /status"))
    }
}
