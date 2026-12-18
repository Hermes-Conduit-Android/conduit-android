package app.conduit.android.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Inbox
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayCircleOutline
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.RateReview
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.ViewColumn
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.conduit.android.data.HermesInboxStore
import app.conduit.android.data.KanbanApi
import app.conduit.android.data.KanbanBoard
import app.conduit.android.data.KanbanBoardInfo
import app.conduit.android.data.KanbanColumn
import app.conduit.android.data.KanbanDraft
import app.conduit.android.data.KanbanLinks
import app.conduit.android.data.KanbanRequests
import app.conduit.android.data.KanbanStatusPresentation
import app.conduit.android.data.KanbanTask
import app.conduit.android.data.KanbanTaskDetail
import app.conduit.android.data.PulseText
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.net.dashboardErrorMessage
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.AppearanceSettings
import app.conduit.android.ui.theme.ClampedFontScale
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitAddButton
import app.conduit.android.ui.theme.ConduitCapsuleIconButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitControlCapsule
import app.conduit.android.ui.theme.ConduitDropdownMenu
import app.conduit.android.ui.theme.ConduitEmptyState
import app.conduit.android.ui.theme.ConduitGlassControl
import app.conduit.android.ui.theme.ConduitHairlineDivider
import app.conduit.android.ui.theme.ConduitMotion
import app.conduit.android.ui.theme.ConduitRadius
import app.conduit.android.ui.theme.ConduitSectionHeader
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.ConduitSheetHeader
import app.conduit.android.ui.theme.ConduitSpacing
import app.conduit.android.ui.theme.ConfirmationDialog
import app.conduit.android.ui.theme.LocalShellBottomChrome
import app.conduit.android.ui.theme.SettingsNoticeBanner
import app.conduit.android.ui.theme.SettingsStatusPill
import app.conduit.android.ui.theme.conduitPressable
import app.conduit.android.ui.theme.conduitSoftEdgeFade
import app.conduit.android.ui.theme.rememberReduceMotion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** What the Tasks board shows: its own reads and writes, one at a time (iOS `KanbanStore`, trimmed to the board). */
private class TasksController(
    private val api: KanbanApi?,
    boardSlugState: MutableState<String?>,
) {
    var boards by mutableStateOf<List<KanbanBoardInfo>>(emptyList())
    var boardSlug by boardSlugState
    var board by mutableStateOf<KanbanBoard?>(null)
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false)

    suspend fun load(refreshBoards: Boolean = boards.isEmpty()) {
        val api = api ?: run { error = tr("Kanban is not connected."); return }
        loading = true
        try {
            if (refreshBoards) {
                val all = api.boards()
                boards = all.boards
                if (boardSlug == null || all.boards.none { it.slug == boardSlug }) boardSlug = all.current
            }
            board = api.board(boardSlug)
            error = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = describe(e)
        } finally {
            loading = false
        }
    }

    /** A write, then the board read again; the error stays on screen. */
    suspend fun mutate(block: suspend (KanbanApi, String?) -> Unit): Boolean {
        val api = api ?: run { error = tr("Kanban is not connected."); return false }
        if (busy) {
            error = tr("Another Kanban change is still being saved.")
            return false
        }
        busy = true
        try {
            block(api, boardSlug)
            error = null
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            error = e.message
            return false
        } catch (e: Exception) {
            error = describe(e)
            return false
        } finally {
            busy = false
            load(refreshBoards = false)
        }
    }

    private fun describe(e: Throwable): String = dashboardErrorMessage(e)
}

private enum class TasksWorkspace {
    KANBAN,
    SCHEDULED,
}

private data class KanbanLaneStyle(
    val icon: ImageVector,
    val tint: Color,
)

private fun kanbanLaneStyle(rawStatus: String): KanbanLaneStyle = when (rawStatus) {
    "triage" -> KanbanLaneStyle(Icons.Rounded.Inbox, ConduitColors.TextSecondary)
    "todo" -> KanbanLaneStyle(Icons.Rounded.RadioButtonUnchecked, ConduitColors.Accent)
    "scheduled" -> KanbanLaneStyle(Icons.Rounded.Schedule, ConduitColors.Scheduled)
    "ready" -> KanbanLaneStyle(Icons.Rounded.PlayCircleOutline, ConduitColors.AuraText)
    "running" -> KanbanLaneStyle(Icons.Rounded.Bolt, ConduitColors.Aura)
    "blocked" -> KanbanLaneStyle(Icons.Rounded.WarningAmber, ConduitColors.Attention)
    "review" -> KanbanLaneStyle(Icons.Rounded.RateReview, ConduitColors.Voice)
    "done" -> KanbanLaneStyle(Icons.Rounded.CheckCircle, ConduitColors.Success)
    "archived" -> KanbanLaneStyle(Icons.Rounded.Archive, ConduitColors.TextTertiary)
    else -> KanbanLaneStyle(Icons.Rounded.Lock, ConduitColors.TextTertiary)
}

/**
 * The Tasks tab combining Kanban and Scheduled Jobs in the unified V2 workspace chrome:
 * rich `Tasks` header with live/profile subtitle, glass action capsule and circular `+` button,
 * `48.dp` sliding glass segmented switcher (`Kanban` / `Scheduled Jobs` with tabular counts),
 * `304.dp` `ConduitSettingsCard` Kanban lanes with quick-move, subtask progress, and meta pills.
 */
