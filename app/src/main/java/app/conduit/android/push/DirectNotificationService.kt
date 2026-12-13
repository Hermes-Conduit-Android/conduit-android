package app.conduit.android.push

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.conduit.android.ConduitApp
import app.conduit.android.MainActivity
import app.conduit.android.R
import app.conduit.android.data.tr

/**
 * Lightweight persistent foreground service (`remoteMessaging`) for Direct
 * Connection notifications.
 *
 * Keeps the authenticated Hermes WebSocket and [DirectHostPushWatcher] active
 * while Conduit is backgrounded so replies, Bot Chat updates, approvals,
 * questions, Pulse cards, and incoming calls arrive in seconds without needing
 * a centrally hosted push relay or Firebase.
 */
class DirectNotificationService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Always enter foreground first when launched via startForegroundService()
        // so an immediate stop when shouldRun(app) flipped false never crashes
        // with ForegroundServiceDidNotStartInTimeException (API 26-36).
        ensureChannel(this)
        val notification = buildStatusNotification(this)
        val enteredForeground = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to enter foreground for Direct live notifications: ${t.javaClass.simpleName}")
            false
        }

        val app = application as? ConduitApp
        if (!enteredForeground || app == null || !shouldRun(app)) {
            isActive = false
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
            return START_NOT_STICKY
        }

        isActive = true
        // Only resume saved credentials when Connection has none yet; never wipe a live Connection.
        if (app.connection.savedCredentials() == null && !app.appLock.locked.value) {
            app.credentialStore.load()?.let { app.connection.resumeSaved(it) }
        }
        app.directWebSocketBridge.start(app.appScope)
        app.directPushWatcher.start(app.appScope)
        DirectPushJobService.schedule(this)
        return START_STICKY
    }

    override fun onDestroy() {
        isActive = false
        val app = application as? ConduitApp
        if (app != null && !app.hasForegroundActivity()) {
            app.directPushWatcher.stop()
            app.directWebSocketBridge.stop()
        }
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_LIVE_CONNECTION = "live_connection"
        const val NOTIFICATION_ID = 42108
        private const val TAG = "ConduitDirectLive"

        /** Whether this foreground service is currently active in the process. */
        @Volatile
        var isActive: Boolean = false
            private set

        fun shouldRun(app: ConduitApp): Boolean =
            app.pushService.shouldRunDirectWatcher() &&
                app.pushStore.liveBackgroundEnabled &&
                (app.connection.savedCredentials() != null || app.credentialStore.load() != null)

        /** Ensures the silent ongoing status channel exists at startup. */
        fun ensureChannel(context: Context) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (manager.getNotificationChannel(CHANNEL_LIVE_CONNECTION) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_LIVE_CONNECTION,
                        tr("Background connection"),
                        NotificationManager.IMPORTANCE_MIN,
                    ).apply {
                        description = tr("Keeps a quiet Direct Connection to Hermes for instant notifications and calls.")
                        setShowBadge(false)
                        enableLights(false)
                        enableVibration(false)
                        setSound(null, null)
                    },
                )
            }
        }

        fun buildStatusNotification(context: Context): Notification {
            val launchIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                NOTIFICATION_ID,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            return NotificationCompat.Builder(context, CHANNEL_LIVE_CONNECTION)
                .setSmallIcon(R.drawable.ic_stat_conduit)
                .setContentTitle(tr("Connected to Hermes"))
                .setContentText(tr("Listening for replies, approvals, and calls."))
                .setOngoing(true)
                .setSilent(true)
                .setShowWhen(false)
                .setPriority(NotificationCompat.PRIORITY_MIN)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setContentIntent(pendingIntent)
                .build()
        }

        /** Starts the live Direct foreground service when allowed (no-op if already active). */
        fun startIfEligible(app: ConduitApp): Boolean {
            if (!shouldRun(app)) return false
            if (isActive) return true
            return try {
                ContextCompat.startForegroundService(app, Intent(app, DirectNotificationService::class.java))
                true
            } catch (t: Throwable) {
                Log.w(TAG, "Deferred live Direct service start (falling back to JobScheduler): ${t.javaClass.simpleName}")
                DirectPushJobService.schedule(app)
                false
            }
        }

        /** Stops the live Direct foreground service if running. */
        fun stop(context: Context) {
            isActive = false
            runCatching {
                context.stopService(Intent(context, DirectNotificationService::class.java))
            }
        }
    }
}
