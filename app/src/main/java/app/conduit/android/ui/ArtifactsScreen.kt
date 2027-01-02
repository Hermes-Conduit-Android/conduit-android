package app.conduit.android.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.DateFormat
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CollectionsBookmark
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayCircleOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SearchOff
import androidx.compose.material.icons.rounded.ViewAgenda
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.Web
import androidx.compose.material.icons.rounded.Web
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.conduit.android.data.ArtifactFile
import app.conduit.android.data.ArtifactFilter
import app.conduit.android.data.ArtifactItem
import app.conduit.android.data.ArtifactKind
import app.conduit.android.data.ArtifactLogic
import app.conduit.android.data.ArtifactOpenKind
import app.conduit.android.data.ArtifactPage
import app.conduit.android.data.ArtifactParse
import app.conduit.android.data.ArtifactSource
import app.conduit.android.data.ArtifactsApi
import app.conduit.android.data.CombinedDashboard
import app.conduit.android.data.DashboardMark
import app.conduit.android.data.HtmlPreviewDocument
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.net.SocketState
import app.conduit.android.net.dashboardErrorMessage
import app.conduit.android.proto.WorkspaceEntry
import app.conduit.android.ui.theme.ConduitBackdrop
import app.conduit.android.ui.theme.ConduitCapsuleIconButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitControlCapsule
import app.conduit.android.ui.theme.ConduitEmptyState
import app.conduit.android.ui.theme.ConduitGlassControl
import app.conduit.android.ui.theme.ConduitRadius
import app.conduit.android.ui.theme.ConduitSectionHeader
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.ConduitSpacing
import app.conduit.android.ui.theme.ConduitTopBar
import app.conduit.android.ui.theme.LocalShellBottomChrome
import app.conduit.android.ui.theme.conduitSoftEdgeFade
import coil3.ImageLoader
import coil3.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import java.util.Date

