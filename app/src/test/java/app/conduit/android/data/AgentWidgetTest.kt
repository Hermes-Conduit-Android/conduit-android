package app.conduit.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentWidgetTest {

    private val specJson = """
        {
          "id": "server-status",
          "title": "Server status",
          "refresh_minutes": 30,
          "blocks": [
            {"type": "text", "id": "status", "label": "Status", "value": "Checking…",
             "binding": {"kind": "prompt", "prompt": "Is the web app up? Reply with one line."}},
            {"type": "list", "id": "digest", "label": "Overnight",
             "binding": {"kind": "cron", "job": "Morning digest"}},
            {"type": "counter", "id": "water", "label": "Water", "unit": "glasses", "step": 1, "value": 2},
            {"type": "button", "id": "restart", "label": "Restart web app",
             "action": {"kind": "prompt", "prompt": "Restart the web app", "confirm": "Restart the web app?"}},
            {"type": "input", "id": "ask", "placeholder": "Ask your agent…"}
          ]
        }
    """.trimIndent()

    @Test
    fun parsesEveryBlockAndBinding() {
        val spec = AgentWidgetParse.parse(specJson)
        assertNotNull(spec)
        spec!!
        assertEquals("server-status", spec.id)
        assertEquals("Server status", spec.title)
        assertEquals(30, spec.refreshMinutes)
        assertEquals(5, spec.blocks.size)
        val text = spec.blocks[0] as AgentWidgetBlock.Text
        assertEquals("Status", text.label)
        assertEquals(AgentWidgetBinding.Prompt("Is the web app up? Reply with one line."), text.binding)
        val list = spec.blocks[1] as AgentWidgetBlock.ListBlock
        assertEquals(AgentWidgetBinding.Cron("Morning digest"), list.binding)
        val counter = spec.blocks[2] as AgentWidgetBlock.Counter
        assertEquals(1, counter.step)
        assertEquals(2, counter.value)
        val button = spec.blocks[3] as AgentWidgetBlock.Button
        assertEquals(AgentWidgetAction.Prompt("Restart the web app", "Restart the web app?"), button.action)
        val input = spec.blocks[4] as AgentWidgetBlock.Input
        assertEquals("Ask your agent…", input.placeholder)
    }

    @Test
    fun clampsRefreshAndCapsBlocks() {
        val blocks = (1..12).joinToString(",") { """{"type":"text","value":"v$it"}""" }
        val low = AgentWidgetParse.parse("""{"title":"T","refresh_minutes":1,"blocks":[$blocks]}""")
        assertNotNull(low)
        assertEquals(AgentWidgetSpec.MIN_REFRESH_MINUTES, low!!.refreshMinutes)
        assertEquals(AgentWidgetParse.MAX_BLOCKS, low.blocks.size)
        val high = AgentWidgetParse.parse("""{"title":"T","refresh_minutes":999,"blocks":[{"type":"text","value":"v"}]}""")
        assertEquals(AgentWidgetSpec.MAX_REFRESH_MINUTES, high!!.refreshMinutes)
    }

    @Test
    fun rejectsUnusableSpecs() {
        assertNull(AgentWidgetParse.parse("not json"))
        assertNull(AgentWidgetParse.parse("""{"blocks":[{"type":"text","value":"v"}]}"""))
        assertNull(AgentWidgetParse.parse("""{"title":"No blocks","blocks":[]}"""))
        assertNull(AgentWidgetParse.parse("""{"title":"Bad button","blocks":[{"type":"button","label":"Go"}]}"""))
    }

    @Test
    fun dropsUnsafeUrlsAndUnknownBindings() {
        val spec = AgentWidgetParse.parse(
            """{"title":"T","blocks":[
                {"type":"text","value":"v","binding":{"kind":"url","url":"javascript:alert(1)"}},
                {"type":"text","value":"v","binding":{"kind":"nope"}},
                {"type":"button","label":"Open","action":{"kind":"open","url":"https://example.com"}}
            ]}""",
        )
        assertNotNull(spec)
        val text = spec!!.blocks[0] as AgentWidgetBlock.Text
        assertNull(text.binding)
        assertNull((spec.blocks[1] as AgentWidgetBlock.Text).binding)
        assertEquals(AgentWidgetAction.Open("https://example.com"), (spec.blocks[2] as AgentWidgetBlock.Button).action)
    }

    @Test
    fun fromMarkdownFindsTheWidgetFence() {
        val markdown = "Here you go:\n\n```conduit-widget\n$specJson\n```\n\nPin it from the card."
        val spec = AgentWidgetParse.fromMarkdown(markdown)
        assertNotNull(spec)
        assertEquals("Server status", spec!!.title)
        assertNull(AgentWidgetParse.fromMarkdown("```json\n$specJson\n```"))
        assertNull(AgentWidgetParse.fromMarkdown("```conduit-widget\n{broken\n```"))
        assertNull(AgentWidgetParse.fromMarkdown("```conduit-widget\n$specJson"))
    }

    @Test
    fun jsonRoundTripKeepsTheSpec() {
        val spec = AgentWidgetParse.parse(specJson)!!
        val encoded = AgentWidgetParse.toJson(spec).toString()
        val again = AgentWidgetParse.parse(encoded)!!
        assertEquals(spec, again)
        assertEquals(spec.title, AgentWidgetParse.parse(AgentWidgetParse.toJson(again).toString())!!.title)
    }

    @Test
    fun recordCodecRoundTrip() {
        val spec = AgentWidgetParse.parse(specJson)!!
        val record = AgentWidgetRecord(
            id = "server-status",
            spec = spec,
            dashboardId = "dash-1",
            profile = "ada",
            appWidgetId = 42,
            state = AgentWidgetState(
                values = mapOf("status" to "Up"),
                items = mapOf("digest" to listOf("a", "b")),
                counters = mapOf("water" to 5),
                updatedAt = 1234L,
                callsDate = "2026-12-20",
                callsToday = 3,
                error = null,
                running = mapOf("restart" to 77L),
            ),
            createdAt = 99L,
            nonce = "n-1",
        )
        val decoded = AgentWidgetCodec.decodeList(AgentWidgetCodec.encodeList(listOf(record))).single()
        assertEquals(record, decoded)
    }

    @Test
    fun counterStepsAndClampsAtZero() {
        val block = AgentWidgetBlock.Counter(id = "water", label = "Water", unit = "glasses", step = 2, value = 1)
        var state = AgentWidgetState()
        assertEquals(1, AgentWidgetLogic.counterValue(block, state))
        state = AgentWidgetLogic.applyCounter(block, state, 1)
        assertEquals(3, AgentWidgetLogic.counterValue(block, state))
        state = AgentWidgetLogic.applyCounter(block, state, -1)
        state = AgentWidgetLogic.applyCounter(block, state, -1)
        assertEquals(0, AgentWidgetLogic.counterValue(block, state))
    }

    @Test
    fun dailyCallCapResetsOnANewDay() {
        var state = AgentWidgetState()
        val today = "2026-12-20"
        repeat(AgentWidgetLogic.DAILY_CALL_CAP) {
            assertTrue(AgentWidgetLogic.canCall(state, today))
            state = AgentWidgetLogic.recordCall(state, today)
        }
        assertFalse(AgentWidgetLogic.canCall(state, today))
        assertEquals(AgentWidgetLogic.DAILY_CALL_CAP, AgentWidgetLogic.callsToday(state, today))
        assertEquals(0, AgentWidgetLogic.callsToday(state, "2026-12-21"))
        assertTrue(AgentWidgetLogic.canCall(state, "2026-12-21"))
    }

    @Test
    fun textAndListFallBackToTheSpecsOwnValues() {
        val text = AgentWidgetBlock.Text(id = "t", label = "Status", value = "Checking…", binding = null)
        val list = AgentWidgetBlock.ListBlock(id = "l", label = null, binding = null, items = listOf("one"))
        assertEquals("Checking…", AgentWidgetLogic.textValue(text, AgentWidgetState()))
        assertEquals("Up", AgentWidgetLogic.textValue(text, AgentWidgetState(values = mapOf("t" to "Up"))))
        assertEquals(listOf("one"), AgentWidgetLogic.listItems(list, AgentWidgetState()))
        assertEquals(listOf("two"), AgentWidgetLogic.listItems(list, AgentWidgetState(items = mapOf("l" to listOf("two")))))
    }

    @Test
    fun rejectsDuplicateBlockIdsIncludingGeneratedOnes() {
        assertNull(AgentWidgetParse.parse("""{"title":"T","blocks":[{"type":"text","id":"a","value":"1"},{"type":"text","id":"a","value":"2"}]}"""))
        // The second block has no id, so it falls back to "b1", which the first already took.
        assertNull(AgentWidgetParse.parse("""{"title":"T","blocks":[{"type":"text","id":"b1","value":"1"},{"type":"text","value":"2"}]}"""))
    }

    @Test
    fun fromMarkdownIgnoresAWidgetFenceQuotedInsideAnotherFence() {
        val quoted = "How to write one:\n\n````markdown\n```conduit-widget\n$specJson\n```\n````\n"
        assertNull(AgentWidgetParse.fromMarkdown(quoted))
        val other = """{"title":"Real","blocks":[{"type":"text","value":"v"}]}"""
        assertEquals("Real", AgentWidgetParse.fromMarkdown(quoted + "\n```conduit-widget\n$other\n```")?.title)
    }

    @Test
    fun aBacktickFenceWithBackticksInItsInfoIsNotAFence() {
        // "```x`y" is inline code, not an opener, so it can't swallow the real widget fence.
        val other = """{"title":"Real","blocks":[{"type":"text","value":"v"}]}"""
        assertEquals("Real", AgentWidgetParse.fromMarkdown("```x`y\n\n```conduit-widget\n$other\n```")?.title)
    }

    @Test
    fun aButtonRunThatNeverFinishedSaysSo() {
        val now = 10_000_000L
        val running = AgentWidgetState(values = mapOf("b" to "…"), running = mapOf("b" to now - 10_000L))
        assertEquals("…", AgentWidgetLogic.buttonResult("b", running, now))
        assertNull(AgentWidgetLogic.buttonResult("b", running, now + AgentWidgetLogic.ACTION_STALE_MS))
        assertEquals("Done", AgentWidgetLogic.buttonResult("b", AgentWidgetState(values = mapOf("b" to "Done")), now))
    }

    @Test
    fun anEditKeepsStateOnlyForUnchangedSources() {
        val old = AgentWidgetParse.parse(specJson)!!
        val state = AgentWidgetState(
            values = mapOf("status" to "Up", "restart" to "Done"),
            items = mapOf("digest" to listOf("a")),
            counters = mapOf("water" to 7),
        )
        val edited = AgentWidgetParse.parse(
            specJson.replace("Is the web app up? Reply with one line.", "Is the API up?")
                .replace("\"prompt\": \"Restart the web app\"", "\"prompt\": \"Delete the database\""),
        )!!
        val kept = AgentWidgetLogic.carryState(old, edited, state)
        assertNull(kept.values["status"])
        assertNull(kept.values["restart"])
        assertEquals(listOf("a"), kept.items["digest"])
        assertEquals(7, kept.counters["water"])
    }

    @Test
    fun widgetsOnlyTalkToTheirOwnDashboard() {
        assertTrue(AgentWidgetLogic.ownsDashboard("dash-A", "DASH-a"))
        assertFalse(AgentWidgetLogic.ownsDashboard("dash-A", "dash-B"))
        assertFalse(AgentWidgetLogic.ownsDashboard("dash-A", null))
        assertFalse(AgentWidgetLogic.ownsDashboard("", ""))
    }

    @Test
    fun periodicSweepWaitsForEachWidgetsOwnInterval() {
        val spec = AgentWidgetParse.parse(specJson)!!.copy(refreshMinutes = 60)
        val now = 10_000_000L
        assertTrue(AgentWidgetLogic.isDue(spec, AgentWidgetState(), now))
        assertFalse(AgentWidgetLogic.isDue(spec, AgentWidgetState(updatedAt = now - 20 * 60_000L), now))
        assertTrue(AgentWidgetLogic.isDue(spec, AgentWidgetState(updatedAt = now - 59 * 60_000L), now))
    }

    @Test
    fun actionKeyChangesWithThePrompt() {
        val a = AgentWidgetAction.Prompt("Restart the web app", "Sure?")
        assertEquals(AgentWidgetLogic.actionKey(a), AgentWidgetLogic.actionKey(a.copy()))
        assertTrue(AgentWidgetLogic.actionKey(a) != AgentWidgetLogic.actionKey(a.copy(prompt = "Delete the database")))
    }

    @Test
    fun repliesBecomeListItems() {
        assertEquals(listOf("one", "two", "-5 °C", "*nix"), AgentWidgetLogic.asItems("- one\n\n• two\n-5 °C\n*nix\n"))
        assertEquals(AgentWidgetParse.MAX_ITEMS, AgentWidgetLogic.asItems((1..20).joinToString("\n")).size)
    }

    @Test
    fun aCallerTimeoutIsNotMistakenForAnRpcTimeout() = kotlinx.coroutines.runBlocking {
        // The RPC's own timeout is a failed call.
        assertNull(app.conduit.android.launch.rpcOrNull { kotlinx.coroutines.withTimeout(1) { kotlinx.coroutines.delay(100) } })
        // A timeout that cancelled our caller still propagates.
        val thrown = runCatching {
            kotlinx.coroutines.withTimeout(50) { app.conduit.android.launch.rpcOrNull { kotlinx.coroutines.delay(500) } }
        }.exceptionOrNull()
        assertTrue(thrown is kotlinx.coroutines.TimeoutCancellationException)
    }
}
