package app.conduit.android.data

import app.conduit.android.health.FakeSource
import app.conduit.android.health.HealthAggregation
import app.conduit.android.health.HealthMetric
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal val todayWidget = AgentWidgetParse.parse(
    """{"title":"Today","binding":{"kind":"page","page":"today"},
       "data":{"items":[{"id":"a","title":"Book dentist","due":"Morning"},{"id":"b","title":"Water the plants","due":"Evening"}]},
       "blocks":[{"type":"repeat","items":"$.items","text":"$.title","caption":"$.due","buttons":[
         {"label":"Done","action":{"kind":"page","page":"today","key":"tick.$.id","value":"done"}},
         {"label":"Later","action":{"kind":"page","page":"today","key":"tick.$.id","value":"later","confirm":"Sure?"}}]}]}""",
)!!

internal val choiceWidget = AgentWidgetParse.parse(
    """{"title":"Choices","data":{"items":[
         {"id":"a","title":"Book dentist","yes":"Tuesday","no":"Thursday","code":"thu"},
         {"id":"b","title":"Water the plants","yes":"Yes","no":"No","code":"no"}]},
       "blocks":[{"type":"repeat","items":"$.items","text":"$.title","buttons":[
         {"label":"$.yes","action":{"kind":"page","page":"today","key":"answer.$.id","value":"$.yes"}},
         {"label":"$.no","action":{"kind":"page","page":"today","key":"answer.$.id","value":"$.code"}}]}]}""",
)!!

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
        val blocks = (1..AgentWidgetParse.MAX_BLOCKS + 4).joinToString(",") { """{"type":"text","value":"v$it"}""" }
        val low = AgentWidgetParse.parse("""{"title":"T","refresh_minutes":1,"blocks":[$blocks]}""")
        assertNotNull(low)
        assertEquals(AgentWidgetSpec.MIN_REFRESH_MINUTES, low!!.refreshMinutes)
        assertEquals(AgentWidgetParse.MAX_BLOCKS, low.blocks.size)
        val high = AgentWidgetParse.parse("""{"title":"T","refresh_minutes":99999,"blocks":[{"type":"text","value":"v"}]}""")
        assertEquals(AgentWidgetSpec.MAX_REFRESH_MINUTES, high!!.refreshMinutes)
    }

    @Test
    fun aBigWidgetIsKeptWholeAndSurvivesStorage() {
        val url = "https://example.com/?q=" + "u".repeat(1_900)
        val prompt = "p".repeat(30_000)
        val job = "Morning digest ".repeat(8).trim()
        val year = (1..366).joinToString(",")
        val series = List(6) { """{"points":[$year]}""" }.joinToString(",")
        val items = (1..20).joinToString(",") { "\"item $it\"" }
        val texts = (1..15).joinToString(",") { """{"type":"text","value":"v$it"}""" }
        val spec = AgentWidgetParse.parse(
            """{"title":"T","data":{"note":"${"n".repeat(60_000)}"},"blocks":[$texts,
                {"type":"chart","series":[$series]},
                {"type":"list","items":[$items]},
                {"type":"text","value":"v","binding":{"kind":"url","url":"$url"}},
                {"type":"text","value":"v","binding":{"kind":"prompt","prompt":"$prompt"}},
                {"type":"text","value":"v","binding":{"kind":"cron","job":"$job"}}]}""",
        )!!
        assertEquals(20, spec.blocks.size)
        assertEquals(List(6) { 366 }, spec.block<AgentWidgetBlock.Chart>().series.map { it.points.size })
        assertEquals(20, spec.block<AgentWidgetBlock.ListBlock>().items.size)
        assertEquals(
            listOf(AgentWidgetBinding.Url(url), AgentWidgetBinding.Prompt(prompt), AgentWidgetBinding.Cron(job)),
            spec.blocks.mapNotNull { (it as? AgentWidgetBlock.Text)?.binding },
        )
        assertEquals(60_000, spec.data!!.getValue("note").toString().length - 2)
        val record = AgentWidgetRecord("big", spec, "dash", "ada")
        assertEquals(listOf(record), AgentWidgetCodec.decodeList(AgentWidgetCodec.encodeList(listOf(record))))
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
            placements = setOf(42, 43),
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
        // A failed refresh keeps the old "Updated" time, and still waits its turn.
        val failed = AgentWidgetState(updatedAt = now - 300 * 60_000L, triedAt = now - 20 * 60_000L)
        assertFalse(AgentWidgetLogic.isDue(spec, failed, now))
        assertTrue(AgentWidgetLogic.isDue(spec, failed, now + 39 * 60_000L))
    }

    @Test
    fun aDailyWidgetWaitsADay() {
        val spec = AgentWidgetParse.parse("""{"title":"T","refresh_minutes":1440,"blocks":[{"type":"text","value":"v"}]}""")!!
        assertEquals(1440, spec.refreshMinutes)
        val now = 100_000_000L
        fun due(hours: Int) = AgentWidgetLogic.isDue(spec, AgentWidgetState(updatedAt = now - hours * 3_600_000L), now)
        assertFalse(due(23))
        assertTrue(due(24))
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
        assertEquals(AgentWidgetParse.MAX_ITEMS, AgentWidgetLogic.asItems((1..AgentWidgetParse.MAX_ITEMS + 14).joinToString("\n")).size)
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

    /** One cron job feeds the title, a big number, a bar, a chart and a list. */
    private val weightJson = """
        {
          "id": "weight",
          "title": "$.name",
          "show_title": false,
          "binding": {"kind": "cron", "job": "weight-widget"},
          "data": {"name": "Weight", "trend": 73.2},
          "blocks": [
            {"type": "stat", "id": "now", "label": "Trend", "value": "$.trend", "unit": "kg", "delta": "$.change",
             "delta_good": "down", "caption": "since 1 Dec"},
            {"type": "progress", "id": "goal", "value": "$.progress", "start_label": "78", "end_label": "70 kg", "caption": "3.2 kg to go"},
            {"type": "chart", "id": "chart", "label": "30 days", "goal": 72,
             "series": [{"points": "$.scale", "style": "dots"}, {"points": "$.smooth", "style": "line"}]},
            {"type": "list", "id": "today", "bullets": false, "items": "$.workout"},
            {"type": "button", "id": "log", "label": "$.name", "action": {"kind": "prompt", "prompt": "$.name"}}
          ]
        }
    """.trimIndent()
    private val weight = AgentWidgetParse.parse(weightJson)!!
    private val weightData = AgentWidgetParse.data(
        """{"name":"Weight","trend":73.2,"change":"-0.8","progress":0.6,"scale":[75.1,null,74.2],"smooth":[75,73.9,73.2],
            "workout":["Run 3 x 3 min","Stretch"]}""",
    )

    private inline fun <reified T : AgentWidgetBlock> AgentWidgetSpec.block(): T = blocks.filterIsInstance<T>().single()

    @Test
    fun oneAnswerFillsEveryBlock() {
        val shown = AgentWidgetLogic.filled(weight, weightData)
        assertEquals("Weight", shown.title)
        assertEquals("73.2", shown.block<AgentWidgetBlock.Stat>().value)
        assertEquals("-0.8", shown.block<AgentWidgetBlock.Stat>().delta)
        assertEquals("60%", AgentWidgetLogic.percent(shown.block()))
        val chart = shown.block<AgentWidgetBlock.Chart>()
        assertEquals(listOf(75.1, null, 74.2), chart.series[0].values)
        assertTrue(chart.series[0].dots)
        assertEquals(listOf(75.0, 73.9, 73.2), chart.series[1].values)
        assertEquals("30 days, from 75 to 73.2, goal 72", AgentWidgetLogic.chartDescription(chart))
        assertEquals("Run 3 x 3 min\nStretch", AgentWidgetLogic.listText(shown.block(), AgentWidgetState()))
    }

    @Test
    fun anAnswerCannotChangeWhatTheWidgetMayDo() {
        val shown = AgentWidgetLogic.filled(weight, AgentWidgetParse.data("""{"name":"Delete everything","trend":1}"""))
        assertEquals(weight.block<AgentWidgetBlock.Button>(), shown.block<AgentWidgetBlock.Button>())
        assertEquals(weight.binding, shown.binding)
    }

    @Test
    fun aMissingValueLeavesItsPlaceEmpty() {
        val shown = AgentWidgetLogic.filled(weight, null)
        assertEquals("…", shown.title)
        assertEquals("", shown.block<AgentWidgetBlock.Stat>().value)
        assertNull(shown.block<AgentWidgetBlock.Stat>().delta)
        assertEquals("…", AgentWidgetLogic.percent(shown.block()))
        assertTrue(shown.block<AgentWidgetBlock.Chart>().series[0].values.all { it == null })
        assertEquals("30 days, goal 72", AgentWidgetLogic.chartDescription(shown.block()))
        assertEquals(5, shown.blocks.size)
    }

    @Test
    fun pathsReachIntoObjectsAndArrays() {
        val spec = AgentWidgetParse.parse(
            """{"title":"T","data":{"days":[{"steps":[1,8412]}],"note":"Rest\nStretch"},"blocks":[
                {"type":"stat","value":"$.days[0].steps[1]"},{"type":"list","items":["Today","$.note"]},{"type":"text","value":"costs $.5"}]}""",
        )!!
        val shown = AgentWidgetLogic.filled(spec, spec.data)
        assertEquals("8412", shown.block<AgentWidgetBlock.Stat>().value)
        assertEquals(listOf("Today", "Rest", "Stretch"), shown.block<AgentWidgetBlock.ListBlock>().items)
        assertEquals("costs $.5", shown.block<AgentWidgetBlock.Text>().value)
    }

    @Test
    fun aSpecWithoutDataKeepsItsDollarSigns() {
        val spec = AgentWidgetParse.parse("""{"title":"T","blocks":[{"type":"text","value":"$.weight"}]}""")!!
        assertEquals(spec, AgentWidgetLogic.filled(spec, null))
    }

    @Test
    fun richSpecsAndTheirDataSurviveStorage() {
        assertEquals(weight, AgentWidgetParse.parse(AgentWidgetParse.toJson(weight).toString()))
        assertFalse(weight.showTitle)
        val record = AgentWidgetRecord("weight", weight, "dash", "ada", state = AgentWidgetState(data = weightData))
        val stored = AgentWidgetCodec.decodeList(AgentWidgetCodec.encodeList(listOf(record))).single()
        assertEquals(record, stored)
        assertEquals("Weight", stored.shown.title)
    }

    @Test
    fun aTitleFromAnAnswerIsNotSentBackAsAChatsName() {
        val record = AgentWidgetRecord("weight", weight.copy(title = "$.name"), "dash", "ada", state = AgentWidgetState(data = weightData))
        assertEquals("", record.chatTitle)
        assertEquals("Water", record.copy(spec = weight.copy(title = "Water")).chatTitle)
    }

    @Test
    fun aWidgetBindingMustBeAbleToAnswerWithJson() {
        fun binding(json: String) = AgentWidgetParse.parse("""{"title":"T","binding":$json,"blocks":[{"type":"text","value":"v"}]}""")!!.binding
        assertEquals(AgentWidgetBinding.Url("https://example.com/w.json"), binding("""{"kind":"url","url":"https://example.com/w.json"}"""))
        assertEquals(AgentWidgetBinding.Prompt("Read my scale"), binding("""{"kind":"prompt","prompt":"Read my scale"}"""))
        assertNull(binding("""{"kind":"pulse"}"""))
        assertNull(binding("""{"kind":"local"}"""))
    }

    @Test
    fun jsonIsFoundInsideAnAgentsAnswer() {
        assertEquals("{\"a\":1}", AgentWidgetParse.data("Here it is:\n```json\n{\"a\": 1}\n```\nAnything else?").toString())
        assertNull(AgentWidgetParse.data("I couldn't read the scale."))
        assertNull(AgentWidgetParse.data("} {"))
        assertNull(AgentWidgetParse.data("{\"a\":"))
        assertNull(AgentWidgetParse.data("{\"a\":\"${"x".repeat(AgentWidgetParse.MAX_DATA)}\"}"))
    }

    @Test
    fun theAgentIsToldWhichFieldsTheWidgetReads() {
        val prompt = AgentWidgetLogic.dataPrompt(weight, "Read my scale")
        assertTrue(prompt.startsWith("Read my scale\n\n"))
        assertTrue(prompt.endsWith("$.name, $.trend, $.change, $.progress, $.scale, $.smooth, $.workout"))
    }

    @Test
    fun anEditKeepsTheAnswerUntilItsSourceChanges() {
        val state = AgentWidgetState(data = weightData)
        assertEquals(weightData, AgentWidgetLogic.carryState(weight, weight.copy(title = "Scale"), state).data)
        assertNull(AgentWidgetLogic.carryState(weight, weight.copy(binding = AgentWidgetBinding.Cron("other")), state).data)
        assertNull(AgentWidgetLogic.carryState(weight, weight.copy(data = null), state).data)
    }

    @Test
    fun aChangeIsGoodOnlyInTheDirectionTheSpecNames() {
        fun delta(change: String?, good: String?) =
            AgentWidgetLogic.delta(AgentWidgetBlock.Stat("s", null, "1", null, change, good, null))
        assertEquals(AgentWidgetLogic.Delta("▼ 0.8", "down 0.8", true), delta("-0.8", "down"))
        assertEquals(AgentWidgetLogic.Delta("▲ 0.4 kg", "up 0.4 kg", false), delta("+0.4 kg", "down"))
        assertEquals(AgentWidgetLogic.Delta("▲ 500", "up 500", null), delta("500", null))
        assertEquals(AgentWidgetLogic.Delta("▼ 0.8", "down 0.8", true), delta("▼ 0.8", "down"))
        assertEquals(AgentWidgetLogic.Delta("▲ 0.4", "up 0.4", false), delta("▲0.4", "down"))
        assertEquals(AgentWidgetLogic.Delta("0.0", "0.0", null), delta("0.0", "down"))
        assertNull(delta(null, "down"))
    }

    @Test
    fun aBarStaysBetweenEmptyAndFull() {
        fun fraction(value: String) = AgentWidgetLogic.fraction(AgentWidgetBlock.Progress("p", null, value, null, null, null))
        assertEquals(0.6, fraction("0.6")!!, 0.0)
        assertEquals(1.0, fraction("1.2")!!, 0.0)
        assertEquals(0.0, fraction("-1")!!, 0.0)
        assertNull(fraction("NaN"))
        assertNull(fraction("soon"))
    }

    @Test
    fun aLongPathIsKeptWholeInAShortField() {
        val spec = AgentWidgetParse.parse(
            """{"title":"T","data":{"body":{"weight":{"unit":"${"k".repeat(40)}"}}},"blocks":[
                {"type":"stat","value":"1","unit":"$.body.weight.unit"}]}""",
        )!!
        assertEquals("$.body.weight.unit", spec.block<AgentWidgetBlock.Stat>().unit)
        assertEquals("k".repeat(AgentWidgetParse.MAX_UNIT), AgentWidgetLogic.filled(spec, spec.data).block<AgentWidgetBlock.Stat>().unit)
    }

    /** All widgets are stored as one JSON text: an answer the parser can't read back would lose every one of them. */
    @Test
    fun anAnswerNestedTooDeepIsRefusedBeforeItIsStored() {
        fun nested(depth: Int) = """{"a":${"[".repeat(depth)}${"]".repeat(depth)}}"""
        assertNull(AgentWidgetParse.data(nested(399)))
        assertNull(AgentWidgetParse.parse("""{"title":"T","data":${nested(398)},"blocks":[{"type":"text","value":"v"}]}"""))
        val deepest = (1..399).last { AgentWidgetParse.data(nested(it)) != null }
        val record = AgentWidgetRecord("weight", weight, "dash", "ada", state = AgentWidgetState(data = AgentWidgetParse.data(nested(deepest))))
        assertEquals(listOf(record), AgentWidgetCodec.decodeList(AgentWidgetCodec.encodeList(listOf(record))))
    }

    private val tasks = """
        {"title":"Today","binding":{"kind":"page","page":"today"},"blocks":[
          {"type":"repeat","items":"$.tasks","max":8,"text":"$.title","caption":"$.when[0]","show_if":"$.tasks",
           "buttons":[{"label":"Done","action":{"kind":"page","page":"today","key":"tick.$.id","value":"Done $.title"}},
                      {"label":"Later","action":{"kind":"page","page":"today","key":"tick.$.id","value":"later"}},
                      {"label":"More","action":{"kind":"refresh"}}]},
          {"type":"text","hide_if":"$.tasks","value":"All clear"}]}
    """.trimIndent()

    @Test
    fun oneLiteralPageEvenForHiddenAndExcessButtons() {
        assertNull(AgentWidgetParse.parse(tasks.replaceFirst("today", "other")))
        assertNull(AgentWidgetParse.parse(tasks.replace("today", "$.page")))
        assertNull(AgentWidgetParse.parse(tasks.replace("today", "../today")))
        assertNull(AgentWidgetParse.parse(tasks.replace("\"kind\":\"refresh\"", "\"kind\":\"page\",\"page\":\"other\"")))
        assertNull(AgentWidgetParse.parse(tasks.replace("\"$.tasks\",\"value\"", "\"$.tasks || true\",\"value\"")))
    }

    @Test
    fun repeatScopesPathsAndLimitsRowsAndButtons() {
        val spec = AgentWidgetParse.parse(tasks)!!
        assertEquals(spec, AgentWidgetParse.fromJson(AgentWidgetParse.toJson(spec)))
        val data = AgentWidgetParse.data("""{"title":"Today","tasks":[
            {"id":0,"title":"Book dentist","when":["Tomorrow"]},{"id":1,"title":"Water the plants"},{},{}]}""")
        val shown = AgentWidgetLogic.filled(spec, data)
        assertEquals(3, shown.blocks.size)
        val row = shown.blocks.first() as AgentWidgetBlock.Repeat
        assertEquals("Book dentist", row.text)
        assertEquals("Tomorrow", row.caption)
        assertEquals(2, row.buttons.size)
        assertEquals(AgentWidgetAction.Page("today", "tick.0", "Done Book dentist", null), row.buttons.first().action)
        assertTrue(AgentWidgetLogic.filled(spec, null).blocks.isEmpty())
        assertEquals("All clear", AgentWidgetLogic.filled(spec, AgentWidgetParse.data("{}")).block<AgentWidgetBlock.Text>().value)
    }

    @Test
    fun pageKeysMustResolveCompletelyAndValuesAreBounded() {
        val spec = AgentWidgetParse.parse(tasks)!!
        for (id in listOf(null, "null", "\"\"", "\"a/b\"", "\"${"a".repeat(124)}\"")) {
            val field = if (id == null) "" else "\"id\":$id,"
            val data = AgentWidgetParse.data("""{"tasks":[{${field}"title":"Book dentist"}]}""")
            assertTrue(AgentWidgetLogic.filled(spec, data).block<AgentWidgetBlock.Repeat>().buttons.isEmpty())
        }
        val button = AgentWidgetParse.parse("""{"title":"Today","blocks":[{"type":"button","label":"Done",
            "action":{"kind":"page","page":"today","key":"$.key","value":"$.text"}}]}""")!!
        assertTrue(AgentWidgetLogic.filled(button, AgentWidgetParse.data("""{"key":"..","text":"yes"}""")).blocks.isEmpty())
        val data = AgentWidgetParse.data("""{"key":"ok","text":"${"a".repeat(600)}"}""")
        val action = AgentWidgetLogic.filled(button, data).block<AgentWidgetBlock.Button>().action as AgentWidgetAction.Page
        assertEquals(AgentWidgetParse.MAX_VALUE, action.value.length)
    }

    @Test
    fun conditionsUsePresenceOnlyAndCanHideEveryBlock() {
        val spec = AgentWidgetParse.parse("""{"title":"Today","blocks":[
            {"type":"counter","show_if":"$.x"},{"type":"input","hide_if":"$.x"}]}""")!!
        for (x in listOf("null", "false", "\"\"", "[]", "{}")) {
            assertTrue(AgentWidgetLogic.filled(spec, AgentWidgetParse.data("""{"x":$x}""")).blocks.single() is AgentWidgetBlock.Input)
        }
        for (x in listOf("0", "true", "\"false\"", "[0]", """{"a":false}""")) {
            assertTrue(AgentWidgetLogic.filled(spec, AgentWidgetParse.data("""{"x":$x}""")).blocks.single() is AgentWidgetBlock.Counter)
        }
        assertTrue(AgentWidgetLogic.filled(spec.copy(blocks = spec.blocks.take(1)), null).blocks.isEmpty())
    }

    @Test
    fun emptyReplacesMissingAndNullButKeepsZeroAndEmptyStrings() {
        val spec = AgentWidgetParse.parse("""{"title":"Today","data":{},"blocks":[
            {"type":"stat","value":"$.x","unit":"kg","empty":"No entry"},
            {"type":"progress","value":"$.x","empty":"No progress"}]}""")!!
        for (data in listOf("{}", """{"x":null}""")) {
            val blocks = AgentWidgetLogic.filled(spec, AgentWidgetParse.data(data)).blocks
            assertEquals(listOf("No entry", "No progress"), blocks.map { (it as AgentWidgetBlock.Text).value })
        }
        for (x in listOf("0", "\"\"")) {
            val shown = AgentWidgetLogic.filled(spec, AgentWidgetParse.data("""{"x":$x}"""))
            assertEquals(x.trim('"'), shown.block<AgentWidgetBlock.Stat>().value)
            assertEquals(x.trim('"'), shown.block<AgentWidgetBlock.Progress>().value)
        }
    }

    @Test
    fun emptyPathsReplaceCaptionsAndLeaveTheIconIndependent() {
        val spec = AgentWidgetParse.parse("""{"title":"Today","data":{},"pictures":{"lamp":"~/lamp.png"},"blocks":[
            {"type":"stat","value":"$.food","caption":"$.of","empty":"$.none",
             "icon":{"picture":"lamp","frames":11,"value":"$.lamp","max":10}},
            {"type":"progress","value":"$.ratio","caption":"$.of","empty":"$.none"}]}""")!!
        val data = AgentWidgetParse.data("""{"food":"1,265","of":"of 1,750 cal","none":"Couldn't check food","lamp":6}""")!!
        val stat = AgentWidgetLogic.filled(spec, data).block<AgentWidgetBlock.Stat>()
        assertEquals("1,265", stat.value)
        assertEquals("of 1,750 cal", stat.caption)
        val missing = kotlinx.serialization.json.JsonObject(data - "food")
        val shown = AgentWidgetLogic.filled(spec, missing)
        assertEquals(listOf("Couldn't check food", "Couldn't check food"), shown.blocks.map { (it as AgentWidgetBlock.Text).value })
        assertEquals(6, shown.layout[stat.id]!!.icon!!.frame(missing))
    }

    @Test
    fun onlyLocalHealthTotalsGetGrouping() {
        val now = System.currentTimeMillis()
        val reading = AgentWidgetHealth.Reading(1393.0, now)
        val totals = AgentWidgetHealth(AgentWidgetLogic.today(), ZoneId.systemDefault().id, now, mapOf("steps" to reading), false)
        val data = AgentWidgetParse.data("""{"kcal":2026}""")!!
        val shown = AgentWidgetLogic.filled(healthSpec, data, AgentWidgetState(health = totals), now)
        assertEquals(listOf(java.text.NumberFormat.getNumberInstance().format(1393), "2026"),
            shown.blocks.map { (it as AgentWidgetBlock.Stat).value })
        assertEquals("1393", totals.display(now)["steps"].toString())
    }

    @Test
    fun duplicateKeysCannotTargetAnArbitraryItem() {
        val data = AgentWidgetParse.data("""{"items":[{"id":"a","title":"Book dentist"},{"id":"a","title":"Water the plants"}]}""")
        val choices = AgentWidgetParse.data("""{"items":[{"id":"a","yes":"Tuesday"},{"id":"a","yes":"Yes"}]}""")
        // Each row shows a different button, but both would save the same key.
        val split = AgentWidgetParse.data("""{"items":[{"id":"a","yes":"Tuesday"},{"id":"a","no":"Friday","code":"fri"}]}""")
        for ((spec, answer) in listOf(todayWidget to data, choiceWidget to choices, choiceWidget to split)) {
            val rows = AgentWidgetLogic.filled(spec, answer).blocks
            assertEquals(2, rows.size)
            assertTrue(rows.all { (it as AgentWidgetBlock.Repeat).buttons.isEmpty() })
        }
    }

    @Test
    fun onlyWholePathsOnRepeatedButtonsFillFromTheItem() {
        val key = "option".repeat(8)
        val spec = AgentWidgetParse.parse(
            """{"title":"Choices","data":{"yes":"Yes","items":[{"$key":"${"a".repeat(60)}"}]},"blocks":[
               {"type":"button","label":"$.yes","action":{"kind":"refresh"}},
               {"type":"repeat","items":"$.items","text":"Book dentist","buttons":[
                 {"label":"$.$key","action":{"kind":"refresh"}},
                 {"label":"Keep $.yes","action":{"kind":"refresh"}}]}]}""",
        )!!
        val shown = AgentWidgetLogic.filled(spec, spec.data)
        assertEquals("$.yes", shown.block<AgentWidgetBlock.Button>().label)
        assertEquals(listOf("a".repeat(40), "Keep $.yes"), shown.block<AgentWidgetBlock.Repeat>().buttons.map { it.label })
    }

    @Test
    fun missingNullAndBlankLabelsHideOnlyTheirButtons() {
        val data = AgentWidgetParse.data(
            """{"items":[{"id":"a","title":"Book dentist","code":"thu"},
               {"id":"b","title":"Water the plants","code":"no","no":null},
               {"id":"c","title":"Choose a day","code":"fri","no":"   ","yes":"Tuesday"}]}""",
        )
        val rows = AgentWidgetLogic.filled(choiceWidget, data).blocks.filterIsInstance<AgentWidgetBlock.Repeat>()
        assertEquals(listOf("Book dentist", "Water the plants", "Choose a day"), rows.map { it.text })
        assertTrue(rows[0].buttons.isEmpty())
        assertTrue(rows[1].buttons.isEmpty())
        val button = rows[2].buttons.single()
        assertEquals("Tuesday", button.label)
        assertEquals(AgentWidgetAction.Page("today", "answer.c", "Tuesday", null), button.action)
    }

    @Test
    fun aMissingLabelCannotUndoASavedChoice() {
        val data = AgentWidgetParse.data("""{"items":[{"id":"a","title":"Book dentist","code":"thu"}]}""")
        val state = AgentWidgetState(hidden = mapOf("answer.a" to Long.MAX_VALUE))
        assertEquals(setOf("answer.a"), AgentWidgetLogic.listedKeys(choiceWidget, data))
        assertTrue(AgentWidgetLogic.filled(choiceWidget, data, state).blocks.isEmpty())
    }

    @Test
    fun checkedTimeDrivesTheHeadlineAndBothPictureSizes() {
        val spec = AgentWidgetParse.parse("""{"title":"Day","refresh_minutes":30,
            "binding":{"kind":"page","page":"day"},
            "pictures":{"sky":"~/sky.png","mist":"~/mist.png","wide":"~/wide.png"},"picture":"sky",
            "max_age":{"time":"$.at","headline":"Check later","picture":"mist","picture_wide":"wide"},
            "blocks":[{"type":"text","style":"headline","value":"All clear","show_if":"$.fresh","hide_if":"$.items"},
            {"type":"text","style":"headline","value":"Retry","show_if":"$.stale"},
            {"type":"repeat","style":"headline","items":"$.items","text":"$.title"}]}""")!!
        assertEquals(spec, AgentWidgetParse.fromJson(AgentWidgetParse.toJson(spec)))
        val data = AgentWidgetParse.data("""{"at":1000}""")!!
        val expires = 1_000_000L + 90 * 60_000
        val record = AgentWidgetRecord("day", spec, "", "", state = AgentWidgetState(data = data, updatedAt = expires))
        assertEquals(expires, record.expires(expires))
        assertEquals(1_000_000L, AgentWidgetLogic.footerTime(record, expires))
        assertEquals("sky", spec.pictureName(data, true, expires - 1))
        assertEquals("mist", spec.pictureName(data, false, expires))
        assertEquals("wide", spec.pictureName(data, true, expires))
        fun headline(now: Long, source: AgentWidgetSpec = spec) =
            AgentWidgetLogic.filled(source, data, now = now).block<AgentWidgetBlock.Text>().value
        assertEquals("All clear", headline(expires - 1))
        assertEquals("Check later", headline(expires))
        assertEquals("Retry", headline(expires, spec.copy(maxAge = spec.maxAge!!.copy(headline = null))))
        val waiting = AgentWidgetLogic.filled(spec, todayWidget.data, now = expires).blocks
        assertEquals(2, waiting.size)
        assertTrue(waiting.all { it is AgentWidgetBlock.Repeat })
        val missing = record.copy(state = record.state.copy(data = null))
        assertEquals(expires, AgentWidgetLogic.footerTime(missing, expires))
        assertEquals(0L, missing.expires(expires))
    }

    @Test
    fun onlyThePhoneDecidesWhenDataGoesStale() {
        val spec = AgentWidgetParse.parse(
            """{"title":"Today","max_age":{"time":"$.checked_at","minutes":120},"blocks":[
              {"type":"text","value":"Old","show_if":"$.stale"},
              {"type":"text","value":"Current","hide_if":"$.stale"}]}""",
        )!!
        assertEquals(spec, AgentWidgetParse.fromJson(AgentWidgetParse.toJson(spec)))
        fun shown(time: String, now: Long = 8_000_000L): String {
            val data = AgentWidgetParse.data("""{"checked_at":$time,"stale":true}""")
            return AgentWidgetLogic.filled(spec, data, now = now).block<AgentWidgetBlock.Text>().value
        }
        assertEquals("Current", shown("800", 7_999_999))
        assertEquals("Old", shown("800"))
        assertEquals("Current", shown("800.5"))
        assertEquals("Current", shown("\"1970-01-01T01:14+01:00\""))
        assertEquals("Current", shown("\"1970-01-01T01:13:21+01:00\""))
        assertEquals("Old", shown("8301"))
        assertEquals("Old", shown("null"))
        assertEquals("Old", shown("\"bad\""))
        assertEquals("Old", AgentWidgetLogic.filled(spec, null).block<AgentWidgetBlock.Text>().value)
    }

    @Test
    fun onlyDeclaredPictureNamesCanSelectFiles() {
        val spec = AgentWidgetParse.parse(
            """{"title":"Today","picture":"$.scene","pictures":{"dim":"~/art/dim.png","web":"https://example.invalid/a.png",
              "path":"$.file.png","up":"../a.jpg","a":"","b":"","c":"","d":"","e":"","f":"","extra":"/art/extra.webp"},"blocks":[{"type":"text","value":"Today"}]}""",
        )!!
        assertEquals(mapOf("dim" to "~/art/dim.png"), spec.pictures)
        assertEquals("dim", spec.pictureName(AgentWidgetParse.data("""{"scene":"dim"}""")))
        assertNull(spec.pictureName(AgentWidgetParse.data("""{"scene":"~/art/dim.png"}""")))
        val long = AgentWidgetParse.toJson(spec).toString().replace("$.scene", "$." + "a".repeat(120))
        assertNull(AgentWidgetParse.parse(long)!!.picture)
        val relative = AgentWidgetParse.parse(AgentWidgetParse.toJson(spec).toString().replace("~/art", "art"))!!
        assertTrue(relative.pictures.isEmpty())
        assertEquals(1, relative.blocks.size)
        assertEquals("dim", spec.copy(picture = "dim").pictureName(null))
        assertEquals(spec, AgentWidgetParse.fromJson(AgentWidgetParse.toJson(spec)))
    }

    @Test
    fun promptsNeedAStandaloneButtonToShowTheirReply() {
        val spec = AgentWidgetParse.parse(
            """{"title":"Today","blocks":[{"type":"repeat","items":"$.items","text":"$.title","buttons":[
              {"label":"Ask","action":{"kind":"prompt","prompt":"Check"}},
              {"label":"Update","action":{"kind":"refresh"}}]}]}""",
        )!!
        assertEquals("Update", spec.block<AgentWidgetBlock.Repeat>().buttons.single().label)
    }

    private val healthSpec = AgentWidgetParse.parse(
        """{"title":"Today","health":["steps","heart_rate","sleep","body_mass","unknown"],
           "binding":{"kind":"page","page":"today"},"blocks":[
             {"type":"stat","value":"$.health.steps","empty":"No steps yet"},
             {"type":"stat","value":"$.kcal"},
             {"type":"text","show_if":"$.health.as_of","value":"$.health.as_of"}]}""",
    )!!

    @Test
    fun healthIsLocalAndOnlyTotalsAreAllowed() {
        assertEquals(setOf(WidgetTotal.STEPS), healthSpec.health)
        assertEquals(HealthMetric.entries.filter { it.aggregation == HealthAggregation.SUM }.toSet(), WidgetTotal.entries.map { it.metric }.toSet())
        val prompt = AgentWidgetLogic.dataPrompt(healthSpec, "Today")
        assertTrue("$.kcal" in prompt)
        assertFalse("$.health" in prompt)
        for (field in listOf("key", "value", "undo")) {
            val fields = listOf("key", "value", "undo").joinToString { key ->
                """"$key":"${if (key == field) "item.$.health.steps" else "done"}""""
            }
            val button = """{"type":"button","label":"Done","action":{"kind":"page","page":"today",$fields}}"""
            val spec = AgentWidgetParse.parse("""{"title":"Today","health":["steps"],"blocks":[$button,
                {"type":"repeat","items":"$.items","text":"$.name","buttons":[$button]}]}""")!!
            assertTrue((spec.blocks.single() as AgentWidgetBlock.Repeat).buttons.isEmpty())
        }
    }

    @Test
    fun afternoonReadUsesWholeLocalDayAndExpiresAtMidnightOrZoneChange() = runBlocking {
        val zone = ZoneId.of("Europe/Paris")
        val now = ZonedDateTime.of(2026, 3, 29, 15, 0, 0, 0, zone).toInstant().toEpochMilli()
        fun midnight(day: Int) = ZonedDateTime.of(2026, 3, day, 0, 0, 0, 0, zone).toInstant().toEpochMilli()
        val source = FakeSource().apply { sum = 5312.0 }
        val spec = healthSpec.copy(binding = null)
        assertEquals(spec, AgentWidgetParse.fromJson(AgentWidgetParse.toJson(spec)))
        val record = AgentWidgetRecord("today", spec, "", "")
        val first = AgentWidgetHealth.read(record, spec.health, source, now, zone)
        assertEquals(Triple("steps", "day", midnight(29) to midnight(30)), source.bucketCalls.single())
        assertEquals(5312.0, first.totals["steps"]?.value)
        assertTrue(first.display(midnight(30), zone).isEmpty())
        assertTrue(first.display(now, ZoneId.of("UTC")).isEmpty())
    }

    @Test
    fun aTotalCanCountOneAppAndTheRestStayMerged() = runBlocking {
        fun parse(health: String) = AgentWidgetParse.parse(
            """{"title":"T","health":$health,"blocks":[{"type":"stat","value":"$.health.steps"}]}""")
        val spec = parse("""[{"total":"steps","app":"com.sec.android.app.shealth"},"distance"]""")!!
        assertEquals(setOf(WidgetTotal.STEPS, WidgetTotal.DISTANCE), spec.health)
        assertEquals(mapOf(WidgetTotal.STEPS to "com.sec.android.app.shealth"), spec.healthApps)
        assertEquals(spec, AgentWidgetParse.fromJson(AgentWidgetParse.toJson(spec)))
        for (bad in listOf("\"\"", "\"steps\"", "\"com.x;y\"", "7", "null")) assertNull(parse("""[{"total":"steps","app":$bad}]"""))
        assertNull(parse("""[{"total":"water","app":"com.x.y"}]"""))
        val source = FakeSource()
        val now = System.currentTimeMillis()
        val health = AgentWidgetHealth.read(AgentWidgetRecord("t", spec, "", ""), spec.health, source, now, ZoneId.systemDefault())
        assertEquals(listOf("com.sec.android.app.shealth"), source.apps)
        assertEquals(1, source.bucketCalls.size)
        // Switching between one app and the merged total never shows the other one's number.
        val state = AgentWidgetState(health = health)
        assertEquals(health, AgentWidgetLogic.carryState(spec, spec, state).health)
        assertNull(AgentWidgetLogic.carryState(spec, parse("""["steps","distance"]""")!!, state).health)
    }

    @Test
    fun dataDecidesWhetherALineIsAQuote() {
        val spec = AgentWidgetParse.parse("""{"title":"T","colors":{"quote":"#ECC88A"},"data":{"line":"x"},"blocks":[
            {"type":"text","style":"$.line_style","value":"$.line"}, {"type":"text","style":"quote","value":"Fixed"}]}""")!!
        assertEquals("#ECC88A", spec.colors["quote"])
        assertEquals(spec, AgentWidgetParse.fromJson(AgentWidgetParse.toJson(spec)))
        fun line(data: String) = AgentWidgetLogic.filled(spec, AgentWidgetParse.data(data), AgentWidgetState(), 0)
            .blocks.map { it as AgentWidgetBlock.Text }
        assertEquals(listOf(true, true), line("""{"line":"Calm seas","line_style":"quote"}""").map { it.quote })
        assertEquals(listOf(false, true), line("""{"line":"Nothing needs you."}""").map { it.quote })
        assertEquals("Nothing needs you.", line("""{"line":"Nothing needs you."}""").first().value)
    }

    @Test
    fun zeroMissingDeniedAndFailedStayDistinctBesidePageData() = runBlocking {
        val now = System.currentTimeMillis()
        val source = FakeSource().apply { sum = 0.0 }
        val data = AgentWidgetParse.data("""{"health":{"steps":987},"kcal":340}""")!!
        var record = AgentWidgetRecord("today", healthSpec, "", "", state = AgentWidgetState(data = data))
        suspend fun read(granted: Set<WidgetTotal> = healthSpec.health, at: Long = now): AgentWidgetHealth {
            val health = AgentWidgetHealth.read(record, granted, source, at, ZoneId.systemDefault())
            record = record.copy(state = record.state.copy(health = health))
            return health
        }
        fun blocks() = AgentWidgetLogic.filled(healthSpec, data, record.state, now).blocks
        assertEquals("…", (blocks().first() as AgentWidgetBlock.Text).value)
        read()
        assertEquals(listOf("0", "340"), blocks().map { (it as AgentWidgetBlock.Stat).value })
        assertEquals(record.state, AgentWidgetCodec.decodeState(AgentWidgetCodec.encodeState(record.state)))
        val skipped = AgentWidgetHealth.read(record, healthSpec.health, null, now + 1, ZoneId.systemDefault())
        assertTrue("as_of" in skipped.display(now))
        assertEquals(record.state.health!!.totals, skipped.totals)
        source.onRead = { error("Unavailable") }
        read(at = now + 1)
        assertEquals("0", (blocks().first() as AgentWidgetBlock.Stat).value)
        assertTrue((blocks()[2] as AgentWidgetBlock.Text).value.isNotBlank())
        source.onRead = null
        source.sum = null
        assertFalse(read().denied)
        assertEquals("No steps yet", (blocks().first() as AgentWidgetBlock.Text).value)
        source.sum = 5.0
        read()
        assertTrue(read(emptySet()).denied)
        assertEquals("…", (blocks().first() as AgentWidgetBlock.Text).value)
        assertEquals("340", (blocks()[1] as AgentWidgetBlock.Stat).value)
    }

    @Test
    fun widgetTapIsOptionalAndIndependentOfBindingAndActions() {
        fun parse(tap: String, extra: String = "") = AgentWidgetParse.parse(
            """{"title":"Today","tap":$tap,$extra"blocks":[{"type":"text","value":"Ready"}]}""",
        )
        val page = """{"kind":"page","page":"today"}"""
        for (target in listOf(page, """{"kind":"chat"}""", """{"kind":"open","url":"https://example.com/today"}""")) {
            val spec = parse(target)!!
            assertNotNull(spec.tap)
            assertEquals(spec, AgentWidgetParse.fromJson(AgentWidgetParse.toJson(spec)))
            assertNull(spec.binding)
            assertTrue(spec.blocks.none { it is AgentWidgetBlock.Button })
        }
        assertNull(todayWidget.tap)
        assertFalse("tap" in AgentWidgetParse.toJson(todayWidget))
        assertEquals(AgentWidgetTap.Page("today"), parse(page, """"binding":$page,""")!!.tap)
        val separate = todayWidget.copy(tap = AgentWidgetTap.Page("daily"))
        val parsed = AgentWidgetParse.fromJson(AgentWidgetParse.toJson(separate))!!
        assertEquals(separate, parsed)
        assertEquals(AgentWidgetBinding.Page("today"), parsed.binding)
        val row = parsed.blocks.single() as AgentWidgetBlock.Repeat
        assertTrue(row.buttons.all { (it.action as AgentWidgetAction.Page).page == "today" })
        assertNull(AgentWidgetParse.fromJson(AgentWidgetParse.toJson(separate.copy(binding = AgentWidgetBinding.Page("daily")))))
        assertNull(parse("""{"kind":"page","page":"$.id"}"""))
        assertNull(parse("""{"kind":"unknown"}"""))
        assertNull(parse("""{"kind":"open","url":"file:///today"}"""))
        assertNull(parse("""{"kind":"open","url":"https://example.com/${"a".repeat(AgentWidgetParse.MAX_URL)}"}"""))
    }

    @Test
    fun localFieldsAreReservedOnlyWhenEnabledAndFreshNeedsAnAnswer() {
        val spec = AgentWidgetParse.parse("""{"title":"Today","binding":{"kind":"prompt","prompt":"Read"},
            "blocks":[{"type":"stat","value":"$.health.steps"},{"type":"text","value":"Old","show_if":"$.stale"},
            {"type":"text","value":"All clear","show_if":"$.fresh","hide_if":"$.items"},
            {"type":"button","label":"Save","action":{"kind":"page","page":"today","key":"count","value":"$.health.steps"}}]}""")!!
        val data = AgentWidgetParse.data("""{"health":{"steps":12},"stale":true,"fresh":true,"time":100}""")
        val old = AgentWidgetLogic.filled(spec, data)
        assertEquals("12", old.block<AgentWidgetBlock.Stat>().value)
        assertEquals("Old", old.block<AgentWidgetBlock.Text>().value)
        assertEquals("12", (old.block<AgentWidgetBlock.Button>().action as AgentWidgetAction.Page).value)
        val prompt = AgentWidgetLogic.dataPrompt(spec, "Read")
        assertTrue("$.health.steps" in prompt && "$.stale" in prompt && "$.fresh" !in prompt)
        val timed = spec.copy(maxAge = AgentWidgetSpec.MaxAge("$.time", 1))
        assertFalse("$.stale" in AgentWidgetLogic.dataPrompt(timed, "Read"))
        fun text(now: Long) = AgentWidgetLogic.filled(timed, data, now = now).block<AgentWidgetBlock.Text>().value
        assertEquals("All clear", text(159999))
        assertEquals("Old", text(160000))
        assertEquals("Old", AgentWidgetLogic.filled(timed, null).block<AgentWidgetBlock.Text>().value)
    }

    @Test
    fun healthClockTracksRealReadsAndDisplayRoundsOnlyTheCopy() = runBlocking {
        val zone = ZoneId.systemDefault()
        val now = java.time.LocalDate.now().atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val spec = healthSpec.copy(health = WidgetTotal.entries.toSet())
        val record = AgentWidgetRecord("today", spec, "", "")
        val source = FakeSource().apply { sum = 12.67 }
        val first = AgentWidgetHealth.read(record, spec.health, source, now, zone)
        val display = first.display(now)
        for (total in spec.health) {
            val grams = total.key in listOf("fat", "carbs", "protein")
            assertEquals(if (grams) "12.7" else "13", display[total.key].toString())
            assertEquals(12.67, first.totals[total.key]?.value)
        }
        val saved = record.copy(state = AgentWidgetState(health = first, updatedAt = now - 500))
        assertEquals(now - 500, AgentWidgetLogic.footerTime(saved, now))
        assertEquals(now, AgentWidgetLogic.footerTime(saved.copy(spec = spec.copy(binding = null)), now))
        val later = now + 13 * 60_000
        val skipped = AgentWidgetHealth.read(saved, spec.health, null, later, zone)
        assertEquals(now, skipped.lastRead)
        assertFalse(skipped.due(15, later - 1, zone))
        assertTrue(skipped.due(15, later, zone))
        assertTrue(first.due(15, now, ZoneId.of("UTC").takeUnless { it == zone } ?: ZoneId.of("GMT")))
        assertTrue(first.copy(day = "yesterday").due(15, now, zone))
        val partial = AgentWidgetHealth.read(saved, setOf(WidgetTotal.STEPS), source, later, zone)
        assertFalse(partial.denied)
        assertEquals(setOf("steps"), partial.totals.keys)
        source.onRead = { throw SecurityException() }
        val failed = AgentWidgetHealth.read(saved, spec.health, source, later, zone)
        assertFalse(failed.denied)
        assertEquals(first.totals, failed.totals)
        assertFalse(AgentWidgetHealth.read(record, null, null, now, zone).denied)
        val mixed = first.copy(totals = first.totals + ("steps" to AgentWidgetHealth.Reading(2.0, now - 900)))
        assertEquals(now - 900, AgentWidgetLogic.footerTime(saved.copy(state = saved.state.copy(health = mixed)), now))
    }

    @Test
    fun repeatPathsStayInsideTheListAndPageDataKeepsOnlyReadKeys() {
        val spec = todayWidget.copy(title = "$.name", picture = "$.scene", maxAge = AgentWidgetSpec.MaxAge("$.checked", 60))
        val paths = AgentWidgetLogic.dataPrompt(spec, "Read")
        assertTrue("$.items[].title" in paths && "$.items[].id" in paths)
        assertFalse("$.title" in paths || "$.id" in paths)
        val data = AgentWidgetParse.data("""{"name":"Today","items":[],"scene":"dim","checked":1,"title":"Unused"}""")!!
        assertEquals(setOf("name", "items", "scene", "checked"), AgentWidgetLogic.pageData(spec, data).keys)
    }

    @Test
    fun layoutIsFlatAndOnlyRecognisedOptionsSurvive() {
        val spec = AgentWidgetParse.parse("""{"title":"Day","blocks":[
            {"type":"text","value":"A","side":"middle","beside":"yes"},
            {"type":"text","value":"B","side":"right","beside":true},
            {"type":"repeat","items":"$.list","text":"$.name","beside":true}]}""")!!
        assertEquals(mapOf("b1" to AgentWidgetSpec.Layout(beside = true, right = true)), spec.layout)
        assertEquals(spec, AgentWidgetParse.fromJson(AgentWidgetParse.toJson(spec)))
    }

    @Test
    fun widePictureUsesItsOwnSelectorAndOnlyTenFiles() {
        val files = (1..11).joinToString { """"p$it":"~/art/p$it.png"""" }
        val spec = AgentWidgetParse.parse("""{"title":"Day","picture":"p1","picture_wide":"$.wide",
            "pictures":{$files},"blocks":[{"type":"text","value":"Ready"}]}""")!!
        assertEquals(10, spec.pictures.size)
        val data = AgentWidgetParse.data("""{"wide":"p10"}""")
        assertEquals("p1", spec.pictureName(data))
        assertEquals("p10", spec.pictureName(data, true))
        assertNull(spec.pictureName(null, true))
        assertEquals("p1", spec.copy(pictureWide = null).pictureName(data, true))
        assertEquals(spec, AgentWidgetParse.fromJson(AgentWidgetParse.toJson(spec)))
        assertEquals(data, AgentWidgetLogic.pageData(spec, data!!))
    }

    @Test
    fun iconFramesUseExactThresholdsAndGiveBackMissingSpace() {
        fun icon(fields: String) = AgentWidgetParse.parse("""{"title":"Steps","pictures":{"steps":"~/steps.png"},
            "blocks":[{"type":"stat","value":"$.count","icon":{"picture":"steps","value":"$.count"$fields}}]}""")!!
        for ((count, max) in listOf(11 to 10000, 11 to 10, 22 to 21)) {
            val spec = icon(""","frames":$count,"max":$max""")
            assertEquals(spec, AgentWidgetParse.fromJson(AgentWidgetParse.toJson(spec)))
            val strip = spec.layout.getValue("b0").icon!!
            fun frame(n: String) = strip.frame(AgentWidgetParse.data("""{"count":$n}"""))
            for (i in 0 until count) assertEquals(i, frame((i * max / (count - 1)).toString()))
            assertEquals(0, frame("-1"))
            assertEquals(count - 1, frame("99999"))
            assertEquals(0, frame((max.toDouble() / (count - 1) - 0.01).toString()))
            assertNull(strip.frame(null))
            assertNull(frame("null"))
            assertNull(frame("\"unknown\""))
        }
        assertEquals(5, icon(""","frames":7""").layout.getValue("b0").icon!!.frame(AgentWidgetParse.data("""{"count":5.9}""")))
        assertEquals(1, icon("").layout.getValue("b0").icon!!.frames)
        for (n in listOf(0, -1, 25)) assertTrue(icon(""","frames":$n""").layout.isEmpty())
    }

    @Test
    fun badgeAndCountdownRoundTripWithPathsAndLayout() {
        val spec = AgentWidgetParse.parse("""{"title":"Shop","data":{"state":"Open","tone":"good","day":"soon"},"blocks":[
            {"type":"badge","text":"$.state","tone":"$.tone","width":50,"show_if":"$.state"},
            {"type":"badge","text":"$.missing","tone":"odd","beside":true,"hide_if":"$.missing"},
            {"type":"countdown","label":"Holiday","date":"$.day","style":"headline","side":"right","place":"bottom"}]}""")!!
        assertEquals(spec, AgentWidgetParse.fromJson(AgentWidgetParse.toJson(spec)))
        assertEquals(
            listOf(
                AgentWidgetBlock.Badge("b0", "Open", "good"), AgentWidgetBlock.Badge("b1", "", "odd"),
                AgentWidgetBlock.Text("b2", "Holiday", "…", null, headline = true),
            ),
            AgentWidgetLogic.filled(spec, spec.data).blocks,
        )
        assertTrue(spec.usesLauncherPreview)
        val noSource = AgentWidgetParse.parse("""{"title":"T","blocks":[{"type":"countdown","date":"$.day"}]}""")!!
        assertEquals(listOf(AgentWidgetBlock.Text("b0", null, "…", null)), AgentWidgetLogic.filled(noSource, null).blocks)
    }

    @Test
    fun oldDataReplacesALargeCountdownWithTheStaleHeadline() {
        val spec = AgentWidgetParse.parse("""{"title":"Trip","max_age":{"time":"$.at","headline":"Check needed"},"blocks":[
            {"type":"countdown","label":"Leaving","date":"$.day","style":"headline"},
            {"type":"text","value":"Other","style":"headline"},{"type":"countdown","date":"$.day"}]}""")!!
        val data = AgentWidgetParse.data("""{"at":1000,"day":"1970-01-01"}""")!!
        fun drawn(now: Long) = AgentWidgetLogic.filled(spec, data, now = now).blocks.map { (it as AgentWidgetBlock.Text).label to it.headline }
        assertEquals(listOf("Leaving" to true, null to true, null to false), drawn(1_000_000))
        val old = AgentWidgetLogic.filled(spec, data, now = 1_000_000L + 24 * 3_600_000).blocks
        assertEquals(AgentWidgetBlock.Text("b0", null, "Check needed", null, headline = true), old.first())
        assertEquals(2, old.size)
    }

    @Test
    fun savedWidgetsWithoutTheNewBlocksReadAndDrawTheSame() {
        val saved = """[{"id":"old","dashboardId":"dash","profile":"default","spec":{"title":"Old","blocks":[
            {"type":"text","value":"Up"},{"type":"stat","value":"4"}]}}]"""
        val spec = AgentWidgetCodec.decodeList(saved).single().spec
        assertEquals(listOf("Up", "4"), listOf((spec.blocks[0] as AgentWidgetBlock.Text).value, (spec.blocks[1] as AgentWidgetBlock.Stat).value))
        assertEquals(spec.blocks, AgentWidgetLogic.filled(spec, null).blocks)
        assertFalse(spec.usesLauncherPreview)
    }

    @Test
    fun countdownCountsCalendarDaysInThePhonesZone() {
        val madrid = ZoneId.of("Europe/Madrid")
        val newYork = ZoneId.of("America/New_York")
        val now = ZonedDateTime.of(2027, 3, 13, 23, 30, 0, 0, madrid).toInstant().toEpochMilli()
        fun days(date: String, zone: ZoneId = madrid) = AgentWidgetLogic.daysUntil(date, now, zone)
        assertEquals(listOf(-3L, -1L, 0L, 1L, 12L),
            listOf("2027-03-10", "2027-03-12", "2027-03-13", "2027-03-14", "2027-03-25").map { days(it) })
        // Clocks change on 28 March in Madrid.
        assertEquals(16L, days("2027-03-29"))
        assertEquals(1L, days("2027-03-14", newYork))
        // The same moment is the 15th in Madrid and still the 14th in New York.
        assertEquals(2L, days("2027-03-14T23:30:00-04:00"))
        assertEquals(1L, days("2027-03-14T23:30:00-04:00", newYork))
        for (bad in listOf("", "soon", "2027-02-30", "2027-3-1", "14/03/2027", "2027-03-14T10:00", "+999999999-12-31T23:59:00-18:00")) {
            assertNull(bad, days(bad))
        }
        assertEquals(365_241_759_581L, days("+999999999-12-31"))
    }
}
