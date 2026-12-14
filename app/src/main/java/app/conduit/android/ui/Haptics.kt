package app.conduit.android.ui

import android.annotation.SuppressLint
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import app.conduit.android.data.ChatDeviceSettings

/**
 * Settings › Chat's Haptic feedback switch, for the touches the app already
 * acknowledges: sending a message, opening its reactions, and holding one
 * open for its menu, plus the selection tick for picker, tab, switch, and
 * segment changes and the confirm note for a finished copy.
 */
object Haptics {
    /** A light tick for a deliberate tap, such as Send. */
    fun tap(view: View) {
        perform(view, HapticFeedbackConstants.VIRTUAL_KEY)
    }

    /** The longer note a long press gives before its menu opens. */
    fun longPress(view: View) {
        perform(view, HapticFeedbackConstants.LONG_PRESS)
    }

    /** The small tick a picker, tab, switch, or segment change gives. */
    fun selection(view: View) {
        perform(view, HapticFeedbackConstants.CLOCK_TICK)
    }

    /** The confirm note a finished action gives, such as copying text. */
    fun success(view: View) {
        perform(view, confirmConstant(Build.VERSION.SDK_INT))
    }

    /** The reject note a failed action gives. */
    fun error(view: View) {
        perform(view, rejectConstant(Build.VERSION.SDK_INT))
    }

    /** [HapticFeedbackConstants.CONFIRM] from API 30, else a plain tap. The constant is inlined, so older versions only ever see the int. */
    @SuppressLint("InlinedApi")
    internal fun confirmConstant(sdkInt: Int): Int =
        if (sdkInt >= Build.VERSION_CODES.R) HapticFeedbackConstants.CONFIRM
        else HapticFeedbackConstants.VIRTUAL_KEY

    /** [HapticFeedbackConstants.REJECT] from API 30, else a long press. The constant is inlined, so older versions only ever see the int. */
    @SuppressLint("InlinedApi")
    internal fun rejectConstant(sdkInt: Int): Int =
        if (sdkInt >= Build.VERSION_CODES.R) HapticFeedbackConstants.REJECT
        else HapticFeedbackConstants.LONG_PRESS

    private fun perform(view: View, feedback: Int) {
        if (!ChatDeviceSettings.values.value.haptics) return
        view.performHapticFeedback(feedback)
    }
}
