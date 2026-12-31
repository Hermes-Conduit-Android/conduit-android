package app.conduit.android.launch

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import app.conduit.android.ConduitApp
import app.conduit.android.data.MiniAppFeature
import app.conduit.android.data.MiniAppNotifyTags
import app.conduit.android.data.MiniAppRecord
import app.conduit.android.data.MiniAppReminder
import app.conduit.android.data.MiniAppStore
import app.conduit.android.data.tr

/**
 * Reminders a mini app sets: an alarm at a wall-clock time that survives a
 * restart (put back when the phone boots) and shows the app's notification,
 * which opens the app when tapped.
 */
object MiniAppReminders {
    const val ACTION_FIRE = "app.conduit.android.miniapp.REMINDER"
    const val EXTRA_ID = "app.conduit.android.miniapp.REMINDER_ID"
    const val EXTRA_INSTANCE = "app.conduit.android.miniapp.REMINDER_INSTANCE"
    const val EXTRA_REMINDER = "app.conduit.android.miniapp.REMINDER_ITEM"
    const val EXTRA_AT = "app.conduit.android.miniapp.REMINDER_AT"

    fun schedule(context: Context, record: MiniAppRecord, reminder: MiniAppReminder) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        val pending = pending(context, record.id, record.instance, reminder.id, reminder.at)
        if (reminder.exact && MiniAppAccess.exactAlarms(context)) {
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, reminder.at, pending)
        } else {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, reminder.at, pending)
        }
    }

    fun cancel(context: Context, id: String, instance: String, reminderId: String, at: Long) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        val pending = pending(context, id, instance, reminderId, at)
        alarms.cancel(pending)
        pending.cancel()
    }

    fun cancelAll(context: Context, record: MiniAppRecord) {
        record.reminders.forEach { cancel(context, record.id, record.instance, it.id, it.at) }
    }

    /** Puts every reminder back after a restart, or when Android lets Conduit set exact alarms. */
    fun rescheduleAll(context: Context) {
        for (record in MiniAppStore.list(context)) {
            if (record.permissions[MiniAppFeature.REMIND.id] != true) continue
            record.reminders.forEach { schedule(context, record, it) }
        }
    }

    /**
     * A reminder's alarm went off. Everything it relies on is checked again,
     * the reminder is taken off the app's list, and the notification is shown.
     * False when the app or the reminder is gone, or the reminder was set
     * again for another time since this alarm went off.
     */
    fun fire(context: Context, id: String, instance: String, reminderId: String, at: Long): Boolean {
        val record = MiniAppStore.get(context, id)
            ?.takeIf { it.instance == instance && it.permissions[MiniAppFeature.REMIND.id] == true } ?: return false
        val reminder = MiniAppStore.takeReminder(context, id, instance, reminderId, at) ?: return false
        val app = context.applicationContext as? ConduitApp
        val locked = app != null && MiniAppAsk.locked(app, record)
        val title = if (locked) record.spec.title else reminder.title.ifEmpty { record.spec.title }
        val body = if (locked) tr("Unlock Conduit to see this reminder") else reminder.body
        val tag = MiniAppNotifyTags.forReminder(reminder.id)
        // So the notification is found again when the app is removed or the permission taken back.
        MiniAppStore.addNotification(context, id, instance, tag, capped = false)
        val fullScreen = reminder.fullScreen && record.permissions[MiniAppFeature.FULL_SCREEN.id] == true
        MiniAppNotify.show(context, record, tag, title, body, fullScreen = fullScreen)
        return true
    }

    private fun pending(context: Context, id: String, instance: String, reminderId: String, at: Long): PendingIntent {
        // The data identifies the alarm: two reminder names that happen to hash alike still get their own.
        val intent = Intent(context, MiniAppReminderReceiver::class.java)
            .setData(
                Uri.Builder().scheme("conduit-miniapp").authority("reminder")
                    .appendPath(id).appendPath(instance).appendPath(reminderId).appendPath(at.toString()).build(),
            )
            .setAction(ACTION_FIRE)
            .putExtra(EXTRA_ID, id)
            .putExtra(EXTRA_INSTANCE, instance)
            .putExtra(EXTRA_REMINDER, reminderId)
            .putExtra(EXTRA_AT, at)
        return PendingIntent.getBroadcast(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}

/** A mini app's reminder went off. */
class MiniAppReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != MiniAppReminders.ACTION_FIRE) return
        val id = intent.getStringExtra(MiniAppReminders.EXTRA_ID) ?: return
        val instance = intent.getStringExtra(MiniAppReminders.EXTRA_INSTANCE) ?: return
        val reminder = intent.getStringExtra(MiniAppReminders.EXTRA_REMINDER) ?: return
        val at = intent.getLongExtra(MiniAppReminders.EXTRA_AT, 0L)
        if (at <= 0L) return
        MiniAppReminders.fire(context.applicationContext, id, instance, reminder, at)
    }
}