/**
 * Artifacts browser with `ConduitTopBar`, 2-tab glass switcher
 * (`Artifacts` / `Folder`), grounded search pill + Grid/List toggle, icon filter chips,
 * `ConduitSectionHeader` day headers, and `ConduitSettingsCard` rows while preserving
 * `PictureViewer`, `PullToRefreshBox`, auto-pagination, `Copy Link`/`Copy Path`, `Save to Files`,
 * `Share`, and external open.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ArtifactsScreen(
    connection: ConduitConnection,
    profile: String,
    /** The open chat's ids; empty with [chatScoped] says the chat has none yet. */
    sessionIds: List<String>,
    /** The open chat's folder, for the Folder screen's way in; null opens the projects' folders. */
    chatFolder: String?,
    onBack: () -> Unit,
    onOpenFolder: (String?) -> Unit,
    /** Read one chat's artifacts ([sessionIds]); false reads the profile's every chat. */
    chatScoped: Boolean = true,
    /** The connected combined group: the page then lists every dashboard's, with a chip each. */
    group: List<CombinedDashboard> = emptyList(),
    /** Offers the Folder screen, which is this page's own dashboard's. */
    showsFolder: Boolean = true,
    /** False as a tab, where there is no page to go back to. */
    showBackButton: Boolean = true,
    initialArtifact: ArtifactItem? = null,
) {
    var pickedDashboard by rememberSaveable { mutableStateOf<String?>(null) }
    val picked = group.firstOrNull { it.id == pickedDashboard }
    val feeds = remember(connection, profile, group, picked) {
        if (group.isEmpty()) {
            listOf(ArtifactFeed(connection, profile))
        } else {
            (picked?.let(::listOf) ?: group).map { member ->
                val own = if (member.kept == null) profile else member.link.savedCredentials()?.profile ?: "default"
                ArtifactFeed(member.link, own, member.mark)
            }
        }
    }
    val offersFolder = showsFolder && picked?.kept == null
    val controller = remember(feeds, sessionIds, chatScoped) { ArtifactsController(feeds, sessionIds, chatScoped) }
    fun feedOf(item: ArtifactItem) = feeds.firstOrNull { it.mark?.dashboardId == item.dashboardId } ?: feeds.first()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val bottomChrome = LocalShellBottomChrome.current
    val chatIsOpen = chatScoped && sessionIds.isNotEmpty()

    val imageLoaders = remember(feeds, context) {
        feeds.associateWith { it.imageLoader(context) }
    }
    fun imageLoaderOf(item: ArtifactItem) = imageLoaders.getValue(feedOf(item))

    var showsPages by rememberSaveable { mutableStateOf(false) }
    var preferGrid by rememberSaveable { mutableStateOf(true) }
    var viewing by remember { mutableStateOf<Pair<ArtifactFeed, WorkspaceEntry>?>(null) }
    var gallery by remember { mutableStateOf<ArtifactGalleryRequest?>(null) }
    var pageView by remember { mutableStateOf<ArtifactPageView?>(null) }
    var busyId by remember { mutableStateOf<String?>(null) }
    var missing by remember { mutableStateOf<ArtifactItem?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    val save = rememberArtifactSave()

    fun readBytes(item: ArtifactItem, onRead: (ArtifactFile) -> Unit) {
        val path = item.openPath ?: return
        if (busyId != null) return
        busyId = item.id
        scope.launch {
            val bytes = try {
                feedOf(item).bytes(path)
            } catch (t: CancellationException) {
                throw t
            } catch (_: Throwable) {
                null
            } finally {
                busyId = null
            }
            if (bytes == null) missing = item else onRead(ArtifactFile(bytes, item.name))
        }
    }

    fun openPage(item: ArtifactItem) {
        val path = item.openPath ?: return
        if (busyId != null) return
        busyId = item.id
        scope.launch {
            val html = try {
                feedOf(item).dataUrl(path)?.let { HtmlPreviewDocument.decodedDocument(it) }
            } catch (t: CancellationException) {
                throw t
            } catch (_: Throwable) {
                null
            } finally {
                busyId = null
            }
            if (html == null) missing = item else pageView = ArtifactPageView(item.name, html)
        }
    }

    /** One opened from Places goes back there, not to this list. */
    fun closed() {
        if (initialArtifact != null) onBack()
    }

    fun openFile(item: ArtifactItem) {
        readBytes(item) { file ->
            failure = file.launchChooser(context, share = false)
            if (failure == null) closed()
        }
    }

    fun openWeb(url: String) {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
            .onSuccess { closed() }
            .onFailure { failure = tr("Couldn't open the link. Try again.") }
    }

    fun open(item: ArtifactItem) {
        if (item.url != null && item.path == null) {
            openWeb(item.url)
            return
        }
        if (item.path == null) {
            missing = item
            return
        }
        when (ArtifactLogic.openKind(item.kind, item.name)) {
            ArtifactOpenKind.Image -> {
                val pictures = controller.items.filter { other ->
                    other.kind == ArtifactKind.Image && other.openPath != null && other.dashboardId == item.dashboardId
                }
                val listed = pictures.takeIf { rows -> rows.any { it.id == item.id } } ?: listOf(item)
                gallery = ArtifactGalleryRequest(
                    feed = feedOf(item),
                    pictures = listed.map { Picture(it.openPath ?: it.path.orEmpty(), it.name) },
                    index = listed.indexOfFirst { it.id == item.id }.coerceAtLeast(0),
                )
            }
            ArtifactOpenKind.Page -> openPage(item)
            ArtifactOpenKind.Markdown, ArtifactOpenKind.Text -> {
                val path = item.openPath ?: return
                viewing = feedOf(item) to WorkspaceEntry(
                    name = item.name,
                    path = path,
                    isDirectory = false,
                    size = item.size,
                    modified = item.date,
                )
            }
            ArtifactOpenKind.File, ArtifactOpenKind.Link -> openFile(item)
        }
    }

    LaunchedEffect(initialArtifact) {
        initialArtifact?.let { item ->
            val own = feeds.firstOrNull { it.link == connection } ?: return@LaunchedEffect
            open(item.copy(dashboardId = own.mark?.dashboardId))
        }
    }

    fun share(item: ArtifactItem) {
        if (item.path == null) {
            val url = item.url ?: return
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, url)
            }
            runCatching { context.startActivity(Intent.createChooser(send, tr("Share"))) }
                .onFailure { failure = tr("Couldn't open the share sheet. Try again.") }
            return
        }
        readBytes(item) { file ->
            failure = file.launchChooser(context, share = true)
        }
    }

    fun saveToFiles(item: ArtifactItem) {
        readBytes(item, save)
    }

    fun copy(item: ArtifactItem) {
        val text = item.url ?: item.path.orEmpty()
        if (text.isNotEmpty()) {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.setPrimaryClip(ClipData.newPlainText(item.name, text))
        }
    }

    LaunchedEffect(controller, controller.filter, controller.query, controller.showMissing) {
        if (controller.loaded && controller.query != controller.loadedQuery) delay(350)
        controller.reload()
    }
    // A combined dashboard that connects adds its own; one alone is read again by a pull, as before.
    LaunchedEffect(controller) {
        if (group.isNotEmpty()) feeds.map { it.link.reconnected }.merge().collect { controller.reload() }
    }

    if (showsPages) {
        val feed = if (picked == null) ArtifactFeed(connection, profile) else feeds.first()
        PagesScreen(
            feed.link,
            feed.profile,
            onBack = { showsPages = false },
            dashboard = feed.mark?.dashboardId ?: LocalFarDashboard.current?.id,
        )
        return
    }

    ConduitBackdrop {
        Column(modifier = Modifier.fillMaxSize().navigationBarsPadding()) {
            ConduitTopBar(
                title = tr("Artifacts"),
                onBack = onBack.takeIf { showBackButton },
                actions = {
                    ConduitControlCapsule {
                        ConduitCapsuleIconButton(
                            icon = Icons.Rounded.Web,
                            contentDescription = tr("Live Pages"),
                            onClick = {
                                Haptics.tap(view)
                                showsPages = true
                            },
                        )
                        if (offersFolder) {
                            ConduitCapsuleIconButton(
                                icon = Icons.Rounded.FolderOpen,
                                contentDescription = tr("Folder"),
                                onClick = {
                                    Haptics.tap(view)
                                    onOpenFolder(chatFolder)
                                },
                            )
                        }
                    }
                },
            )

            // 2-tab glass switcher chrome (Artifacts / Folder)
            if (offersFolder) {
                WorkspaceModeBar(
                    selectedFolder = false,
                    onSelectArtifacts = {},
                    onSelectFolder = { onOpenFolder(chatFolder) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 4.dp),
                )
            }
            if (group.isNotEmpty()) {
                DashboardChips(
                    marks = group.map { it.mark },
                    selectedId = picked?.id,
                    onPick = { pickedDashboard = it },
                    showsAll = true,
                )
                if (controller.unread.isNotEmpty()) {
                    Text(
                        text = trf("%s couldn't be read.", controller.unread.joinToString()),
                        style = MaterialTheme.typography.bodySmall,
                        color = ConduitColors.TextSecondary,
                        modifier = Modifier.padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 4.dp),
                    )
                }
            }

            // Grounded Search Pill + Grid/List Toggle
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val searchShape = RoundedCornerShape(ConduitRadius.Composer)
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 42.dp)
                        .clip(searchShape)
                        .background(ConduitColors.ComposerSurface, searchShape)
                        .border(1.dp, ConduitColors.ComposerStroke, searchShape)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Search,
                        contentDescription = null,
                        tint = ConduitColors.TextSecondary,
                        modifier = Modifier.size(18.dp),
                    )
                    Box(modifier = Modifier.weight(1f)) {
                        if (controller.query.isEmpty()) {
                            Text(
                                text = tr("Search names and chats"),
                                style = MaterialTheme.typography.bodyMedium,
                                color = ConduitColors.TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        BasicTextField(
                            value = controller.query,
                            onValueChange = { controller.query = it },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodyMedium.copy(color = ConduitColors.TextPrimary),
                            cursorBrush = SolidColor(ConduitColors.Accent),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (controller.query.isNotEmpty()) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = tr("Clear search"),
                            tint = ConduitColors.TextSecondary,
                            modifier = Modifier
                                .size(18.dp)
                                .clickable(role = Role.Button) { controller.query = "" },
                        )
                    }
                }

                ConduitGlassControl(
                    cornerRadius = 18.dp,
                    onClick = {
                        Haptics.tap(view)
                        preferGrid = !preferGrid
                    },
                    modifier = Modifier
                        .size(42.dp)
                        .semantics {
                            contentDescription = if (preferGrid) tr("Switch to list view") else tr("Switch to thumbnail grid")
                        },
                ) {
                    Icon(
                        imageVector = if (preferGrid) Icons.Rounded.ViewAgenda else Icons.Rounded.GridView,
                        contentDescription = null,
                        tint = ConduitColors.TextPrimary,
                        modifier = Modifier.size(19.dp),
                    )
                }
            }

            // Icon filter chips + Show Missing Files toggle
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (option in ArtifactFilter.legacy) {
                    ArtifactPillChip(
                        title = option.title,
                        icon = filterIcon(option),
                        isOn = controller.filter == option,
                        onClick = {
                            Haptics.tap(view)
                            if (controller.filter != option) controller.filter = option
                        },
                    )
                }
                ArtifactPillChip(
                    title = tr("Show Missing Files"),
                    icon = if (controller.showMissing) Icons.Rounded.Visibility else Icons.Rounded.VisibilityOff,
                    isOn = controller.showMissing,
                    onClick = {
                        Haptics.tap(view)
                        controller.showMissing = !controller.showMissing
                    },
                )
            }

            PullToRefreshBox(
                isRefreshing = controller.loading && controller.loaded,
                onRefresh = { scope.launch { controller.reload() } },
                modifier = Modifier.weight(1f).fillMaxWidth(),
            ) {
                when {
                    !controller.loaded -> Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(color = ConduitColors.Accent, strokeWidth = 2.dp)
                    }
                    controller.items.isEmpty() && controller.error != null -> ConduitEmptyState(
                        icon = Icons.Rounded.CollectionsBookmark,
                        title = tr("Artifacts couldn't load"),
                        description = controller.error.orEmpty(),
                        actionLabel = tr("Try Again"),
                        actionIcon = Icons.Rounded.Refresh,
                        onAction = { scope.launch { controller.reload() } },
                    )
                    controller.items.isEmpty() -> {
                        val narrowed = controller.query.isNotBlank() || controller.filter != ArtifactFilter.All
                        val hiddenNote = if (controller.showMissing) {
                            ""
                        } else {
                            " " + tr("Files no longer on your Hermes host are hidden.")
                        }
                        ConduitEmptyState(
                            icon = if (narrowed) Icons.Rounded.SearchOff else Icons.Rounded.CollectionsBookmark,
                            title = if (narrowed) tr("No Results") else tr("No Artifacts Yet"),
                            description = when {
                                narrowed -> tr("Nothing here matches.") + hiddenNote
                                chatScoped && sessionIds.isEmpty() ->
                                    tr("Files, pages and links from this chat show up here once Hermes has saved it.") + hiddenNote
                                else ->
                                    tr("Files Hermes sends or writes, pages it draws, files you attach and links show up here.") +
                                        hiddenNote
                            },
                        )
                    }
                    else -> LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .conduitSoftEdgeFade(top = 8.dp, bottom = 16.dp),
                        contentPadding = PaddingValues(
                            start = ConduitSpacing.ScreenHorizontal,
                            end = ConduitSpacing.ScreenHorizontal,
                            top = 4.dp,
                            bottom = if (bottomChrome > 0.dp) bottomChrome + 24.dp else 24.dp,
                        ),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        for (day in ArtifactParse.days(controller.items)) {
                            item(key = "day-header-${day.day}") {
                                ConduitSectionHeader(
                                    title = ArtifactLogic.dayTitle(day.day),
                                    count = day.items.size,
                                    horizontalPadding = 2.dp,
                                    modifier = Modifier.padding(top = 6.dp),
                                )
                            }
                            if (preferGrid) {
                                val visual = day.items.filter { it.isVisual }
                                if (visual.isNotEmpty()) {
                                    item(key = "day-grid-${day.day}") {
                                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            for (row in visual.chunked(3)) {
                                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                    for (item in row) {
                                                        Box(modifier = Modifier.weight(1f)) {
                                                            ArtifactTile(
                                                                item = item,
                                                                imageLoader = imageLoaderOf(item),
                                                                busy = busyId == item.id,
                                                                onOpen = { open(item) },
                                                                onSave = { saveToFiles(item) },
                                                                onShare = { share(item) },
                                                                onCopy = { copy(item) },
                                                            )
                                                            feedOf(item).mark?.let { DashboardBadge(it, Modifier.padding(6.dp)) }
                                                        }
                                                    }
                                                    repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                                                }
                                            }
                                        }
                                    }
                                }
                                val listItems = day.items.filter { !it.isVisual }
                                listItems.forEach { item ->
                                    item(key = "row-${day.day}-${item.id}") {
                                        Box {
                                            ArtifactCardRow(
                                                item = item,
                                                detail = artifactDetailLine(context, item, chatIsOpen),
                                                imageLoader = imageLoaderOf(item),
                                                busy = busyId == item.id,
                                                onOpen = { open(item) },
                                                onSave = { saveToFiles(item) },
                                                onShare = { share(item) },
                                                onCopy = { copy(item) },
                                            )
                                            feedOf(item).mark?.let { DashboardBadge(it, Modifier.padding(4.dp)) }
                                        }
                                    }
                                }
                            } else {
                                day.items.forEach { item ->
                                    item(key = "list-${day.day}-${item.id}") {
                                        Box {
                                            ArtifactCardRow(
                                                item = item,
                                                detail = artifactDetailLine(context, item, chatIsOpen),
                                                imageLoader = imageLoaderOf(item),
                                                busy = busyId == item.id,
                                                onOpen = { open(item) },
                                                onSave = { saveToFiles(item) },
                                                onShare = { share(item) },
                                                onCopy = { copy(item) },
                                            )
                                            feedOf(item).mark?.let { DashboardBadge(it, Modifier.padding(4.dp)) }
                                        }
                                    }
                                }
                            }
                        }
                        controller.nextBefore?.let { before ->
                            item(key = "more") {
                                ArtifactsLoadMore(
                                    before = before,
                                    loading = controller.loadingMore,
                                    error = controller.loadMoreError,
                                    onLoad = { scope.launch { controller.loadMore() } },
                                    onRetry = { scope.launch { controller.retry() } },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    val far = LocalFarDashboard.current
    viewing?.let { (feed, entry) ->
        WorkspaceFileViewer(
            api = remember(feed) { feed.link.workspaceApi() },
            profile = feed.profile,
            entry = entry,
            onClose = { viewing = null; closed() },
            // The saved texts are the dashboard on screen's.
            cache = (context.applicationContext as? app.conduit.android.ConduitApp)?.workspaceTextCache
                .takeIf { far == null && feed.link === (context.applicationContext as? app.conduit.android.ConduitApp)?.conduitConnection },
        )
    }

    gallery?.let { request ->
        PictureViewer(
            pictures = request.pictures,
            startIndex = request.index,
            imageLoader = imageLoaders[request.feed] ?: imageLoaders.values.first(),
            onBytes = { url -> request.feed.bytes(url) },
            onClose = { gallery = null; closed() },
        )
    }

    pageView?.let { page ->
        ArtifactPageViewer(name = page.name, html = page.html, onClose = { pageView = null; closed() })
    }

    missing?.let { item ->
        AlertDialog(
            onDismissRequest = { missing = null; closed() },
            shape = RoundedCornerShape(24.dp),
            containerColor = MaterialTheme.colorScheme.surface,
            confirmButton = { AlertTextButton(tr("OK")) { missing = null; closed() } },
            title = { Text(tr("This file is no longer on your Hermes host."), style = MaterialTheme.typography.titleMedium) },
            text = { Text(item.path.orEmpty(), style = MaterialTheme.typography.bodySmall) },
        )
    }

    failure?.let { message ->
        AlertDialog(
            onDismissRequest = { failure = null; closed() },
            shape = RoundedCornerShape(24.dp),
            containerColor = MaterialTheme.colorScheme.surface,
            confirmButton = { AlertTextButton(tr("OK")) { failure = null; closed() } },
            text = { Text(message, style = MaterialTheme.typography.bodySmall) },
        )
    }
}

@Composable
internal fun PageFileDialog(file: ArtifactFile?, dismiss: () -> Unit) {
    val context = LocalContext.current
    val save = rememberArtifactSave()
    if (file == null) return
    fun launch(share: Boolean) {
        file.launchChooser(context, share)?.let { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
        dismiss()
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(file.name, style = MaterialTheme.typography.titleMedium) },
        text = {
            Column {
                AlertTextButton(tr("Open")) { launch(false) }
                AlertTextButton(tr("Save to Files")) { save(file); dismiss() }
                AlertTextButton(tr("Share")) { launch(true) }
            }
        },
        confirmButton = { AlertTextButton(tr("Cancel"), dismiss) },
    )
}

@Composable
private fun AlertTextButton(title: String, onClick: () -> Unit) {
    TextButton(onClick = onClick) {
        Text(title, color = ConduitColors.Accent, fontWeight = FontWeight.SemiBold)
    }
}

private data class ArtifactGalleryRequest(val feed: ArtifactFeed, val pictures: List<Picture>, val index: Int)

private data class ArtifactPageView(val name: String, val html: String)

@Composable
private fun rememberArtifactSave(): (ArtifactFile) -> Unit {
    val context = LocalContext.current
    var pendingSave by remember { mutableStateOf<ArtifactFile?>(null) }

    val savePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("*/*"),
    ) { uri ->
        val request = pendingSave
        pendingSave = null
        if (uri != null) {
            // The request is gone when Android rebuilt the screen behind the picker, for example on a turn of the phone.
            val saved = request != null && runCatching {
                checkNotNull(context.contentResolver.openOutputStream(uri)).use { it.write(request.bytes) }
            }.isSuccess
            if (!saved) Toast.makeText(context, tr("Couldn't save the file. Try again."), Toast.LENGTH_LONG).show()
        }
    }

    return { file ->
        pendingSave = file
        savePicker.launch(file.name)
    }
}

private fun ArtifactFile.launchChooser(context: Context, share: Boolean): String? {
    val problem = tr("Couldn't open the share sheet. Try again.")
    val uri = PictureSharing.stage(context, bytes, name)
        ?: return if (share) problem else tr("Couldn't save the file. Try again.")
    val mime = ArtifactLogic.mimeType(name)
    val intent = if (share) {
        Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri)
    } else {
        Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
    }
    intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    return try {
        context.startActivity(Intent.createChooser(intent, if (share) tr("Share") else tr("Open")))
        null
    } catch (_: Exception) {
        problem
    }
}

