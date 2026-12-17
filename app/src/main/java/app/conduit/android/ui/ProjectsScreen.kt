package app.conduit.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOff
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SearchOff
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.conduit.android.data.ProjectSort
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.net.runCatchingDashboard
import app.conduit.android.proto.ProjectSessionLane
import app.conduit.android.proto.ProjectSummary
import app.conduit.android.proto.SessionSummary
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitAddButton
import app.conduit.android.ui.theme.ConduitBackdrop
import app.conduit.android.ui.theme.ConduitCapsuleIconButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitControlCapsule
import app.conduit.android.ui.theme.ConduitDropdownMenu
import app.conduit.android.ui.theme.ConduitEmptyState
import app.conduit.android.ui.theme.ConduitMotion
import app.conduit.android.ui.theme.ConduitRadius
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.ConduitSpacing
import app.conduit.android.ui.theme.ConduitTopBar
import app.conduit.android.ui.theme.ConduitUnreadDot
import app.conduit.android.ui.theme.ConfirmationDialog
import app.conduit.android.ui.theme.SettingsNoticeBanner
import app.conduit.android.ui.theme.SettingsStatusPill
import app.conduit.android.ui.theme.conduitPressable
import app.conduit.android.ui.theme.conduitSoftEdgeFade
import app.conduit.android.ui.theme.rememberReduceMotion
import kotlinx.coroutines.launch

