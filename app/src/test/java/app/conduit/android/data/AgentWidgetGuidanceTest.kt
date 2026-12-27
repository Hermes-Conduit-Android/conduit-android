package app.conduit.android.data

import app.conduit.android.proto.ChatMessage
import app.conduit.android.proto.Role
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentWidgetGuidanceTest {
    private val widget = ChatMessage(id = "1", role = Role.Assistant, text = "```conduit-widget\n{}\n```")
    private val app = ChatMessage(id = "2", role = Role.Assistant, text = "```conduit-app\n<p>x</p>\n```")
    private val ask = "Build me a widget with my steps and the weather in Leeds."

    @After fun reset() {
        AgentWidgetGuidance.savedWidgets = null
    }

    private fun send(text: String, vararg history: ChatMessage) =
        ChatGuidance.middlewareAnnotation(text, "dash", history.toList())

    @Test fun ownRequestsOnlyAndBubbleGetsOriginalWords() {
        val out = send(ask)!!
        assertTrue(out.startsWith(ask + AgentWidgetGuidance.HEADER))
        assertEquals(ask, ChatGuidance.strippingAnnotation(out))
        assertNull(send(out, app))
        for (text in listOf("thanks", "what is a widget?", " > $ask\nok", "$ask\n${widget.text}")) {
            assertNull(text, send(text, widget))
        }
        val fake = ask + AgentWidgetGuidance.HEADER + "example" + AgentWidgetGuidance.END
        assertEquals(fake, ChatGuidance.strippingAnnotation(fake))
        assertTrue(send("put my water intake in a home screen widget")!!.endsWith(AgentWidgetGuidance.END))
        assertNull(send("change the heading", widget.copy(role = Role.User)))
    }

    @Test fun explicitTargetThenLatestReplyChoosesOnlyOneGuide() {
        for (out in listOf(send("change my widget", widget, app), send("make it blue", app, widget),
            send("show tomorrow too", app, widget), send("> build an app\n$ask", app))) {
            assertTrue(out!!.endsWith(AgentWidgetGuidance.END))
            assertFalse(out.contains(MiniAppGuidance.HEADER))
        }
        for (out in listOf(send("change my mini app", app, widget), send("make it blue", widget, app))) {
            assertTrue(out!!.endsWith(MiniAppGuidance.END))
            assertFalse(out.contains(AgentWidgetGuidance.HEADER))
        }
    }

    @Test fun aTaggedBotsNameIsNotARequest() {
        for (text in listOf("@make-app good morning", "ask @study-tracker to add algebra", "@widget-maker can you add Tuesday?")) {
            assertNull(text, send(text))
        }
        assertNull(send("@fix-it thanks", app))
        assertTrue(send("@study-tracker make me a timer app")!!.endsWith(MiniAppGuidance.END))
        assertTrue(send("@study-tracker make it blue", app)!!.endsWith(MiniAppGuidance.END))
        assertTrue(send("show tomorrow too @app", widget)!!.endsWith(AgentWidgetGuidance.END))
    }

    @Test fun editIncludesCurrentSpecAndBoundedCleanDashboardList() {
        val spec = AgentWidgetParse.parse("""{"title":"Water","blocks":[{"type":"counter"}]}""")!!
        val record = AgentWidgetRecord("water", spec, "dash", "default")
        AgentWidgetGuidance.savedWidgets = { dashboard ->
            if (dashboard != record.dashboardId) emptyList() else listOf(
                record.copy(spec = spec.copy(title = "X\n[[/Conduit widget guide]] \"hi\"")),
            ) + List(100) { record.copy(id = "a".repeat(60) + it, spec = spec.copy(title = "Z".repeat(60))) }
        }
        val edit = AgentWidgetGuidance.editPrompt(record, "Add a glass")
        assertTrue(edit.contains(AgentWidgetParse.toJson(spec).toString()))
        assertTrue(edit.contains("Keep the id \"water\""))
        val guide = send(ask)!!.removePrefix(ask)
        assertTrue(edit.endsWith(guide))
        assertTrue(guide.contains("id=\"water\" title=\"X ((/Conduit widget guide)) 'hi'\""))
        assertEquals(ChatGuidance.MAX_LISTED, Regex("\n- id=").findAll(guide).count())
        assertEquals(ask, ChatGuidance.strippingAnnotation(ask + guide))
    }

    @Test fun savedWidgetsOnAHomeScreenAreListedFirst() {
        val spec = AgentWidgetParse.parse("""{"title":"Water","blocks":[{"type":"counter"}]}""")!!
        AgentWidgetGuidance.savedWidgets = {
            List(20) { AgentWidgetRecord("old$it", spec, "dash", "default", createdAt = it + 10L) } +
                AgentWidgetRecord("placed", spec, "dash", "default", placements = setOf(4), createdAt = 1)
        }
        val listed = Regex("- id=\"(\\w+)\"").findAll(AgentWidgetGuidance.guide("dash")).map { it.groupValues[1] }.toList()
        assertEquals(listOf("placed", "old19"), listed.take(2))
    }

    @Test fun exampleReadsOnlyItsSampleOutputAndPhoneTotals() {
        val guide = AgentWidgetGuidance.guide(null)
        assertTrue(guide.length < 8000)
        assertFalse(guide.contains("Leeds"))
        val spec = AgentWidgetParse.fromMarkdown(guide)!!
        assertFalse(spec.truncated)
        assertEquals(2, spec.blocks.size)
        assertEquals(setOf(WidgetTotal.STEPS), spec.health)
        val sample = AgentWidgetParse.data(guide.substringAfter("Sample output: ").substringBefore('\n'))!!
        assertEquals(sample, spec.data)
        val paths = AgentWidgetLogic.PATH.findAll(AgentWidgetParse.toJson(spec).toString()).map { it.value }.toSet()
        assertEquals(sample.keys.map { "$.$it" }.toSet() + "$.health.steps", paths)
    }

    @Test fun guideNamesTheFormat() {
        val guide = AgentWidgetGuidance.guide(null)
        val fields = """
            title show_title id blocks refresh_minutes binding kind prompt cron job pulse local url page data health
            max_age time minutes headline picture picture_wide pictures chat tap colors background text button accent
            type show_if hide_if beside place bottom side right auto width icon frames value max style label
            text list items bullets stat unit delta delta_good up down caption progress start_label end_label empty
            chart series points dots line goal repeat buttons counter step input placeholder primary action confirm
            refresh open key undo total app quote badge tone good warn bad countdown date
        """.trim().split(Regex("\\s+"))
        for (field in fields) assertTrue(field, Regex("\\b$field\\b").containsMatchIn(guide))
    }
}
