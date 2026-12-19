package app.conduit.android.push

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat
import app.conduit.android.ConduitApp
import app.conduit.android.data.normalizeDashboardScope
import app.conduit.android.ui.HeldSends

/** Handles the "Retry" action on an outbox failure notification after validating lock and dashboard binding. */
class OutboxRetryReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as? ConduitApp ?: return
        val sessionKey = intent.getStringExtra(EXTRA_SESSION_KEY)?.trim().orEmpty()
        val entryId = intent.getStringExtra(EXTRA_ENTRY_ID)?.trim().orEmpty()
        if (sessionKey.isEmpty() || entryId.isEmpty()) return

        val activeId = app.pushService.signedInDashboardId()
        val activeScope = normalizeDashboardScope((app.connection.savedCredentials() ?: app.credentialStore.load())?.baseUrl)
        val locked = app.appLock.locked.value
        val intentOk = isRetryAuthorized(
            intent.getStringExtra(EXTRA_DASHBOARD_ID), activeId,
            intent.getStringExtra(EXTRA_DASHBOARD_SCOPE), activeScope, locked,
        )
        val entry = if (intentOk) HeldSends.all(sessionKey).firstOrNull { it.id == entryId } else null
        if (entry == null || !isRetryAuthorized(entry.dashboardId, activeId, entry.dashboard, activeScope, locked)) return

        // Persist Failed -> Pending before dismissing the notification so a failed disk commit keeps the alert.
        if (!HeldSends.retry(sessionKey, entryId)) return
        if (intent.hasExtra(PushNotifier.EXTRA_NOTIFICATION_ID)) {
            val id = intent.getIntExtra(PushNotifier.EXTRA_NOTIFICATION_ID, 0)
            val tag = intent.getStringExtra(PushNotifier.EXTRA_NOTIFICATION_TAG)
            val compat = NotificationManagerCompat.from(context)
            if (tag != null) compat.cancel(tag, id) else compat.cancel(id)
            app.pushNotifier.tracker.remove(id, tag)
        }
        app.syncOutboxSchedule()
        app.outboxDrainController.drainNow()
    }

    companion object {
        const val EXTRA_SESSION_KEY = "app.conduit.android.outbox.session_key"
        const val EXTRA_ENTRY_ID = "app.conduit.android.outbox.entry_id"
        const val EXTRA_DASHBOARD_ID = "app.conduit.android.outbox.dashboard_id"
        const val EXTRA_DASHBOARD_SCOPE = "app.conduit.android.outbox.dashboard_scope"

        /** Fails closed when locked, signed out, or when dashboard id/scope mismatches the active dashboard. */
        internal fun isRetryAuthorized(
            expectedDashboardId: String?,
            activeDashboardId: String?,
            expectedDashboardScope: String?,
            activeDashboardScope: String?,
            isLocked: Boolean,
        ): Boolean {
            if (isLocked) return false
            val activeScope = normalizeDashboardScope(activeDashboardScope).ifEmpty { return false }
            val expectedId = expectedDashboardId?.trim()?.takeIf { it.isNotEmpty() }
            if (expectedId != null && expectedId != activeDashboardId?.trim()?.takeIf { it.isNotEmpty() }) return false
            val expectedScope = normalizeDashboardScope(expectedDashboardScope)
            return if (expectedScope.isEmpty()) expectedId != null else expectedScope == activeScope
        }
    }
}
