package app.conduit.android.ui

import android.content.Context
import android.content.Intent
import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.AddToHomeScreen
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SearchOff
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Web
import androidx.compose.material.icons.rounded.WebStories
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.conduit.android.ConduitApp
import app.conduit.android.data.Credentials
import app.conduit.android.data.ListedPage
import app.conduit.android.data.NotifierPluginCapabilities
import app.conduit.android.data.OpenPage
import app.conduit.android.data.PageStore
import app.conduit.android.data.PageVersion
import app.conduit.android.data.PagesApi
import app.conduit.android.data.SavedDashboardEntry
import app.conduit.android.data.listPages
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.launch.PageLink
import app.conduit.android.launch.PageShortcuts
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.net.dashboardErrorMessage
import app.conduit.android.ui.cards.KeptCardView
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitDropdownMenu
import app.conduit.android.ui.theme.ConduitEmptyState
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.ConduitSpacing
import app.conduit.android.ui.theme.SettingsNoticeBanner
import app.conduit.android.ui.theme.SettingsSubpageScaffold
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Where the open chat's `::page` blocks read their pages; null where there is no chat around them. */
val LocalPages = compositionLocalOf<PagesApi?> { null }

/** The stores a chat's page lists under All Live Pages; null leaves that out. */
internal val LocalPageStores = compositionLocalOf<(suspend () -> List<PageStore>)?> { null }

/**
 * [profile]'s pages, then every other profile's under its bot's name: a bot publishes into its own.
 * While the bots can't be read, the [known] stores stand in for theirs.
 */
internal suspend fun ConduitConnection.pageStores(profile: String, known: List<PageStore> = emptyList()): List<PageStore> {
    val own = pagesApi(profile)?.let { PageStore(it, profile) }
    val bots = try {
        botRoster()?.bots.orEmpty()
    } catch (_: Throwable) {
        // A roster that doesn't answer in time also ends in a CancellationException.
        currentCoroutineContext().ensureActive()
        return (listOfNotNull(own) + known).distinctBy { it.profile }
    }
    return listOfNotNull(own) + bots.filterNot { it.name.equals(profile, ignoreCase = true) }
        .mapNotNull { bot -> pagesApi(bot.name)?.let { PageStore(it, bot.name, bot.displayLabel) } }
}

private fun isGone(error: Throwable) = (error as? DashboardHttpException)?.status == 404

private fun pageFailure(error: Throwable): String =
    if (isGone(error)) tr("Page no longer on the host") else dashboardErrorMessage(error)

/** What opening a Live Page from its home-screen shortcut found: the page, or why it can't show. */
internal sealed interface PageShortcutLoad {
    data class Ready(val api: PagesApi, val page: OpenPage) : PageShortcutLoad
    data class Failed(val message: String, val canRetry: Boolean) : PageShortcutLoad
    /** The app moved to another dashboard while this page was being read: close, don't show it there. */
    data object Stale : PageShortcutLoad
}

/**
 * Opens the page [link] names: switches to its saved dashboard when needed, waits for that
 * dashboard to connect and reads the newest version. A dashboard, its sign-in or the page
 * being gone says so instead of opening another page or dashboard; no connection can be tried
 * again.
 */
