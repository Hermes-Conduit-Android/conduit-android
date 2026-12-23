package app.conduit.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavGraphBuilder
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import app.conduit.android.ConduitApp
import app.conduit.android.data.FeedsStore
import app.conduit.android.data.feedErrorText
import app.conduit.android.data.tr
import app.conduit.android.launch.ShareDraft
import app.conduit.android.launch.ShareDraftBus
import app.conduit.android.net.SocketState
import kotlinx.coroutines.launch

/** A report always gets a page of its own: a second one tapped must not land on the first one's. */
internal fun NavHostController.openFeedTap(tap: FeedTapOutcome.Open) {
    if (tap.switched) navigate(ROUTE_SESSIONS) { popUpTo(0) }
    navigate(tap.route) { launchSingleTop = tap.route == ROUTE_INBOX }
}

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
        val scope = rememberCoroutineScope()
        val looks = rememberFeedLooks(state.rows)
        FeedReportsScreen(
            viewModel = viewModel(
                factory = viewModelFactory { initializer { FeedReportsViewModel(store, dashboard, profile, feed) } },
            ),
            title = if (feed == null) tr("All unread") else row?.feed?.name ?: tr("Reports"),
            subtitle = row?.source?.label,
            feedUnread = row?.feed?.unread,
            gone = feed != null && row == null && state.dashboardId == dashboard && profile in state.answered,
            sourceOf = { report ->
                if (feed != null) null
                else listOfNotNull(report.report.feedName, state.sources.firstOrNull { it.profile == report.profile }?.label)
                    .joinToString(" · ")
            },
            looks = looks.takeIf { feed == null },
            onOpen = { nav.navigate(FeedRoutes.report(dashboard, it.profile, it.report.feedId, it.report.id)) },
            onBack = back,
            menu = row?.let {
                { close, onFailure ->
                    FeedManageMenuItems(
                        feed = it.feed,
                        close = close,
                        onChange = { change ->
                            scope.launch {
                                store.change(dashboard) { update(it.source.profile, it.feed.id, change) }
                                    .onFailure { error -> onFailure(feedErrorText(error)) }
                            }
                        },
                        onSettings = { nav.navigate(FeedRoutes.settings(dashboard, it.source.profile, it.feed.id)) },
                    )
                }
            },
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
            onAsk = { profile, words ->
                ShareDraftBus.set(ShareDraft(words, emptyList(), profile = profile, dashboard = entry.text(FeedRoutes.DASHBOARD)))
            },
            onBack = back,
        )
    }
    composable(FeedRoutes.NEW, FeedRoutes.arguments) { entry ->
        val dashboard = entry.text(FeedRoutes.DASHBOARD)
        FeedCreateScreen(
            store = store,
            changes = feedChanges(store, dashboard),
            // Its settings next: the address and token to give the sender.
            onCreated = { profile, feed ->
                nav.navigate(FeedRoutes.settings(dashboard, profile, feed.id)) { popUpTo(FeedRoutes.NEW) { inclusive = true } }
            },
            onBack = back,
        )
    }
    composable(FeedRoutes.SETTINGS, FeedRoutes.arguments) { entry ->
        val dashboard = entry.text(FeedRoutes.DASHBOARD)
        FeedSettingsScreen(
            store = store,
            changes = feedChanges(store, dashboard),
            dashboard = dashboard,
            profile = entry.text(FeedRoutes.PROFILE).orEmpty(),
            feedId = entry.text(FeedRoutes.FEED).orEmpty(),
            dashboardUrl = app.connection.savedCredentials()?.baseUrl,
            onDeleted = {
                back()
                // Opened from the feed's own page: that has nothing left to show either.
                if (nav.currentDestination?.route == FeedRoutes.REPORTS) back()
            },
            onBack = back,
        )
    }
}

@Composable
private fun feedChanges(store: FeedsStore, dashboard: String?): FeedChangesViewModel =
    viewModel(factory = viewModelFactory { initializer { FeedChangesViewModel(store, dashboard) } })

private fun NavBackStackEntry.text(argument: String): String? = arguments?.getString(argument)?.ifBlank { null }