/**
 * Projects list and detail page using `ConduitTopBar`, `ConduitControlCapsule`,
 * `ConduitAddButton`, `ConduitSettingsCard`, `ConduitEmptyState`, and `Icons.Rounded.*` while
 * preserving search, sort, pull-to-refresh, `ProjectCreateSheet`, Rename, Delete, and thread lines.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProjectsScreen(
    viewModel: ProjectsViewModel,
    onBack: () -> Unit,
    onOpenChat: (storedId: String, profile: String?) -> Unit,
    /** New conversation in a project's folder, in a profile (iOS `createNewSession(cwd:inProfile:)`). */
    onNewChatIn: (cwd: String, profile: String?) -> Unit = { _, _ -> },
    /** New conversation on Home's page, which has no folder (iOS `startNewChat(inProfile:)`). */
    onNewChat: () -> Unit = {},
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var opened by remember { mutableStateOf<ProjectSummary?>(null) }
    var page by remember { mutableStateOf<ProjectPageState?>(null) }
    var pageLoading by remember { mutableStateOf(false) }
    var createOpen by rememberSaveable { mutableStateOf(false) }
    var renameProject by remember { mutableStateOf<ProjectSummary?>(null) }
    var deleteProject by remember { mutableStateOf<ProjectSummary?>(null) }
    var renameSession by remember { mutableStateOf<SessionSummary?>(null) }
    var deleteSession by remember { mutableStateOf<SessionSummary?>(null) }

    fun loadPage(project: ProjectSummary) {
        opened = project
        pageLoading = true
        scope.launch {
            val result = runCatchingDashboard { viewModel.loadPage(project) }
            if (opened?.id == project.id) {
                page = result.getOrElse { ProjectPageState(project = project, failed = true) }
                pageLoading = false
            }
        }
    }

    fun openProject(project: ProjectSummary) = loadPage(project)

    fun closePage() {
        opened = null
        page = null
    }

    BackHandler(enabled = opened != null) { closePage() }

    val shown = opened
    if (shown != null) {
        ProjectPageScreen(
            project = shown,
            page = page?.copy(workstreamSessionIds = state.workstreamSessionIds),
            loading = pageLoading,
            onBack = { closePage() },
            onRetry = { loadPage(shown) },
            onOpenChat = onOpenChat,
            ownerProfile = shown.listedProfile ?: viewModel.currentProfile,
            onNewConversation = { profile ->
                val folder = shown.primaryPath?.trim().orEmpty()
                when {
                    folder.isNotEmpty() -> onNewChatIn(folder, profile)
                    shown.isHome -> onNewChat()
                }
            },
            onRenameSession = { renameSession = it },
            onDeleteSession = { deleteSession = it },
        )
    } else {
        ConduitBackdrop {
            Column(modifier = Modifier.fillMaxSize()) {
                ProjectsHeader(
                    count = state.projects.size,
                    onBack = onBack,
                    onNewProject = { createOpen = true },
                    sort = state.sort,
                    onSort = viewModel::setSort,
                )
                if (state.projects.isNotEmpty()) {
                    ProjectSearchField(query = state.query, onQuery = viewModel::setQuery)
                }
                state.error?.let { message ->
                    SettingsNoticeBanner(
                        message = tr(message),
                        modifier = Modifier
                            .padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 4.dp)
                            .clickable { viewModel.dismissError() },
                    )
                }
                PullToRefreshBox(
                    isRefreshing = state.loading && state.projects.isNotEmpty(),
                    onRefresh = viewModel::refresh,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    when {
                        state.loading && state.projects.isEmpty() -> {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(color = ConduitColors.Accent, strokeWidth = 2.dp)
                            }
                        }
                        state.projects.isEmpty() && state.loadFailed -> {
                            ConduitEmptyState(
                                icon = Icons.Rounded.FolderOff,
                                title = tr("Couldn’t Load Projects"),
                                description = tr("Hermes didn’t answer. Pull down or try again."),
                                actionLabel = tr("Try Again"),
                                actionIcon = Icons.Rounded.Refresh,
                                onAction = viewModel::refresh,
                            )
                        }
                        state.projects.isEmpty() -> {
                            ConduitEmptyState(
                                icon = Icons.Rounded.FolderOpen,
                                title = tr("No Projects"),
                                description = tr("Projects you make here or in Hermes Desktop show here."),
                                actionLabel = tr("New Project"),
                                actionIcon = Icons.Rounded.Add,
                                onAction = { createOpen = true },
                            )
                        }
                        state.shown.isEmpty() -> {
                            ConduitEmptyState(
                                icon = Icons.Rounded.SearchOff,
                                title = tr("No Matching Projects"),
                                description = tr("Try a different search."),
                            )
                        }
                        else -> LazyColumn(
                            modifier = Modifier
                                .fillMaxSize()
                                .conduitSoftEdgeFade(top = 8.dp, bottom = 16.dp),
                            contentPadding = PaddingValues(
                                start = ConduitSpacing.ScreenHorizontal,
                                end = ConduitSpacing.ScreenHorizontal,
                                top = 8.dp,
                                bottom = 28.dp,
                            ),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(items = state.shown, key = { it.listId }) { project ->
                                ProjectRow(
                                    project = project,
                                    unread = project.listId in state.unread,
                                    onClick = { openProject(project) },
                                    editable = viewModel.isEditable(project),
                                    busy = state.mutating,
                                    onRename = { renameProject = project },
                                    onDelete = { deleteProject = project },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    renameProject?.let { project ->
        RenameProjectDialog(
            initialName = project.title,
            onDismiss = { renameProject = null },
            onRename = { name ->
                renameProject = null
                scope.launch { viewModel.renameProject(project, name) }
            },
        )
    }
    deleteProject?.let { project ->
        ConfirmationDialog(
            title = tr("Delete project?"),
            message = trf("This removes %s from Hermes. Its folders, files and conversations are kept.", project.title),
            confirmLabel = tr("Delete"),
            isDestructive = true,
            onConfirm = {
                deleteProject = null
                scope.launch { viewModel.deleteProject(project) }
            },
            onDismiss = { deleteProject = null },
        )
    }
    renameSession?.let { session ->
        RenameSessionDialog(
            initialTitle = session.title,
            onDismiss = { renameSession = null },
            onRename = { title ->
                renameSession = null
                scope.launch {
                    if (viewModel.renameSession(session, title)) opened?.let { loadPage(it) }
                }
            },
        )
    }
    deleteSession?.let { session ->
        DeleteSessionDialog(
            onDismiss = { deleteSession = null },
            onDelete = {
                deleteSession = null
                scope.launch {
                    if (viewModel.deleteSession(session)) opened?.let { loadPage(it) }
                }
            },
        )
    }

    if (createOpen) {
        ProjectCreateSheet(
            viewModel = viewModel,
            onDismiss = { createOpen = false },
            onCreated = { project ->
                createOpen = false
                openProject(project)
            },
        )
    }
}

@Composable
private fun ProjectsHeader(
    count: Int,
    onBack: () -> Unit,
    onNewProject: () -> Unit,
    sort: ProjectSort,
    onSort: (ProjectSort) -> Unit,
) {
    val view = LocalView.current
    var sortOpen by remember { mutableStateOf(false) }

    ConduitTopBar(
        title = tr("Projects"),
        subtitle = if (count > 0) trf("%s projects", count) else null,
        onBack = onBack,
        actions = {
            ConduitControlCapsule {
                Box {
                    ConduitCapsuleIconButton(
                        icon = Icons.Rounded.SwapVert,
                        contentDescription = tr("Sort Projects"),
                        onClick = {
                            Haptics.tap(view)
                            sortOpen = true
                        },
                    )
                    ConduitDropdownMenu(expanded = sortOpen, onDismissRequest = { sortOpen = false }) {
                        ProjectSort.entries.forEach { option ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = tr(option.title),
                                        fontWeight = if (option == sort) FontWeight.SemiBold else FontWeight.Normal,
                                    )
                                },
                                trailingIcon = if (option == sort) {
                                    {
                                        Icon(
                                            imageVector = Icons.Rounded.Check,
                                            contentDescription = null,
                                            tint = ConduitColors.Accent,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                } else {
                                    null
                                },
                                onClick = {
                                    sortOpen = false
                                    onSort(option)
                                },
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.width(4.dp))
            ConduitAddButton(
                contentDescription = tr("New Project"),
                onClick = {
                    Haptics.tap(view)
                    onNewProject()
                },
            )
        },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ProjectRow(
    project: ProjectSummary,
    unread: Boolean,
    onClick: () -> Unit,
    editable: Boolean,
    busy: Boolean,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    val reduceMotion = rememberReduceMotion()
    val interactionSource = remember { MutableInteractionSource() }
    var menuOpen by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(ConduitRadius.SettingsCard)

    Box {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .conduitPressable(interactionSource = interactionSource, reduceMotion = reduceMotion)
                .clip(shape)
                .background(ConduitColors.CardFill, shape)
                .border(0.5.dp, ConduitColors.CardStroke, shape)
                .combinedClickable(
                    interactionSource = interactionSource,
                    indication = ripple(bounded = true, color = ConduitColors.TextPrimary.copy(alpha = 0.08f)),
                    onClick = onClick,
                    onLongClick = { if (editable) menuOpen = true },
                ),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box {
                    ProjectTile(project = project, size = 44.dp)
                    if (unread) {
                        ConduitUnreadDot(
                            size = 10.dp,
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(top = 1.dp, end = 1.dp),
                        )
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = tr(project.title),
                            color = ConduitColors.TextPrimary,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (project.isAuto) {
                            SettingsStatusPill(
                                label = tr("Discovered"),
                                color = ConduitColors.TextSecondary,
                            )
                        }
                    }
                    project.primaryPath?.takeIf { it.isNotBlank() }?.let { path ->
                        Text(
                            text = path,
                            color = ConduitColors.TextSecondary,
                            style = MaterialTheme.typography.labelMedium,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = project.sessionCount.toString(),
                    color = ConduitColors.TextSecondary,
                    style = MaterialTheme.typography.labelLarge.tabularNumbers(),
                )
                Spacer(Modifier.width(4.dp))
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                    contentDescription = null,
                    tint = ConduitColors.TextTertiary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
        ConduitDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            DropdownMenuItem(
                text = { Text(tr("Rename…")) },
                leadingIcon = { Icon(Icons.Rounded.Edit, contentDescription = null, modifier = Modifier.size(18.dp)) },
                enabled = !busy,
                onClick = { menuOpen = false; onRename() },
            )
            DropdownMenuItem(
                text = { Text(tr("Delete"), color = ConduitColors.Destructive) },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Rounded.DeleteOutline,
                        contentDescription = null,
                        tint = ConduitColors.Destructive,
                        modifier = Modifier.size(18.dp),
                    )
                },
                enabled = !busy,
                onClick = { menuOpen = false; onDelete() },
            )
        }
    }
}

@Composable
private fun ProjectSearchField(query: String, onQuery: (String) -> Unit) {
    val shape = RoundedCornerShape(ConduitRadius.ControlCapsule)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 6.dp)
            .heightIn(min = 44.dp)
            .clip(shape)
            .background(ConduitColors.ComposerSurface, shape)
            .border(1.dp, ConduitColors.ComposerStroke, shape)
            .padding(horizontal = 14.dp, vertical = 10.dp),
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
            if (query.isEmpty()) {
                Text(
                    text = tr("Search projects"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = ConduitColors.TextSecondary,
                )
            }
            BasicTextField(
                value = query,
                onValueChange = onQuery,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = ConduitColors.TextPrimary),
                cursorBrush = SolidColor(ConduitColors.Accent),
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (query.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button) { onQuery("") }
                    .semantics { contentDescription = tr("Clear search") },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = null,
                    tint = ConduitColors.TextSecondary,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
private fun RenameProjectDialog(
    initialName: String,
    onDismiss: () -> Unit,
    onRename: (String) -> Unit,
) {
    var draft by remember(initialName) { mutableStateOf(initialName) }
    val focus = remember { FocusRequester() }
    val trimmed = draft.trim()
    val changed = trimmed.isNotEmpty() && trimmed != initialName.trim()
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(tr("Rename project"), style = MaterialTheme.typography.titleMedium) },
        text = {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                placeholder = { Text(tr("Project name")) },
                singleLine = true,
                colors = editorFieldColors(),
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
        },
        confirmButton = {
            TextButton(enabled = changed, onClick = { onRename(trimmed) }) {
                Text(tr("Rename"), color = if (changed) ConduitColors.Accent else ConduitColors.TextSecondary, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(tr("Cancel"), color = ConduitColors.TextSecondary) }
        },
    )
    LaunchedEffect(Unit) { focus.requestFocus() }
}

/** A project's colored folder tile; Home gets a house (`Icons.Rounded.Home` / `Icons.Rounded.Folder`). */
@Composable
internal fun ProjectTile(project: ProjectSummary, size: Dp) {
    val color = projectColor(project)
    val shape = RoundedCornerShape(size * 0.3f)
    Box(
        modifier = Modifier
            .size(size)
            .clip(shape)
            .background(color.copy(alpha = 0.16f), shape)
            .border(1.dp, color.copy(alpha = 0.32f), shape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = if (project.isHome) Icons.Rounded.Home else Icons.Rounded.Folder,
            contentDescription = null,
            tint = color,
            modifier = Modifier.size(size * 0.46f),
        )
    }
}

/** A project's colour: its own hex, else accent for Home and amber for a repo. */
internal fun projectColor(project: ProjectSummary): Color {
    val hex = project.colorHex?.trim().orEmpty()
    if (hex.isNotEmpty()) parseHexColor(hex)?.let { return it }
    return if (project.isHome) ConduitColors.Accent else ConduitColors.Attention
}

private fun parseHexColor(value: String): Color? {
    val hex = value.removePrefix("#")
    val parsed = hex.toLongOrNull(16) ?: return null
    val argb = when (hex.length) {
        6 -> 0xFF000000L or parsed
        8 -> parsed
        else -> return null
    }
    return Color(argb.toInt())
}

@Composable
private fun ProjectPageScreen(
    project: ProjectSummary,
    page: ProjectPageState?,
    loading: Boolean,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    onOpenChat: (String, String?) -> Unit,
    ownerProfile: String,
    onNewConversation: (profile: String?) -> Unit,
    onRenameSession: (SessionSummary) -> Unit,
    onDeleteSession: (SessionSummary) -> Unit,
) {
    val collapsed = remember(project.id) { mutableStateOf(setOf<String>()) }
    var profileFilter by remember(project.id) { mutableStateOf<String?>(null) }
    val mixed = page?.mixedProfiles.orEmpty()
    val shownFilter = profileFilter?.takeIf { filter -> mixed.any { it.equals(filter, ignoreCase = true) } }
    val lanes = page?.lanes(shownFilter).orEmpty()
    val allSessions = page?.lanes(null).orEmpty().flatMap { it.sessions }
    val hasFolder = !project.primaryPath.isNullOrBlank()
    val canStartConversation = hasFolder || project.isHome
    val newChatProfiles = (listOf(ownerProfile) + page?.parts.orEmpty().map { it.profile })
        .distinctBy { it.lowercase() }
    val newConversationLabel =
        if (!hasFolder && project.isHome) tr("New Chat") else trf("New conversation in %s", project.title)
    val count = if (page != null) allSessions.size else project.sessionCount

    ConduitBackdrop {
        Column(modifier = Modifier.fillMaxSize()) {
            ConduitTopBar(
                title = page?.project?.title ?: project.title,
                subtitle = trf("%s conversations", count),
                onBack = onBack,
                actions = if (canStartConversation) {
                    {
                        NewConversationButton(
                            label = newConversationLabel,
                            profiles = newChatProfiles.takeIf { shownFilter == null && it.size > 1 }.orEmpty(),
                            pageProfile = shownFilter ?: ownerProfile,
                            onStart = onNewConversation,
                            asButton = false,
                        )
                    }
                } else {
                    null
                },
            )

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .conduitSoftEdgeFade(top = 8.dp, bottom = 16.dp),
                contentPadding = PaddingValues(
                    start = ConduitSpacing.ScreenHorizontal,
                    end = ConduitSpacing.ScreenHorizontal,
                    top = 6.dp,
                    bottom = 28.dp,
                ),
            ) {
                item(key = "hero") {
                    ConduitSettingsCard(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 12.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            ProjectTile(project = project, size = 56.dp)
                            Spacer(Modifier.width(14.dp))
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Text(
                                    text = page?.project?.title ?: project.title,
                                    color = ConduitColors.TextPrimary,
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                project.primaryPath?.takeIf { it.isNotBlank() }?.let { path ->
                                    Text(
                                        text = path,
                                        color = ConduitColors.TextSecondary,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontFamily = FontFamily.Monospace,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Text(
                                    text = trf("%s conversations", count),
                                    color = ConduitColors.TextSecondary,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                }

                if (mixed.isNotEmpty()) {
                    item(key = "profiles") {
                        Row(
                            modifier = Modifier
                                .padding(bottom = 10.dp)
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            ProfileFilterChip(tr("All"), selected = shownFilter == null) {
                                profileFilter = null
                            }
                            mixed.forEach { profile ->
                                ProfileFilterChip(
                                    label = profileDisplayName(profile),
                                    selected = shownFilter?.equals(profile, ignoreCase = true) == true,
                                ) {
                                    profileFilter = profile
                                }
                            }
                        }
                    }
                }

                when {
                    loading && page == null -> item(key = "loading") {
                        Box(
                            modifier = Modifier.fillMaxWidth().heightIn(min = 140.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    color = ConduitColors.Accent,
                                    strokeWidth = 2.dp,
                                )
                                Text(
                                    text = tr("Loading conversations…"),
                                    color = ConduitColors.TextSecondary,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                    }
                    (page == null || page.failed) && lanes.isEmpty() -> item(key = "failed") {
                        ConduitEmptyState(
                            icon = Icons.Rounded.FolderOff,
                            title = tr("Conversations unavailable"),
                            description = tr("Couldn't load this project's conversations."),
                            actionLabel = tr("Try Again"),
                            actionIcon = Icons.Rounded.Refresh,
                            onAction = onRetry,
                        )
                    }
                    page != null && lanes.all { it.sessions.isEmpty() } -> item(key = "empty") {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            ConduitEmptyState(
                                icon = Icons.Rounded.FolderOpen,
                                title = tr("No Conversations"),
                                description = tr("This project does not have any conversations yet."),
                            )
                            if (canStartConversation) {
                                NewConversationButton(
                                    label = tr("New conversation"),
                                    profiles = newChatProfiles.takeIf { shownFilter == null && it.size > 1 }.orEmpty(),
                                    pageProfile = shownFilter ?: ownerProfile,
                                    onStart = onNewConversation,
                                    asButton = true,
                                )
                            }
                        }
                    }
                    else -> lanes.forEach { lane ->
                        val isCollapsed = collapsed.value.contains(lane.id)
                        item(key = "lane-${lane.id}") {
                            LaneHeader(
                                lane = lane,
                                project = project,
                                collapsed = isCollapsed,
                                onClick = {
                                    collapsed.value = if (isCollapsed) {
                                        collapsed.value - lane.id
                                    } else {
                                        collapsed.value + lane.id
                                    }
                                },
                            )
                        }
                        if (!isCollapsed) {
                            items(
                                items = lane.sessions,
                                key = { "row-${lane.id}-${it.id}-${it.updatedAt}" },
                            ) { session ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(IntrinsicSize.Min),
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .padding(start = 18.dp, end = 6.dp)
                                            .fillMaxHeight()
                                            .width(1.5.dp)
                                            .background(ConduitColors.TextPrimary.copy(alpha = 0.16f)),
                                    )
                                    var rowMenu by remember { mutableStateOf(false) }
                                    Box(modifier = Modifier.weight(1f)) {
                                        SessionRow(
                                            session = session,
                                            done = false,
                                            onClick = { onOpenChat(session.id, session.profile) },
                                            onLongClick = { rowMenu = true },
                                        )
                                        ConduitDropdownMenu(expanded = rowMenu, onDismissRequest = { rowMenu = false }) {
                                            DropdownMenuItem(
                                                text = { Text(tr("Rename…")) },
                                                leadingIcon = {
                                                    Icon(Icons.Rounded.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
                                                },
                                                onClick = { rowMenu = false; onRenameSession(session) },
                                            )
                                            DropdownMenuItem(
                                                text = { Text(tr("Delete"), color = ConduitColors.Destructive) },
                                                leadingIcon = {
                                                    Icon(
                                                        imageVector = Icons.Rounded.DeleteOutline,
                                                        contentDescription = null,
                                                        tint = ConduitColors.Destructive,
                                                        modifier = Modifier.size(18.dp),
                                                    )
                                                },
                                                onClick = { rowMenu = false; onDeleteSession(session) },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.navigationBarsPadding())
        }
    }
}

@Composable
private fun NewConversationButton(
    label: String,
    profiles: List<String>,
    pageProfile: String,
    onStart: (String?) -> Unit,
    asButton: Boolean,
) {
    val view = LocalView.current
    var menuOpen by remember { mutableStateOf(false) }
    val onClick: () -> Unit = {
        Haptics.tap(view)
        if (profiles.size > 1) {
            menuOpen = true
        } else {
            onStart(pageProfile)
        }
    }
    Box {
        if (asButton) {
            ConduitAccentButton(
                label = tr("New conversation"),
                icon = Icons.Rounded.Add,
                style = AccentButtonStyle.PRIMARY,
                onClick = onClick,
            )
        } else {
            ConduitControlCapsule {
                ConduitCapsuleIconButton(
                    icon = Icons.Rounded.EditNote,
                    contentDescription = label,
                    tint = ConduitColors.Accent,
                    onClick = onClick,
                )
            }
        }
        ConduitDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            profiles.forEach { profile ->
                DropdownMenuItem(
                    text = { Text(profileDisplayName(profile)) },
                    onClick = { menuOpen = false; onStart(profile) },
                )
            }
        }
    }
}

@Composable
private fun LaneHeader(
    lane: ProjectSessionLane,
    project: ProjectSummary,
    collapsed: Boolean,
    onClick: () -> Unit,
) {
    val reduceMotion = rememberReduceMotion()
    val chevronRotation by animateFloatAsState(
        targetValue = if (collapsed) -90f else 0f,
        animationSpec = ConduitMotion.easeSpec(reduceMotion = reduceMotion),
        label = "laneChevron",
    )

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 42.dp)
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.KeyboardArrowDown,
            contentDescription = null,
            tint = ConduitColors.TextSecondary,
            modifier = Modifier
                .size(18.dp)
                .rotate(chevronRotation),
        )
        Icon(
            imageVector = Icons.Rounded.Folder,
            contentDescription = null,
            tint = projectColor(project),
            modifier = Modifier.size(16.dp),
        )
        Text(
            text = tr(lane.title),
            color = ConduitColors.TextPrimary,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        lanePath(lane, project)?.let { path ->
            Text(
                text = path,
                color = ConduitColors.TextSecondary,
                style = MaterialTheme.typography.labelSmall,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
        Spacer(Modifier.weight(1f))
        Text(
            text = lane.sessions.size.toString(),
            color = ConduitColors.TextTertiary,
            style = MaterialTheme.typography.labelMedium.tabularNumbers(),
        )
    }
}

private fun lanePath(lane: ProjectSessionLane, project: ProjectSummary): String? {
    val raw = lane.path?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val root = project.primaryPath?.trim()?.takeIf { it.isNotEmpty() } ?: return raw
    val prefix = if (root.endsWith("/")) root else "$root/"
    return if (raw.startsWith(prefix)) raw.removePrefix(prefix) else raw
}

@Composable
private fun ProfileFilterChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val shape = CircleShape
    Box(
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .heightIn(min = 34.dp)
            .clip(shape)
            .background(
                if (selected) ConduitColors.Accent.copy(alpha = 0.18f) else ConduitColors.CardFill,
                shape,
            )
            .border(
                width = 0.5.dp,
                color = if (selected) ConduitColors.Accent.copy(alpha = 0.45f) else ConduitColors.CardStroke,
                shape = shape,
            )
            .selectable(selected = selected, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = tr(label),
            color = if (selected) ConduitColors.Accent else ConduitColors.TextSecondary,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
        )
    }
}