internal suspend fun loadPageShortcut(
    link: PageLink,
    dashboard: SavedDashboardEntry?,
    activeDashboard: () -> String?,
    hasCall: Boolean,
    switchDashboard: suspend (Credentials) -> Unit,
    connection: ConduitConnection,
    foreground: () -> Unit,
    /** Called once this page's dashboard is the active one, before waiting on it. */
    onActive: () -> Unit = {},
): PageShortcutLoad {
    if (dashboard == null) {
        return PageShortcutLoad.Failed(
            tr("This page's dashboard is no longer in Conduit. Add it again to open this page."),
            canRetry = false,
        )
    }
    val target = dashboard.credentials()
        ?: return PageShortcutLoad.Failed(tr("This page's dashboard is signed out. Sign in to it to open this page."), canRetry = false)
    if (link.dashboard != activeDashboard()) {
        if (hasCall) return PageShortcutLoad.Failed(tr("Finish the call before opening this page."), canRetry = false)
        switchDashboard(target)
    }
    onActive()
    foreground()
    if (!awaitLinkedDashboard(connection) { link.dashboard == activeDashboard() }) {
        return PageShortcutLoad.Failed(
            tr("Couldn't reach this page's dashboard. Check this device's network connection, then try again."),
            canRetry = true,
        )
    }
    // Until the plugin says how it takes a profile, a read could reach another profile's page of the same id.
    if (connection.pluginCapabilities.value.state == NotifierPluginCapabilities.State.Unknown) {
        withTimeoutOrNull(CAPABILITIES_WAIT_MS) { connection.refreshPluginCapabilities() }
    }
    if (connection.pluginCapabilities.value.state == NotifierPluginCapabilities.State.Unknown) {
        return PageShortcutLoad.Failed(
            tr("Couldn't open this page. Check this device's network connection, then try again."),
            canRetry = true,
        )
    }
    // A switch during the wait moved the app elsewhere; retrying switches back to this page's dashboard.
    if (link.dashboard != activeDashboard()) {
        return PageShortcutLoad.Failed(
            tr("Couldn't reach this page's dashboard. Check this device's network connection, then try again."),
            canRetry = true,
        )
    }
    val api = connection.pagesApi(link.profile)
        ?: return PageShortcutLoad.Failed(tr("Sign in to this page's dashboard again, then try again."), canRetry = true)
    return try {
        val page = api.open(link.page)
        // Another dashboard took over while the page was being read: don't show it there.
        if (link.dashboard != activeDashboard()) return PageShortcutLoad.Stale
        PageShortcutLoad.Ready(api, page)
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        PageShortcutLoad.Failed(pageFailure(t), canRetry = !isGone(t))
    }
}

/** How long a shortcut waits for the plugin to say how it takes a profile. */
private const val CAPABILITIES_WAIT_MS = 5_000L

/** True when a page shortcut that was shown on [readOn] no longer belongs on screen. */
internal fun shortcutLeftItsDashboard(readOn: String?, active: String?, dashboardSignedIn: Boolean): Boolean =
    readOn != null && (active != readOn || !dashboardSignedIn)

/**
 * A page Hermes published, in the reply that shows it (`::page{id="…"}`).
 * Open draws it full screen; both views share one [OpenPage.storage], and the
 * inline one is drawn again on the way back so it shows what changed. Another
 * version picked there stays there: the reply shows the one it named.
 */