@Composable
fun TasksScreen(
    connection: ConduitConnection,
    hermesInboxStore: HermesInboxStore? = null,
) {
    val api = remember(connection) { connection.kanbanApi() }
    val boardSlugState = rememberSaveable { mutableStateOf<String?>(null) }
    val controller = remember(api) { TasksController(api, boardSlugState) }
    val profile = remember(connection) { connection.savedCredentials()?.profile ?: "default" }
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val reduceMotion = rememberReduceMotion()
    val layoutDirection = LocalLayoutDirection.current

    var activeWorkspace by rememberSaveable { mutableStateOf(TasksWorkspace.KANBAN) }
    var openTask by rememberSaveable(stateSaver = jsonSaver()) { mutableStateOf<KanbanTask?>(null) }
    var newTaskLane by rememberSaveable { mutableStateOf<String?>(null) }
    var boardEditor by rememberSaveable(stateSaver = jsonSaver()) { mutableStateOf<KanbanBoardEditorTarget?>(null) }
    var showSearchBar by rememberSaveable { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var showAdminMenu by remember { mutableStateOf(false) }
    var showBoardMenu by remember { mutableStateOf(false) }

    // Triggers forwarded to ScheduledJobsScreen from the unified header bar.
    var cronCreateTrigger by remember { mutableIntStateOf(0) }
    var cronBlueprintTrigger by remember { mutableIntStateOf(0) }
    var cronRefreshTrigger by remember { mutableIntStateOf(0) }
    var activeCronCount by remember { mutableIntStateOf(0) }

    LaunchedEffect(controller) { controller.load() }

    val openKanbanCount = remember(controller.board) {
        controller.board?.columns
            ?.filter { it.name != "done" && it.name != "archived" }
            ?.sumOf { it.tasks.size }
            ?: 0
    }
    val currentBoardInfo = remember(controller.boards, controller.boardSlug) {
        controller.boards.firstOrNull { it.slug == controller.boardSlug }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Unified V2 Tasks header bar
        ClampedFontScale(maxFontScale = 1.35f) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = tr("Tasks"),
                        style = MaterialTheme.typography.headlineMedium,
                        color = ConduitColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { heading() },
                    )
                    if (activeWorkspace == TasksWorkspace.KANBAN) {
                        val synced = controller.board != null && controller.error == null
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(if (synced) ConduitColors.Success else ConduitColors.TextTertiary),
                            )
                            Text(
                                text = currentBoardInfo?.displayName ?: if (synced) tr("Board synced") else tr("Polling sync"),
                                style = MaterialTheme.typography.labelSmall,
                                color = if (synced) ConduitColors.Success else ConduitColors.TextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    } else {
                        Text(
                            text = "@$profile",
                            style = MaterialTheme.typography.labelSmall,
                            color = ConduitColors.TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                ConduitControlCapsule {
                    if (activeWorkspace == TasksWorkspace.KANBAN) {
                        ConduitCapsuleIconButton(
                            icon = Icons.Rounded.Search,
                            contentDescription = tr("Search tasks"),
                            tint = if (showSearchBar || searchQuery.isNotBlank()) ConduitColors.Accent else null,
                            dotColor = if (searchQuery.isNotBlank()) ConduitColors.Accent else null,
                            onClick = {
                                Haptics.tap(view)
                                showSearchBar = !showSearchBar
                                if (!showSearchBar && searchQuery.isNotBlank()) {
                                    searchQuery = ""
                                }
                            },
                        )
                        ConduitCapsuleIconButton(
                            icon = Icons.Rounded.Refresh,
                            contentDescription = tr("Refresh board"),
                            enabled = !controller.loading,
                            onClick = {
                                Haptics.tap(view)
                                scope.launch { controller.load(refreshBoards = true) }
                            },
                        )
                        Box {
                            ConduitCapsuleIconButton(
                                icon = Icons.Rounded.MoreVert,
                                contentDescription = tr("Kanban board actions"),
                                enabled = !controller.busy,
                                onClick = {
                                    Haptics.tap(view)
                                    showAdminMenu = true
                                },
                            )
                            ConduitDropdownMenu(
                                expanded = showAdminMenu,
                                onDismissRequest = { showAdminMenu = false },
                            ) {
                                DropdownMenuItem(
                                    leadingIcon = {
                                        Icon(Icons.Rounded.Tune, contentDescription = null, modifier = Modifier.size(18.dp))
                                    },
                                    text = { Text(tr("Board Settings…")) },
                                    enabled = currentBoardInfo != null,
                                    onClick = {
                                        showAdminMenu = false
                                        currentBoardInfo?.let { boardEditor = KanbanBoardEditorTarget.Settings(it) }
                                    },
                                )
                                DropdownMenuItem(
                                    leadingIcon = {
                                        Icon(Icons.Rounded.Dashboard, contentDescription = null, modifier = Modifier.size(18.dp))
                                    },
                                    text = { Text(tr("New Board…")) },
                                    onClick = {
                                        showAdminMenu = false
                                        boardEditor = KanbanBoardEditorTarget.New
                                    },
                                )
                                DropdownMenuItem(
                                    leadingIcon = {
                                        Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                                    },
                                    text = { Text(tr("Refresh Board")) },
                                    onClick = {
                                        showAdminMenu = false
                                        scope.launch { controller.load(refreshBoards = true) }
                                    },
                                )
                            }
                        }
                    } else {
                        ConduitCapsuleIconButton(
                            icon = Icons.Rounded.AutoAwesome,
                            contentDescription = tr("From a blueprint"),
                            tint = ConduitColors.Scheduled,
                            onClick = {
                                Haptics.tap(view)
                                cronBlueprintTrigger += 1
                            },
                        )
                        ConduitCapsuleIconButton(
                            icon = Icons.Rounded.Refresh,
                            contentDescription = tr("Refresh scheduled jobs"),
                            onClick = {
                                Haptics.tap(view)
                                cronRefreshTrigger += 1
                            },
                        )
                    }
                }

                ConduitAddButton(
                    contentDescription = if (activeWorkspace == TasksWorkspace.KANBAN) {
                        tr("New task")
                    } else {
                        tr("New job")
                    },
                    enabled = if (activeWorkspace == TasksWorkspace.KANBAN) !controller.busy else true,
                    onClick = {
                        Haptics.tap(view)
                        if (activeWorkspace == TasksWorkspace.KANBAN) {
                            newTaskLane = KanbanDraft.initialStatus(null)
                        } else {
                            cronCreateTrigger += 1
                        }
                    },
                )
            }
        }

        // Full-width 48.dp sliding glass segmented switcher (Kanban / Scheduled Jobs)
        TasksWorkspaceSegmentedControl(
            selectedWorkspace = activeWorkspace,
            openKanbanCount = openKanbanCount,
            activeCronCount = activeCronCount,
            onSelect = { next ->
                if (next != activeWorkspace) {
                    Haptics.tap(view)
                    activeWorkspace = next
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 4.dp),
        )

        Spacer(Modifier.height(4.dp))

        AnimatedContent(
            targetState = activeWorkspace,
            transitionSpec = {
                if (reduceMotion) {
                    fadeIn(ConduitMotion.settleSpec(reduceMotion = true)) togetherWith
                        fadeOut(ConduitMotion.settleSpec(reduceMotion = true))
                } else {
                    val rtlSign = if (layoutDirection == LayoutDirection.Rtl) -1 else 1
                    val forward = targetState == TasksWorkspace.SCHEDULED
                    val dir = (if (forward) 1 else -1) * rtlSign
                    (slideInHorizontally(ConduitMotion.easeSpec()) { it / 4 * dir } +
                        fadeIn(ConduitMotion.settleSpec())) togetherWith
                        (slideOutHorizontally(ConduitMotion.easeSpec()) { -it / 4 * dir } +
                            fadeOut(ConduitMotion.settleSpec()))
                }
            },
            label = "tasksWorkspaceSwitch",
            modifier = Modifier.weight(1f),
        ) { workspace ->
            when (workspace) {
                TasksWorkspace.SCHEDULED -> ScheduledJobsScreen(
                    connection = connection,
                    createTrigger = cronCreateTrigger,
                    blueprintTrigger = cronBlueprintTrigger,
                    refreshTrigger = cronRefreshTrigger,
                    onActiveCountChanged = { activeCronCount = it },
                    hermesInboxStore = hermesInboxStore,
                )

                TasksWorkspace.KANBAN -> KanbanWorkspaceBody(
                    controller = controller,
                    currentBoardInfo = currentBoardInfo,
                    showBoardMenu = showBoardMenu,
                    onShowBoardMenuChange = { showBoardMenu = it },
                    showSearchBar = showSearchBar,
                    searchQuery = searchQuery,
                    onSearchQueryChange = { searchQuery = it },
                    onCloseSearch = {
                        showSearchBar = false
                        searchQuery = ""
                    },
                    onSelectBoard = { slug ->
                        controller.boardSlug = slug
                        scope.launch { controller.load(refreshBoards = false) }
                    },
                    onOpenBoardSettings = { currentBoardInfo?.let { boardEditor = KanbanBoardEditorTarget.Settings(it) } },
                    onOpenNewBoard = { boardEditor = KanbanBoardEditorTarget.New },
                    onRetry = { scope.launch { controller.load(refreshBoards = true) } },
                    onAddTask = { lane -> newTaskLane = KanbanDraft.initialStatus(lane) },
                    onOpenTask = { openTask = it },
                    onQuickMoveTask = { task, dest ->
                        scope.launch {
                            controller.mutate { a, slug -> a.move(task.id, slug, dest) }
                        }
                    },
                )
            }
        }
    }

    openTask?.let { task ->
        TaskDetailSheet(
            api = api,
            controller = controller,
            task = task,
            onDismiss = { openTask = null },
        )
    }
    newTaskLane?.let { lane ->
        val boardLanes = controller.board?.let { b ->
            KanbanStatusPresentation.orderedColumns(b.columns)
                .map { KanbanStatusPresentation.forStatus(it.name) }
                .filter { KanbanStatusPresentation.canCreateTask(it.rawValue) }
        }.orEmpty()
        val lanes = if (boardLanes.none { it.rawValue == lane }) {
            listOf(KanbanStatusPresentation.forStatus(lane)) + boardLanes
        } else {
            boardLanes
        }
        TaskComposerSheet(
            api = api,
            editingTask = null,
            initialLane = lane,
            lanes = lanes,
            boardDefaultWorkspaceKind = currentBoardInfo?.defaultWorkspaceKind,
            boardDefaultWorkdir = currentBoardInfo?.defaultWorkdir,
            busy = controller.busy,
            errorText = controller.error,
            onDismiss = { newTaskLane = null },
            onSubmit = { draft ->
                controller.mutate { a, slug ->
                    a.createTask(
                        slug, draft.title, draft.body, draft.priority, draft.lane,
                        assigneeSelection = draft.assignee,
                        workspaceKind = draft.workspaceKind,
                        workspacePath = draft.workspacePath,
                    )
                }
            },
        )
    }
    boardEditor?.let { target ->
        KanbanBoardEditorSheet(
            api = api,
            target = target,
            onDismiss = { boardEditor = null },
            onSaved = { createdSlug ->
                if (createdSlug != null) {
                    boardEditor = null
                    controller.boardSlug = createdSlug
                }
                scope.launch { controller.load(refreshBoards = true) }
            },
        )
    }
}

@Composable
private fun TasksWorkspaceSegmentedControl(
    selectedWorkspace: TasksWorkspace,
    openKanbanCount: Int,
    activeCronCount: Int,
    onSelect: (TasksWorkspace) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isDark = AppearanceSettings.isDark
    val reduceMotion = rememberReduceMotion()
    val layoutDirection = LocalLayoutDirection.current

    ClampedFontScale(maxFontScale = 1.35f) {
        ConduitGlassControl(
            modifier = modifier.height(48.dp),
            cornerRadius = ConduitRadius.SegmentedControl,
        ) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(4.dp),
            ) {
                val segmentWidth = maxWidth / 2
                val targetIndex = if (selectedWorkspace == TasksWorkspace.KANBAN) 0 else 1
                val visualIndex = if (layoutDirection == LayoutDirection.Rtl) 1 - targetIndex else targetIndex
                val pillOffset by animateDpAsState(
                    targetValue = segmentWidth * visualIndex,
                    animationSpec = ConduitMotion.overshootSpec(reduceMotion = reduceMotion),
                    label = "tasksSegmentOffset",
                )

                val pillShape = RoundedCornerShape(17.dp)
                Box(
                    modifier = Modifier
                        .offset { IntOffset(pillOffset.roundToPx(), 0) }
                        .width(segmentWidth)
                        .fillMaxHeight()
                        .clip(pillShape)
                        .background(ConduitColors.Accent.copy(alpha = if (isDark) 0.22f else 0.14f))
                        .border(1.dp, ConduitColors.Accent.copy(alpha = 0.36f), pillShape),
                )

                Row(modifier = Modifier.fillMaxSize()) {
                    TasksSegmentItem(
                        label = tr("Kanban"),
                        count = openKanbanCount,
                        icon = Icons.Rounded.ViewColumn,
                        isSelected = selectedWorkspace == TasksWorkspace.KANBAN,
                        onClick = { onSelect(TasksWorkspace.KANBAN) },
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                    TasksSegmentItem(
                        label = tr("Scheduled Jobs"),
                        count = activeCronCount,
                        icon = Icons.Rounded.Schedule,
                        isSelected = selectedWorkspace == TasksWorkspace.SCHEDULED,
                        onClick = { onSelect(TasksWorkspace.SCHEDULED) },
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                    )
                }
            }
        }
    }
}

