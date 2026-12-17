package app.conduit.android.ui.orbs

import app.conduit.android.data.BotLiveStep
import app.conduit.android.data.BotPortraitStatus
import app.conduit.android.data.HermesToolCategory
import app.conduit.android.ui.LiquidOrbFramePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConduitOrbMappingTest {

    @Test
    fun stateForToolMapsAllHermesToolFamilies() {
        val searching = listOf(
            "web_search", "read_file", "web_extract", "browser_navigate", "fetch_url",
            "memory_recall", "dns_lookup", "find_files", "grep_workspace", "skills_list", "VISION_ANALYZE",
        )
        for (tool in searching) {
            assertEquals("expected Searching for $tool", OrbState.Searching, ConduitOrb.stateForTool(tool))
        }

        val solving = listOf(
            "terminal", "execute_code", "code_runner", "apply_patch", "write_file",
            "edit_buffer", "shell_cmd", "process_status", "run_tests",
        )
        for (tool in solving) {
            assertEquals("expected Solving for $tool", OrbState.Solving, ConduitOrb.stateForTool(tool))
        }

        val connecting = listOf(
            "delegate_task", "send_message", "message_agent", "mcp_github_issue", "handoff_to_bot",
        )
        for (tool in connecting) {
            assertEquals("expected Connecting for $tool", OrbState.Connecting, ConduitOrb.stateForTool(tool))
        }

        assertEquals(OrbState.Working, ConduitOrb.stateForTool(null))
        assertEquals(OrbState.Working, ConduitOrb.stateForTool(""))
        assertEquals(OrbState.Working, ConduitOrb.stateForTool("custom_unknown_tool"))

        // Precedence: Searching > Solving > Connecting (matching iOS ConduitOrb.state(forTool:)).
        assertEquals(OrbState.Searching, ConduitOrb.stateForTool("read_code"))
        assertEquals(OrbState.Solving, ConduitOrb.stateForTool("run_message"))
    }

    @Test
    fun stateForStepAndWaitsOnPersonMatchAllLiveStepPhasesAndCategories() {
        assertFalse(ConduitOrb.waitsOnPerson(null))
        assertFalse(ConduitOrb.waitsOnPerson(BotLiveStep(BotLiveStep.Phase.THINKING)))
        assertFalse(ConduitOrb.waitsOnPerson(BotLiveStep(BotLiveStep.Phase.TOOL, HermesToolCategory.TERMINAL)))
        assertTrue(ConduitOrb.waitsOnPerson(BotLiveStep(BotLiveStep.Phase.APPROVAL)))
        assertTrue(ConduitOrb.waitsOnPerson(BotLiveStep(BotLiveStep.Phase.INPUT)))

        assertEquals(OrbState.Working, ConduitOrb.stateForStep(null))
        assertEquals(OrbState.Composing, ConduitOrb.stateForStep(BotLiveStep(BotLiveStep.Phase.THINKING)))
        assertEquals(OrbState.Working, ConduitOrb.stateForStep(BotLiveStep(BotLiveStep.Phase.APPROVAL)))
        assertEquals(OrbState.Working, ConduitOrb.stateForStep(BotLiveStep(BotLiveStep.Phase.INPUT)))

        assertEquals(OrbState.Solving, ConduitOrb.stateForStep(BotLiveStep(BotLiveStep.Phase.TOOL, HermesToolCategory.TERMINAL)))
        assertEquals(OrbState.Solving, ConduitOrb.stateForStep(BotLiveStep(BotLiveStep.Phase.TOOL, HermesToolCategory.CODE)))
        assertEquals(OrbState.Searching, ConduitOrb.stateForStep(BotLiveStep(BotLiveStep.Phase.TOOL, HermesToolCategory.FILES)))
        assertEquals(OrbState.Searching, ConduitOrb.stateForStep(BotLiveStep(BotLiveStep.Phase.TOOL, HermesToolCategory.WEB)))
        assertEquals(OrbState.Searching, ConduitOrb.stateForStep(BotLiveStep(BotLiveStep.Phase.TOOL, HermesToolCategory.BROWSER)))
        assertEquals(OrbState.Connecting, ConduitOrb.stateForStep(BotLiveStep(BotLiveStep.Phase.TOOL, HermesToolCategory.AGENTS)))
        assertEquals(OrbState.Connecting, ConduitOrb.stateForStep(BotLiveStep(BotLiveStep.Phase.TOOL, HermesToolCategory.MESSAGES)))
        assertEquals(OrbState.Working, ConduitOrb.stateForStep(BotLiveStep(BotLiveStep.Phase.TOOL, HermesToolCategory.TOOL)))
        assertEquals(OrbState.Working, ConduitOrb.stateForStep(BotLiveStep(BotLiveStep.Phase.TOOL, null)))
    }

    @Test
    fun stateForPortraitMapsWorkingAndReplyingAndHidesOrbWhenWaitingOnPerson() {
        assertEquals(OrbState.Working, ConduitOrb.stateForPortrait(BotPortraitStatus.Working(2)))
        assertEquals(OrbState.Composing, ConduitOrb.stateForPortrait(BotPortraitStatus.Replying()))
        assertEquals(
            OrbState.Solving,
            ConduitOrb.stateForPortrait(
                BotPortraitStatus.Replying(
                    step = "Running terminal",
                    liveStep = BotLiveStep(BotLiveStep.Phase.TOOL, HermesToolCategory.TERMINAL),
                ),
            ),
        )
        assertNull(
            ConduitOrb.stateForPortrait(
                BotPortraitStatus.Replying(
                    step = "Waiting for your approval",
                    liveStep = BotLiveStep(BotLiveStep.Phase.APPROVAL),
                ),
            ),
        )
        assertNull(
            ConduitOrb.stateForPortrait(
                BotPortraitStatus.Replying(
                    step = "Waiting for your answer",
                    liveStep = BotLiveStep(BotLiveStep.Phase.INPUT),
                ),
            ),
        )
        assertNull(ConduitOrb.stateForPortrait(BotPortraitStatus.NeedsYou(1)))
        assertNull(ConduitOrb.stateForPortrait(BotPortraitStatus.Helping("Ada")))
        assertNull(ConduitOrb.stateForPortrait(BotPortraitStatus.Agents(2)))
        assertNull(ConduitOrb.stateForPortrait(BotPortraitStatus.InRooms(listOf("Lab"))))
        assertNull(ConduitOrb.stateForPortrait(BotPortraitStatus.WaitingOn("Bob")))
        assertNull(ConduitOrb.stateForPortrait(BotPortraitStatus.Idle))
    }

    @Test
    fun movesPausesUnderPowerSaveOrModerateAndAboveThermalStatus() {
        assertTrue(ConduitOrb.moves(powerSave = false, thermalThrottled = false))
        assertFalse(ConduitOrb.moves(powerSave = true, thermalThrottled = false))
        assertFalse(ConduitOrb.moves(powerSave = false, thermalThrottled = true))
        assertFalse(ConduitOrb.moves(powerSave = true, thermalThrottled = true))

        // API 29+ thermal statuses: NONE(0) and LIGHT(1) move; MODERATE(2) and SEVERE(3) pause.
        assertTrue(ConduitOrb.moves(powerSave = false, thermalStatus = LiquidOrbFramePolicy.THERMAL_NONE))
        assertTrue(ConduitOrb.moves(powerSave = false, thermalStatus = 1))
        assertFalse(ConduitOrb.moves(powerSave = false, thermalStatus = LiquidOrbFramePolicy.THERMAL_MODERATE))
        assertFalse(ConduitOrb.moves(powerSave = false, thermalStatus = LiquidOrbFramePolicy.THERMAL_SEVERE))
        assertFalse(ConduitOrb.moves(powerSave = true, thermalStatus = LiquidOrbFramePolicy.THERMAL_NONE))
    }
}