/** One dashboard's artifacts for one profile; [mark] is set where the page lists several dashboards. */
internal data class ArtifactFeed(val link: ConduitConnection, val profile: String, val mark: DashboardMark? = null) {
    val api: ArtifactsApi? = link.artifactsApi()

    /** A combined dashboard known to be offline isn't waited for. */
    val answers: Boolean get() = mark == null || link.state.value == SocketState.Open

    fun imageLoader(context: Context) = ImageLoader.Builder(context)
        .components { add(GatewayPictureFetcherFactory { path -> bytes(path) }) }
        .build()

    suspend fun dataUrl(path: String): String? = api?.dataUrl(path, profile)

    suspend fun bytes(path: String): ByteArray? = api?.bytes(path, profile)
}

/** The page's lists: every dashboard is read, paged and given up on by itself, so none waits for another. */
internal class ArtifactsController(
    private val feeds: List<ArtifactFeed>,
    private val sessionIds: List<String>,
    private val chatScoped: Boolean,
) {
    /** What each dashboard has answered. */
    private var pages by mutableStateOf<Map<ArtifactFeed, ArtifactPage>>(emptyMap())

    /** Why a dashboard's last read failed. It is left out of paging until the list is read again, or [retry]. */
    private var failures by mutableStateOf<Map<ArtifactFeed, String>>(emptyMap())

    /** The dashboards asked and not heard from yet. */
    private var asked by mutableStateOf<Set<ArtifactFeed>>(emptySet())

    val items: List<ArtifactItem> by derivedStateOf {
        ArtifactParse.combine(
            feeds.mapNotNull { feed ->
                // One that can't be read has no older page to wait for.
                pages[feed]?.let { if (feed in failures && pages.size > 1) it.copy(nextBefore = null) else it }
            },
        )
    }

    /** Where the next page starts, over every dashboard with more; null once all are read to their start. */
    val nextBefore: Int? by derivedStateOf {
        pages.values.mapNotNull { it.nextBefore }.takeIf { it.isNotEmpty() }?.sum()
    }

    /** The dashboards whose next page can be asked for now. */
    private val open: List<ArtifactFeed> by derivedStateOf {
        pages.filter { (feed, page) -> page.nextBefore != null && feed !in asked && feed !in failures }.keys.toList()
    }
    var loaded by mutableStateOf(false)
        private set
    var loading by mutableStateOf(false)
        private set

    /** Waiting for the next page, with no other dashboard to go on with. */
    val loadingMore: Boolean by derivedStateOf { asked.isNotEmpty() && open.isEmpty() }

    /** Why nothing is listed: no dashboard answered. */
    var error by mutableStateOf<String?>(null)
        private set

    /** The combined dashboards that didn't answer while another did. */
    val unread: List<String> by derivedStateOf {
        if (error != null) emptyList() else feeds.filter { it in failures }.mapNotNull { it.mark?.name }
    }

    /** Why the list goes no further, once no dashboard can. */
    val loadMoreError: String? by derivedStateOf {
        if (open.isNotEmpty() || asked.isNotEmpty()) null
        else failures.entries.firstOrNull { (feed, _) -> pages[feed]?.nextBefore != null }?.value
    }

    var filter by mutableStateOf(ArtifactFilter.All)
    var query by mutableStateOf("")
    var showMissing by mutableStateOf(false)

    val loadedQuery: String get() = loadedKey?.query.orEmpty()

    private data class ListKey(val filter: ArtifactFilter, val query: String, val showMissing: Boolean)

    private var loadedKey by mutableStateOf<ListKey?>(null)
    private var generation = 0

    suspend fun reload() {
        error = null
        if (chatScoped && sessionIds.isEmpty()) {
            pages = emptyMap()
            loaded = true
            loading = false
            return
        }
        generation += 1
        val ticket = generation
        val key = ListKey(filter, query.trim(), showMissing)
        // A list read for other filters goes with the first answer, or when none comes.
        var stale = loadedKey != key
        loading = true
        failures = emptyMap()
        asked = feeds.toSet()
        try {
            coroutineScope {
                for (feed in feeds) launch {
                    read(feed, key, before = null, ticket)?.let { page ->
                        pages = (if (stale) emptyMap() else pages) + (feed to page)
                        stale = false
                        loadedKey = key
                        loaded = true
                    }
                }
            }
            if (ticket != generation) return
            if (stale) {
                pages = emptyMap()
                error = failures.values.firstOrNull()
            }
            loaded = true
        } finally {
            if (ticket == generation) loading = false
        }
    }

    /** Asks every dashboard that can go on for its next page. */
    suspend fun loadMore() {
        val key = loadedKey ?: return
        val ticket = generation
        val next = open
        asked = asked + next
        coroutineScope {
            for (feed in next) launch {
                val shown = pages[feed] ?: return@launch
                read(feed, key, shown.nextBefore, ticket)?.let { page ->
                    pages = pages + (feed to ArtifactPage(ArtifactParse.merge(shown.items, page.items), page.nextBefore))
                }
            }
        }
    }

    suspend fun retry() {
        failures = emptyMap()
        loadMore()
    }

    /** One page of [feed]; null when it can't be read, or when the list has been read again since [ticket]. */
    private suspend fun read(feed: ArtifactFeed, key: ListKey, before: Int?, ticket: Int): ArtifactPage? = try {
        val api = feed.api?.takeIf { feed.answers } ?: throw IllegalStateException(
            tr("Conduit isn't connected to Hermes right now. It reconnects on its own, so try again in a moment."),
        )
        val page = api.page(
            feed.profile, sessionIds, key.filter, key.query, key.showMissing, before,
            callTimeoutMs = ANSWER_LIMIT_MS.takeIf { feeds.size > 1 },
        )
        page.copy(items = page.items.map { it.copy(dashboardId = feed.mark?.dashboardId) }).takeIf { ticket == generation }
    } catch (t: CancellationException) {
        throw t
    } catch (t: Throwable) {
        if (ticket == generation) failures = failures + (feed to dashboardErrorMessage(t))
        null
    } finally {
        if (ticket == generation) asked = asked - feed
    }

    private companion object {
        /** A combined dashboard that takes the request and never answers is given up on, and named as unread. */
        const val ANSWER_LIMIT_MS = 30_000L
    }
}

