package app.conduit.android.ui

import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Web
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.conduit.android.data.ConduitPage
import app.conduit.android.data.OpenPage
import app.conduit.android.data.PageVersion
import app.conduit.android.data.PagesApi
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.net.dashboardErrorMessage
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitDropdownMenu
import app.conduit.android.ui.theme.ConduitEmptyState
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.ConduitSpacing
import app.conduit.android.ui.theme.SettingsNoticeBanner
import app.conduit.android.ui.theme.SettingsSubpageScaffold
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Where the open chat's `::page` blocks read their pages; null where there is no chat around them. */
val LocalPages = compositionLocalOf<PagesApi?> { null }

private fun pageFailure(error: Throwable): String =
    if ((error as? DashboardHttpException)?.status == 404) {
        tr("Page no longer on the host")
    } else {
        dashboardErrorMessage(error)
    }

/**
 * A page Hermes published, in the reply that shows it (`::page{id="…"}`).
 * Open draws it full screen; both views share one [OpenPage.storage], and the
 * inline one is drawn again on the way back so it shows what changed.
 */
@Composable
internal fun ConduitPageBlock(id: String, version: Int?, modifier: Modifier = Modifier) {
    val api = LocalPages.current
    if (api == null) {
        PreviewFileCard(name = id, label = tr("Live Page"), failed = false, modifier = modifier)
        return
    }
    var attempt by remember(api, id, version) { mutableIntStateOf(0) }
    var page by remember(api, id, version) { mutableStateOf<OpenPage?>(null) }
    var failure by remember(api, id, version) { mutableStateOf<String?>(null) }
    var fullScreen by remember(api, id, version) { mutableStateOf(false) }

    LaunchedEffect(api, id, version, attempt) {
        failure = null
        try {
            page = api.open(id, version)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            failure = pageFailure(t)
        }
    }

    val shown = page
    val failed = failure
    when {
        failed != null -> PreviewFileCard(
            name = shown?.title ?: id,
            label = "$failed ${tr("Try Again")}",
            failed = true,
            modifier = modifier.clickable(role = Role.Button) { page = null; attempt++ },
        )
        shown == null -> PreviewLoadingCard(name = tr("Live Page"), modifier = modifier)
        fullScreen -> {
            PreviewLoadingCard(name = shown.title, modifier = modifier)
            ArtifactPageViewer(
                shown.title, shown.html, onClose = { fullScreen = false }, storage = shown.storage, version = shown.version,
            )
        }
        else -> PreviewPageCard(
            name = shown.title,
            html = shown.html,
            modifier = modifier,
            onUnavailable = { failure = tr("Live Pages couldn't load") },
            storage = shown.storage,
            onOpen = { fullScreen = true },
        )
    }
}

/** Every page Hermes published for [profile]: open one, or delete it from the host. */
@Composable
fun PagesScreen(connection: ConduitConnection, profile: String, onBack: () -> Unit) {
    PagesScreen(remember(connection, profile) { connection.pagesApi(profile) }, onBack)
}

