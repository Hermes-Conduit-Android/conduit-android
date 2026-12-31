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
    private const val NOTIFICATION_ID = 47120

    fun channelId(instance: String) = CHANNEL_PREFIX + instance

    /** The tag Android knows this notification by: the app's instance and the page's tag, so two tags never share one. */
    fun androidTag(record: MiniAppRecord, tag: String) = record.instance + ":" + tag

    /**
     * Page tags this app is showing right now, read back from Android, so a notification the
     * user tapped or swiped away frees its place. Null when Android can't say. Replaceable in tests.
     */
    @Volatile
    var listed: (Context, MiniAppRecord) -> Set<String>? = { context, record ->
        runCatching {
            val prefix = record.instance + ":"
            context.getSystemService(NotificationManager::class.java)?.activeNotifications.orEmpty()
                .filter { it.notification.channelId == channelId(record.instance) }
                .mapNotNull { it.tag }
                .filter { it.startsWith(prefix) }
                .map { it.removePrefix(prefix) }
                .toSet()
        }.getOrNull()
    }

    /** The app's channel, made the first time it shows something; its name is the app's. */
    fun ensureChannel(context: Context, record: MiniAppRecord) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(channelId(record.instance)) != null) return
        val channel = NotificationChannel(channelId(record.instance), record.spec.title, NotificationManager.IMPORTANCE_HIGH).apply {
            description = tr("Notifications and reminders")
        }
        manager.createNotificationChannel(channel)
    }

    /** Shows or replaces one notification; false when Android hasn't allowed Conduit to post it. */
    fun show(context: Context, record: MiniAppRecord, tag: String, title: String, body: String, fullScreen: Boolean = false): Boolean {
        val allowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (!allowed) return false
        ensureChannel(context, record)
        val open = PendingIntent.getActivity(
            context,
            androidTag(record, tag).hashCode() and 0x7fffffff,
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
        return runCatching { NotificationManagerCompat.from(context).notify(androidTag(record, tag), NOTIFICATION_ID, builder.build()) }.isSuccess
    }

    fun dismiss(context: Context, record: MiniAppRecord, tag: String) {
        NotificationManagerCompat.from(context).cancel(androidTag(record, tag), NOTIFICATION_ID)
    }

    /** Removes everything the app is showing, including anything left on its channel, keeping its channel for later. */
    fun dismissAll(context: Context, record: MiniAppRecord) {
        val all = record.notifications.toSet() + listed(context, record).orEmpty()
        all.forEach { dismiss(context, record, it) }
    }

    /** Deletes the app's channel, and with it whatever it still shows. */
    fun forget(context: Context, instance: String) {
        context.getSystemService(NotificationManager::class.java)?.deleteNotificationChannel(channelId(instance))
    }
}
