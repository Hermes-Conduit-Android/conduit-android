package app.conduit.android.calls

import android.app.Activity
import android.os.Build
import android.view.WindowManager
import app.conduit.android.data.AppLock

/** The lock-screen window exception belongs to the mounted, answered voice sheet. */
internal class AnsweredCallDisplay(private val activity: Activity, private val appLock: AppLock) {
    private var call: AnsweredCall? = null
    private var resumed = false
    private var showing = false

    fun show(call: AnsweredCall) {
        this.call = call
        refresh()
    }

    fun clear(call: AnsweredCall) {
        if (this.call !== call) return
        this.call = null
        refresh()
    }

    fun resume() {
        resumed = true
        refresh()
    }

    fun pause() {
        resumed = false
        refresh()
    }

    @Suppress("DEPRECATION") // API 26 predates Activity.setShowWhenLocked and setTurnScreenOn.
    fun refresh() {
        val owner = call
        val enabled = resumed && owner?.sessionId != null && !appLock.locked.value &&
            owner.isLive
        if (showing == enabled) return
        showing = enabled
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            activity.setShowWhenLocked(enabled)
            activity.setTurnScreenOn(enabled)
        } else {
            val flags = WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            if (enabled) activity.window.addFlags(flags) else activity.window.clearFlags(flags)
        }
    }
}
