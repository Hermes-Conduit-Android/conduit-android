package app.conduit.android.ui

import app.conduit.android.data.Credentials
import app.conduit.android.data.SavedDashboardEntry
import app.conduit.android.data.tr
import app.conduit.android.push.PushTap

internal sealed interface FeedTapOutcome {
    /** [switched]: another dashboard was opened for it, so what was on screen belongs to the old one. */
    data class Open(val route: String, val switched: Boolean = false) : FeedTapOutcome
    data class CannotOpen(val message: String) : FeedTapOutcome
    data object AwaitingUnlock : FeedTapOutcome
}

/**
 * Where a report's notification leads: the report, on the dashboard and profile that sent it. The
 * saved dashboard it names is opened when another one is signed in; one this phone doesn't know, or
 * a notification that names none where several are saved, is said rather than guessed.
 */
internal fun resolveFeedTap(
    tap: PushTap,
    signedInDashboardId: String?,
    savedDashboards: List<SavedDashboardEntry>,
    /** A saved dashboard's id in notifications. */
    idOf: (SavedDashboardEntry) -> String,
    needsUnlock: (Credentials) -> Boolean,
    requestUnlock: (Credentials) -> Unit,
    switchDashboard: (SavedDashboardEntry, Credentials) -> Unit,
): FeedTapOutcome {
    val report = tap.feedReport ?: return FeedTapOutcome.Open(ROUTE_INBOX)
    val unknown by lazy {
        FeedTapOutcome.CannotOpen(tr("This notification belongs to a dashboard this device doesn't recognize. Add that dashboard again to continue."))
    }
    val target = report.dashboardId ?: signedInDashboardId?.takeIf { savedDashboards.size <= 1 } ?: return unknown
    if (target != signedInDashboardId) {
        val entry = savedDashboards.firstOrNull { idOf(it) == target } ?: return unknown
        val credentials = entry.credentials()?.takeIf { entry.signedIn } ?: return unknown
        if (needsUnlock(credentials)) {
            requestUnlock(credentials)
            return FeedTapOutcome.AwaitingUnlock
        }
        switchDashboard(entry, credentials)
    }
    return FeedTapOutcome.Open(
        FeedRoutes.report(target, tap.profile?.ifBlank { null } ?: "default", report.feedId, report.reportId),
        switched = target != signedInDashboardId,
    )
}
