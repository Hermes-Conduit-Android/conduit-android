package app.conduit.android.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Port of iOS `BotWorkstreamsTests.swift` Edit Bot > Work settings tests.
 */
class BotWorkSettingsTest {
    private fun obj(raw: String): JsonObject = Json.parseToJsonElement(raw) as JsonObject

    @Test
    fun `work settings parse plugin fields and clamp max_running`() {
        val settings = BotWorkSettings.parse(
            obj(
                """
                {
                  "ok": true, "policy": "lookups", "max_running": 3, "max_running_limit": 6,
                  "after_restart": "ask", "workstream_approvals": "off",
                  "chat_approvals": "smart", "unavailable": ""
                }
                """.trimIndent(),
            ),
        )!!
        assertEquals(BotWorkPolicy.LOOKUPS, settings.policy)
        assertEquals(3, settings.maxRunning)
        assertEquals(6, settings.maxRunningLimit)
        assertEquals(BotWorkSettings.AfterRestart.ASK, settings.afterRestart)
        assertEquals(BotWorkSettings.Approvals.OFF, settings.approvals)
        assertEquals("smart", settings.chatApprovals)
        assertNull(settings.unavailable)
        assertTrue(settings.isOn)

        val clamped = BotWorkSettings.parse(
            obj("""{"ok":true,"policy":"off","max_running":9,"max_running_limit":6,"unavailable":"plugin host"}"""),
        )!!
        assertEquals(6, clamped.maxRunning)
        assertFalse(clamped.isOn)
        assertEquals(BotWorkSettings.Approvals.CHATS, clamped.approvals)
        assertEquals("plugin host", clamped.unavailable)

        val clampedLow = BotWorkSettings.parse(
            obj("""{"ok":true,"policy":"lookups","max_running":0,"max_running_limit":4}"""),
        )!!
        assertEquals(1, clampedLow.maxRunning)

        assertNull(BotWorkSettings.parse(obj("""{"ok":true,"policy":"maybe","max_running":2}""")))
        assertNull(BotWorkSettings.parse(obj("""{"ok":false,"policy":"strict","max_running":2}""")))
        assertNull(BotWorkSettings.parse(obj("""{"ok":true,"policy":"strict"}""")))
    }

    @Test
    fun `quick_steps are offered only when supported, 0 becomes null, and current value merges`() {
        val older = BotWorkSettings.parse(obj("""{"ok":true,"policy":"lookups","max_running":2}"""))!!
        assertNull(older.quickSteps)
        assertTrue(older.quickStepsChoices.isEmpty())

        val newer = BotWorkSettings.parse(
            obj("""{"ok":true,"policy":"lookups","max_running":2,"quick_steps":5,"quick_steps_choices":[5,10,20]}"""),
        )!!
        assertEquals(5, newer.quickSteps)
        assertEquals(listOf(5, 10, 20), newer.effectiveQuickStepsChoices)

        val picked = newer.copy(quickSteps = 20)
        val diff = picked.change(from = newer)
        assertEquals(1, diff.size)
        assertEquals(20, diff["quick_steps"]?.jsonPrimitive?.intOrNull)
        assertTrue(newer.change(from = newer).isEmpty())

        // Bot's current value absent from plugin list is merged in sorted order
        val other = newer.copy(quickSteps = 15)
        assertEquals(listOf(5, 10, 15, 20), other.effectiveQuickStepsChoices)

        val single = BotWorkSettings.parse(
            obj("""{"ok":true,"policy":"lookups","max_running":2,"quick_steps":20,"quick_steps_choices":[5]}"""),
        )!!
        assertEquals(listOf(5, 20), single.effectiveQuickStepsChoices)

        val zero = BotWorkSettings.parse(
            obj("""{"ok":true,"policy":"lookups","max_running":2,"quick_steps":0,"quick_steps_choices":[5,10]}"""),
        )!!
        assertNull(zero.quickSteps)
    }

    @Test
    fun `coordination is parsed only when plugin sends it and diffed cleanly`() {
        val older = BotWorkSettings.parse(obj("""{"ok":true,"policy":"lookups","max_running":2}"""))!!
        assertNull(older.coordination)

        val newer = BotWorkSettings.parse(
            obj("""{"ok":true,"policy":"lookups","max_running":2,"coordination":"ask"}"""),
        )!!
        assertEquals(BotWorkSettings.Coordination.ASK, newer.coordination)
        val picked = newer.copy(coordination = BotWorkSettings.Coordination.AUTO)
        val diff = picked.change(from = newer)
        assertEquals(1, diff.size)
        assertEquals("auto", diff["coordination"]?.jsonPrimitive?.content)
        assertTrue(newer.change(from = newer).isEmpty())

        for (mode in BotWorkSettings.Coordination.entries) {
            assertTrue(BotWorkSettings.coordinationCaption(mode, "Furina").contains("Furina"))
        }
    }

