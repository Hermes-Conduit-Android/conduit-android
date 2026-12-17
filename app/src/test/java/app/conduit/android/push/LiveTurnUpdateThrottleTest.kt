package app.conduit.android.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveTurnUpdateThrottleTest {

    @Test
    fun coalescesUpdatesWithin2SecondsAndLatestHeldWins() {
        val throttle = LiveTurnUpdateThrottle(intervalMs = 2_000L, overdueAfterMs = 4_000L)
        val thinking = TurnProgressState(phase = TurnPhase.THINKING)
        val tool = TurnProgressState(phase = TurnPhase.TOOL, tool = ToolCategory.FILES, tools = 1)
        val writing = TurnProgressState(phase = TurnPhase.WRITING, tools = 1)

        throttle.started("a", thinking, nowMs = 1_000L)

        assertEquals(LiveTurnUpdateThrottle.Decision.At(3_000L), throttle.offer(tool, "a", nowMs = 1_500L))
        assertTrue(throttle.holds("a"))

        // Second rapid state overwrites the first held state
        assertEquals(LiveTurnUpdateThrottle.Decision.At(3_000L), throttle.offer(writing, "a", nowMs = 2_200L))

        val flushed = throttle.due("a", nowMs = 3_000L)
        assertEquals(writing, flushed)
        assertFalse(throttle.holds("a"))
        assertNull(throttle.due("a", nowMs = 3_100L))
    }

    @Test
    fun urgentWaitsOnUserFlipAndTerminalPhasesBypassThrottleImmediately() {
        val throttle = LiveTurnUpdateThrottle(intervalMs = 2_000L, overdueAfterMs = 4_000L)
        val thinking = TurnProgressState(phase = TurnPhase.THINKING)
        val approval = TurnProgressState(phase = TurnPhase.APPROVAL)
        val input = TurnProgressState(phase = TurnPhase.INPUT)
        val done = TurnProgressState(phase = TurnPhase.DONE, endedAtMs = 1_400L)

        throttle.started("a", thinking, nowMs = 1_000L)
        // Entering waitsOnUser bypasses throttle
        assertEquals(LiveTurnUpdateThrottle.Decision.Now, throttle.offer(approval, "a", nowMs = 1_100L))
        // Staying in waitsOnUser (approval -> input) is throttled
        assertEquals(LiveTurnUpdateThrottle.Decision.At(3_100L), throttle.offer(input, "a", nowMs = 1_200L))
        // Leaving waitsOnUser bypasses throttle and drops held state
        assertEquals(LiveTurnUpdateThrottle.Decision.Now, throttle.offer(thinking, "a", nowMs = 1_300L))
        assertFalse(throttle.holds("a"))
        // Terminal phase bypasses throttle
        assertEquals(LiveTurnUpdateThrottle.Decision.Now, throttle.offer(done, "a", nowMs = 1_400L))
    }

    @Test
    fun dropsOverdueHeldStatePastIntervalPlusOverdueWindow() {
        val throttle = LiveTurnUpdateThrottle(intervalMs = 2_000L, overdueAfterMs = 4_000L)
        val thinking = TurnProgressState(phase = TurnPhase.THINKING)
        val writing = TurnProgressState(phase = TurnPhase.WRITING)

        throttle.started("a", thinking, nowMs = 1_000L)
        assertEquals(LiveTurnUpdateThrottle.Decision.At(3_000L), throttle.offer(writing, "a", nowMs = 1_500L))

        // At 7_001ms (> 1_000 + 2_000 + 4_000 = 7_000ms), held state is stale and dropped
        assertNull(throttle.due("a", nowMs = 7_001L))
        assertFalse(throttle.holds("a"))

        // Exactly on boundary (7_000ms) is still allowed
        throttle.started("b", thinking, nowMs = 1_000L)
        throttle.offer(writing, "b", nowMs = 1_500L)
        assertEquals(writing, throttle.due("b", nowMs = 7_000L))
    }

    @Test
    fun forgetClearsHeldAndSentState() {
        val throttle = LiveTurnUpdateThrottle()
        val thinking = TurnProgressState(phase = TurnPhase.THINKING)
        val writing = TurnProgressState(phase = TurnPhase.WRITING)

        throttle.started("a", thinking, nowMs = 1_000L)
        throttle.offer(writing, "a", nowMs = 1_200L)
        assertTrue(throttle.holds("a"))

        throttle.forget("a")
        assertFalse(throttle.holds("a"))
        assertEquals(LiveTurnUpdateThrottle.Decision.Now, throttle.offer(writing, "a", nowMs = 1_300L))
    }
}
