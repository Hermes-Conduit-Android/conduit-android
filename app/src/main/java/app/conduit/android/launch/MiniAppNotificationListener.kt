package app.conduit.android.launch

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import app.conduit.android.data.MiniAppLimits

/** One notification another app is showing, as a mini app may read it. */
data class MiniAppNotification(val app: String, val packageName: String, val title: String, val text: String, val time: Long)

/**
 * Lets a mini app the user allowed read what other apps are showing. Android
 * keeps the service shut until the user enables notification access for
 * Conduit in Settings; nothing is kept here, only what is showing now.
 */
class MiniAppNotificationListener : NotificationListenerService() {
    override fun onListenerConnected() {
        connected = this
    }

    override fun onListenerDisconnected() {
        if (connected === this) connected = null
    }

    override fun onDestroy() {
        if (connected === this) connected = null
        super.onDestroy()
    }

    private fun readActive(): List<MiniAppNotification> {
        val active = runCatching { activeNotifications }.getOrNull() ?: return emptyList()
        return active.take(MiniAppLimits.MAX_NOTIFICATIONS_READ).map(::describe)
    }

    private fun describe(shown: StatusBarNotification): MiniAppNotification {
        val extras = shown.notification?.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = (extras?.getCharSequence(Notification.EXTRA_TEXT) ?: extras?.getCharSequence(Notification.EXTRA_BIG_TEXT))
            ?.toString().orEmpty()
        val app = runCatching {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(shown.packageName, 0)).toString()
        }.getOrDefault(shown.packageName)
        return MiniAppNotification(app, shown.packageName, title, text, shown.postTime)
    }

    companion object {
        @Volatile
        private var connected: MiniAppNotificationListener? = null

        /** What other apps are showing now, or null when Android hasn't connected the listener yet. Replaceable in tests. */
        @Volatile
        var visible: () -> List<MiniAppNotification>? = { connected?.readActive() }
    }
}