@Composable
internal fun ConduitPageBlock(id: String, version: Int?, modifier: Modifier = Modifier) {
    val api = LocalPages.current
    if (api == null) {
        PreviewFileCard(name = id, label = tr("Live Page"), failed = false, modifier = modifier)
        return
    }
    val context = LocalContext.current
    val far = LocalFarDashboard.current
    val home = remember(api, id, context, far) {
        (far?.id ?: (context.applicationContext as? ConduitApp)?.dashboardRegistry?.activeId())
            ?.let { PageLink.create(id, it, api.profile) }
    }
    var attempt by remember(api, id, version) { mutableIntStateOf(0) }
    var page by remember(api, id, version) { mutableStateOf<OpenPage?>(null) }
    var failure by remember(api, id, version) { mutableStateOf<String?>(null) }
    var viewed by remember(api, id, version) { mutableStateOf<OpenPage?>(null) }
    // An icon already on the home screen follows the page's name, read inline as well as opened.
    LaunchedEffect(home, page?.title) {
        val title = page?.title ?: return@LaunchedEffect
        home?.let { PageShortcuts.refresh(context, it, title) }
    }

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
    val open = viewed
    when {
        failed != null -> PreviewFileCard(
            name = shown?.title ?: id,
            label = "$failed ${tr("Try Again")}",
            failed = true,
            modifier = modifier.clickable(role = Role.Button) { page = null; attempt++ },
        )
        shown == null -> PreviewLoadingCard(name = tr("Live Page"), modifier = modifier)
        open != null -> {
            PreviewLoadingCard(name = shown.title, modifier = modifier)
            PageViewer(
                api = api,
                id = id,
                page = open,
                onPage = {
                    if (viewed != null) {
                        viewed = it
                        if (it.version == version) page = it
                    }
                },
                onClose = {
                    viewed = null
                    // The version this reply names was read apart from what the viewer may have changed.
                    if (version != null && open.storage !== shown.storage) { page = null; attempt++ }
                },
                stale = true,
                stores = LocalPageStores.current,
                home = home,
            )
        }
        shown.card != null -> Column(modifier) {
            KeptCardView(api, id, shown)
            TextButton(onClick = { viewed = shown }) {
                Text(tr("Open full screen"), color = ConduitColors.Accent, fontWeight = FontWeight.SemiBold)
            }
        }
        else -> PreviewPageCard(
            name = shown.title,
            html = shown.html,
            modifier = modifier,
            onUnavailable = { failure = tr("Live Pages couldn't load") },
            storage = shown.storage,
            onOpen = { viewed = shown },
        )
    }
}

/** The normal screen stays underneath while a widget opens a page. */
@Composable
internal fun WidgetPage(api: PagesApi, id: String, routeId: String?, home: PageLink? = null, onClose: () -> Unit) {
    val context = LocalContext.current
    var page by remember(api, id) { mutableStateOf<OpenPage?>(null) }
    val openedOn = remember(api, id) { routeId }
    LaunchedEffect(routeId) { if (routeId != openedOn) onClose() }
    LaunchedEffect(api, id) {
        try {
            page = api.open(id)
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            android.widget.Toast.makeText(context, pageFailure(error), android.widget.Toast.LENGTH_LONG).show()
            onClose()
        }
    }
    page?.let { PageViewer(api, id, it, onPage = { page = it }, onClose = onClose, home = home) }
}

/**
 * A Live Page opened from its home-screen shortcut: [load] reads the newest version behind the
 * sign-in and App Lock, then it draws full screen (saving still works). While loading, or when
 * it can't open, this stands on its own: just Done and the reason, with Try Again when the
 * reason could clear.
 */
@Composable
internal fun PageShortcut(link: PageLink, load: suspend () -> PageShortcutLoad, onClose: () -> Unit) {
    var attempt by remember(link) { mutableIntStateOf(0) }
    var loaded by remember(link) { mutableStateOf<PageShortcutLoad?>(null) }
    var page by remember(link) { mutableStateOf<OpenPage?>(null) }
    LaunchedEffect(link, attempt) {
        loaded = null
        page = null
        when (val result = load()) {
            PageShortcutLoad.Stale -> onClose()
            else -> {
                loaded = result
                if (result is PageShortcutLoad.Ready) page = result.page
            }
        }
    }
    val ready = loaded as? PageShortcutLoad.Ready
    val shown = page
    if (ready != null && shown != null) {
        PageViewer(ready.api, link.page, shown, onPage = { page = it }, onClose = onClose, home = link)
        return
    }
    ShortcutFrame(onClose) {
        val state = loaded
        if (state is PageShortcutLoad.Failed) {
            ConduitEmptyState(
                icon = Icons.Rounded.ErrorOutline,
                title = tr("Live Page"),
                description = state.message,
                actionLabel = if (state.canRetry) tr("Try Again") else null,
                onAction = if (state.canRetry) ({ attempt++ }) else null,
                modifier = Modifier.verticalScroll(rememberScrollState()),
            )
        } else {
            CircularProgressIndicator(color = ConduitColors.Accent, strokeWidth = 2.dp)
        }
    }
}

