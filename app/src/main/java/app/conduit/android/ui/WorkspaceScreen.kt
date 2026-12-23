package app.conduit.android.ui

import android.content.Context
import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.CollectionsBookmark
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOff
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Web
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.conduit.android.data.WorkspaceApi
import app.conduit.android.data.WorkspaceFileKind
import app.conduit.android.data.WorkspacePaths
import app.conduit.android.data.WorkspaceRootOption
import app.conduit.android.data.tr
import app.conduit.android.net.dashboardErrorMessage
import app.conduit.android.proto.ProjectSummary
import app.conduit.android.proto.WorkspaceEntry
import app.conduit.android.ui.theme.ConduitBackdrop
import app.conduit.android.ui.theme.ConduitCapsuleIconButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitControlCapsule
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
import kotlinx.coroutines.launch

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
) {
    val api = remember(connection) { connection.workspaceApi() }
    val controller = remember(connection, profile) { WorkspaceController(connection, api, profile) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val view = LocalView.current

    LaunchedEffect(initialPath) { controller.start(initialPath) }

    var viewing by remember { mutableStateOf<WorkspaceEntry?>(null) }
    var gallery by remember { mutableStateOf<GalleryRequest?>(null) }
    var showsRecent by remember { mutableStateOf(false) }
    var focusedFolder by remember { mutableStateOf<String?>(null) }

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

    fun open(entry: WorkspaceEntry) {
        if (entry.isDirectory) {
            focusedFolder = entry.path
            scope.launch { controller.toggle(entry) }
            return
        }
        if (WorkspaceFileKind.forName(entry.name) == WorkspaceFileKind.Picture) {
            val listed = if (images.any { it.path == entry.path }) images else listOf(entry)
            gallery = GalleryRequest(
                pictures = listed.map { Picture(it.path, it.name) },
                index = listed.indexOfFirst { it.path == entry.path }.coerceAtLeast(0),
            )
        } else {
            viewing = entry
        }
    }

    val root = controller.roots.firstOrNull { it.path == controller.root }
    val rows = controller.rows()
    val breadcrumbPath = focusedFolder?.takeIf { path ->
        val rootPath = controller.root
        rootPath != null && path.startsWith(rootPath) && (path == rootPath || controller.expanded.contains(path))
    } ?: controller.root

    ConduitBackdrop {
        Column(modifier = Modifier.fillMaxSize().navigationBarsPadding()) {
            ConduitTopBar(
                title = tr("Workspace"),
                subtitle = root?.title ?: root?.path,
                onBack = onBack,
                actions = {
                    ConduitControlCapsule {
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
                        val isSelected = option.path == controller.root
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
            val activeRootPath = controller.root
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
                controller.root == null -> ConduitEmptyState(
                    icon = Icons.Rounded.FolderOpen,
                    title = tr("No Folder Yet"),
                    description = controller.error ?: tr("Your projects' folders show here."),
                    actionLabel = controller.error?.let { tr("Try Again") },
                    actionIcon = Icons.Rounded.Refresh,
                    onAction = controller.error?.let {
                        { scope.launch { controller.start(initialPath) } }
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
                    contentPadding = PaddingValues(
                        start = ConduitSpacing.ScreenHorizontal,
                        end = ConduitSpacing.ScreenHorizontal,
                        top = 6.dp,
                        bottom = 24.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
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
                                ConduitSettingsCard(
                                    modifier = Modifier.fillMaxWidth(),
                                    cornerRadius = ConduitRadius.SettingsCard,
                                ) {
                                    Column(modifier = Modifier.fillMaxWidth()) {
                                        recentItems.forEachIndexed { idx, entry ->
                                            if (idx > 0) ConduitHairlineDivider(insetStart = 48.dp, insetEnd = 14.dp)
                                            WorkspaceTreeRow(
                                                entry = entry,
                                                depth = 0,
                                                expanded = false,
                                                loading = false,
                                                detail = controller.relativeLocation(entry),
                                                onClick = { open(entry) },
                                            )
                                        }
                                    }
                                }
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
                                        WorkspaceTreeRow(
                                            entry = entry,
                                            depth = depth,
                                            expanded = controller.expanded.contains(entry.path),
                                            loading = controller.loading.contains(entry.path),
                                            detail = controller.detail(entry, context),
                                            onClick = { open(entry) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // The saved texts are the dashboard on screen's.
    val far = LocalFarDashboard.current
    viewing?.let { entry ->
        WorkspaceFileViewer(
            api = api,
            profile = profile,
            entry = entry,
            onClose = { viewing = null },
            cache = (context.applicationContext as? app.conduit.android.ConduitApp)?.workspaceTextCache.takeIf { far == null },
        )
    }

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

private data class GalleryRequest(val pictures: List<Picture>, val index: Int)

private class WorkspaceController(
    private val connection: ConduitConnection,
    private val api: WorkspaceApi?,
    private val profile: String,
) {
    var roots by mutableStateOf<List<WorkspaceRootOption>>(emptyList())
        private set
    var root by mutableStateOf<String?>(null)
        private set
    var entries by mutableStateOf<Map<String, List<WorkspaceEntry>>>(emptyMap())
    var expanded by mutableStateOf<Set<String>>(emptySet())
        private set
    var loading by mutableStateOf<Set<String>>(emptySet())
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var recent by mutableStateOf<List<WorkspaceEntry>>(emptyList())
        private set

    suspend fun start(initialPath: String?) {
        if (roots.isEmpty()) roots = loadRoots(initialPath)
        roots.firstOrNull()?.let { if (root == null) open(it.path) }
    }

    private suspend fun loadRoots(initialPath: String?): List<WorkspaceRootOption> {
        val options = ArrayList<WorkspaceRootOption>()
        val chat = initialPath?.trim()?.takeIf { it.isNotEmpty() }
        if (chat != null) options += WorkspaceRootOption(chat, tr("This chat's folder"), isChat = true)
        val projects: List<ProjectSummary> = try {
            connection.projects(profile)
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            if (options.isEmpty()) error = message(t)
            emptyList()
        }
        projects.forEach { project ->
            val path = project.primaryPath?.trim().orEmpty()
            if (path.isEmpty()) return@forEach
            val seen = options.any { WorkspacePaths.normalized(it.path) == WorkspacePaths.normalized(path) }
            if (!seen) options += WorkspaceRootOption(path, project.title)
        }
        return options
    }

    suspend fun open(path: String) {
        if (root == path && entries[path] != null) return
        root = path
        entries = emptyMap()
        expanded = emptySet()
        error = null
        recent = emptyList()
        load(path)
        loadRecent()
    }

    suspend fun refresh() {
        val scope = root ?: return
        val folders = listOf(scope) + expanded.toList()
        folders.forEach { load(it) }
        loadRecent()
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

    private fun flatten(folder: String, depth: Int): List<Pair<WorkspaceEntry, Int>> =
        (entries[folder] ?: emptyList()).flatMap { entry ->
            val row = listOf(entry to depth)
            if (entry.isDirectory && expanded.contains(entry.path)) row + flatten(entry.path, depth + 1) else row
        }

    fun detail(entry: WorkspaceEntry, context: Context): String {
        if (entry.isDirectory) return ""
        val parts = ArrayList<String>()
        entry.size?.let { parts += Formatter.formatShortFileSize(context, it) }
        entry.modified?.let { parts += WorkspacePaths.dateText(it) }
        return parts.joinToString(" · ")
    }

    fun relativeLocation(entry: WorkspaceEntry): String {
        val scope = root ?: return entry.path
        val place = WorkspacePaths.relative(entry.path, scope) ?: entry.path
        val parts = listOf(place, entry.modified?.let { WorkspacePaths.dateText(it) } ?: "").filter { it.isNotEmpty() }
        return parts.joinToString(" · ")
    }

    private suspend fun load(folder: String): Boolean {
        val api = api ?: run {
            error = tr("Connect to Hermes to browse its files.")
            return false
        }
        val scope = root ?: return false
        loading = loading + folder
        try {
            val listing = api.list(scope, folder, profile)
            entries = entries + (folder to listing.entries)
            error = null
            return true
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            if (folder == scope || entries[folder] == null) error = message(t)
            return false
        } finally {
            loading = loading - folder
        }
    }

    private suspend fun loadRecent() {
        val api = api ?: return
        val scope = root ?: return
        val found = try {
            api.recent(scope, profile)
        } catch (t: CancellationException) {
            throw t
        } catch (_: Throwable) {
            return
        }
        if (root == scope) recent = found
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

@Composable
private fun WorkspaceTreeRow(
    entry: WorkspaceEntry,
    depth: Int,
    expanded: Boolean,
    loading: Boolean,
    detail: String,
    onClick: () -> Unit,
) {
    val (icon, tint) = workspaceEntryIcon(entry, expanded)
    val indent = (14 + depth * 18).dp

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(start = indent, end = 12.dp, top = 6.dp, bottom = 6.dp),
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
    }
}