private fun filterIcon(filter: ArtifactFilter): ImageVector = when (filter) {
    ArtifactFilter.All -> Icons.Rounded.Apps
    ArtifactFilter.Images -> Icons.Rounded.Image
    ArtifactFilter.Videos -> Icons.Rounded.PlayCircleOutline
    ArtifactFilter.Audios -> Icons.Rounded.GraphicEq
    ArtifactFilter.Pages -> Icons.Rounded.Web
    ArtifactFilter.Files -> Icons.Rounded.Description
    ArtifactFilter.Links -> Icons.Rounded.Link
}

internal fun artifactKindIcon(kind: ArtifactKind): ImageVector = when (kind) {
    ArtifactKind.Image -> Icons.Rounded.Image
    ArtifactKind.Video -> Icons.Rounded.PlayCircleOutline
    ArtifactKind.Audio -> Icons.Rounded.GraphicEq
    ArtifactKind.Page -> Icons.Rounded.Web
    ArtifactKind.Document, ArtifactKind.File -> Icons.Rounded.Description
    ArtifactKind.Link -> Icons.Rounded.Link
}

private fun artifactKindTint(kind: ArtifactKind): Color = when (kind) {
    ArtifactKind.Page -> ConduitColors.Accent
    ArtifactKind.Document, ArtifactKind.File -> ConduitColors.Error
    ArtifactKind.Audio -> ConduitColors.Aura
    ArtifactKind.Image, ArtifactKind.Video -> ConduitColors.Voice
    ArtifactKind.Link -> ConduitColors.TextSecondary
}

