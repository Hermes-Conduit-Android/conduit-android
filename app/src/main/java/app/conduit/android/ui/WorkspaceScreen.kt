package app.conduit.android.ui

import android.content.Context
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.CollectionsBookmark
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOff
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Web
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.conduit.android.data.NotifierPluginCapabilities
import app.conduit.android.data.PickedFile
import app.conduit.android.data.WorkspaceApi
import app.conduit.android.data.WorkspaceFileKind
import app.conduit.android.data.WorkspacePaths
import app.conduit.android.data.WorkspaceRootOption
import app.conduit.android.data.WorkspaceSearchResult
import app.conduit.android.data.WorkspaceTextCache
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.data.workspaceChangeMessage
import app.conduit.android.net.DashboardHttpException
import app.conduit.android.net.dashboardErrorMessage
import app.conduit.android.proto.WorkspaceEntry
import app.conduit.android.ui.theme.ConduitBackdrop
import app.conduit.android.ui.theme.ConduitCapsuleIconButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitControlCapsule
import app.conduit.android.ui.theme.ConduitDropdownMenu
import app.conduit.android.ui.theme.ConduitEmptyState
import app.conduit.android.ui.theme.ConduitGlassControl
import app.conduit.android.ui.theme.ConduitHairlineDivider
import app.conduit.android.ui.theme.ConduitRadius
import app.conduit.android.ui.theme.ConduitSectionHeader
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.ConduitSpacing
import app.conduit.android.ui.theme.ConduitTopBar
import app.conduit.android.ui.theme.conduitSoftEdgeFade
import coil3.ImageLoader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.io.File

/**
 * Workspace Folder Explorer using `ConduitTopBar`, 2-tab glass switcher
 * chrome (`Artifacts` / `Folder`), horizontal root selector pills, monospace
 * `WorkspaceBreadcrumbBar`, and type-colored `Icons.Rounded.*` file icons while preserving
 * `WorkspaceFileViewer` and `PictureViewer`.
 */
