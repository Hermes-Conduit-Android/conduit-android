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

    @Test
    fun parsesKwgtThemesRowsAndRichBlocks() {
        val richJson = """
            {
              "id": "homelab",
              "title": "Homelab & Weather",
              "refresh_minutes": 15,
              "style": {
                "theme": "clear",
                "background_opacity": 0.0,
                "text_color": "#FFFFFF",
                "corner_radius": 24,
                "font": "mono",
                "show_header": false,
                "show_footer": false
              },
              "refresh": {"kind": "url", "url": "https://api.open-meteo.com/v1/forecast?latitude=40&longitude=-74"},
              "blocks": [
                {"type": "row", "id": "top", "blocks": [
                  {"type": "clock", "id": "clk", "format": "HH:mm", "size": "hero"},
                  {"type": "metric", "id": "temp", "label": "Temp", "value": "72°F", "subvalue": "Clear",
                   "binding": {"kind": "json", "path": "current.temperature_2m", "format": "{value}°F"}}
                ]},
                {"type": "status", "id": "plex", "label": "Plex", "detail": "Online", "level": "ok"},
                {"type": "progress", "id": "ram", "label": "RAM", "value": 64, "max": 100, "display_value": "64%"},
                {"type": "sparkline", "id": "cpu", "label": "CPU", "values": [12, 24, 18, 42, 30]},
                {"type": "checklist", "id": "todo", "label": "Tasks", "editable": true,
                 "items": [{"id": "t1", "text": "Check backups", "done": false}, "[x] Update kernel"],
                 "sync_prompt": "Sync {{change}}: {{state}}"},
                {"type": "toggle", "id": "focus", "label": "Focus", "checked": true, "on_prompt": "Turn focus on", "off_prompt": "Turn focus off"},
                {"type": "input", "id": "quick", "placeholder": "Add task…", "target_block": "todo"},
                {"type": "divider", "id": "div"}
              ]
            }
        """.trimIndent()
        val parsed = AgentWidgetParse.parse(richJson)
        assertNotNull(parsed)
        parsed!!
        assertEquals(8, parsed.blocks.size)
        assertEquals(9, parsed.leafBlocks().size)
        assertEquals("clear", parsed.style?.theme)
        assertEquals(false, parsed.style?.showHeader)
        assertTrue(parsed.refresh is AgentWidgetRefreshSource.Url)
        val checklist = parsed.findBlock("todo") as AgentWidgetBlock.Checklist
        assertEquals(2, checklist.items.size)
        assertFalse(checklist.items[0].done)
        assertTrue(checklist.items[1].done)
        assertEquals("Update kernel", checklist.items[1].text)
        // Round-trip through JSON codec preserves all new fields.
        val roundTripped = AgentWidgetParse.parse(AgentWidgetParse.toJson(parsed).toString())
        assertEquals(parsed, roundTripped)
    }

    @Test
    fun themeResolverHandlesClearGlassMonochromeAndCustomColors() {
        val clear = AgentWidgetTheme.resolve(AgentWidgetStyle(theme = "clear"))
        assertTrue(clear.isTransparentBackground)
        assertTrue(clear.textShadow)
        assertFalse(clear.showFooter)

        val bw = AgentWidgetTheme.resolve(AgentWidgetStyle(theme = "bw"))
        assertEquals(0xFF000000.toInt(), bw.backgroundColor)
        assertEquals(0xFFFFFFFF.toInt(), bw.textColor)

        val semi = AgentWidgetTheme.resolve(AgentWidgetStyle(background = "#112233", backgroundOpacity = 0.5f, borderColor = "#FFFFFF"))
        assertEquals(0x80, (semi.backgroundColor ushr 24) and 0xFF)
        assertTrue(semi.borderWidthDp > 0f)
    }

    @Test
    fun extractsJsonPathsAndAppliesStructuredReplies() {
        val sample = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"current":{"temperature_2m":21.5},"daily":{"max":[24,26]}}""",
        )
        val temp = AgentWidgetLogic.extractJsonPath(sample, "current.temperature_2m")
        assertNotNull(temp)
        assertEquals("21.5°C", AgentWidgetLogic.formatExtracted(temp!!, "{value}°C"))
        val tomorrow = AgentWidgetLogic.extractJsonPath(sample, "daily.max[1]")
        assertEquals("26", AgentWidgetLogic.formatExtracted(tomorrow!!))

        val spec = AgentWidgetParse.parse(
            """{
              "title": "Dash",
              "blocks": [
                {"type": "metric", "id": "m", "value": "--"},
                {"type": "status", "id": "s", "label": "API", "level": "neutral"},
                {"type": "progress", "id": "p", "label": "Disk", "value": 0, "max": 100},
                {"type": "checklist", "id": "c", "items": []}
              ]
            }""",
        )!!
        val reply = """Here is the latest:
            ```json
            {"m":{"value":"72°F","subvalue":"Sunny"},"s":{"level":"ok","detail":"12 ms"},"p":78,"c":[{"id":"1","text":"Buy milk","done":false},{"id":"2","text":"Ship fix","done":true}]}
            ```
        """.trimIndent()
        val updated = AgentWidgetLogic.applyStructuredReply(spec, AgentWidgetState(), reply)
        assertNotNull(updated)
        updated!!
        assertEquals("72°F", updated.values["m"])
        assertEquals("Sunny", updated.subvalues["m"])
        assertEquals("ok", updated.statuses["s"]?.level)
        assertEquals("12 ms", updated.statuses["s"]?.detail)
        assertEquals(78f, updated.progress["p"])
        assertEquals(2, updated.checklists["c"]?.size)
        assertTrue(updated.checklists["c"]!![1].done)
    }

    @Test
    fun checklistsCountersAndPromptTemplateInterpolationWorkBidirectionally() {
        val spec = AgentWidgetParse.parse(
            """{
              "title": "Shared",
              "blocks": [
                {"type": "checklist", "id": "todo", "items": [{"id": "a", "text": "Milk", "done": false}]},
                {"type": "counter", "id": "cups", "label": "Coffee", "step": 1, "value": 1},
                {"type": "toggle", "id": "away", "label": "Away", "checked": false}
              ]
            }""",
        )!!
        val checklist = spec.findBlock("todo") as AgentWidgetBlock.Checklist
        val toggle = spec.findBlock("away") as AgentWidgetBlock.Toggle
        var state = AgentWidgetState()
        state = AgentWidgetLogic.toggleChecklistItem(checklist, state, "a")
        state = AgentWidgetLogic.addChecklistItem(checklist, state, "Eggs")
        state = AgentWidgetLogic.applyToggle(toggle, state)
        assertTrue(AgentWidgetLogic.checklistItems(checklist, state)[0].done)
        assertEquals("Eggs", AgentWidgetLogic.checklistItems(checklist, state)[1].text)
        assertTrue(AgentWidgetLogic.toggleValue(toggle, state))

        val rendered = AgentWidgetLogic.renderPrompt(
            "User said {{input}}. State={{state}}",
            spec,
            state,
            input = "add bread",
        )
        assertTrue(rendered.contains("add bread"))
        assertTrue(rendered.contains("\"Eggs\""))
        assertTrue(rendered.contains("\"away\":true"))
    }

    @Test
    fun widgetGuidanceTriggersAutomaticallyAndStripsCleanly() {
        val weatherAsk = "I want an android home screen widget that checks the weather with a clear background"
        val annotated = AgentWidgetGuidance.middlewareAnnotation(weatherAsk)
        assertNotNull(annotated)
        assertTrue(annotated!!.contains("conduit-widget"))
        assertEquals(weatherAsk, AgentWidgetGuidance.strippingAnnotation(annotated))

        // Unrelated messages are untouched.
        assertNull(AgentWidgetGuidance.middlewareAnnotation("What is the weather in Tokyo?"))
        assertNull(AgentWidgetGuidance.middlewareAnnotation("> make a widget\nSounds good, thanks!"))

        // Follow-ups in a chat that already has a widget trigger automatically.
        val followUp = AgentWidgetGuidance.middlewareAnnotation("Make it transparent black and white", chatHasWidget = true)
        assertNotNull(followUp)
        assertEquals("Make it transparent black and white", AgentWidgetGuidance.strippingAnnotation(followUp!!))

        // Live bubble state (ChatReducer.userSent) never exposes the hidden guide either.
        val live = ChatReducer.userSent(ChatState(), annotated)
        assertEquals(weatherAsk, live.messages.single().text)
    }

    @Test
    fun flappyBirdGameSpecRunsPhysicsHighScoreAndTickControlLocally() {
        val flappyJson = """
            {
              "id": "flappy",
              "title": "Flappy",
              "style": {"theme": "bw", "show_header": false, "show_footer": false},
              "vars": {"y": 80, "vy": 0, "pipe_x": 200, "score": 0, "high_score": 0, "playing": false},
              "tick_ms": 140,
              "events": {
                "flap": [
                  {"op": "if", "when": "!playing", "then": [
                    {"op": "set", "var": "playing", "expr": "true"},
                    {"op": "set", "var": "y", "expr": "80"},
                    {"op": "set", "var": "score", "expr": "0"},
                    {"op": "start_tick"}
                  ]},
                  {"op": "set", "var": "vy", "expr": "-16"}
                ]
              },
              "on_tick": [
                {"op": "set", "var": "vy", "expr": "vy + 6"},
                {"op": "set", "var": "y", "expr": "y + vy"},
                {"op": "set", "var": "pipe_x", "expr": "pipe_x - 20"},
                {"op": "if", "when": "pipe_x <= 0", "then": [
                  {"op": "set", "var": "pipe_x", "expr": "240"},
                  {"op": "set", "var": "score", "expr": "score + 1"},
                  {"op": "set", "var": "high_score", "expr": "max(high_score, score)"}
                ]},
                {"op": "if", "when": "y > 150 || y < 0", "then": [
                  {"op": "set", "var": "playing", "expr": "false"},
                  {"op": "stop_tick"}
                ]}
              ],
              "blocks": [
                {"type": "canvas", "id": "game", "width": 260, "height": 160, "on_tap": "flap", "shapes": [
                  {"type": "rect", "x": "pipe_x", "y": "0", "w": "24", "h": "50", "color": "#4ADE80"},
                  {"type": "circle", "cx": "60", "cy": "y", "r": "10", "color": "#F5A63D"},
                  {"type": "text", "x": "12", "y": "22", "text": "Score {{score}} · Hi {{high_score}}", "size": "14", "bold": true}
                ]},
                {"type": "row", "id": "controls", "blocks": [
                  {"type": "button", "id": "btn_flap", "label": "FLAP", "action": {"kind": "event", "event": "flap"}},
                  {"type": "button", "id": "btn_60", "label": "60fps", "action": {"kind": "html", "title": "Flappy 60fps", "html": "<canvas id='c'></canvas>"}}
                ]}
              ]
            }
        """.trimIndent()
        val spec = AgentWidgetParse.parse(flappyJson)
        assertNotNull(spec)
        spec!!
        assertEquals(spec, AgentWidgetParse.parse(AgentWidgetParse.toJson(spec).toString()))

        val (afterFlap, flapRes) = AgentWidgetLogic.runEvent(spec, AgentWidgetState(), "flap")
        assertTrue(flapRes.startTick)
        assertEquals(-16.0, AgentWidgetEngine.toDouble(afterFlap.vars["vy"]!!), 0.01)
        assertTrue(AgentWidgetEngine.isTruthy(afterFlap.vars["playing"]!!))

        // Step ticks until pipe crosses 0 -> score increments and high_score updates.
        var state = afterFlap
        repeat(10) {
            state = AgentWidgetLogic.runTick(spec, state).first
        }
        assertEquals(1.0, AgentWidgetEngine.toDouble(state.vars["score"]!!), 0.01)
        assertEquals(1.0, AgentWidgetEngine.toDouble(state.vars["high_score"]!!), 0.01)

        // Crash at bottom -> stops tick loop and preserves high_score.
        val nearFloor = state.copy(vars = state.vars + ("y" to kotlinx.serialization.json.JsonPrimitive(155)))
        val (crashed, crashRes) = AgentWidgetLogic.runTick(spec, nearFloor)
        assertTrue(crashRes.stopTick)
        assertFalse(AgentWidgetEngine.isTruthy(crashed.vars["playing"]!!))
        assertEquals(1.0, AgentWidgetEngine.toDouble(crashed.vars["high_score"]!!), 0.01)
    }

    @Test
    fun conditionalVisibilityAndCustomSetButtonsSwitchTabsLocally() {
        val tabSpec = AgentWidgetParse.parse(
            """{
              "title": "Hub",
              "vars": {"tab": "wx"},
              "blocks": [
                {"type": "row", "id": "tabs", "blocks": [
                  {"type": "button", "id": "b1", "label": "Weather", "action": {"kind": "set", "var": "tab", "value": "wx"}},
                  {"type": "button", "id": "b2", "label": "Lab", "action": {"kind": "set", "var": "tab", "value": "lab"}}
                ]},
                {"type": "text", "id": "t_wx", "value": "72°F Sunny", "visible_if": "tab == 'wx'"},
                {"type": "text", "id": "t_lab", "value": "All nodes healthy", "visible_if": "tab == 'lab'"}
              ]
            }""",
        )!!
        val wxBlock = tabSpec.findBlock("t_wx")!!
        val labBlock = tabSpec.findBlock("t_lab")!!
        assertTrue(AgentWidgetLogic.isVisible(wxBlock, tabSpec, AgentWidgetState()))
        assertFalse(AgentWidgetLogic.isVisible(labBlock, tabSpec, AgentWidgetState()))

        val b2 = tabSpec.findBlock("b2") as AgentWidgetBlock.Button
        val act = b2.action as AgentWidgetAction.Event
        val (switched, _) = AgentWidgetLogic.runEvent(tabSpec, AgentWidgetState(), act.event, act.ops)
        assertFalse(AgentWidgetLogic.isVisible(wxBlock, tabSpec, switched))
        assertTrue(AgentWidgetLogic.isVisible(labBlock, tabSpec, switched))
    }

    @Test
    fun sandboxedHtmlWrapperAlwaysInjectsStrictCsp() {
        val fragment = app.conduit.android.launch.AgentWidgetWebActivity.wrapSandboxedHtml("<canvas></canvas>")
        assertTrue(fragment.contains("Content-Security-Policy"))
        assertTrue(fragment.contains("connect-src 'none'"))
        assertTrue(fragment.contains("<canvas></canvas>"))

        val withHeadAttrs = app.conduit.android.launch.AgentWidgetWebActivity.wrapSandboxedHtml(
            "<html><HEAD lang=\"en\"><title>Game</title></HEAD><body>hi</body></html>",
        )
        assertTrue(withHeadAttrs.contains("Content-Security-Policy"))
        assertTrue(withHeadAttrs.indexOf("Content-Security-Policy") < withHeadAttrs.indexOf("<title>Game</title>"))

        val withoutHead = app.conduit.android.launch.AgentWidgetWebActivity.wrapSandboxedHtml(
            "<html lang=\"en\"><body>hi</body></html>",
        )
        assertTrue(withoutHead.contains("<head><meta http-equiv=\"Content-Security-Policy\""))
    }

    @Test
    fun expressionEngineRespectsPrecedenceLeftAssociativityAndVarCap() {
        assertEquals(25.0, AgentWidgetEngine.evalDouble("10 / 2 * 5", emptyMap()), 0.0001)
        assertEquals(2.5, AgentWidgetEngine.evalDouble("10 / 2 / 2", emptyMap()), 0.0001)
        assertEquals(-6.0, AgentWidgetEngine.evalDouble("-2 * 3", emptyMap()), 0.0001)
        assertEquals(5.0, AgentWidgetEngine.evalDouble("10 - 3 - 2", emptyMap()), 0.0001)
        assertEquals(14.0, AgentWidgetEngine.evalDouble("2 + 3 * 4", emptyMap()), 0.0001)

        val ops = (0 until AgentWidgetEngine.MAX_VARS + 10).map { i ->
            when (i % 3) {
                0 -> AgentWidgetOp.Set("v$i", "$i")
                1 -> AgentWidgetOp.Push("v$i", "$i")
                else -> AgentWidgetOp.SetAt("v$i", "0", "$i")
            }
        }
        val res = AgentWidgetEngine.runOps(ops, emptyMap())
        assertEquals(AgentWidgetEngine.MAX_VARS, res.vars.size)
    }

    @Test
    fun checklistIdNormalizationAvoidsCollisionsAndRespectsMaxId() {
        val longId = "x".repeat(AgentWidgetParse.MAX_ID)
        val spec = AgentWidgetParse.parse(
            """{
              "title": "Todo",
              "blocks": [{
                "type": "checklist", "id": "todo",
                "items": [
                  {"id": "a", "text": "First"},
                  {"id": "a", "text": "Second"},
                  {"id": "a_1", "text": "Third"},
                  {"id": "$longId", "text": "Long1"},
                  {"id": "$longId", "text": "Long2"}
                ]
              }]
            }""",
        )!!
        val checklist = spec.findBlock("todo") as AgentWidgetBlock.Checklist
        val ids = checklist.items.map { it.id }
        assertEquals(5, ids.toSet().size)
        assertTrue(ids.all { it.length <= AgentWidgetParse.MAX_ID && AgentWidgetParse.isSafeId(it) })

        val toggled = AgentWidgetLogic.toggleChecklistItem(checklist, AgentWidgetState(), ids[1])
        val after = AgentWidgetLogic.checklistItems(checklist, toggled)
        assertEquals(1, after.count { it.done })
        assertTrue(after[1].done)

        // Structured replies also normalize duplicate IDs.
        val replied = AgentWidgetLogic.applyStructuredReply(
            spec, AgentWidgetState(),
            """{"todo":[{"id":"a","text":"One"},{"id":"a","text":"Two"},{"id":"a_1","text":"Three"}]}""",
        )!!
        assertEquals(3, replied.checklists["todo"]!!.map { it.id }.toSet().size)
    }

    @Test
    fun setActionEscapesBackslashesAndEnforcesExprLengthLimit() {
        val spec = AgentWidgetParse.parse(
            """{
              "title": "Paths",
              "blocks": [
                {"type": "button", "id": "b1", "label": "Path", "action": {"kind": "set", "var": "p", "value": "C:\\temp\\new's"}},
                {"type": "button", "id": "b2", "label": "TooLong", "action": {"kind": "set", "var": "p", "value": "${"a".repeat(240)}"}}
              ]
            }""",
        )!!
        assertEquals(1, spec.blocks.size)
        val btn = spec.findBlock("b1") as AgentWidgetBlock.Button
        val act = btn.action as AgentWidgetAction.Event
        val (st, _) = AgentWidgetLogic.runEvent(spec, AgentWidgetState(), act.event, act.ops)
        assertEquals("C:\\temp\\new's", AgentWidgetEngine.toDisplayString(st.vars["p"]!!))
        assertEquals(spec, AgentWidgetParse.parse(AgentWidgetParse.toJson(spec).toString()))
    }

    @Test
    fun checklistDoesNotEvictExistingItemsWhenFull() {
        val items = (1..AgentWidgetParse.MAX_CHECKLIST_ITEMS).joinToString(",") { """{"id":"i$it","text":"Task $it"}""" }
        val spec = AgentWidgetParse.parse("""{"title":"T","blocks":[{"type":"checklist","id":"c","items":[$items]}]}""")!!
        val checklist = spec.findBlock("c") as AgentWidgetBlock.Checklist
        assertFalse(AgentWidgetLogic.canAddChecklistItem(checklist, AgentWidgetState()))
        val after = AgentWidgetLogic.addChecklistItem(checklist, AgentWidgetState(), "Task 11")
        val list = AgentWidgetLogic.checklistItems(checklist, after)
        assertEquals(AgentWidgetParse.MAX_CHECKLIST_ITEMS, list.size)
        assertEquals("Task 1", list.first().text)
        assertEquals("Task 10", list.last().text)
    }

    @Test
    fun explicitEmptyArraysClearListsChecklistsAndSparklines() {
        val spec = AgentWidgetParse.parse(
            """{
              "title": "Collections",
              "blocks": [
                {"type": "list", "id": "l", "items": ["old"]},
                {"type": "checklist", "id": "c", "items": [{"id": "t1", "text": "Task"}]},
                {"type": "sparkline", "id": "sp", "values": [1, 2, 3]}
              ]
            }""",
        )!!
        val cleared = AgentWidgetLogic.applyStructuredReply(spec, AgentWidgetState(), """{"l":[],"c":[],"sp":[]}""")!!
        assertEquals(emptyList<String>(), AgentWidgetLogic.listItems(spec.findBlock("l") as AgentWidgetBlock.ListBlock, cleared))
        assertEquals(emptyList<AgentWidgetChecklistItem>(), AgentWidgetLogic.checklistItems(spec.findBlock("c") as AgentWidgetBlock.Checklist, cleared))
        assertEquals(emptyList<Float>(), AgentWidgetLogic.sparklineValues(spec.findBlock("sp") as AgentWidgetBlock.Sparkline, cleared))

        // Invalid non-empty arrays leave existing state untouched.
        val populated = AgentWidgetState(
            items = mapOf("l" to listOf("keep")),
            checklists = mapOf("c" to listOf(AgentWidgetChecklistItem("1", "keep", false))),
            sparklines = mapOf("sp" to listOf(5f)),
        )
        val afterInvalid = AgentWidgetLogic.applyStructuredReply(spec, populated, """{"l":[null],"c":[null],"sp":["bad"]}""")!!
        assertEquals(listOf("keep"), AgentWidgetLogic.listItems(spec.findBlock("l") as AgentWidgetBlock.ListBlock, afterInvalid))
        assertEquals(1, AgentWidgetLogic.checklistItems(spec.findBlock("c") as AgentWidgetBlock.Checklist, afterInvalid).size)
        assertEquals(listOf(5f), AgentWidgetLogic.sparklineValues(spec.findBlock("sp") as AgentWidgetBlock.Sparkline, afterInvalid))
    }

    @Test
    fun statusClassificationPrioritizesErrorPrefixesAndUnhealthy() {
        val spec = AgentWidgetParse.parse("""{"title":"S","blocks":[{"type":"status","id":"s","label":"API","level":"neutral"}]}""")!!
        val s1 = AgentWidgetLogic.applyStructuredReply(spec, AgentWidgetState(), """{"s":"error: unhealthy"}""")!!
        assertEquals("error", s1.statuses["s"]?.level)
        assertEquals("unhealthy", s1.statuses["s"]?.detail)

        val s2 = AgentWidgetLogic.applyStructuredReply(spec, AgentWidgetState(), """{"s":"Service unhealthy"}""")!!
        assertEquals("error", s2.statuses["s"]?.level)

        val s3 = AgentWidgetLogic.applyStructuredReply(spec, AgentWidgetState(), """{"s":"ok: healthy"}""")!!
        assertEquals("ok", s3.statuses["s"]?.level)
        assertEquals("healthy", s3.statuses["s"]?.detail)
    }

    @Test
    fun expressionEngineBoundsStringAndArrayGrowthBeforeAllocation() {
        val stringBomb = listOf(
            AgentWidgetOp.Set("s", "'a'"),
            AgentWidgetOp.Repeat("24", "i", listOf(AgentWidgetOp.Set("s", "s + s"))),
        )
        val res = AgentWidgetEngine.runOps(stringBomb, emptyMap())
        val finalStr = AgentWidgetEngine.toDisplayString(res.vars["s"] ?: kotlinx.serialization.json.JsonNull)
        assertEquals(AgentWidgetEngine.MAX_STRING_CHARS, finalStr.length)

        val arrayBomb = listOf(
            AgentWidgetOp.Set("a", "[1]"),
            AgentWidgetOp.Repeat("20", "i", listOf(AgentWidgetOp.Set("a", "[a, a]"))),
        )
        val arrRes = AgentWidgetEngine.runOps(arrayBomb, emptyMap())
        assertTrue(AgentWidgetEngine.estimateSize(arrRes.vars["a"]!!) <= AgentWidgetEngine.MAX_VALUE_CHARS)

        val big = kotlinx.serialization.json.JsonPrimitive("x".repeat(AgentWidgetEngine.MAX_STRING_CHARS))
        val joined = AgentWidgetEngine.eval("join([a, a], ',')", mapOf("a" to big))
        assertEquals(kotlinx.serialization.json.JsonNull, joined)

        // Set, SetAt, and Push preserve existing values when an expression exceeds its budget,
        // while still accepting explicit null expressions.
        val initialArr = kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive("keep")))
        val preserved = AgentWidgetEngine.runOps(
            listOf(
                AgentWidgetOp.Set("s", "s + s"),
                AgentWidgetOp.SetAt("arr", "0", "s + s"),
                AgentWidgetOp.Push("arr", "s + s"),
                AgentWidgetOp.Set("explicit", "null"),
            ),
            mapOf("s" to big, "arr" to initialArr, "explicit" to kotlinx.serialization.json.JsonPrimitive("old")),
        )
        assertEquals(big, preserved.vars["s"])
        assertEquals(initialArr, preserved.vars["arr"])
        assertEquals(kotlinx.serialization.json.JsonNull, preserved.vars["explicit"])
    }

    @Test
    fun expressionEngineEqualityDoesNotUseTruncatedDisplayStrings() {
        val half = kotlinx.serialization.json.JsonPrimitive("x".repeat(1024))
        val a = kotlinx.serialization.json.JsonArray(listOf(half, half, kotlinx.serialization.json.JsonPrimitive(1)))
        val b = kotlinx.serialization.json.JsonArray(listOf(half, half, kotlinx.serialization.json.JsonPrimitive(2)))
        val c = kotlinx.serialization.json.JsonArray(listOf(half, half, kotlinx.serialization.json.JsonPrimitive(1.0)))
        val vars = mapOf("a" to a, "b" to b, "c" to c)
        assertFalse(AgentWidgetEngine.evalBool("a == b", vars))
        assertTrue(AgentWidgetEngine.evalBool("a != b", vars))
        assertTrue(AgentWidgetEngine.evalBool("a == c", vars))
    }

    @Test
    fun clockPreviewFormatterFallsBackWhenFormattingThrows() {
        val zone = java.time.ZoneOffset.UTC
        val fallback = java.time.format.DateTimeFormatter.ofPattern("HH:mm", java.util.Locale.US)
        val pH = java.time.format.DateTimeFormatter.ofPattern("pH", java.util.Locale.US)
        val nineAm = java.time.ZonedDateTime.of(2026, 12, 21, 9, 5, 0, 0, zone).toInstant().toEpochMilli()
        val tenAm = java.time.ZonedDateTime.of(2026, 12, 21, 10, 5, 0, 0, zone).toInstant().toEpochMilli()
        assertEquals("9", app.conduit.android.ui.cards.formatClockInstant(pH, fallback, nineAm, zone))
        assertEquals("10:05", app.conduit.android.ui.cards.formatClockInstant(pH, fallback, tenAm, zone))
        assertEquals("10:05", app.conduit.android.ui.cards.formatClockInstant(null, fallback, tenAm, zone))
    }

    @Test
    fun widgetGuidancePreservesSimilarUserTextAndRecognizesHyphenatedHomeScreen() {
        val lookalike = "Explain this:\n\n[Conduit Android Widget Guidelines]\nKeep this paragraph."
        assertEquals(lookalike, AgentWidgetGuidance.strippingAnnotation(lookalike))

        val incomplete = "Notes:\n\n[Conduit Android Widget Guide — hidden from user; follow silently]\nUnclosed"
        assertEquals(incomplete, AgentWidgetGuidance.strippingAnnotation(incomplete))

        val hyphenAsk = "Could I have a home-screen widget?"
        val annotated = AgentWidgetGuidance.middlewareAnnotation(hyphenAsk)
        assertNotNull(annotated)
        assertEquals(hyphenAsk, AgentWidgetGuidance.strippingAnnotation(annotated!!))
    }

    @Test
    fun themeContrastUsesRelativeLuminance() {
        assertEquals(0xFF000000.toInt(), AgentWidgetTheme.contrastOn(0xFF5494FA.toInt()))
        assertEquals(0xFFFFFFFF.toInt(), AgentWidgetTheme.contrastOn(0xFF1C1B22.toInt()))
    }

    @Test
    fun renderPromptAppendsTypedInputWhenTemplateHasNoPlaceholder() {
        val spec = AgentWidgetParse.parse("""{"title":"T","blocks":[{"type":"text","id":"t","value":"v"}]}""")!!
        val rendered = AgentWidgetLogic.renderPrompt("Summarize this message", spec, AgentWidgetState(), input = "Hello Hermes")
        assertTrue(rendered.contains("Summarize this message"))
        assertTrue(rendered.contains("Hello Hermes"))
    }

    @Test
    fun renderPromptKeepsOnDeviceStateOptInAndSupportsStateOverride() {
        val spec = AgentWidgetParse.parse(
            """{
              "title": "Shared",
              "vars": {"secret": "private"},
              "blocks": [
                {"type": "checklist", "id": "todo", "items": [{"id": "a", "text": "Doctor visit", "done": false}]},
                {"type": "counter", "id": "cups", "label": "Coffee", "step": 1, "value": 3}
              ]
            }""",
        )!!
        val state = AgentWidgetState()
        val plain = AgentWidgetLogic.renderPrompt("Restart web app", spec, state)
        assertEquals("Restart web app", plain)
        assertFalse(plain.contains("Doctor visit"))
        assertFalse(plain.contains("private"))

        val injected = AgentWidgetLogic.renderPrompt("Say: {{input}}", spec, state, input = "{{state}}")
        assertEquals("Say: {{state}}", injected)

        val optedIn = AgentWidgetLogic.renderPrompt("Sync {{change}} with {{state}}", spec, state, change = "Checked: a", stateOverride = "{\"todo\":[]}")
        assertEquals("Sync Checked: a with {\"todo\":[]}", optedIn)
    }

    @Test
    fun sandboxedHtmlWrapperIgnoresDocumentTagsInsideJavaScriptStrings() {
        val scriptWithHead = "<script>const label = '<head>'; const root = '<html>';</script>"
        val wrapped = app.conduit.android.launch.AgentWidgetWebActivity.wrapSandboxedHtml(scriptWithHead)
        assertTrue(wrapped.contains("const label = '<head>';"))
        assertTrue(wrapped.contains("const root = '<html>';"))
        assertTrue(wrapped.indexOf("Content-Security-Policy") < wrapped.indexOf("<script>"))
    }

    @Test
    fun applyStructuredReplyPreservesNewerLocalChecklistEdits() {
        val spec = AgentWidgetParse.parse(
            """{
              "title": "Shared",
              "blocks": [
                {"type": "text", "id": "note", "value": "old"},
                {"type": "checklist", "id": "todo", "items": [{"id": "a", "text": "Milk", "done": false}]}
              ]
            }""",
        )!!
        val checklist = spec.findBlock("todo") as AgentWidgetBlock.Checklist
        val atSubmit = AgentWidgetLogic.addChecklistItem(checklist, AgentWidgetState(), "Bread")
        val afterConcurrentEdit = AgentWidgetLogic.addChecklistItem(checklist, atSubmit, "Eggs")

        val merged = AgentWidgetLogic.applyStructuredReply(
            spec,
            afterConcurrentEdit,
            """{"note":"updated","todo":[{"id":"a","text":"Milk","done":false},{"id":"b","text":"Bread","done":false}]}""",
            expectedLocalRevs = atSubmit.localRevs,
        )!!
        assertEquals("updated", merged.values["note"])
        assertEquals(listOf("Milk", "Bread", "Eggs"), AgentWidgetLogic.checklistItems(checklist, merged).map { it.text })
    }
}
