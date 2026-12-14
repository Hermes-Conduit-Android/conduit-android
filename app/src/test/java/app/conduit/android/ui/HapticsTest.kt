package app.conduit.android.ui

import android.view.HapticFeedbackConstants
import org.junit.Assert.assertEquals
import org.junit.Test

/** The semantic haptic constants behind [Haptics.success] and [Haptics.error]. */
class HapticsTest {

    @Test
    fun `confirm falls back to a tap before API 30`() {
        assertEquals(HapticFeedbackConstants.VIRTUAL_KEY, Haptics.confirmConstant(26))
        assertEquals(HapticFeedbackConstants.VIRTUAL_KEY, Haptics.confirmConstant(29))
        assertEquals(HapticFeedbackConstants.CONFIRM, Haptics.confirmConstant(30))
        assertEquals(HapticFeedbackConstants.CONFIRM, Haptics.confirmConstant(36))
    }

    @Test
    fun `reject falls back to a long press before API 30`() {
        assertEquals(HapticFeedbackConstants.LONG_PRESS, Haptics.rejectConstant(26))
        assertEquals(HapticFeedbackConstants.LONG_PRESS, Haptics.rejectConstant(29))
        assertEquals(HapticFeedbackConstants.REJECT, Haptics.rejectConstant(30))
        assertEquals(HapticFeedbackConstants.REJECT, Haptics.rejectConstant(36))
    }
}
