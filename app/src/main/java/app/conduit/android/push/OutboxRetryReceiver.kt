package app.conduit.android.push

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import app.conduit.android.ConduitApp
import app.conduit.android.data.normalizeDashboardScope
import app.conduit.android.ui.HeldSends
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Handles the "Retry" action on an outbox send-failure notification.
 * Validates active dashboard binding and App Lock state before re-queuing.
 */
class OutboxRetryReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as? ConduitApp ?: return
        val sessionKey = intent.getStringExtra(EXTRA_SESSION_KEY)?.trim().orEmpty()
        val entryId = intent.getStringExtra(EXTRA_ENTRY_ID)?.trim().orEmpty()
        val expectedDashboardId = intent.getStringExtra(EXTRA_DASHBOARD_ID)?.trim()?.takeIf { it.isNotEmpty() }
        val expectedDashboardScope = intent.getStringExtra(EXTRA_DASHBOARD_SCOPE)?.trim()?.takeIf { it.isNotEmpty() }
        if (sessionKey.isEmpty() || entryId.isEmpty()) return

        val activeDashboardId = app.pushService.signedInDashboardId()
        val activeDashboardScope = normalizeDashboardScope(
            (app.connection.savedCredentials() ?: app.credentialStore.load())?.baseUrl,
        )
        if (!isRetryAuthorized(
                expectedDashboardId = expectedDashboardId,
                activeDashboardId = activeDashboardId,
                expectedDashboardScope = expectedDashboardScope,
                activeDashboardScope = activeDashboardScope,
                isLocked = app.appLock.locked.value,
            )
        ) {
            return
        }

        val entry = HeldSends.all(sessionKey).firstOrNull { it.id == entryId } ?: return
        if (!isRetryAuthorized(
                expectedDashboardId = entry.dashboardId,
                activeDashboardId = activeDashboardId,
                expectedDashboardScope = entry.dashboard,
                activeDashboardScope = activeDashboardScope,
                isLocked = app.appLock.locked.value,
            )
        ) {
            return
        }

        if (intent.hasExtra(PushNotifier.EXTRA_NOTIFICATION_ID)) {
            val notificationId = intent.getIntExtra(PushNotifier.EXTRA_NOTIFICATION_ID, 0)
            NotificationManagerCompat.from(context).cancel(notificationId)
            app.pushNotifier.tracker.remove(notificationId)
        }

        if (!HeldSends.retry(sessionKey, entryId)) return
        OutboxDrainJobService.schedule(context)

        val pending = goAsync()
        app.appScope.launch {
            try {
                app.outboxDrainController.drainOnce()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "Outbox retry drain failed: ${t.javaClass.simpleName}")
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val EXTRA_SESSION_KEY = "app.conduit.android.outbox.session_key"
        const val EXTRA_ENTRY_ID = "app.conduit.android.outbox.entry_id"
        const val EXTRA_DASHBOARD_ID = "app.conduit.android.outbox.dashboard_id"
        const val EXTRA_DASHBOARD_SCOPE = "app.conduit.android.outbox.dashboard_scope"
        private const val TAG = "ConduitOutboxRetry"

        /**
         * Fails closed when locked, signed out, or when dashboard id/scope does not
         * match the active signed-in dashboard.
         */
        internal fun isRetryAuthorized(
            expectedDashboardId: String?,
            activeDashboardId: String?,
            expectedDashboardScope: String?,
            activeDashboardScope: String?,
            isLocked: Boolean,
        ): Boolean {
            if (isLocked) return false
            val activeScope = normalizeDashboardScope(activeDashboardScope)
            if (activeScope.isEmpty()) return false
            val expectedId = expectedDashboardId?.trim()?.takeIf { it.isNotEmpty() }
            if (expectedId != null) {
                val activeId = activeDashboardId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
                if (expectedId != activeId) return false
            }
            val expectedScope = normalizeDashboardScope(expectedDashboardScope)
            if (expectedScope.isEmpty()) {
                return expectedId != null
            }
            return expectedScope == activeScope
        }
    }
}
