package app.conduit.android.launch

import android.app.NotificationChannel
import android.app.NotificationManager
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
import app.conduit.android.data.tr

/**
 * Keeps a mini app's ongoing tasks on the phone after the page is left, with
 * its own notification: [MiniAppFeature.BACKGROUND] for the page itself and
 * [MiniAppFeature.FOREGROUND] for a task it is showing the progress of. Each
 * task the page started is kept on its own, so stopping one leaves the others
 * running; the service stops with the last of them.
 */
object MiniAppForeground {
    private data class Shown(val id: String, val instance: String, val feature: MiniAppFeature, val title: String, val body: String)

    private val owners = LinkedHashMap<String, Shown>()

    /** True once the service has called startForeground, so stopping it can't trip Android's start-up rule. */
    @Volatile private var promoted = false

    private fun key(id: String, instance: String, feature: MiniAppFeature) = "$id:$instance:${feature.id}"

    /** Starts the service, or replaces its notification with this one. False when Android refused to start it. */
    @Synchronized
    fun show(context: Context, record: MiniAppRecord, feature: MiniAppFeature, title: String, body: String): Boolean {
        val shown = Shown(record.id, record.instance, feature, title, body)
        val key = key(record.id, record.instance, feature)
        owners[key] = shown
        if (runCatching { start(context, shown) }.isSuccess) return true
        owners.remove(key)
        return false
    }

    /** Ends one task when the page stops it; the app's other task, if any, goes on. */
    @Synchronized
    fun stop(context: Context, record: MiniAppRecord, feature: MiniAppFeature) =
        drop(context) { it.id == record.id && it.instance == record.instance && it.feature == feature }

    /** Ends everything the app has running, when it is removed. */
    @Synchronized
    fun stopForApp(context: Context, id: String, instance: String) =
        drop(context) { it.id == id && it.instance == instance }

    private fun drop(context: Context, which: (Shown) -> Boolean) {
        owners.values.removeAll(which)
        val left = owners.values.lastOrNull()
        if (left != null) {
            // Show the task that is still running; false means the service was already gone.
            runCatching { start(context, left) }
            return
        }
        if (!promoted) return // Still starting: the service sees there is nothing to keep and stops itself.
        promoted = false
        runCatching { context.stopService(Intent(context, MiniAppForegroundService::class.java)) }
    }

    private fun start(context: Context, shown: Shown) {
        val intent = Intent(context, MiniAppForegroundService::class.java)
            .putExtra(MiniAppForegroundService.EXTRA_ID, shown.id)
            .putExtra(MiniAppForegroundService.EXTRA_INSTANCE, shown.instance)
            .putExtra(MiniAppForegroundService.EXTRA_FEATURE, shown.feature.id)
            .putExtra(MiniAppForegroundService.EXTRA_TITLE, shown.title)
            .putExtra(MiniAppForegroundService.EXTRA_BODY, shown.body)
        ContextCompat.startForegroundService(context, intent)
    }

    /** The service has promoted itself. False when it found nothing to keep running. */
    @Synchronized
    internal fun promoted(live: Boolean): Boolean {
        promoted = live
        return live
    }

    /** The service is gone. */
    @Synchronized
    internal fun stopped() {
        promoted = false
    }

    /** Whether the app has a task that is meant to be running. */
    @Synchronized
    internal fun live(id: String, instance: String): Boolean = owners.values.any { it.id == id && it.instance == instance }

    /** The feature a running ongoing notification belongs to, or null. */
    @Synchronized
    fun showing(id: String, instance: String): MiniAppFeature? =
        owners.values.lastOrNull { it.id == id && it.instance == instance }?.feature

    /** Forget what was showing (tests start from a clean process). */
    @Synchronized
    internal fun clear() {
        owners.clear()
        promoted = false
    }
}

/** One ongoing notification for a mini app, kept by Android while it runs. */
class MiniAppForegroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getStringExtra(EXTRA_ID)
        val instance = intent?.getStringExtra(EXTRA_INSTANCE)
        val record = id?.let { MiniAppStore.get(this, it) }?.takeIf { it.instance == instance }
        val live = record != null && MiniAppForeground.live(record.id, record.instance)
        val channel = if (record != null) {
            MiniAppNotify.ensureChannel(this, record)
            MiniAppNotify.channelId(record.instance)
        } else {
            fallbackChannel()
        }
        val title = intent?.getStringExtra(EXTRA_TITLE).orEmpty().ifEmpty { record?.spec?.title ?: tr("Mini app task") }
        val body = intent?.getStringExtra(EXTRA_BODY).orEmpty()
        val builder = NotificationCompat.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_stat_conduit)
            .setContentTitle(title)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
        if (record != null) {
            val open = PendingIntent.getActivity(
                this,
                0,
                MiniAppActivity.intent(this, record.id, record.instance).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.setContentIntent(open).setColor(MiniAppActivity.iconColor(record))
        }
        if (body.isNotEmpty()) {
            builder.setContentText(body).setStyle(NotificationCompat.BigTextStyle().bigText(body))
        }
        // Android 8+ ends the process when a service started for the foreground is stopped
        // before it has promoted itself, so every path promotes first and stops after.
        val feature = intent?.getStringExtra(EXTRA_FEATURE)?.let { id -> MiniAppFeature.entries.firstOrNull { it.id == id } }
        val location = feature == MiniAppFeature.BACKGROUND_LOCATION
        val entered = runCatching {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> startForeground(
                    NOTIFICATION_ID,
                    builder.build(),
                    if (location) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
                // A location foreground service on Android 10 to 13 needs its type too.
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && location ->
                    startForeground(NOTIFICATION_ID, builder.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
                else -> startForeground(NOTIFICATION_ID, builder.build())
            }
        }.isSuccess
        if (!entered || !MiniAppForeground.promoted(live)) {
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        MiniAppForeground.stopped()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        super.onDestroy()
    }

    private fun fallbackChannel(): String {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager != null && manager.getNotificationChannel(FALLBACK_CHANNEL) == null) {
            manager.createNotificationChannel(
                NotificationChannel(FALLBACK_CHANNEL, tr("Mini app tasks"), NotificationManager.IMPORTANCE_LOW),
            )
        }
        return FALLBACK_CHANNEL
    }

    companion object {
        const val EXTRA_ID = "app.conduit.android.miniapp.FGS_ID"
        const val EXTRA_INSTANCE = "app.conduit.android.miniapp.FGS_INSTANCE"
        const val EXTRA_FEATURE = "app.conduit.android.miniapp.FGS_FEATURE"
        const val EXTRA_TITLE = "app.conduit.android.miniapp.FGS_TITLE"
        const val EXTRA_BODY = "app.conduit.android.miniapp.FGS_BODY"
        const val NOTIFICATION_ID = 47121
        const val FALLBACK_CHANNEL = "mini-app-task"
    }
}