    @Test
    fun `Everything Here policy is gated on plugin policies list`() {
        val older = BotWorkSettings.parse(obj("""{"ok":true,"policy":"lookups","max_running":2}"""))!!
        assertEquals(BotWorkPolicy.OLDER_POLICIES, older.policies)
        assertEquals(listOf(BotWorkPolicy.LOOKUPS, BotWorkPolicy.STRICT), older.availablePolicyChoices)

        val newer = BotWorkSettings.parse(
            obj("""{"ok":true,"policy":"open","policies":["off","strict","lookups","open","later"],"max_running":2}"""),
        )!!
        assertEquals(BotWorkPolicy.OPEN, newer.policy)
        assertTrue(newer.isOn)
        assertEquals(
            listOf(BotWorkPolicy.OFF, BotWorkPolicy.STRICT, BotWorkPolicy.LOOKUPS, BotWorkPolicy.OPEN),
            newer.policies,
        )
        assertEquals(
            listOf(BotWorkPolicy.LOOKUPS, BotWorkPolicy.OPEN, BotWorkPolicy.STRICT),
            newer.availablePolicyChoices,
        )

        val picked = newer.copy(policy = BotWorkPolicy.LOOKUPS)
        assertEquals("lookups", picked.change(from = newer)["policy"]?.jsonPrimitive?.content)

        for (policy in BotWorkPolicy.entries) {
            assertTrue(BotWorkSettings.policyCaption(policy, "Furina").isNotEmpty())
        }
    }

    @Test
    fun `coordinate work toggle and diff-only serialization match iOS`() {
        val old = BotWorkSettings(maxRunning = 2)
        assertEquals(4, BotWorkSettings().maxRunning)
        assertEquals(BotWorkPolicy.LOOKUPS, old.policy)

        val fromOff = BotWorkSettings(policy = BotWorkPolicy.OFF).withCoordinateWorkEnabled(true)
        assertEquals(BotWorkPolicy.LOOKUPS, fromOff.policy)

        val keepStrict = BotWorkSettings(policy = BotWorkPolicy.STRICT).withCoordinateWorkEnabled(true)
        assertEquals(BotWorkPolicy.STRICT, keepStrict.policy)
        assertEquals(BotWorkPolicy.OFF, keepStrict.withCoordinateWorkEnabled(false).policy)

        assertTrue(old.change(from = old).isEmpty())
        val changed = old.copy(approvals = BotWorkSettings.Approvals.ASK, maxRunning = 4)
        val diff = changed.change(from = old)
        assertEquals(2, diff.size)
        assertEquals("ask", diff["workstream_approvals"]?.jsonPrimitive?.content)
        assertEquals(4, diff["max_running"]?.jsonPrimitive?.intOrNull)
    }

    @Test
    fun `workstream_model reads, serializes, resets to JsonNull, and supports standalone reasoning_effort`() {
        val read = BotWorkSettings.parse(
            obj("""{"ok":true,"policy":"strict","max_running":2,"workstream_model":{"model":"claude-sonnet-5-5","provider":"anthropic"}}"""),
        )!!
        assertEquals(BotWorkModelSpec("claude-sonnet-5-5", "anthropic"), read.workstreamModel)

        assertNull(
            BotWorkSettings.parse(obj("""{"ok":true,"policy":"strict","max_running":2,"workstream_model":null}"""))!!.workstreamModel,
        )
        assertNull(
            BotWorkSettings.parse(obj("""{"ok":true,"policy":"strict","max_running":2,"workstream_model":{"model":" "}}"""))!!.workstreamModel,
        )

        val own = BotWorkSettings()
        val picked = own.copy(workstreamModel = BotWorkModelSpec(model = "gpt-5.5"))
        val sent = picked.change(from = own)["workstream_model"] as JsonObject
        assertEquals(1, sent.size)
        assertEquals("gpt-5.5", sent["model"]?.jsonPrimitive?.content)

        val resetDiff = own.change(from = picked)
        assertEquals(1, resetDiff.size)
        assertEquals(JsonNull, resetDiff["workstream_model"])

        // Standalone reasoning_effort without model drops provider and model
        val effortRead = BotWorkSettings.parse(
            obj("""{"ok":true,"policy":"strict","max_running":2,"workstream_model":{"reasoning_effort":"high","provider":"anthropic"}}"""),
        )!!
        val level = effortRead.workstreamModel!!
        assertTrue(level.followsBotChat)
        assertEquals("", level.provider)
        assertEquals("high", level.reasoningEffort)

        val effortPicked = BotWorkSettings(
            workstreamModel = BotWorkModelSpec(model = "", provider = "anthropic", reasoningEffort = "low"),
        )
        val effortSent = effortPicked.change(from = BotWorkSettings())["workstream_model"] as JsonObject
        assertEquals(1, effortSent.size)
        assertEquals("low", effortSent["reasoning_effort"]?.jsonPrimitive?.content)
        assertNull(effortSent["model"])
        assertNull(effortSent["provider"])
        assertNull(BotWorkModelSpec.parse(obj("""{"provider":"anthropic"}""")))
    }

    @Test
    fun `approvals caption adapts when Hermes chat_approvals is off`() {
        val asks = BotWorkSettings.approvalsCaption(
            BotWorkSettings(approvals = BotWorkSettings.Approvals.ASK, chatApprovals = "manual"),
            "Furina",
        )
        assertTrue(asks.contains("Furina"))

        val askWhenOff = BotWorkSettings.approvalsCaption(
            BotWorkSettings(approvals = BotWorkSettings.Approvals.ASK, chatApprovals = "off"),
            "Furina",
        )
        assertNotEquals(asks, askWhenOff)
        assertTrue(askWhenOff.contains("Hermes"))

        val chatsOff = BotWorkSettings.approvalsCaption(
            BotWorkSettings(approvals = BotWorkSettings.Approvals.CHATS, chatApprovals = "off"),
            "Furina",
        )
        val chatsManual = BotWorkSettings.approvalsCaption(
            BotWorkSettings(approvals = BotWorkSettings.Approvals.CHATS, chatApprovals = "manual"),
            "Furina",
        )
        assertNotEquals(chatsOff, chatsManual)
    }
}