private fun artifactDetailLine(context: Context, item: ArtifactItem, chatIsOpen: Boolean): String {
    val parts = ArrayList<String>()
    parts += item.kind.title
    if (item.source == ArtifactSource.Attached) parts += tr("You sent")
    if (!item.exists) {
        parts += tr("No longer on the host")
    } else if (item.kind != ArtifactKind.Link) {
        item.size?.let { parts += Formatter.formatShortFileSize(context, it) }
    }
    if (item.kind == ArtifactKind.Link) item.host?.let { parts += it }
    if (chatIsOpen) {
        parts += DateFormat.getTimeFormat(context).format(Date((item.date * 1000).toLong()))
    } else {
        item.sessionTitle.takeIf { it.isNotBlank() }?.let { parts += it }
    }
    return parts.joinToString(" · ")
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ArtifactCardRow(
    item: ArtifactItem,
    detail: String,
    imageLoader: ImageLoader,
    busy: Boolean,
    onOpen: () -> Unit,
    onSave: () -> Unit,
    onShare: () -> Unit,
    onCopy: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val tint = artifactKindTint(item.kind)
    val thumbShape = RoundedCornerShape(11.dp)
    val model = item.openPath ?: item.url

    Box {
        ConduitSettingsCard(
            modifier = Modifier.fillMaxWidth(),
            cornerRadius = ConduitRadius.GlassSurface,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 64.dp)
                    .combinedClickable(onClick = onOpen, onLongClick = { menuOpen = true })
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (item.kind == ArtifactKind.Image && model != null) {
                    AsyncImage(
                        model = model,
                        contentDescription = null,
                        imageLoader = imageLoader,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(44.dp)
                            .clip(thumbShape)
                            .background(ConduitColors.CardFill, thumbShape),
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(thumbShape)
                            .background(tint.copy(alpha = 0.14f), thumbShape)
                            .border(0.5.dp, tint.copy(alpha = 0.25f), thumbShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = artifactKindIcon(item.kind),
                            contentDescription = null,
                            tint = tint,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = item.name,
                        color = ConduitColors.TextPrimary,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = detail,
                        color = ConduitColors.TextSecondary,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (busy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        color = ConduitColors.Accent,
                        strokeWidth = 2.dp,
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .clickable(role = Role.Button) { menuOpen = true },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.MoreVert,
                            contentDescription = tr("More"),
                            tint = ConduitColors.TextSecondary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
        ArtifactMenu(
            item = item,
            expanded = menuOpen,
            onDismiss = { menuOpen = false },
            onOpen = onOpen,
            onSave = onSave,
            onShare = onShare,
            onCopy = onCopy,
        )
    }
}

@Composable
private fun ArtifactPillChip(
    title: String,
    icon: ImageVector,
    isOn: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .heightIn(min = 36.dp)
            .clip(CircleShape)
            .background(
                if (isOn) ConduitColors.Accent.copy(alpha = 0.16f) else ConduitColors.CardFill,
                CircleShape,
            )
            .border(
                width = if (isOn) 1.dp else 0.5.dp,
                color = if (isOn) ConduitColors.Accent.copy(alpha = 0.50f) else ConduitColors.CardStroke,
                shape = CircleShape,
            )
            .clickable(role = Role.Tab, onClick = onClick)
            .semantics { selected = isOn }
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (isOn) ConduitColors.Accent else ConduitColors.TextSecondary,
            modifier = Modifier.size(15.dp),
        )
        Text(
            text = title,
            color = if (isOn) ConduitColors.Accent else ConduitColors.TextPrimary,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (isOn) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
        )
    }
}

@Composable
private fun ArtifactsLoadMore(
    before: Int,
    loading: Boolean,
    error: String?,
    onLoad: () -> Unit,
    onRetry: () -> Unit,
) {
    Box(
        modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp),
        contentAlignment = Alignment.Center,
    ) {
        when {
            error != null -> TextButton(onClick = onRetry) {
                Text(
                    text = tr("Try Again"),
                    color = ConduitColors.Accent,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            loading -> CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                color = ConduitColors.Accent,
                strokeWidth = 2.dp,
            )
            else -> LaunchedEffect(before) { onLoad() }
        }
    }
}
