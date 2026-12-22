package app.conduit.android.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Issue #208: sweep intervals, fast rings cadence, and Doze-safe JobScheduler dedup. */
class DirectPollCadenceTest {

    @Test
    fun `interval table`() {
        val s = 1_000L
        val min = 60_000L
        val safeGapMs = (DirectHostPushWatcher.QUIET_TURNS_SAFE_GAP_SECONDS * 1_000.0).toLong()
        // foreground, socketConnected, powerSave, metered -> expected
        val table = listOf(
            listOf(true, true, false, false) to 20 * s,
            listOf(true, true, false, true) to 40 * s,
            listOf(true, true, true, false) to 60 * s,
            listOf(true, true, true, true) to 60 * s,
            listOf(true, false, false, false) to 20 * s,
            listOf(true, false, false, true) to 40 * s,
            listOf(true, false, true, false) to 60 * s,
            listOf(true, false, true, true) to 60 * s,
            // Background + connected stays capped at 5 min (well below 540 s quiet-turns gap).
            listOf(false, true, false, false) to 5 * min,
            listOf(false, true, false, true) to 5 * min,
            listOf(false, true, true, false) to 5 * min,
            listOf(false, true, true, true) to 5 * min,
            listOf(false, false, false, false) to 20 * s,
            listOf(false, false, false, true) to 40 * s,
            listOf(false, false, true, false) to 60 * s,
            listOf(false, false, true, true) to 60 * s,
        )
        for ((state, expected) in table) {
            val (foreground, socketConnected, powerSave, metered) = state
            val actual = directPollIntervalMs(foreground, socketConnected, powerSave, metered)
            assertEquals("$state", expected, actual)
            assertTrue("$state must stay below quiet-turns safe gap ($safeGapMs ms)", actual < safeGapMs)
        }
    }

    @Test
    fun `feeds are checked every minute off screen and less when it costs more`() {
        assertEquals(60_000L, directFeedsPollIntervalMs(powerSave = false, metered = false))
        assertEquals(120_000L, directFeedsPollIntervalMs(powerSave = false, metered = true))
        assertEquals(180_000L, directFeedsPollIntervalMs(powerSave = true, metered = false))
        assertEquals(180_000L, directFeedsPollIntervalMs(powerSave = true, metered = true))
    }

    @Test
    fun `rings cadence stays fast and stretches to 30 s under power save or metered`() {
        assertEquals(20_000L, directRingsPollIntervalMs(powerSave = false, metered = false))
        assertEquals(30_000L, directRingsPollIntervalMs(powerSave = false, metered = true))
        assertEquals(30_000L, directRingsPollIntervalMs(powerSave = true, metered = false))
        assertEquals(30_000L, directRingsPollIntervalMs(powerSave = true, metered = true))
    }

    @Test
    fun `shouldSkipSweep skips only when FGS swept recently on elapsedRealtime`() {
        val fresh = DirectPushJobService.FRESH_SWEEP_MS
        assertTrue(DirectPushJobService.shouldSkipSweep(true, true, 100_000L, 100_000L + fresh - 1L))
        // Deep Doze: FGS flags stay true while elapsedRealtime advances past freshness -> must run.
        assertFalse(DirectPushJobService.shouldSkipSweep(true, true, 100_000L, 100_000L + fresh))
        assertFalse(DirectPushJobService.shouldSkipSweep(true, true, 0L, 100_000L))
        assertFalse(DirectPushJobService.shouldSkipSweep(false, true, 100_000L, 101_000L))
        assertFalse(DirectPushJobService.shouldSkipSweep(true, false, 100_000L, 101_000L))
        assertFalse(DirectPushJobService.shouldSkipSweep(true, true, 100_000L, 99_000L))
    }
}
