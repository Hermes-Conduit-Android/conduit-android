package app.conduit.android.launch

import android.content.Context
import app.conduit.android.data.MiniAppFeature
import app.conduit.android.data.MiniAppRecord
import app.conduit.android.data.MiniAppStore

/**
 * Ends what a permission or an app left behind, so a switch turned off in
 * Settings or Remove app really stops everything.
 */
object MiniAppScheduling {
    /** The user switched [feature] off for this app. */
    fun revoked(context: Context, record: MiniAppRecord, feature: MiniAppFeature) {
        when (feature) {
            MiniAppFeature.NOTIFY -> {
                MiniAppNotify.dismissAll(context, record)
                MiniAppStore.clearNotifications(context, record.id, record.instance)
            }
            MiniAppFeature.REMIND -> {
                MiniAppReminders.cancelAll(context, record)
                MiniAppStore.clearReminders(context, record.id, record.instance)
            }
            MiniAppFeature.REFRESH -> {
                MiniAppRefresh.cancel(context, record.instance)
                MiniAppStore.setRefresh(context, record.id, record.instance, 0)
            }
            MiniAppFeature.BACKGROUND, MiniAppFeature.FOREGROUND ->
                MiniAppForeground.stopForApp(context, record.id, record.instance)
            else -> Unit
        }
    }

    /** The app is removed: nothing it scheduled outlives it. */
    fun forget(context: Context, record: MiniAppRecord) {
        MiniAppReminders.cancelAll(context, record)
        MiniAppNotify.dismissAll(context, record)
        forget(context, record.id, record.instance)
    }

    /** The same, for an app whose record is already gone (cleanup retries). */
    fun forget(context: Context, id: String, instance: String) {
        MiniAppRefresh.cancel(context, instance)
        MiniAppForeground.stopForApp(context, id, instance)
        MiniAppNotify.forget(context, instance)
    }
}