@Composable
private fun TasksSegmentItem(
    label: String,
    count: Int,
    icon: ImageVector,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val reduceMotion = rememberReduceMotion()
    val interactionSource = remember { MutableInteractionSource() }
    val contentColor = if (isSelected) ConduitColors.Accent else ConduitColors.TextSecondary
    val shape = RoundedCornerShape(17.dp)

    Row(
        modifier = modifier
            .conduitPressable(interactionSource = interactionSource, reduceMotion = reduceMotion)
            .clip(shape)
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(bounded = true, color = ConduitColors.Accent.copy(alpha = 0.12f)),
                role = Role.Tab,
                onClick = onClick,
            )
            .semantics { selected = isSelected }
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = contentColor,
            modifier = Modifier.size(17.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
            color = if (isSelected) ConduitColors.TextPrimary else ConduitColors.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (count > 0) {
            Spacer(Modifier.width(5.dp))
            Text(
                text = count.toString(),
                style = MaterialTheme.typography.labelSmall.tabularNumbers(),
                color = contentColor,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(contentColor.copy(alpha = 0.14f))
                    .padding(horizontal = 6.dp, vertical = 1.dp),
            )
        }
    }
}

@Composable
private fun KanbanWorkspaceBody(
    controller: TasksController,
    currentBoardInfo: KanbanBoardInfo?,
    showBoardMenu: Boolean,
    onShowBoardMenuChange: (Boolean) -> Unit,
    showSearchBar: Boolean,
    searchQuery: String,
    onSearchQueryChange: (String) -> Unit,
    onCloseSearch: () -> Unit,
    onSelectBoard: (String) -> Unit,
    onOpenBoardSettings: () -> Unit,
    onOpenNewBoard: () -> Unit,
    onRetry: () -> Unit,
    onAddTask: (String?) -> Unit,
    onOpenTask: (KanbanTask) -> Unit,
    onQuickMoveTask: (KanbanTask, String) -> Unit,
) {
    val view = LocalView.current
    val bottomChrome = LocalShellBottomChrome.current

    val filteredColumns = remember(controller.board, searchQuery) {
        val ordered = controller.board?.let { KanbanStatusPresentation.orderedColumns(it.columns) }.orEmpty()
        val q = searchQuery.trim().lowercase()
        if (q.isEmpty()) {
            ordered
        } else {
            ordered.map { col ->
                col.copy(
                    tasks = col.tasks.filter { task ->
                        task.title.lowercase().contains(q) ||
                            (task.latestSummary?.lowercase()?.contains(q) == true) ||
                            (task.assignee?.lowercase()?.contains(q) == true)
                    },
                )
            }
        }
    }
    val totalTasks = remember(filteredColumns) { filteredColumns.sumOf { it.tasks.size } }

    Column(modifier = Modifier.fillMaxSize()) {
        // Board selector pill row when boards are available
        if (controller.boards.isNotEmpty()) {
            LazyRow(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                item(key = "board_selector") {
                    Box {
                        val boardTitle = currentBoardInfo?.displayName ?: controller.boardSlug ?: tr("Board")
                        ConduitGlassControl(
                            cornerRadius = 18.dp,
                            onClick = {
                                Haptics.tap(view)
                                onShowBoardMenuChange(true)
                            },
                        ) {
                            Row(
                                modifier = Modifier.padding(start = 12.dp, end = 8.dp, top = 7.dp, bottom = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Dashboard,
                                    contentDescription = null,
                                    tint = ConduitColors.Accent,
                                    modifier = Modifier.size(16.dp),
                                )
                                Text(
                                    text = boardTitle,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = ConduitColors.TextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = totalTasks.toString(),
                                    style = MaterialTheme.typography.labelSmall.tabularNumbers(),
                                    color = ConduitColors.TextSecondary,
                                    modifier = Modifier
                                        .clip(CircleShape)
                                        .background(ConduitColors.TextPrimary.copy(alpha = 0.08f))
                                        .padding(horizontal = 6.dp, vertical = 1.dp),
                                )
                                Icon(
                                    imageVector = Icons.Rounded.KeyboardArrowDown,
                                    contentDescription = null,
                                    tint = ConduitColors.TextSecondary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }

                        ConduitDropdownMenu(
                            expanded = showBoardMenu,
                            onDismissRequest = { onShowBoardMenuChange(false) },
                        ) {
                            controller.boards.forEach { b ->
                                DropdownMenuItem(
                                    leadingIcon = {
                                        Icon(
                                            imageVector = Icons.Rounded.Dashboard,
                                            contentDescription = null,
                                            tint = if (b.slug == controller.boardSlug) ConduitColors.Accent else ConduitColors.TextSecondary,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    },
                                    text = {
                                        Text(
                                            text = b.displayName,
                                            fontWeight = if (b.slug == controller.boardSlug) FontWeight.SemiBold else FontWeight.Normal,
                                        )
                                    },
                                    onClick = {
                                        onShowBoardMenuChange(false)
                                        onSelectBoard(b.slug)
                                    },
                                )
                            }
                            HorizontalDivider(color = ConduitColors.Divider)
                            if (currentBoardInfo != null) {
                                DropdownMenuItem(
                                    leadingIcon = {
                                        Icon(Icons.Rounded.Tune, contentDescription = null, modifier = Modifier.size(18.dp))
                                    },
                                    text = { Text(tr("Board Settings…")) },
                                    onClick = {
                                        onShowBoardMenuChange(false)
                                        onOpenBoardSettings()
                                    },
                                )
                            }
                            DropdownMenuItem(
                                leadingIcon = {
                                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                },
                                text = { Text(tr("New Board…")) },
                                onClick = {
                                    onShowBoardMenuChange(false)
                                    onOpenNewBoard()
                                },
                            )
                        }
                    }
                }
            }
        }

        // Expandable frosted search field
        AnimatedVisibility(
            visible = showSearchBar,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            val shape = RoundedCornerShape(22.dp)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 4.dp)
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
                    if (searchQuery.isEmpty()) {
                        Text(
                            text = tr("Search tasks"),
                            style = MaterialTheme.typography.bodyMedium,
                            color = ConduitColors.TextSecondary,
                        )
                    }
                    BasicTextField(
                        value = searchQuery,
                        onValueChange = onSearchQueryChange,
                        singleLine = true,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(color = ConduitColors.TextPrimary),
                        cursorBrush = SolidColor(ConduitColors.Accent),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .clickable(role = Role.Button, onClick = onCloseSearch)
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

        controller.error?.let { err ->
            SettingsNoticeBanner(
                message = err,
                isError = true,
                modifier = Modifier.padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 4.dp),
                trailing = {
                    TextButton(onClick = onRetry) {
                        Text(tr("Try Again"), color = ConduitColors.Accent, fontWeight = FontWeight.SemiBold)
                    }
                },
            )
        }

        val board = controller.board
        when {
            board == null && controller.loading -> {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = ConduitColors.Accent, strokeWidth = 2.dp)
                }
            }
            board == null -> {
                ConduitEmptyState(
                    icon = Icons.Rounded.ViewColumn,
                    title = tr("No board to show"),
                    description = tr("Connect to Hermes to load your Kanban board."),
                    actionLabel = tr("Try Again"),
                    actionIcon = Icons.Rounded.Refresh,
                    onAction = onRetry,
                )
            }
            board.columns.all { it.tasks.isEmpty() } -> {
                ConduitEmptyState(
                    icon = Icons.Rounded.ViewColumn,
                    title = tr("No tasks yet"),
                    description = tr("Create your first Kanban task to start tracking work."),
                    actionLabel = tr("New task"),
                    actionIcon = Icons.Rounded.Add,
                    onAction = { onAddTask(null) },
                )
            }
            else -> {
                LazyRow(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = ConduitSpacing.ScreenHorizontal,
                        end = ConduitSpacing.ScreenHorizontal,
                        top = 4.dp,
                        bottom = if (bottomChrome > 0.dp) bottomChrome + 12.dp else 16.dp,
                    ),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(filteredColumns, key = { it.name }) { column ->
                        KanbanLaneCard(
                            column = column,
                            canMoveTasks = !controller.busy,
                            onAddTask = { onAddTask(column.name) },
                            onClickTask = onOpenTask,
                            onQuickMoveTask = onQuickMoveTask,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun KanbanLaneCard(
    column: KanbanColumn,
    canMoveTasks: Boolean,
    onAddTask: () -> Unit,
    onClickTask: (KanbanTask) -> Unit,
    onQuickMoveTask: (KanbanTask, String) -> Unit,
) {
    val view = LocalView.current
    val pres = KanbanStatusPresentation.forStatus(column.name)
    val style = kanbanLaneStyle(column.name)
    val isLocked = KanbanStatusPresentation.isLockedDestination(column.name)
    val canCreateHere = KanbanStatusPresentation.canCreateTask(column.name)

    ConduitSettingsCard(
        modifier = Modifier
            .width(304.dp)
            .fillMaxHeight(),
        cornerRadius = ConduitRadius.SettingsCard,
    ) {
        Column(modifier = Modifier.fillMaxSize().padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(style.tint.copy(alpha = 0.15f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = style.icon,
                        contentDescription = null,
                        tint = style.tint,
                        modifier = Modifier.size(16.dp),
                    )
                }
                Text(
                    text = pres.displayName,
                    style = MaterialTheme.typography.titleSmall,
                    color = ConduitColors.TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = column.tasks.size.toString(),
                    style = MaterialTheme.typography.labelMedium.tabularNumbers(),
                    color = ConduitColors.TextSecondary,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(ConduitColors.TextPrimary.copy(alpha = 0.07f))
                        .padding(horizontal = 7.dp, vertical = 1.dp),
                )
                if (isLocked) {
                    LockedLanePill(tint = style.tint)
                }
                Spacer(Modifier.weight(1f))
                if (canCreateHere) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(ConduitColors.Accent.copy(alpha = 0.12f))
                            .clickable(role = Role.Button) {
                                Haptics.tap(view)
                                onAddTask()
                            }
                            .semantics { contentDescription = trf("Add task to %s", pres.displayName) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Add,
                            contentDescription = null,
                            tint = ConduitColors.Accent,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            HorizontalDivider(thickness = 0.5.dp, color = ConduitColors.Divider)
            Spacer(Modifier.height(10.dp))

            if (column.tasks.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (isLocked) {
                            tr("Hermes moves tasks here automatically")
                        } else {
                            trf("No tasks in %s", pres.displayName)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = ConduitColors.TextTertiary,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .conduitSoftEdgeFade(bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 12.dp),
                ) {
                    items(column.tasks, key = { it.id }) { task ->
                        KanbanTaskCard(
                            task = task,
                            laneStyle = style,
                            canQuickMove = canMoveTasks,
                            onClick = { onClickTask(task) },
                            onQuickMove = { dest -> onQuickMoveTask(task, dest) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LockedLanePill(tint: Color) {
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(tint.copy(alpha = 0.12f))
            .padding(horizontal = 6.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.Lock,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(10.dp),
        )
        Text(
            text = tr("Locked"),
            style = MaterialTheme.typography.labelSmall,
            color = tint,
            maxLines = 1,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun KanbanTaskCard(
    task: KanbanTask,
    laneStyle: KanbanLaneStyle,
    canQuickMove: Boolean,
    onClick: () -> Unit,
    onQuickMove: (String) -> Unit,
) {
    val view = LocalView.current
    val reduceMotion = rememberReduceMotion()
    val interactionSource = remember { MutableInteractionSource() }
    var showMoveMenu by remember { mutableStateOf(false) }

    val cardTint = when {
        task.status == "blocked" || !task.lastFailureError.isNullOrBlank() -> ConduitColors.Attention.copy(alpha = 0.08f)
        task.status == "running" -> ConduitColors.Aura.copy(alpha = 0.07f)
        else -> Color.Transparent
    }
    val shape = RoundedCornerShape(16.dp)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .conduitPressable(interactionSource = interactionSource, reduceMotion = reduceMotion)
            .clip(shape)
            .background(if (cardTint == Color.Transparent) ConduitColors.CardFill else cardTint)
            .border(width = 0.5.dp, color = ConduitColors.CardStroke, shape = shape)
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(bounded = true, color = ConduitColors.TextPrimary.copy(alpha = 0.10f)),
                role = Role.Button,
                onClick = onClick,
            ),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = task.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = ConduitColors.TextPrimary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )

                if (canQuickMove) {
                    Box {
                        Box(
                            modifier = Modifier
                                .size(28.dp)
                                .clip(CircleShape)
                                .clickable(role = Role.Button) {
                                    Haptics.tap(view)
                                    showMoveMenu = true
                                }
                                .semantics { contentDescription = trf("Move %s", task.title) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.SwapHoriz,
                                contentDescription = null,
                                tint = ConduitColors.TextSecondary,
                                modifier = Modifier.size(16.dp),
                            )
                        }

                        ConduitDropdownMenu(
                            expanded = showMoveMenu,
                            onDismissRequest = { showMoveMenu = false },
                        ) {
                            KanbanStatusPresentation.manuallySelectableStatuses
                                .filter { it.rawValue != task.status }
                                .forEach { dest ->
                                    val destStyle = kanbanLaneStyle(dest.rawValue)
                                    DropdownMenuItem(
                                        leadingIcon = {
                                            Icon(
                                                imageVector = destStyle.icon,
                                                contentDescription = null,
                                                tint = destStyle.tint,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        },
                                        text = { Text(trf("Move to %s", dest.displayName)) },
                                        onClick = {
                                            showMoveMenu = false
                                            Haptics.tap(view)
                                            onQuickMove(dest.rawValue)
                                        },
                                    )
                                }
                            HorizontalDivider(color = ConduitColors.Divider)
                            DropdownMenuItem(
                                enabled = false,
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Rounded.Lock,
                                        contentDescription = null,
                                        tint = ConduitColors.TextTertiary,
                                        modifier = Modifier.size(16.dp),
                                    )
                                },
                                text = {
                                    Text(
                                        text = tr("Scheduled, Running & Review are Hermes-controlled"),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = ConduitColors.TextTertiary,
                                    )
                                },
                                onClick = {},
                            )
                        }
                    }
                }
            }

            task.latestSummary?.takeIf { it.isNotBlank() }?.let { summary ->
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = ConduitColors.TextSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            val total = task.progressTotal ?: 0
            if (total > 0) {
                TaskProgressRow(
                    done = task.progressDone ?: 0,
                    total = total,
                    laneStyle = laneStyle,
                )
            }

            val linkTotal = task.parentCount + task.childCount
            val hasMeta = !task.assignee.isNullOrBlank() ||
                (task.priority ?: 0) > 0 ||
                (task.commentCount ?: 0) > 0 ||
                linkTotal > 0

            if (hasMeta) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    task.assignee?.takeIf { it.isNotBlank() }?.let { assignee ->
                        TaskMetaPill(text = "@$assignee", tint = ConduitColors.Accent)
                    }
                    task.priority?.takeIf { it > 0 }?.let { priority ->
                        TaskMetaPill(
                            text = "P$priority",
                            tint = if (priority >= 3) ConduitColors.Error else ConduitColors.Attention,
                        )
                    }
                    task.commentCount?.takeIf { it > 0 }?.let { count ->
                        TaskMetaPill(
                            text = count.toString(),
                            icon = Icons.Rounded.ChatBubbleOutline,
                            tint = ConduitColors.TextSecondary,
                        )
                    }
                    if (linkTotal > 0) {
                        TaskMetaPill(
                            text = linkTotal.toString(),
                            icon = Icons.Rounded.AccountTree,
                            tint = ConduitColors.TextSecondary,
                        )
                    }
                }
            }

            if (!task.lastFailureError.isNullOrBlank()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(ConduitColors.Attention.copy(alpha = 0.12f))
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = Icons.Rounded.WarningAmber,
                        contentDescription = null,
                        tint = ConduitColors.Attention,
                        modifier = Modifier.size(14.dp).padding(top = 1.dp),
                    )
                    Text(
                        text = task.lastFailureError,
                        style = MaterialTheme.typography.labelSmall,
                        color = ConduitColors.Attention,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun TaskMetaPill(
    text: String,
    tint: Color,
    icon: ImageVector? = null,
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(tint.copy(alpha = 0.12f))
            .padding(horizontal = 7.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(11.dp),
            )
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall.tabularNumbers(),
            color = tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun TaskProgressRow(
    done: Int,
    total: Int,
    laneStyle: KanbanLaneStyle,
) {
    val clampedDone = done.coerceIn(0, total)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        LinearProgressIndicator(
            progress = { (clampedDone.toFloat() / total.toFloat()).coerceIn(0f, 1f) },
            modifier = Modifier
                .weight(1f)
                .height(4.dp)
                .clip(CircleShape),
            color = if (clampedDone >= total) ConduitColors.Success else laneStyle.tint,
            trackColor = ConduitColors.TextPrimary.copy(alpha = 0.08f),
        )
        Text(
            text = "$clampedDone/$total",
            style = MaterialTheme.typography.labelSmall.tabularNumbers(),
            color = ConduitColors.TextSecondary,
        )
    }
}

@Composable
private fun TaskLinkRow(
    id: String,
    board: KanbanBoard?,
    onClick: () -> Unit,
) {
    val linked = KanbanLinks.linkedTask(id, board)
    val linkedTitle = linked?.title?.takeIf { it.isNotBlank() } ?: KanbanLinks.shortId(id)
    val shortId = KanbanLinks.shortId(id)
    val statusName = linked?.let { KanbanStatusPresentation.forStatus(it.status).displayName }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = trf("Open linked task %s", linkedTitle) }
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            Text(
                text = linkedTitle,
                style = MaterialTheme.typography.bodyMedium,
                color = ConduitColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = if (statusName != null) "$shortId · $statusName" else shortId,
                style = MaterialTheme.typography.labelSmall,
                color = ConduitColors.TextTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun TaskDetailSheet(
    api: KanbanApi?,
    controller: TasksController,
    task: KanbanTask,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var viewingId by remember(task.id) { mutableStateOf(task.id) }
    var detail by remember(task.id) { mutableStateOf<KanbanTaskDetail?>(null) }
    var comment by rememberSaveable(task.id) { mutableStateOf("") }
    var confirmDelete by remember { mutableStateOf(false) }
    var editOpen by rememberSaveable(task.id) { mutableStateOf(false) }
    var moveOpen by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }

    suspend fun reload() {
        try {
            detail = api?.task(viewingId, controller.boardSlug)
            failure = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = dashboardErrorMessage(e)
        }
    }
    LaunchedEffect(viewingId) { reload() }

    fun switchTo(id: String) {
        if (id == viewingId) return
        detail = null
        failure = null
        comment = ""
        editOpen = false
        moveOpen = false
        confirmDelete = false
        viewingId = id
    }

    val shown = detail?.task ?: task.takeIf { viewingId == task.id }
    val headerTask = shown ?: KanbanLinks.linkedTask(viewingId, controller.board)
    val headerTitle = headerTask?.title?.takeIf { it.isNotBlank() } ?: KanbanLinks.shortId(viewingId)
    val headerStatus = headerTask?.status?.let { KanbanStatusPresentation.forStatus(it).displayName }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = ConduitColors.Background,
    ) {
        Column(modifier = Modifier.fillMaxWidth().navigationBarsPadding()) {
            ConduitSheetHeader(
                title = headerTitle,
                subtitle = headerStatus,
                onDismiss = onDismiss,
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (shown != null) {
                    val statusPresentation = KanbanStatusPresentation.forStatus(shown.status)
                    val laneStyle = kanbanLaneStyle(shown.status)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        SettingsStatusPill(label = statusPresentation.displayName, color = laneStyle.tint)
                        shown.assignee?.takeIf { it.isNotBlank() }?.let { assignee ->
                            SettingsStatusPill(label = "@$assignee", color = ConduitColors.Accent)
                        }
                        shown.priority?.takeIf { it > 0 }?.let { priority ->
                            SettingsStatusPill(
                                label = "P$priority",
                                color = if (priority >= 3) ConduitColors.Error else ConduitColors.Attention,
                            )
                        }
                        (shown.commentCount ?: 0).takeIf { it > 0 }?.let { count ->
                            TaskMetaPill(
                                text = count.toString(),
                                icon = Icons.Rounded.ChatBubbleOutline,
                                tint = ConduitColors.TextSecondary,
                            )
                        }
                        val linkTotal = shown.parentCount + shown.childCount
                        if (linkTotal > 0) {
                            TaskMetaPill(
                                text = linkTotal.toString(),
                                icon = Icons.Rounded.AccountTree,
                                tint = ConduitColors.TextSecondary,
                            )
                        }
                    }

                    val total = shown.progressTotal ?: 0
                    if (total > 0) {
                        TaskProgressRow(
                            done = shown.progressDone ?: 0,
                            total = total,
                            laneStyle = laneStyle,
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(modifier = Modifier.weight(1f)) {
                            ConduitAccentButton(
                                label = tr("Move to…"),
                                icon = Icons.Rounded.SwapHoriz,
                                style = AccentButtonStyle.TONAL,
                                enabled = !controller.busy,
                                onClick = { moveOpen = true },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            ConduitDropdownMenu(expanded = moveOpen, onDismissRequest = { moveOpen = false }) {
                                KanbanStatusPresentation.manuallySelectableStatuses
                                    .filter { it.rawValue != shown.status }
                                    .forEach { status ->
                                        val destStyle = kanbanLaneStyle(status.rawValue)
                                        DropdownMenuItem(
                                            leadingIcon = {
                                                Icon(
                                                    imageVector = destStyle.icon,
                                                    contentDescription = null,
                                                    tint = destStyle.tint,
                                                    modifier = Modifier.size(18.dp),
                                                )
                                            },
                                            text = { Text(trf("Move to %s", status.displayName)) },
                                            onClick = {
                                                moveOpen = false
                                                scope.launch {
                                                    controller.mutate { a, slug -> a.move(viewingId, slug, status.rawValue) }
                                                    reload()
                                                }
                                            },
                                        )
                                    }
                            }
                        }
                        ConduitAccentButton(
                            label = tr("Edit task"),
                            icon = Icons.Rounded.Edit,
                            style = AccentButtonStyle.TONAL,
                            enabled = !controller.busy,
                            onClick = { editOpen = true },
                            modifier = Modifier.weight(1f),
                        )
                    }

                    shown.body?.takeIf { it.isNotBlank() }?.let { body ->
                        ConduitSettingsCard(modifier = Modifier.fillMaxWidth()) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = tr("Description"),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = ConduitColors.TextSecondary,
                                )
                                Text(
                                    text = body,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = ConduitColors.TextPrimary,
                                )
                            }
                        }
                    }

                    shown.result?.takeIf { it.isNotBlank() }?.let { result ->
                        ConduitSettingsCard(modifier = Modifier.fillMaxWidth()) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = tr("Result"),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = ConduitColors.Success,
                                )
                                Text(
                                    text = result,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = ConduitColors.TextSecondary,
                                )
                            }
                        }
                    }

                    shown.lastFailureError?.takeIf { it.isNotBlank() }?.let { lastErr ->
                        SettingsNoticeBanner(message = lastErr, isError = true)
                    }
                } else {
                    Box(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(color = ConduitColors.Accent, strokeWidth = 2.dp)
                    }
                }

                failure?.let { err ->
                    SettingsNoticeBanner(
                        message = err,
                        isError = true,
                        trailing = {
                            TextButton(onClick = { scope.launch { reload() } }) {
                                Text(tr("Try Again"), color = ConduitColors.Accent)
                            }
                        },
                    )
                }

                if (shown != null) {
                    val parents = detail?.parents.orEmpty()
                    val children = detail?.children.orEmpty()
                    if (parents.isNotEmpty() || children.isNotEmpty()) {
                        ConduitSectionHeader(
                            title = tr("Dependencies"),
                            count = parents.size + children.size,
                            horizontalPadding = 2.dp,
                        )
                        ConduitSettingsCard(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                if (parents.isNotEmpty()) {
                                    Text(
                                        text = tr("Blocked by"),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = ConduitColors.TextSecondary,
                                        modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 4.dp),
                                    )
                                    parents.forEachIndexed { index, id ->
                                        if (index > 0) ConduitHairlineDivider(insetStart = 14.dp, insetEnd = 14.dp)
                                        TaskLinkRow(id = id, board = controller.board, onClick = { switchTo(id) })
                                    }
                                }
                                if (parents.isNotEmpty() && children.isNotEmpty()) {
                                    ConduitHairlineDivider(insetStart = 14.dp, insetEnd = 14.dp)
                                }
                                if (children.isNotEmpty()) {
                                    Text(
                                        text = tr("Blocks"),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = ConduitColors.TextSecondary,
                                        modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 4.dp),
                                    )
                                    children.forEachIndexed { index, id ->
                                        if (index > 0) ConduitHairlineDivider(insetStart = 14.dp, insetEnd = 14.dp)
                                        TaskLinkRow(id = id, board = controller.board, onClick = { switchTo(id) })
                                    }
                                }
                            }
                        }
                    }

                    ConduitSectionHeader(
                        title = tr("Comments"),
                        count = detail?.comments?.size,
                        horizontalPadding = 2.dp,
                    )
                    detail?.comments?.takeIf { it.isNotEmpty() }?.let { comments ->
                        ConduitSettingsCard(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.fillMaxWidth()) {
                                comments.forEachIndexed { index, c ->
                                    if (index > 0) {
                                        ConduitHairlineDivider(insetStart = 14.dp, insetEnd = 14.dp)
                                    }
                                    Column(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                                        verticalArrangement = Arrangement.spacedBy(2.dp),
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Text(
                                                text = c.author,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = ConduitColors.Accent,
                                                fontWeight = FontWeight.SemiBold,
                                                modifier = Modifier.weight(1f),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            c.createdAt?.let { at ->
                                                Text(
                                                    text = PulseText.relative(at),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = ConduitColors.TextTertiary,
                                                    maxLines = 1,
                                                )
                                            }
                                        }
                                        Text(
                                            text = c.body,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = ConduitColors.TextPrimary,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = comment,
                            onValueChange = { comment = it },
                            placeholder = { Text(tr("Add a comment")) },
                            colors = editorFieldColors(),
                            modifier = Modifier.weight(1f),
                        )
                        ConduitAccentButton(
                            label = tr("Send"),
                            icon = Icons.AutoMirrored.Rounded.Send,
                            style = AccentButtonStyle.PRIMARY,
                            enabled = comment.isNotBlank() && !controller.busy,
                            onClick = {
                                val text = comment
                                comment = ""
                                scope.launch {
                                    controller.mutate { a, slug -> a.addComment(viewingId, slug, text) }
                                    reload()
                                }
                            },
                        )
                    }

                    ConduitAccentButton(
                        label = tr("Delete task"),
                        icon = Icons.Rounded.DeleteOutline,
                        style = AccentButtonStyle.DESTRUCTIVE,
                        enabled = !controller.busy,
                        onClick = { confirmDelete = true },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }

    if (editOpen && shown != null) {
        val editing = shown
        val lanes = KanbanStatusPresentation.manuallySelectableStatuses.toMutableList().apply {
            if (none { it.rawValue == editing.status }) add(0, KanbanStatusPresentation.forStatus(editing.status))
        }
        TaskComposerSheet(
            api = api,
            editingTask = editing,
            initialLane = editing.status,
            lanes = lanes,
            boardDefaultWorkspaceKind = null,
            boardDefaultWorkdir = null,
            busy = controller.busy,
            errorText = controller.error,
            onDismiss = { editOpen = false },
            onSubmit = { draft ->
                val patch = KanbanRequests.taskPatch(editing, draft.title, draft.body, draft.priority, draft.lane)
                var ok = true
                if (patch.isNotEmpty()) {
                    ok = controller.mutate { a, slug -> a.updateTask(viewingId, slug, patch) }
                }
                if (ok) {
                    val newAssignee = draft.assignee.reassignProfile
                    val oldAssignee = editing.assignee?.trim()?.takeIf { it.isNotEmpty() }
                    if (newAssignee != oldAssignee) {
                        ok = controller.mutate { a, slug -> a.reassignTask(viewingId, slug, newAssignee) }
                    }
                }
                if (ok) reload()
                ok
            },
        )
    }

    if (confirmDelete && shown != null) {
        val deleting = shown
        ConfirmationDialog(
            title = tr("Delete task?"),
            message = trf("This permanently deletes “%s” and cannot be undone.", deleting.title),
            confirmLabel = tr("Delete"),
            isDestructive = true,
            onConfirm = {
                confirmDelete = false
                scope.launch {
                    if (controller.mutate { a, slug -> a.deleteTask(viewingId, slug) }) onDismiss()
                }
            },
            onDismiss = { confirmDelete = false },
        )
    }
}
