package app.conduit.android.launch

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import app.conduit.android.R
import app.conduit.android.data.MiniAppRecord
import app.conduit.android.data.tr

/**
 * What a mini app shows in the shade: its own channel, named after the app,
 * and one notification per tag, so setting a tag again replaces the last one.
 */
object MiniAppNotify {
    private const val CHANNEL_PREFIX = "mini-app-"

    fun channelId(instance: String) = CHANNEL_PREFIX + instance

    /** The app's channel, made the first time it shows something; its name is the app's. */
    fun ensureChannel(context: Context, record: MiniAppRecord) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(channelId(record.instance)) != null) return
        val channel = NotificationChannel(channelId(record.instance), record.spec.title, NotificationManager.IMPORTANCE_HIGH).apply {
            description = tr("Notifications and reminders")
        }
        manager.createNotificationChannel(channel)
    }

    /** The notification id for [tag]: the same tag replaces the same notification. */
    fun id(record: MiniAppRecord, tag: String): Int = "miniapp:${record.instance}:$tag".hashCode() and 0x7fffffff

    /** Shows or replaces one notification; false when Android hasn't allowed Conduit to post it. */
    fun show(context: Context, record: MiniAppRecord, tag: String, title: String, body: String, fullScreen: Boolean = false): Boolean {
        val allowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (!allowed) return false
        ensureChannel(context, record)
        val open = PendingIntent.getActivity(
            context,
            id(record, tag),
            MiniAppActivity.intent(context, record.id, record.instance).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(context, channelId(record.instance))
            .setSmallIcon(R.drawable.ic_stat_conduit)
            .setContentTitle(title)
            .setContentText(body)
            .setAutoCancel(true)
            .setContentIntent(open)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setColor(MiniAppActivity.iconColor(record))
        if (body.isNotEmpty()) builder.setStyle(NotificationCompat.BigTextStyle().bigText(body))
        if (fullScreen && MiniAppAccess.fullScreen(context)) builder.setFullScreenIntent(open, true)
        return runCatching { NotificationManagerCompat.from(context).notify(id(record, tag), builder.build()) }.isSuccess
    }

    fun dismiss(context: Context, record: MiniAppRecord, tag: String) {
        NotificationManagerCompat.from(context).cancel(id(record, tag))
    }

    /** Removes everything the app is showing, keeping its channel for later. */
    fun dismissAll(context: Context, record: MiniAppRecord) {
        record.notifications.forEach { dismiss(context, record, it) }
    }

    /** Deletes the app's channel, and with it whatever it still shows. */
    fun forget(context: Context, instance: String) {
        context.getSystemService(NotificationManager::class.java)?.deleteNotificationChannel(channelId(instance))
    }
}