/** The full-screen frame a shortcut's page shows while it loads or can't open: Done leaves. */
@Composable
private fun ShortcutFrame(onClose: () -> Unit, content: @Composable () -> Unit) {
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Column(Modifier.fillMaxSize().background(ConduitColors.Background).statusBarsPadding()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = tr("Done"),
                    color = ConduitColors.Accent,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.clickable(onClick = onClose).padding(8.dp),
                )
            }
            HorizontalDivider(color = ConduitColors.overlay(0.12f))
            Box(Modifier.fillMaxWidth().weight(1f), Alignment.Center) { content() }
        }
    }
}

/**
 * What a viewer reads next: [version], or null for the newest. A [picked] version can be changed while it is the
 * newest. A [reload] was asked for, so a card's live values are asked now too.
 */
private class PageRead(val version: Int?, val picked: Boolean = false, val reload: Boolean = false)

/**
 * A page full screen (iOS `PageViewerSheet`): pick another version, read it again, share its HTML, or list
 * every page. [onPage] hears each page read here, for the caller to hand back as [page], once even after
 * [onClose]; a read that fails keeps the one before, unless the host no longer has it.
 */
@Composable
internal fun PageViewer(
    api: PagesApi,
    id: String,
    page: OpenPage,
    onPage: (OpenPage) -> Unit,
    onClose: () -> Unit,
    /** [page] was read a while ago, so it is read again behind it. */
    stale: Boolean = false,
    stores: (suspend () -> List<PageStore>)? = null,
    /** Where the page lives, for Add to home screen; null keeps that out of More. */
    home: PageLink? = null,
) {
    val context = LocalContext.current
    // The icon on the home screen follows the page's name whenever its newest version is read.
    LaunchedEffect(home, page.title) {
        home?.let { PageShortcuts.refresh(context, it, page.title) }
    }
    var read by remember { mutableStateOf(if (stale) PageRead(page.version) else null) }
    var failure by remember { mutableStateOf<Throwable?>(null) }
    var shareFailed by remember { mutableStateOf(false) }
    var listing by remember { mutableStateOf(false) }

    LaunchedEffect(read) {
        val wanted = read ?: return@LaunchedEffect
        failure = null
        shareFailed = false
        try {
            val answer = api.open(id, wanted.version, editIfCurrent = wanted.picked, reload = wanted.reload)
            // A tap since then asked for something else, and this read is only cancelled with the next frame.
            if (read !== wanted) return@LaunchedEffect
            onPage(answer)
            read = null
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            if (read === wanted) failure = t
        }
    }
    val failed = failure
    val retry = { read = read?.let { PageRead(it.version, it.picked, it.reload) } }

    ArtifactPageViewer(
        name = page.title,
        html = page.html,
        onClose = onClose,
        storage = page.storage,
        version = page.version,
        actions = {
            PageActions(
                page = page,
                home = home,
                onPick = { read = PageRead(it, picked = true) },
                onReload = { read = PageRead(page.version, reload = true) },
                onShare = { shareFailed = !sharePage(context, page) },
                onAllPages = stores?.let { { listing = true } },
            )
        },
        notice = {
            if (read != null && failed == null) LinearProgressIndicator(Modifier.fillMaxWidth(), color = ConduitColors.Accent)
            when {
                failed != null && !isGone(failed) -> SettingsNoticeBanner(
                    message = tr("Couldn't reload this page. Showing the previous copy.") + "\n" + pageFailure(failed),
                    modifier = Modifier.padding(ConduitSpacing.SM),
                    isError = true,
                    trailing = { TryAgain(retry) },
                )
                shareFailed -> SettingsNoticeBanner(
                    message = tr("Couldn't open the share sheet. Try again."),
                    modifier = Modifier.padding(ConduitSpacing.SM),
                    isError = true,
                )
            }
        },
        instead = failed?.takeIf(::isGone)?.let {
            {
                ConduitEmptyState(
                    icon = Icons.Rounded.Web,
                    title = tr("Live Page"),
                    description = pageFailure(it),
                    modifier = Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding(),
                    actionLabel = tr("Try Again"),
                    onAction = retry,
                )
            }
        } ?: page.card?.let {
            {
                KeptCardView(
                    api, id, page,
                    Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).navigationBarsPadding()
                        .padding(ConduitSpacing.ScreenHorizontal),
                )
            }
        },
    )

    if (listing && stores != null) {
        Dialog(
            onDismissRequest = { listing = false },
            properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
        ) {
            PagesScreen(stores, onBack = { listing = false }, dashboard = home?.dashboard)
        }
    }
}

