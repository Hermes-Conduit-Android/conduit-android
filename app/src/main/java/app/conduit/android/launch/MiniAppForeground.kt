package app.conduit.android.launch

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.conduit.android.R
import app.conduit.android.data.MiniAppFeature
import app.conduit.android.data.MiniAppRecord
import app.conduit.android.data.MiniAppStore

/**
 * Keeps a mini app's ongoing task on the phone after the page is left, with
 * its own notification: [MiniAppFeature.BACKGROUND] for the page itself and
 * [MiniAppFeature.FOREGROUND] for a task it is showing the progress of.
 */
object MiniAppForeground {
    private data class Shown(val id: String, val instance: String, val feature: MiniAppFeature)

    @Volatile private var shown: Shown? = null

    /** Starts the service, or replaces its notification with this one. */
    fun show(context: Context, record: MiniAppRecord, feature: MiniAppFeature, title: String, body: String): Boolean {
        shown = Shown(record.id, record.instance, feature)
        val intent = Intent(context, MiniAppForegroundService::class.java)
            .putExtra(MiniAppForegroundService.EXTRA_ID, record.id)
            .putExtra(MiniAppForegroundService.EXTRA_INSTANCE, record.instance)
            .putExtra(MiniAppForegroundService.EXTRA_TITLE, title)
            .putExtra(MiniAppForegroundService.EXTRA_BODY, body)
        val started = runCatching { ContextCompat.startForegroundService(context, intent) }.isSuccess
        if (!started) shown = null
        return started
    }

    /** Ends it when the page stops what it started. */
    fun stop(context: Context, record: MiniAppRecord, feature: MiniAppFeature) {
        val now = shown ?: return
        if (now.id != record.id || now.instance != record.instance || now.feature != feature) return
        shown = null
        runCatching { context.stopService(Intent(context, MiniAppForegroundService::class.java)) }
    }

    /** Ends whatever the app has running, when it is removed or the permission taken back. */
    fun stopForApp(context: Context, id: String, instance: String) {
        val now = shown ?: return
        if (now.id != id || now.instance != instance) return
        shown = null
        runCatching { context.stopService(Intent(context, MiniAppForegroundService::class.java)) }
    }

    /** The feature a running ongoing notification belongs to, or null. */
    fun showing(id: String, instance: String): MiniAppFeature? =
        shown?.takeIf { it.id == id && it.instance == instance }?.feature

    /** Forget what was showing (tests start from a clean process). */
    internal fun clear() {
        shown = null
    }
}

/** One ongoing notification for a mini app, kept by Android while it runs. */
class MiniAppForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getStringExtra(EXTRA_ID)
        val instance = intent?.getStringExtra(EXTRA_INSTANCE)
        val record = id?.let { MiniAppStore.get(this, it) }
        if (record == null || record.instance != instance) {
            stopSelf()
            return START_NOT_STICKY
        }
        val title = intent?.getStringExtra(EXTRA_TITLE).orEmpty().ifEmpty { record.spec.title }
        val body = intent?.getStringExtra(EXTRA_BODY).orEmpty()
        MiniAppNotify.ensureChannel(this, record)
        val open = PendingIntent.getActivity(
            this,
            0,
            MiniAppActivity.intent(this, record.id, record.instance).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(this, MiniAppNotify.channelId(record.instance))
            .setSmallIcon(R.drawable.ic_stat_conduit)
            .setContentTitle(title)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(open)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setColor(MiniAppActivity.iconColor(record))
        if (body.isNotEmpty()) {
            builder.setContentText(body).setStyle(NotificationCompat.BigTextStyle().bigText(body))
        }
        val entered = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, builder.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, builder.build())
            }
        }.isSuccess
        if (!entered) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_ID = "app.conduit.android.miniapp.FGS_ID"
        const val EXTRA_INSTANCE = "app.conduit.android.miniapp.FGS_INSTANCE"
        const val EXTRA_TITLE = "app.conduit.android.miniapp.FGS_TITLE"
        const val EXTRA_BODY = "app.conduit.android.miniapp.FGS_BODY"
        const val NOTIFICATION_ID = 47121
    }
}
