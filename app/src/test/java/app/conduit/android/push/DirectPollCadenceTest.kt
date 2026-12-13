package app.conduit.android.push

import org.junit.Assert.assertEquals
import org.junit.Test

/** Issue #208: the sweep interval for every screen × socket × battery saver × metered state. */
class DirectPollCadenceTest {

    @Test
    fun `interval table`() {
        val s = 1_000L
        val min = 60_000L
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
            listOf(false, true, false, false) to 5 * min,
            listOf(false, true, false, true) to 10 * min,
            listOf(false, true, true, false) to 15 * min,
            listOf(false, true, true, true) to 15 * min,
            listOf(false, false, false, false) to 20 * s,
            listOf(false, false, false, true) to 40 * s,
            listOf(false, false, true, false) to 60 * s,
            listOf(false, false, true, true) to 60 * s,
        )
        for ((state, expected) in table) {
            val (foreground, socketConnected, powerSave, metered) = state
            assertEquals("$state", expected, directPollIntervalMs(foreground, socketConnected, powerSave, metered))
        }
    }
}