@Composable
internal fun PagesScreen(api: PagesApi?, onBack: () -> Unit) {
    val scope = rememberCoroutineScope()
    var pages by remember(api) { mutableStateOf<List<ConduitPage>?>(null) }
    var failure by remember(api) { mutableStateOf<String?>(null) }
    var attempt by remember(api) { mutableIntStateOf(0) }
    var open by remember(api) { mutableStateOf<OpenPage?>(null) }
    var busyId by remember(api) { mutableStateOf<String?>(null) }
    var versions by remember(api) { mutableStateOf<Pair<String, List<PageVersion>>?>(null) }
    var deleting by remember(api) { mutableStateOf<ConduitPage?>(null) }

    LaunchedEffect(api, attempt) {
        failure = null
        try {
            pages = (api ?: throw DashboardHttpException(0, "")).list()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            failure = if ((t as? DashboardHttpException)?.status == 404) {
                tr("Live Pages need a newer Conduit plugin on your Hermes host.")
            } else {
                dashboardErrorMessage(t)
            }
        }
    }

    /** One call about [page] at a time; a refusal shows above the list. */
    fun run(page: ConduitPage, call: suspend (PagesApi) -> Unit) {
        if (api == null || busyId != null) return
        busyId = page.id
        failure = null
        scope.launch {
            try {
                call(api)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                failure = pageFailure(t)
            } finally {
                busyId = null
            }
        }
    }

    BackHandler(onBack = onBack)
    SettingsSubpageScaffold(
        title = tr("Live Pages"),
        onBack = onBack,
        actions = {
            IconButton(onClick = { attempt++ }) {
                Icon(Icons.Rounded.Refresh, contentDescription = tr("Refresh"), tint = ConduitColors.TextPrimary)
            }
        },
    ) {
        val listed = pages
        failure?.let { message ->
            item(key = "failure") { SettingsNoticeBanner(message = message, isError = true, isPositive = false) }
        }
        when {
            listed == null -> if (failure == null) {
                item(key = "loading") {
                    Box(Modifier.fillMaxWidth().padding(ConduitSpacing.ScreenHorizontal), Alignment.Center) {
                        CircularProgressIndicator(color = ConduitColors.Accent, strokeWidth = 2.dp)
                    }
                }
            }
            listed.isEmpty() -> item(key = "empty") {
                ConduitEmptyState(
                    icon = Icons.Rounded.Web,
                    title = tr("No Live Pages Yet"),
                    description = tr("Ask Hermes for a tracker, a checklist or a calculator and it can publish one here."),
                )
            }
            else -> for (page in listed) {
                item(key = page.id) {
                    PageRow(
                        page = page,
                        busy = busyId == page.id,
                        enabled = busyId == null,
                        onOpen = { run(page) { open = it.open(page.id) } },
                        onDelete = { deleting = page },
                        versions = versions?.takeIf { it.first == page.id }?.second,
                        onVersions = { run(page) { versions = page.id to it.versions(page.id) } },
                        onVersion = { number ->
                            versions = null
                            if (number != null) run(page) { open = it.open(page.id, number.takeIf { n -> n != page.current }) }
                        },
                    )
                }
            }
        }
    }

    open?.let { page ->
        ArtifactPageViewer(page.title, page.html, onClose = { open = null }, storage = page.storage, version = page.version)
    }

    deleting?.let { page ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            shape = RoundedCornerShape(24.dp),
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text(tr("Delete this page?"), style = MaterialTheme.typography.titleMedium) },
            text = {
                Text(
                    page.title + "\n\n" + tr("Hermes removes the page, every version of it and what it saved."),
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    deleting = null
                    run(page) {
                        it.delete(page.id)
                        pages = pages?.filterNot { other -> other.id == page.id }
                    }
                }) { Text(tr("Delete"), color = ConduitColors.Error, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = {
                TextButton(onClick = { deleting = null }) { Text(tr("Cancel"), color = ConduitColors.Accent) }
            },
        )
    }
}

@Composable
private fun PageRow(
    page: ConduitPage,
    busy: Boolean,
    /** Off while a call about any page runs. */
    enabled: Boolean,
    onOpen: () -> Unit,
    onDelete: () -> Unit,
    /** The page's versions while its menu shows them. */
    versions: List<PageVersion>?,
    onVersions: () -> Unit,
    /** The version picked from the menu; null closes it. */
    onVersion: (Int?) -> Unit,
) {
    ConduitSettingsCard(modifier = Modifier.fillMaxWidth().padding(bottom = ConduitSpacing.SM)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled, role = Role.Button, onClick = onOpen)
                .padding(start = ConduitSpacing.ScreenHorizontal, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = page.title,
                    style = MaterialTheme.typography.titleSmall,
                    color = ConduitColors.TextPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                page.description?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = ConduitColors.TextSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = DateUtils.getRelativeTimeSpanString(page.updatedAtMs).toString(),
                    style = MaterialTheme.typography.labelSmall,
                    color = ConduitColors.TextSecondary,
                )
            }
            if (page.versionCount > 1) {
                Box {
                    IconButton(onClick = onVersions, enabled = enabled) {
                        Icon(Icons.Rounded.History, contentDescription = tr("Version"), tint = ConduitColors.TextSecondary)
                    }
                    ConduitDropdownMenu(expanded = versions != null, onDismissRequest = { onVersion(null) }) {
                        versions.orEmpty().forEach { version ->
                            DropdownMenuItem(
                                text = {
                                    Column {
                                        val name = trf("Version %s", version.number.toString())
                                        Text(if (version.number == page.current) name + " · " + tr("Current") else name)
                                        Text(
                                            text = listOfNotNull(
                                                DateUtils.getRelativeTimeSpanString(version.createdAtMs).toString(),
                                                version.note,
                                            ).joinToString(" · "),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = ConduitColors.TextSecondary,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                },
                                onClick = { onVersion(version.number) },
                            )
                        }
                    }
                }
            }
            IconButton(onClick = onDelete, enabled = enabled) {
                if (busy) {
                    CircularProgressIndicator(Modifier.size(18.dp), color = ConduitColors.Accent, strokeWidth = 2.dp)
                } else {
                    Icon(Icons.Rounded.Delete, contentDescription = tr("Delete"), tint = ConduitColors.TextSecondary)
                }
            }
        }
    }
}