@Composable
fun WorkspaceScreen(
    connection: ConduitConnection,
    profile: String,
    initialPath: String?,
    onBack: () -> Unit,
    onOpenArtifacts: (() -> Unit)? = null,
    /** The saved texts are those of the dashboard on screen: another one's folder keeps none. */
    cache: WorkspaceTextCache? = (LocalContext.current.applicationContext as? app.conduit.android.ConduitApp)?.workspaceTextCache
        .takeIf { LocalFarDashboard.current == null },
) {
    // The connection object outlives a dashboard switch, so the dashboard is a key of its own.
    // Reading it decrypts the sign-in, so only a socket change, which every switch brings, reads it again.
    val socketState by connection.state.collectAsStateWithLifecycle()
    val dashboard = remember(connection, socketState) { connection.savedCredentials()?.baseUrl }
    val api = remember(connection, dashboard) { connection.workspaceApi() }
    val controller = remember(api, profile) { WorkspaceController(connection, api, profile) }
    val edits: WorkspaceEditsViewModel = viewModel(
        key = "workspace-edits|$dashboard|$profile",
        factory = viewModelFactory {
            initializer { WorkspaceEditsViewModel(cache) { connection.savedCredentials()?.baseUrl } }
        },
    )
    val plugin by connection.pluginCapabilities.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val view = LocalView.current

    // Another dashboard or profile starts without a search.
    var query by rememberSaveable(dashboard, profile) { mutableStateOf("") }
    /** The search to go back to, while the tree shows a folder it found. */
    var leftQuery by rememberSaveable(dashboard, profile) { mutableStateOf<String?>(null) }
    var leftAt by rememberSaveable { mutableStateOf(0 to 0) }
    /** The root picked by hand: a rotation makes the controller anew, and the search is for this one. */
    var pickedRoot by rememberSaveable(dashboard, profile) { mutableStateOf<String?>(null) }
    val words = query.trim()
    val showsSearch = controller.canChange && words.isNotEmpty()
    val found = controller.found?.takeIf { it.root == controller.root && it.words == words }
    val searching = showsSearch && found?.round != controller.round

    LaunchedEffect(controller, initialPath) { controller.start(initialPath) { pickedRoot } }
    // A new word, folder or round ends the search before it.
    LaunchedEffect(controller, controller.root, controller.round, words, showsSearch) {
        if (!searching) return@LaunchedEffect
        delay(SEARCH_PAUSE_MS)
        controller.search(words)
    }
    LaunchedEffect(controller, edits.change) {
        val change = edits.change ?: return@LaunchedEffect
        edits.changeSeen()
        if (!change.found) if (change.succeeded) Haptics.success(view) else Haptics.error(view)
        if (change.root == controller.root) scope.launch { controller.refresh() }
    }

    var gallery by remember { mutableStateOf<GalleryRequest?>(null) }
    var showsRecent by remember { mutableStateOf(false) }
    var focusedFolder by remember { mutableStateOf<String?>(null) }
    /** The folder a search found, until its row has scrolled into view. */
    var revealed by remember { mutableStateOf<String?>(null) }
    var revealing by remember { mutableStateOf<Job?>(null) }
    val list = rememberLazyListState()
    val offersUpdate = !controller.canChange && !plugin.mayServe(NotifierPluginCapabilities.CAPABILITY_WORKSPACE_FILES)
    // What loads above the first row would else be out of sight: a list stays at the row it showed.
    DisposableEffect(controller.canChange, offersUpdate, controller.recent.isEmpty()) {
        if (list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset == 0) list.requestScrollToItem(0)
        onDispose {}
    }
    val target = remember(controller, controller.root, controller.realRoot, controller.canChange) {
        controller.root?.takeIf { controller.canChange }?.let { root ->
            api?.let { WorkspaceTarget(it, dashboard, profile, root, controller.realRoot ?: root) }
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val resolver = context.applicationContext.contentResolver
        edits.upload(uris.map { uri -> { signal -> PickedFile.of(resolver, uri, signal) } }, File(context.cacheDir, "workspace-uploads"))
    }

    val canPaste = plugin.reports(NotifierPluginCapabilities.CAPABILITY_WORKSPACE_COPY)

    /** Paste for [folder], when something copied can go there. */
    fun paste(folder: String): WorkspaceRowAction? {
        val into = target?.takeIf { canPaste } ?: return null
        val copied = edits.pasteable(into, folder) ?: return null
        return WorkspaceRowAction(trf("Paste %s", copied.name), enabled = !edits.busy) { edits.duplicate(into, copied, folder) }
    }

    /** What [entry]'s menu offers, in iOS' order. */
    fun actions(entry: WorkspaceEntry): List<WorkspaceRowAction> {
        val changes = target?.takeIf { it.canChange(entry) } ?: return emptyList()
        val carries = changes.canCarry(entry)
        return buildList {
            if (carries && canPaste) add(WorkspaceRowAction(tr("Copy")) { edits.copy(entry, changes) })
            if (entry.isDirectory) paste(entry.path)?.let(::add)
            add(WorkspaceRowAction(tr("Rename"), enabled = !edits.busy) { edits.ask(WorkspaceDialog.Rename(changes, entry)) })
            if (carries) {
                add(WorkspaceRowAction(tr("Move"), enabled = !edits.busy) { edits.ask(WorkspaceDialog.Move(changes, entry)) })
                add(WorkspaceRowAction(tr("Duplicate"), enabled = !edits.busy) { edits.duplicate(changes, entry) })
            }
            add(WorkspaceRowAction(tr("Delete"), enabled = !edits.busy, destructive = true) { edits.ask(WorkspaceDialog.Delete(changes, entry)) })
        }
    }

    val images = remember(controller.entries) {
        controller.entries.values.flatten()
            .filter { !it.isDirectory && WorkspaceFileKind.forName(it.name) == WorkspaceFileKind.Picture }
            .distinctBy { it.path }
    }
    val imageLoader = remember(api, profile, context) {
        ImageLoader.Builder(context)
            .components {
                add(GatewayPictureFetcherFactory { path -> api?.imageBytes(path, profile) })
            }
            .build()
    }

    /** Leaves the search for the tree, with [folder] open in it. A second tap takes over from the first. */
    fun reveal(folder: String) {
        val root = controller.root
        revealing?.cancel()
        revealing = scope.launch {
            val shown = controller.reveal(folder)
            when {
                // Another folder or search came first.
                controller.root != root || query.trim() != words -> Unit
                shown -> {
                    leftQuery = query
                    leftAt = list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset
                    query = ""
                    // Its row is only there to scroll to once the tree's card is on screen.
                    list.requestScrollToItem(PAST_TREE)
                    focusedFolder = folder
                    revealed = folder
                }
                else -> edits.say(tr("This folder couldn't load"), controller.error ?: tr(CUT_FOLDERS))
            }
        }
    }

    fun open(entry: WorkspaceEntry, line: Int? = null) {
        if (entry.isDirectory && showsSearch) return reveal(entry.path)
        if (entry.isDirectory) {
            focusedFolder = entry.path
            scope.launch { controller.toggle(entry) }
            return
        }
        // A line found in an SVG shows its source.
        if (line == null && WorkspaceFileKind.forName(entry.name) == WorkspaceFileKind.Picture) {
            val listed = if (images.any { it.path == entry.path }) images else listOf(entry)
            gallery = GalleryRequest(
                pictures = listed.map { Picture(it.path, it.name) },
                index = listed.indexOfFirst { it.path == entry.path }.coerceAtLeast(0),
            )
        } else {
            edits.view(entry, target?.takeIf { it.canChange(entry) }, fromSearch = showsSearch, line = line)
        }
    }

    val root = controller.roots.firstOrNull { controller.samePath(it.path, controller.root) }
    val rows = controller.rows()
    // A search is for the whole root.
    val breadcrumbPath = focusedFolder?.takeIf { !showsSearch && it in controller.expanded } ?: controller.realRoot

    // Back goes from a folder found to its search, then out of the search, then out of the screen.
    val leavesSearch = controller.canChange && (leftQuery != null || query.isNotEmpty())
    val back = {
        if (leavesSearch) {
            revealing?.cancel()
            query = leftQuery.orEmpty()
            if (leftQuery != null) list.requestScrollToItem(leftAt.first, leftAt.second)
            leftQuery = null
        } else {
            onBack()
        }
    }
    BackHandler(enabled = leavesSearch, onBack = back)

    ConduitBackdrop {
        Column(modifier = Modifier.fillMaxSize().navigationBarsPadding()) {
            ConduitTopBar(
                title = tr("Workspace"),
                subtitle = root?.title ?: root?.path,
                onBack = back,
                actions = {
                    ConduitControlCapsule {
                        if (target != null && breadcrumbPath != null &&
                            WorkspacePaths.isExact(target.root) && WorkspacePaths.isExact(breadcrumbPath)
                        ) {
                            WorkspaceAddButton(
                                enabled = !edits.busy,
                                paste = paste(breadcrumbPath),
                                onUpload = {
                                    edits.pickFor(target, breadcrumbPath)
                                    picker.launch(arrayOf("*/*"))
                                },
                                onCreate = { edits.ask(WorkspaceDialog.Create(target, breadcrumbPath, isDirectory = it)) },
                            )
                        }
                        ConduitCapsuleIconButton(
                            icon = Icons.Rounded.Refresh,
                            contentDescription = tr("Refresh"),
                            onClick = {
                                Haptics.tap(view)
                                scope.launch { controller.refresh() }
                            },
                        )
                    }
                },
            )

            // 2-tab glass switcher chrome (Artifacts <-> Folder)
            WorkspaceModeBar(
                selectedFolder = true,
                onSelectArtifacts = onOpenArtifacts ?: onBack,
                onSelectFolder = {},
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 4.dp),
            )

            // Horizontal root selector pills
            if (controller.roots.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    controller.roots.forEach { option ->
                        val isSelected = controller.samePath(option.path, controller.root)
                        val shape = CircleShape
                        Row(
                            modifier = Modifier
                                .clip(shape)
                                .background(
                                    if (isSelected) ConduitColors.Accent.copy(alpha = 0.16f) else ConduitColors.CardFill,
                                    shape,
                                )
                                .border(
                                    width = if (isSelected) 1.dp else 0.5.dp,
                                    color = if (isSelected) ConduitColors.Accent.copy(alpha = 0.50f) else ConduitColors.CardStroke,
                                    shape = shape,
                                )
                                .clickable(role = Role.Tab) {
                                    Haptics.tap(view)
                                    focusedFolder = null
                                    pickedRoot = option.path
                                    leftQuery = null
                                    revealing?.cancel()
                                    scope.launch { controller.open(option.path) }
                                }
                                .semantics { selected = isSelected }
                                .padding(horizontal = 12.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = if (option.isChat) Icons.Rounded.ChatBubbleOutline else Icons.Rounded.FolderOpen,
                                contentDescription = null,
                                tint = if (isSelected) ConduitColors.Accent else ConduitColors.TextSecondary,
                                modifier = Modifier.size(15.dp),
                            )
                            Text(
                                text = option.title,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                                color = if (isSelected) ConduitColors.Accent else ConduitColors.TextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            // Monospace interactive breadcrumb bar
            val activeRootPath = controller.realRoot
            if (!activeRootPath.isNullOrBlank() && !breadcrumbPath.isNullOrBlank()) {
                WorkspaceBreadcrumbBar(
                    rootPath = activeRootPath,
                    currentPath = breadcrumbPath,
                    onTapSegment = { target ->
                        focusedFolder = target
                        controller.collapseBelow(target)
                    },
                    modifier = Modifier.padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 2.dp),
                )
            }

            when {
                controller.root == null && controller.starting -> Box(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(22.dp),
                        color = ConduitColors.Accent,
                        strokeWidth = 2.dp,
                    )
                }
                controller.root == null -> ConduitEmptyState(
                    icon = Icons.Rounded.FolderOpen,
                    title = tr("No Folder Yet"),
                    description = controller.error ?: tr("Your projects' folders show here."),
                    actionLabel = controller.error?.let { tr("Try Again") },
                    actionIcon = Icons.Rounded.Refresh,
                    onAction = controller.error?.let {
                        { scope.launch { controller.start(initialPath) { pickedRoot } } }
                    },
                )
                controller.error != null && controller.root?.let { controller.entries[it] } == null -> ConduitEmptyState(
                    icon = Icons.Rounded.FolderOff,
                    title = tr("This folder couldn't load"),
                    description = controller.error.orEmpty(),
                    actionLabel = tr("Try Again"),
                    actionIcon = Icons.Rounded.Refresh,
                    onAction = { scope.launch { controller.refresh() } },
                )
                else -> LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .conduitSoftEdgeFade(top = 8.dp, bottom = 16.dp),
                    state = list,
                    contentPadding = PaddingValues(
                        start = ConduitSpacing.ScreenHorizontal,
                        end = ConduitSpacing.ScreenHorizontal,
                        top = 6.dp,
                        bottom = 24.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (controller.canChange) {
                        item(key = "search") {
                            ExtraSearchBar(query, tr("Search names and inside files")) {
                                revealing?.cancel()
                                query = it
                                leftQuery = null
                            }
                        }
                    } else if (offersUpdate) {
                        item(key = "update") {
                            WorkspaceNote(tr("Update the Conduit plugin on your Hermes host to search this folder and make, move or delete files here. Settings › Conduit plugin can update it."))
                        }
                    }
                    if (showsSearch) {
                        workspaceResults(
                            found = found,
                            searching = searching,
                            location = controller::relativeLocation,
                            names = { WorkspaceEntryCard(it, controller, ::actions) { entry -> open(entry) } },
                            onOpen = ::open,
                            onRetry = controller::searchAgain,
                        )
                        return@LazyColumn
                    }
                    if (controller.recent.isNotEmpty()) {
                        val recentItems = controller.recent.take(12)
                        item(key = "recent-header") {
                            ConduitSectionHeader(
                                title = tr("Recently Changed"),
                                count = recentItems.size,
                                collapsed = !showsRecent,
                                onToggleCollapse = { showsRecent = !showsRecent },
                                horizontalPadding = 2.dp,
                            )
                        }
                        if (showsRecent) {
                            item(key = "recent-card") {
                                WorkspaceEntryCard(recentItems, controller, ::actions) { open(it) }
                            }
                        }
                    }

                    item(key = "files-header") {
                        ConduitSectionHeader(
                            title = tr("Files"),
                            count = rows.size,
                            horizontalPadding = 2.dp,
                        )
                    }

                    if (rows.isEmpty()) {
                        item(key = "empty") {
                            if (controller.loading.isNotEmpty()) {
                                Box(
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(22.dp),
                                        color = ConduitColors.Accent,
                                        strokeWidth = 2.dp,
                                    )
                                }
                            } else {
                                ConduitEmptyState(
                                    icon = Icons.Rounded.FolderOpen,
                                    title = tr("Empty Folder"),
                                    description = tr("Nothing in this folder yet."),
                                )
                            }
                        }
                    } else {
                        item(key = "files-card") {
                            ConduitSettingsCard(
                                modifier = Modifier.fillMaxWidth(),
                                cornerRadius = ConduitRadius.SettingsCard,
                            ) {
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    rows.forEachIndexed { idx, (entry, depth) ->
                                        if (idx > 0) ConduitHairlineDivider(insetStart = 44.dp, insetEnd = 14.dp)
                                        key(entry.path) {
                                            WorkspaceTreeRow(
                                                entry = entry,
                                                depth = depth,
                                                expanded = controller.expanded.contains(entry.path),
                                                loading = controller.loading.contains(entry.path),
                                                detail = controller.detail(entry, context),
                                                actions = actions(entry),
                                                onClick = { open(entry) },
                                                onShown = { revealed = null }.takeIf { revealed == entry.path },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (controller.isCut) item(key = "cut") { WorkspaceNote(tr(CUT_FOLDERS)) }
                }
            }
        }
    }

    val editor = edits.editor
    val viewing = edits.viewing
    if (editor != null) {
        WorkspaceEditorScreen(editor, edits)
    } else if (viewing != null) {
        // Drawn anew after the editor, so it reads what the host has now.
        WorkspaceFileViewer(
            api = api,
            profile = profile,
            entry = viewing.entry,
            onClose = edits::closeViewer,
            cache = cache,
            onEdit = if (viewing.target != null) edits::edit else null,
            preparingEdit = edits.preparing,
            fromSearch = viewing.fromSearch,
            line = viewing.line,
            pythonLines = viewing.pythonLines,
        )
    }
    WorkspaceEditDialogs(edits)

    gallery?.let { request ->
        PictureViewer(
            pictures = request.pictures,
            startIndex = request.index,
            imageLoader = imageLoader,
            onBytes = { url -> api?.imageBytes(url, profile) },
            onClose = { gallery = null },
        )
    }
}

/** More items than the tree's list has, so it ends on its card. */
private const val PAST_TREE = 9

/** iOS lets typing settle for as long. */
private const val SEARCH_PAUSE_MS = 350L

/** A busy host is asked this many times more: a local search ends there after 8 s. */
private const val BUSY_RETRIES = 5
private const val BUSY_WAIT_MS = 2_000L

private data class GalleryRequest(val pictures: List<Picture>, val index: Int)

private class WorkspaceController(
    private val connection: ConduitConnection,
    private val api: WorkspaceApi?,
    private val profile: String,
) {
    private var chatRoot by mutableStateOf<WorkspaceRootOption?>(null)
    /** Null until Hermes answers. */
    private var projectRoots by mutableStateOf<List<WorkspaceRootOption>?>(null)
    /** The chat's folder, then the projects' others. */
    val roots: List<WorkspaceRootOption>
        get() = (listOfNotNull(chatRoot) + projectRoots.orEmpty()).distinctBy { WorkspacePaths.normalized(it.path) }
    var root by mutableStateOf<String?>(null)
        private set
    /** [root] as the host names it, which its rows' paths start with: the root may be a link or `~`. */
    var realRoot by mutableStateOf<String?>(null)
        private set
    /** The last request of each folder; an earlier one's late answer is dropped. */
    private val requests = HashMap<String, Int>()
    private var recentRequest = 0
    var entries by mutableStateOf<Map<String, List<WorkspaceEntry>>>(emptyMap())
    var expanded by mutableStateOf<Set<String>>(emptySet())
        private set
    var loading by mutableStateOf<Set<String>>(emptySet())
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var recent by mutableStateOf<List<WorkspaceEntry>>(emptyList())
        private set
    /** The host's plugin listed this root, so it can change it too. */
    var canChange by mutableStateOf(false)
        private set
    /** The folders that hold more than the host lists. */
    private var cut by mutableStateOf<Set<String>>(emptySet())
    val isCut: Boolean get() = cut.any { it == root || it in expanded }
    /** The last search that ended. */
    var found by mutableStateOf<WorkspaceFound?>(null)
        private set
    /** Goes up when the folder may have changed, so a search from an earlier round is asked again. */
    var round by mutableIntStateOf(0)
        private set

    private var starts by mutableIntStateOf(0)
    /** The folders to show aren't known yet. */
    val starting get() = starts > 0

    /**
     * Opens [picked], the folder the person chose last, when it still is one of the roots, else the first. Runs
     * again when the chat's folder becomes known, which cancels the run before it, reads and all.
     */
    suspend fun start(initialPath: String?, picked: () -> String?) {
        starts++
        try {
            initialPath?.trim()?.takeIf { it.isNotEmpty() }?.let {
                chatRoot = WorkspaceRootOption(it, tr("This chat's folder"), isChat = true)
            }
            coroutineScope {
                // The chat's folder doesn't need the projects, which may take long or fail.
                val before = picked()
                val known = if (before == null) roots.isNotEmpty() else roots.any { samePath(it.path, before) }
                val opening = if (known) launch { openFirst(before) } else null
                readProjects()
                // Asked again: another folder may have been chosen while the projects were read.
                if (opening == null) openFirst(picked())
            }
        } finally {
            starts--
        }
    }

    /** Reads the projects unless they are known; a refresh asks again after a failure. */
    private suspend fun readProjects() {
        if (projectRoots != null) return
        val projects = try {
            connection.projects(profile)
        } catch (t: Throwable) {
            // Hermes not answering in time is a CancellationException too: only this screen's own ends here.
            currentCoroutineContext().ensureActive()
            if (roots.isEmpty()) error = message(t)
            return
        }
        // A refresh meanwhile may have got them first: a folder opened from its list has to stay in it.
        if (projectRoots != null) return
        if (root == null) error = null
        projectRoots = projects.mapNotNull { project ->
            project.primaryPath?.trim()?.takeIf { it.isNotEmpty() }?.let { WorkspaceRootOption(it, project.title) }
        }
    }

    /** Hermes may name a folder with or without a slash at the end. */
    fun samePath(a: String, b: String?) = b != null && WorkspacePaths.normalized(a) == WorkspacePaths.normalized(b)

    /** The first folder, unless the person is already in another; one whose read was cancelled is read again. */
    private suspend fun openFirst(picked: String?) {
        val current = root?.takeIf { open -> (samePath(open, picked) || expanded.isNotEmpty()) && roots.any { samePath(it.path, open) } }
        val first = roots.firstOrNull { samePath(it.path, picked) } ?: roots.firstOrNull()
        (current ?: first?.path)?.let { open(it) }
    }

    suspend fun open(path: String) {
        if (samePath(path, root) && entries[root] != null) return
        root = path
        realRoot = path
        entries = emptyMap()
        expanded = emptySet()
        error = null
        recent = emptyList()
        canChange = false
        found = null
        load(path)
        loadRecent()
    }

    suspend fun refresh() {
        val scope = root ?: return
        load(scope)
        dropGone()
        // Parents first: a folder that went takes the ones inside it along.
        expanded.sortedBy { it.length }.forEach { folder ->
            if (root == scope && folder in expanded) {
                load(folder)
                dropGone()
            }
        }
        if (root == scope) {
            searchAgain()
            loadRecent()
        }
        readProjects()
    }

    fun searchAgain() {
        round++
    }

    /**
     * Searches the root for [words]. The plugin turns a third search away while two run, and one Conduit
     * gave up on still runs there, so a busy host is asked again.
     */
    suspend fun search(words: String) {
        val api = api ?: return
        val scope = root ?: return
        val asked = round
        var retries = BUSY_RETRIES
        var result: WorkspaceSearchResult? = null
        var failure: String? = null
        while (result == null && failure == null) {
            try {
                result = api.search(scope, words, profile)
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                if ((t as? DashboardHttpException)?.status == 503 && retries-- > 0) delay(BUSY_WAIT_MS)
                else failure = workspaceChangeMessage(t)
            }
        }
        if (root == scope) found = WorkspaceFound(scope, words, asked, result, failure)
    }

    /**
     * Opens [folder] and the ones above it in the tree (iOS `reveal`). False when one couldn't be read,
     * or when the tree doesn't list it even when read again.
     */
    suspend fun reveal(folder: String): Boolean {
        val top = WorkspacePaths.normalized(realRoot ?: return false)
        val way = generateSequence(folder, WorkspacePaths::parent).takeWhile { it != top && WorkspacePaths.isIn(it, top) }
        way.toList().asReversed().forEach { path ->
            if (entries[path] == null && !load(path)) return false
            expanded = expanded + path
        }
        fun isListed() = rows().any { it.first.path == folder }
        // The search may know of folders made since the tree was read.
        if (!isListed()) (way + listOfNotNull(root)).forEach { load(it) }
        return isListed()
    }

    /** Forgets the folders no listing leads to any more, and the rows of closed ones, which are read again on opening. */
    private fun dropGone() {
        val reached = LinkedHashSet<String>()
        val waiting = ArrayDeque(listOfNotNull(root))
        while (waiting.isNotEmpty()) {
            val folder = waiting.removeFirst()
            if (reached.add(folder)) entries[folder]?.filter { it.isDirectory }?.mapTo(waiting) { it.path }
        }
        expanded = expanded.filterTo(LinkedHashSet()) { it in reached }
        entries = entries.filterKeys { it == root || it in expanded }
    }

    suspend fun toggle(entry: WorkspaceEntry) {
        if (!entry.isDirectory) return
        if (expanded.contains(entry.path)) {
            expanded = expanded - entry.path
            return
        }
        expanded = expanded + entry.path
        if (entries[entry.path] == null && !load(entry.path)) expanded = expanded - entry.path
    }

    fun collapseBelow(targetPath: String) {
        val clean = targetPath.trimEnd('/')
        if (clean == root?.trimEnd('/')) {
            expanded = emptySet()
        } else {
            expanded = expanded.filter { path ->
                val p = path.trimEnd('/')
                p == clean || clean.startsWith("$p/")
            }.toSet()
        }
    }

    fun rows(): List<Pair<WorkspaceEntry, Int>> {
        val scope = root ?: return emptyList()
        return flatten(scope, 0)
    }

    /** [trail] is the folders above, so a link back to one of them isn't opened inside itself. */
    private fun flatten(folder: String, depth: Int, trail: Set<String> = emptySet()): List<Pair<WorkspaceEntry, Int>> =
        (entries[folder] ?: emptyList()).flatMap { entry ->
            val row = listOf(entry to depth)
            if (entry.isDirectory && entry.path in expanded && entry.path !in trail) {
                row + flatten(entry.path, depth + 1, trail + entry.path)
            } else {
                row
            }
        }

    fun detail(entry: WorkspaceEntry, context: Context): String {
        if (entry.isDirectory) return ""
        val parts = ArrayList<String>()
        entry.size?.let { parts += Formatter.formatShortFileSize(context, it) }
        entry.modified?.let { parts += WorkspacePaths.dateText(it) }
        return parts.joinToString(" · ")
    }

    fun relativeLocation(entry: WorkspaceEntry): String {
        val scope = realRoot ?: return entry.path
        val place = WorkspacePaths.relative(entry.path, scope) ?: entry.path
        val parts = listOf(place, entry.modified?.let { WorkspacePaths.dateText(it) } ?: "").filter { it.isNotEmpty() }
        return parts.joinToString(" · ")
    }

    /** Reads [folder]'s rows; false when that failed. */
    private suspend fun load(folder: String): Boolean {
        val api = api ?: run {
            error = tr("Connect to Hermes to browse its files.")
            return false
        }
        val scope = root ?: return false
        val request = (requests[folder] ?: 0) + 1
        requests[folder] = request
        loading = loading + folder
        try {
            val listing = api.list(scope, folder, profile)
            // Another root was opened, or the folder asked for again, meanwhile.
            if (root != scope || requests[folder] != request) return true
            if (folder == scope) {
                canChange = listing.fromPlugin
                realRoot = listing.path
            }
            entries = entries + (folder to listing.entries)
            cut = if (listing.truncated) cut + folder else cut - folder
            error = null
            return true
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            if (root != scope || requests[folder] != request) return true
            if (folder == scope || entries[folder] == null) error = message(t)
            return false
        } finally {
            if (requests[folder] == request) loading = loading - folder
        }
    }

    private suspend fun loadRecent() {
        val api = api ?: return
        val scope = root ?: return
        val request = ++recentRequest
        val found = try {
            api.recent(scope, profile)
        } catch (t: CancellationException) {
            throw t
        } catch (_: Throwable) {
            return
        }
        if (root == scope && recentRequest == request) recent = found
    }

    private fun message(t: Throwable): String = dashboardErrorMessage(t)
}

/** Shared 2-tab glass switcher between Artifacts and Folder. */
@Composable
internal fun WorkspaceModeBar(
    selectedFolder: Boolean,
    onSelectArtifacts: () -> Unit,
    onSelectFolder: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val view = LocalView.current
    ConduitGlassControl(
        modifier = modifier,
        cornerRadius = ConduitRadius.ControlCapsule,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            WorkspaceModePill(
                label = tr("Artifacts"),
                icon = Icons.Rounded.CollectionsBookmark,
                selected = !selectedFolder,
                onClick = {
                    if (selectedFolder) {
                        Haptics.tap(view)
                        onSelectArtifacts()
                    }
                },
                modifier = Modifier.weight(1f),
            )
            WorkspaceModePill(
                label = tr("Folder"),
                icon = Icons.Rounded.FolderOpen,
                selected = selectedFolder,
                onClick = {
                    if (!selectedFolder) {
                        Haptics.tap(view)
                        onSelectFolder()
                    }
                },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun WorkspaceModePill(
    label: String,
    icon: ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val pillShape = RoundedCornerShape(18.dp)
    Row(
        modifier = modifier
            .clip(pillShape)
            .background(
                if (selected) ConduitColors.Accent.copy(alpha = 0.20f) else Color.Transparent,
                pillShape,
            )
            .then(
                if (selected) Modifier.border(0.5.dp, ConduitColors.Accent.copy(alpha = 0.45f), pillShape)
                else Modifier,
            )
            .clickable(role = Role.Tab, onClick = onClick)
            .semantics { this.selected = selected }
            .padding(vertical = 8.dp, horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (selected) ConduitColors.Accent else ConduitColors.TextSecondary,
            modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = if (selected) ConduitColors.Accent else ConduitColors.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun WorkspaceBreadcrumbBar(
    rootPath: String,
    currentPath: String,
    onTapSegment: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val segments = remember(rootPath, currentPath) {
        val cleanRoot = rootPath.trimEnd('/')
        val relative = if (currentPath.startsWith(cleanRoot) && currentPath.length > cleanRoot.length) {
            currentPath.removePrefix(cleanRoot).trimStart('/').split('/').filter { it.isNotBlank() }
        } else {
            emptyList()
        }
        buildList {
            add(cleanRoot.ifEmpty { "/" } to rootPath)
            var acc = cleanRoot
            relative.forEach { seg ->
                acc = if (acc.endsWith("/")) "$acc$seg" else "$acc/$seg"
                add(seg to acc)
            }
        }
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        segments.forEachIndexed { index, (label, path) ->
            val isLast = index == segments.lastIndex
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontWeight = if (isLast) FontWeight.SemiBold else FontWeight.Medium,
                    fontFamily = FontFamily.Monospace,
                ),
                color = if (isLast) ConduitColors.Accent else ConduitColors.TextSecondary,
                maxLines = 1,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(enabled = !isLast) { onTapSegment(path) }
                    .padding(horizontal = 6.dp, vertical = 4.dp),
            )
            if (!isLast) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    contentDescription = null,
                    tint = ConduitColors.TextTertiary,
                    modifier = Modifier.size(14.dp),
                )
            }
        }
    }
}

private val CODE_EXTENSIONS = setOf(
    "kt", "kts", "java", "swift", "ts", "tsx", "js", "jsx", "py", "rs", "go",
    "json", "yaml", "yml", "xml", "toml", "sh", "bash", "zsh", "css", "scss",
    "sql", "c", "cc", "cpp", "h", "hpp", "rb", "php", "dart", "gradle",
)

private fun workspaceEntryIcon(entry: WorkspaceEntry, expanded: Boolean): Pair<ImageVector, Color> {
    if (entry.isDirectory) {
        return (if (expanded) Icons.Rounded.FolderOpen else Icons.Rounded.Folder) to ConduitColors.Accent
    }
    return when (WorkspaceFileKind.forName(entry.name)) {
        WorkspaceFileKind.Picture -> Icons.Rounded.Image to ConduitColors.Voice
        WorkspaceFileKind.Page -> Icons.Rounded.Web to ConduitColors.Attention
        WorkspaceFileKind.Markdown -> Icons.Rounded.Description to ConduitColors.Aura
        WorkspaceFileKind.Text -> {
            val ext = entry.name.substringAfterLast('.', "").lowercase()
            if (ext in CODE_EXTENSIONS) {
                Icons.Rounded.Code to ConduitColors.Success
            } else {
                Icons.Rounded.Description to ConduitColors.TextSecondary
            }
        }
    }
}

/** The top bar's +, for the folder the breadcrumb ends in (iOS `actions(in:)`). */
@Composable
private fun WorkspaceAddButton(
    enabled: Boolean,
    paste: WorkspaceRowAction?,
    onUpload: () -> Unit,
    onCreate: (isDirectory: Boolean) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        ConduitCapsuleIconButton(
            icon = Icons.Rounded.Add,
            contentDescription = tr("Add to Folder"),
            onClick = { open = true },
        )
        ConduitDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text(tr("New Folder")) }, enabled = enabled, onClick = { open = false; onCreate(true) })
            DropdownMenuItem(text = { Text(tr("New File")) }, enabled = enabled, onClick = { open = false; onCreate(false) })
            DropdownMenuItem(text = { Text(tr("Upload Files")) }, enabled = enabled, onClick = { open = false; onUpload() })
            paste?.let {
                DropdownMenuItem(text = { Text(it.label) }, enabled = it.enabled, onClick = { open = false; it.run() })
            }
        }
    }
}

/** One line of a row's menu. */
private class WorkspaceRowAction(
    val label: String,
    val enabled: Boolean = true,
    val destructive: Boolean = false,
    val run: () -> Unit,
)

/** Entries from all over the root, each with its place in it. */
@Composable
private fun WorkspaceEntryCard(
    entries: List<WorkspaceEntry>,
    controller: WorkspaceController,
    actions: (WorkspaceEntry) -> List<WorkspaceRowAction>,
    onOpen: (WorkspaceEntry) -> Unit,
) {
    ConduitSettingsCard(modifier = Modifier.fillMaxWidth(), cornerRadius = ConduitRadius.SettingsCard) {
        Column(modifier = Modifier.fillMaxWidth()) {
            entries.forEachIndexed { idx, entry ->
                if (idx > 0) ConduitHairlineDivider(insetStart = 48.dp, insetEnd = 14.dp)
                key(entry.path) {
                    WorkspaceTreeRow(
                        entry = entry,
                        depth = 0,
                        expanded = false,
                        loading = controller.loading.contains(entry.path),
                        detail = controller.relativeLocation(entry),
                        actions = actions(entry),
                        onClick = { onOpen(entry) },
                    )
                }
            }
        }
    }
}

/**
 * Opens on a tap. A long press or the ⋯ button offers [actions], when there are any.
 * With [onShown] it scrolls into view, then calls it.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun WorkspaceTreeRow(
    entry: WorkspaceEntry,
    depth: Int,
    expanded: Boolean,
    loading: Boolean,
    detail: String,
    actions: List<WorkspaceRowAction>,
    onClick: () -> Unit,
    onShown: (() -> Unit)? = null,
) {
    val place = remember { BringIntoViewRequester() }
    if (onShown != null) LaunchedEffect(Unit) {
        // Its place is known once it has been laid out.
        withFrameNanos {}
        place.bringIntoView()
        onShown()
    }
    val (icon, tint) = workspaceEntryIcon(entry, expanded)
    val view = LocalView.current
    // Kept as they were when the menu opened, so a refresh under it can't point them at another file.
    var menu by remember { mutableStateOf<List<WorkspaceRowAction>>(emptyList()) }
    val openMenu = { menu = actions }.takeIf { actions.isNotEmpty() }
    val indent = (14 + depth * 18).dp

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .bringIntoViewRequester(place)
            .heightIn(min = 48.dp)
            .combinedClickable(
                role = Role.Button,
                onClick = onClick,
                onLongClickLabel = openMenu?.let { tr("More") },
                onLongClick = openMenu?.let {
                    {
                        Haptics.longPress(view)
                        it()
                    }
                },
            )
            .semantics {
                customActions = actions.filter { it.enabled }.map { action ->
                    CustomAccessibilityAction(action.label) { action.run(); true }
                }
            }
            .padding(start = indent, end = if (openMenu == null) 12.dp else 2.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (entry.isDirectory) {
            Icon(
                imageVector = if (expanded) Icons.Rounded.KeyboardArrowDown else Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = ConduitColors.TextSecondary,
                modifier = Modifier.size(18.dp),
            )
        } else {
            Spacer(Modifier.width(18.dp))
        }
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(20.dp),
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = entry.name,
                color = ConduitColors.TextPrimary,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (entry.isDirectory) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (detail.isNotEmpty()) {
                Text(
                    text = detail,
                    color = ConduitColors.TextSecondary,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (loading) {
            CircularProgressIndicator(
                modifier = Modifier.size(14.dp),
                color = ConduitColors.Accent,
                strokeWidth = 1.5.dp,
            )
        }
        if (openMenu != null) {
            Box {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(role = Role.Button, onClick = openMenu)
                        .semantics { contentDescription = tr("More") + ", " + entry.name },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.MoreHoriz, null, Modifier.size(18.dp), tint = ConduitColors.TextSecondary)
                }
                ConduitDropdownMenu(expanded = menu.isNotEmpty(), onDismissRequest = { menu = emptyList() }) {
                    menu.forEach { action ->
                        DropdownMenuItem(
                            text = {
                                Text(action.label, color = if (action.destructive) ConduitColors.Destructive else Color.Unspecified)
                            },
                            enabled = action.enabled,
                            onClick = {
                                menu = emptyList()
                                action.run()
                            },
                        )
                    }
                }
            }
        }
    }
}
