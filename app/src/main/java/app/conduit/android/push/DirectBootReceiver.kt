package app.conduit.android.push

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.conduit.android.ConduitApp
import app.conduit.android.launch.MiniAppReminders

/**
 * Restores Direct Connection notifications and Conduit-owned alarms after device reboot,
 * app update, timezone change, or exact-alarm permission grant.
 */
class DirectBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in ALLOWED_ACTIONS) return
        val app = context.applicationContext as? ConduitApp ?: return
        app.phoneSyncController.alarmSource.rescheduleAll()
        MiniAppReminders.rescheduleAll(context)
        if (action !in BOOT_ACTIONS) return
        app.syncOutboxSchedule()
        app.syncHealthSchedule()
        if (!app.pushService.shouldRunDirectWatcher()) return
        DirectPushJobService.schedule(context)
        DirectNotificationService.startIfEligible(app)
    }

    private companion object {
        // String literal avoids API 31 InlinedApi lint on minSdk 26 (`AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED`).
        const val ACTION_EXACT_ALARM_STATE_CHANGED = "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED"
        val BOOT_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
        )
        val ALLOWED_ACTIONS = BOOT_ACTIONS + setOf(
            Intent.ACTION_TIMEZONE_CHANGED,
            ACTION_EXACT_ALARM_STATE_CHANGED,
        )
    }
}