@Composable
private fun RowScope.PageActions(
    page: OpenPage,
    home: PageLink?,
    onPick: (Int) -> Unit,
    onReload: () -> Unit,
    onShare: () -> Unit,
    onAllPages: (() -> Unit)?,
) {
    val context = LocalContext.current
    var versions by remember { mutableStateOf(false) }
    var more by remember { mutableStateOf(false) }
    // The newest version shown read-only, as a reply that names it does: picking it makes it editable.
    val named = page.version == page.current
    Box {
        PageIconButton(Icons.Rounded.History, tr("Version"), enabled = page.versions.size > if (named) 0 else 1) { versions = true }
        VersionMenu(
            versions = page.versions.takeIf { versions }, current = page.current,
            shown = if (named) null else page.version ?: page.current,
        ) { picked ->
            versions = false
            picked?.let(onPick)
        }
    }
    Box {
        PageIconButton(Icons.Rounded.MoreVert, tr("More")) { more = true }
        ConduitDropdownMenu(expanded = more, onDismissRequest = { more = false }) {
            @Composable
            fun Action(label: String, icon: ImageVector, action: () -> Unit) = DropdownMenuItem(
                text = { Text(label) },
                leadingIcon = { Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp)) },
                onClick = { more = false; action() },
            )
            Action(tr("Reload"), Icons.Rounded.Refresh, onReload)
            // Share sends the page's HTML, which a card has none of.
            if (page.card == null) Action(tr("Share"), Icons.Rounded.Share, onShare)
            home?.let { link ->
                Action(tr("Add to home screen"), Icons.AutoMirrored.Rounded.AddToHomeScreen) {
                    val placed = PageShortcuts.pin(context, link, page.title)
                    Toast.makeText(
                        context,
                        if (placed) tr("Finish placing it on your home screen.")
                        else tr("Your launcher can't add icons. Open this page from Live Pages instead."),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
            onAllPages?.let { Action(tr("All Live Pages"), Icons.Rounded.WebStories, it) }
        }
    }
}

/** The page's HTML as a file, for the share sheet; false when it couldn't be opened. */
private fun sharePage(context: Context, page: OpenPage): Boolean {
    // A file's name holds 255 bytes, and a host's title up to 200 characters.
    val name = page.title.replace('/', '-').take(60) + ".html"
    val uri = PictureSharing.stage(context, page.html.toByteArray(), name) ?: return false
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/html"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    return runCatching { context.startActivity(Intent.createChooser(send, tr("Share"))) }.isSuccess
}

@Composable
private fun TryAgain(onClick: () -> Unit) {
    TextButton(onClick = onClick) { Text(tr("Try Again"), color = ConduitColors.Accent, fontWeight = FontWeight.SemiBold) }
}

/** An icon with its name as a tooltip, for a long press or a pointer. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PageIconButton(
    icon: ImageVector,
    label: String,
    enabled: Boolean = true,
    tint: Color = ConduitColors.TextPrimary,
    onClick: () -> Unit,
) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
        tooltip = { PlainTooltip { Text(label) } },
        state = rememberTooltipState(),
    ) {
        IconButton(onClick = onClick, enabled = enabled) {
            Icon(icon, contentDescription = label, tint = if (enabled) tint else ConduitColors.TextTertiary)
        }
    }
}

/**
 * Every page Hermes published, [profile]'s and the other bots': open one, or delete it from the host.
 * [dashboard] is the dashboard their home-screen shortcuts open; null reads the one in use.
 */
@Composable
fun PagesScreen(connection: ConduitConnection, profile: String, onBack: (() -> Unit)?, dashboard: String? = null) {
    PagesScreen(remember(connection, profile) { suspend { connection.pageStores(profile) } }, onBack, dashboard = dashboard)
}

@Composable
internal fun PagesScreen(
    stores: suspend () -> List<PageStore>,
    onBack: (() -> Unit)?,
    initialPage: ListedPage? = null,
    dashboard: String? = null,
) {
    val context = LocalContext.current
    val far = LocalFarDashboard.current
    val homeDashboard = dashboard ?: far?.id ?: (context.applicationContext as? ConduitApp)?.dashboardRegistry?.activeId()
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    var pages by remember(stores) { mutableStateOf<List<ListedPage>?>(null) }
    var listFailure by remember(stores) { mutableStateOf<Throwable?>(null) }
    var failure by remember(stores) { mutableStateOf<String?>(null) }
    var attempt by remember(stores) { mutableIntStateOf(0) }
    var query by rememberSaveable(stores) { mutableStateOf("") }
    var open by remember(stores) { mutableStateOf<Pair<ListedPage, OpenPage>?>(null) }
    var busyKey by remember(stores) { mutableStateOf<String?>(null) }
    var versions by remember(stores) { mutableStateOf<Pair<String, List<PageVersion>>?>(null) }
    var deleting by remember(stores) { mutableStateOf<ListedPage?>(null) }
    // A refresh sent before a page was deleted still lists it when it answers.
    val deleted = remember(stores) { mutableSetOf<String>() }

    LaunchedEffect(stores, attempt) {
        failure = null
        listFailure = null
        try {
            pages = stores().listPages(pages.orEmpty()).filterNot { it.key in deleted }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            listFailure = t
            listState.scrollToItem(0)
        }
    }

    /** One call about [row] at a time; a refusal shows above the list. */
    fun run(row: ListedPage, call: suspend (PagesApi) -> Unit) {
        if (busyKey != null) return
        busyKey = row.key
        failure = null
        scope.launch {
            try {
                call(row.store.api)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                failure = pageFailure(t)
                listState.scrollToItem(0) // The banner is above the rows.
            } finally {
                busyKey = null
            }
        }
    }

    LaunchedEffect(initialPage) {
        initialPage?.let { row -> run(row) { open = row to it.open(row.page.id) } }
    }
    if (onBack != null) BackHandler(onBack = onBack)
    SettingsSubpageScaffold(
        title = tr("Live Pages"),
        onBack = onBack,
        actions = {
            PageIconButton(Icons.Rounded.Refresh, tr("Refresh")) { attempt++ }
        },
        listState = listState,
    ) {
        val listed = pages
        val found = listed.orEmpty().filter { it.matches(query) }
        if (!listed.isNullOrEmpty()) {
            item(key = "search") { ExtraSearchBar(query, tr("Search Live Pages")) { query = it } }
            listFailure?.let { error ->
                item(key = "listFailure") {
                    SettingsNoticeBanner(dashboardErrorMessage(error), isError = true, trailing = { TryAgain { attempt++ } })
                }
            }
        }
        failure?.let { message ->
            item(key = "failure") { SettingsNoticeBanner(message = message, isError = true, isPositive = false) }
        }
        when {
            listed.isNullOrEmpty() && listFailure != null -> item(key = "unread") {
                val outdated = listFailure?.let(::isGone) == true
                ConduitEmptyState(
                    icon = Icons.Rounded.ErrorOutline,
                    title = tr(if (outdated) "Update the Conduit plugin" else "Live Pages couldn't load"),
                    description = if (outdated) {
                        tr("Live Pages need a newer Conduit plugin on your Hermes host.")
                    } else {
                        listFailure?.let(::dashboardErrorMessage).orEmpty()
                    },
                    actionLabel = tr("Try Again"),
                    onAction = { attempt++ },
                )
            }
            listed == null -> {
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
            found.isEmpty() -> item(key = "noResults") {
                ConduitEmptyState(Icons.Rounded.SearchOff, tr("No Results"), tr("Nothing here matches."))
            }
            else -> for (row in found) {
                val id = row.page.id
                item(key = row.key) {
                    PageRow(
                        row = row,
                        busy = busyKey == row.key,
                        enabled = busyKey == null,
                        onOpen = { run(row) { open = row to it.open(id) } },
                        onDelete = { deleting = row },
                        versions = versions?.takeIf { it.first == row.key }?.second,
                        onVersions = { run(row) { versions = row.key to it.versions(id) } },
                        onVersion = { number ->
                            versions = null
                            if (number != null) run(row) { open = row to it.open(id, number, editIfCurrent = true) }
                        },
                    )
                }
            }
        }
    }

    open?.let { (row, page) ->
        PageViewer(
            row.store.api,
            row.page.id,
            page,
            onPage = { if (open != null) open = row to it },
            onClose = {
                open = null
                if (initialPage != null) onBack?.invoke()
            },
            home = homeDashboard?.let { PageLink.create(row.page.id, it, row.store.profile) },
        )
    }

    deleting?.let { row ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            shape = RoundedCornerShape(24.dp),
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text(tr("Delete this page?"), style = MaterialTheme.typography.titleMedium) },
            text = {
                Text(
                    row.page.title + "\n\n" + tr("Hermes removes the page, every version of it and what it saved."),
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    deleting = null
                    run(row) {
                        try {
                            it.delete(row.page.id)
                        } catch (e: DashboardHttpException) {
                            if (!isGone(e)) throw e // Gone already, as asked.
                        }
                        deleted += row.key
                        pages = pages?.filterNot { other -> other.key == row.key }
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
    row: ListedPage,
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
    val page = row.page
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
                    // Whose it is, when it changed last, and how many versions it has.
                    text = listOfNotNull(
                        row.store.label,
                        DateUtils.getRelativeTimeSpanString(page.updatedAtMs).toString(),
                        trf("%s versions", page.versionCount),
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = ConduitColors.TextSecondary,
                )
            }
            if (page.versionCount > 1) {
                Box {
                    PageIconButton(Icons.Rounded.History, tr("Version"), enabled, ConduitColors.TextSecondary, onVersions)
                    VersionMenu(versions, page.current, onPick = onVersion)
                }
            }
            if (busy) {
                Box(Modifier.size(48.dp), Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(18.dp), color = ConduitColors.Accent, strokeWidth = 2.dp)
                }
            } else {
                PageIconButton(Icons.Rounded.Delete, tr("Delete"), enabled, ConduitColors.TextSecondary, onDelete)
            }
        }
    }
}

/** A page's [versions] while they show, the one drawn now ([shown]) ticked. */
@Composable
private fun VersionMenu(versions: List<PageVersion>?, current: Int, shown: Int? = null, onPick: (Int?) -> Unit) {
    ConduitDropdownMenu(expanded = versions != null, onDismissRequest = { onPick(null) }) {
        versions.orEmpty().forEach { version ->
            DropdownMenuItem(
                modifier = Modifier.semantics { selected = version.number == shown },
                text = {
                    Column {
                        val name = trf("Version %s", version.number.toString())
                        Text(if (version.number == current) name + " · " + tr("Current") else name)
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
                trailingIcon = if (version.number == shown) {
                    { Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }
                } else {
                    null
                },
                onClick = { onPick(version.number) },
            )
        }
    }
}
