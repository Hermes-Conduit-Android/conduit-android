package app.conduit.android.ui

import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.composable
import androidx.navigation.navArgument
import app.conduit.android.ConduitApp
import app.conduit.android.data.tr
import app.conduit.android.launch.ShareDraft
import app.conduit.android.launch.ShareDraftBus
import app.conduit.android.net.SocketState

/** The Inbox feed pages behind the mailbox: the scheduled runs, a feed's reports and one report. */
internal fun NavGraphBuilder.feedDestinations(app: ConduitApp, nav: NavHostController) {
    val store = app.feedsStore
    val back: () -> Unit = { nav.popBackStack() }

    composable(FeedRoutes.SCHEDULED) {
        val socket by app.connection.state.collectAsStateWithLifecycle()
        InboxScreen(
            store = app.hermesInboxStore,
            connected = socket == SocketState.Open,
            onOpenChat = { stored, profile -> nav.navigate(ChatStoredRoute.build(stored, profile)) },
            onBack = back,
        )
    }
    composable(FeedRoutes.REPORTS, FeedRoutes.arguments) { entry ->
        val dashboard = entry.text(FeedRoutes.DASHBOARD)
        val profile = entry.text(FeedRoutes.PROFILE)
        val feed = entry.text(FeedRoutes.FEED)
        val state by store.state.collectAsStateWithLifecycle()
        val row = profile?.let { state.row(it, feed) }
        FeedReportsScreen(
            viewModel = viewModel(
                factory = viewModelFactory { initializer { FeedReportsViewModel(store, dashboard, profile, feed) } },
            ),
            title = if (feed == null) tr("All unread") else row?.feed?.name ?: tr("Reports"),
            subtitle = row?.source?.label,
            feedUnread = row?.feed?.unread,
            sourceOf = { report ->
                if (feed != null) null
                else listOfNotNull(report.report.feedName, state.sources.firstOrNull { it.profile == report.profile }?.label)
                    .joinToString(" · ")
            },
            onOpen = { nav.navigate(FeedRoutes.report(dashboard, it.profile, it.report.feedId, it.report.id)) },
            onBack = back,
        )
    }
    composable(FeedRoutes.REPORT, FeedRoutes.arguments) { entry ->
        val socket by app.connection.state.collectAsStateWithLifecycle()
        FeedReportScreen(
            viewModel = viewModel(
                factory = viewModelFactory {
                    initializer {
                        FeedReportViewModel(
                            store,
                            dashboard = entry.text(FeedRoutes.DASHBOARD),
                            profile = entry.text(FeedRoutes.PROFILE).orEmpty(),
                            feed = entry.text(FeedRoutes.FEED).orEmpty(),
                            report = entry.text(FeedRoutes.REPORT_ID).orEmpty(),
                        )
                    }
                },
            ),
            connected = socket == SocketState.Open,
            // The new chat takes the words as an unsent draft, on the profile that keeps the report.
            onAsk = { profile, words -> ShareDraftBus.set(ShareDraft(words, emptyList(), profile = profile)) },
            onBack = back,
        )
    }
}

private fun NavBackStackEntry.text(argument: String): String? = arguments?.getString(argument)?.ifBlank { null }
