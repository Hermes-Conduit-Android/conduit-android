package app.conduit.android.ui.work

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.QuestionAnswer
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.conduit.android.ConduitApp
import app.conduit.android.data.BotQuestionAnswer
import app.conduit.android.data.BotWorkAction
import app.conduit.android.data.BotWorkCoordination
import app.conduit.android.data.BotWorkItem
import app.conduit.android.data.BotWorkLook
import app.conduit.android.data.BotWorkManageAction
import app.conduit.android.data.BotWorkModelSpec
import app.conduit.android.data.BotWorkResolvedList
import app.conduit.android.data.BotWorkSnapshot
import app.conduit.android.data.BotWorkStore
import app.conduit.android.data.WorkstreamActOutcome
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.ui.Haptics
import app.conduit.android.ui.LocalFarDashboard
import app.conduit.android.ui.tabularNumbers
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.SettingsSegmentedBar
import app.conduit.android.ui.theme.botFaceShape
import kotlinx.coroutines.launch

/** Pure sectioning, collapse, and empty-state logic for [BotWorkPanel] and [BotOverviewSheet]. */
object BotWorkPanelLogic {
    const val RECENT_SHOWN_LIMIT: Int = 3

    enum class PanelSection {
        ASKED_YOU,
        PINNED,
        ACTIVE,
        RECENT,
        COORDINATION,
        RESOLVED,
    }

    /** Sections visible for [snapshot] in exact iOS order. */
    fun orderedSections(snapshot: BotWorkSnapshot): List<PanelSection> = buildList {
        if (snapshot.openQuestions.isNotEmpty()) add(PanelSection.ASKED_YOU)
        if (snapshot.pinned.isNotEmpty()) add(PanelSection.PINNED)
        if (snapshot.active.isNotEmpty()) add(PanelSection.ACTIVE)
        if (snapshot.recent.isNotEmpty()) add(PanelSection.RECENT)
        if (snapshot.coordination?.items?.isNotEmpty() == true) add(PanelSection.COORDINATION)
        if (snapshot.resolvedCount > 0) add(PanelSection.RESOLVED)
    }

    fun visibleRecent(recent: List<BotWorkItem>, showsAllRecent: Boolean): List<BotWorkItem> =
        if (showsAllRecent) recent else recent.take(RECENT_SHOWN_LIMIT)

    fun hasMoreRecent(recent: List<BotWorkItem>): Boolean = recent.size > RECENT_SHOWN_LIMIT

    fun showsCountStrip(snapshot: BotWorkSnapshot): Boolean =
        snapshot.items.isNotEmpty() || snapshot.questionCount > 0 || snapshot.backgroundCount > 0

    fun showsBackgroundChip(snapshot: BotWorkSnapshot): Boolean = snapshot.backgroundCount > 0

    fun showsEmptyState(snapshot: BotWorkSnapshot): Boolean =
        !showsCountStrip(snapshot) && snapshot.resolvedCount == 0

    fun showsResolvedLoadMore(list: BotWorkResolvedList?): Boolean =
        list != null && !list.isLoading && list.hasMore

    fun overviewSections(
        showsWork: Boolean,
        showsHolds: Boolean,
    ): List<BotOverviewSection> = buildList {
        if (showsWork) add(BotOverviewSection.WORK)
        if (showsHolds) add(BotOverviewSection.HOLDS)
        add(BotOverviewSection.ARTIFACTS)
    }
}

/** Segmented tabs offered by [BotOverviewSheet] (matches iOS `BotOverviewSheet.Section`). */
enum class BotOverviewSection {
    WORK,
    HOLDS,
    ARTIFACTS,
}

/**
 * Full port of iOS `BotWorkPanel`: bot header (or Resolved/Coordination subview header), refusal
 * banner, horizontal count chips, loading/error/empty states, and all 6 sections in exact iOS
 * order (`Asked you`, `Pinned`, `Active`, `Recent`, `Coordination`, `Resolved`).
 *
 * Keeps row `expanded` state and `replies` drafts in panel-scoped state keyed by `ref` so rows
 * moving between sections preserve drafts and disclosure state.
 */
@Composable
fun BotWorkPanel(
    workStore: BotWorkStore,
    profile: String,
    onClose: () -> Unit,
    onOpenWorkstream: (BotWorkItem) -> Unit,
    modifier: Modifier = Modifier,
    botName: String? = null,
    showsHeader: Boolean = true,
    isConnected: Boolean = true,
    botAvatar: (@Composable () -> Unit)? = null,
    roomNameForId: (String) -> String? = { null },
    hasGroupRoom: (String) -> Boolean = { roomNameForId(it) != null },
    onOpenGroupRoom: ((String) -> Unit)? = null,
    onOpenBotScreen: (() -> Unit)? = null,
    resolveModelDisplay: ((BotWorkModelSpec) -> String)? = null,
    onRefresh: (suspend () -> Unit)? = null,
    onLoadResolved: (suspend (Boolean) -> Unit)? = null,
    onAct: (suspend (BotWorkItem, BotWorkAction, String?, String?) -> Boolean)? = null,
    onManage: (suspend (BotWorkItem, BotWorkManageAction) -> Unit)? = null,
    onAnswerQuestion: (suspend (BotWorkCoordination.CoordinationItem, BotQuestionAnswer) -> Unit)? = null,
    besideContent: (@Composable () -> Unit)? = null,
) {
    if (besideContent != null) {
        Box(modifier = modifier.fillMaxSize()) {
            besideContent()
        }
        return
    }

    val state by workStore.state.collectAsStateWithLifecycle()
    val snapshot = state.snapshot(profile)
    val resolvedList = state.resolvedList(profile)
    val refusal = state.refusal(profile)
    val couldNotRead = state.couldNotRead(profile)
    val resolvedBotName = botName?.takeIf { it.isNotBlank() }
        ?: snapshot?.botName?.takeIf { it.isNotBlank() }
        ?: profile

    // Panel-scoped row disclosure & reply drafts so moving rows across sections preserves state.
    var expandedRefs by remember(profile) { mutableStateOf(emptySet<String>()) }
    var replyDrafts by remember(profile) { mutableStateOf(emptyMap<String, String>()) }
    var showsAllRecent by remember(profile) { mutableStateOf(false) }
    var showsResolved by remember(profile) { mutableStateOf(false) }
    var showsCoordination by remember(profile) { mutableStateOf(false) }
    var selectedWhyItem by remember(profile) { mutableStateOf<BotWorkCoordination.CoordinationItem?>(null) }

    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val view = LocalView.current
    // Refs repeat across dashboards, and the notifications cleared here are the one on screen's.
    val far = LocalFarDashboard.current
    val toggleExpanded: (String) -> Unit = { ref ->
        val expanding = ref !in expandedRefs
        expandedRefs = if (expanding) expandedRefs + ref else expandedRefs - ref
        if (expanding && far == null) {
            (context.applicationContext as? ConduitApp)?.pushNotifier?.clearForChat(
                profile = profile,
                sessionIds = workStore.sessionIdsForWork(profile, ref),
                workRef = ref,
            )
        }
    }

    // Clear refusal when the panel leaves composition (matches iOS `.onDisappear`).
    DisposableEffect(workStore, profile) {
        onDispose { workStore.setRefusal(null, profile) }
    }

    // Auto-pop Coordination subview if the 24h ledger empties (matches iOS `.onChange`).
    val coordinationEmpty = snapshot?.coordination?.items.isNullOrEmpty()
    LaunchedEffect(coordinationEmpty, showsCoordination) {
        if (showsCoordination && coordinationEmpty) {
            showsCoordination = false
        }
    }

    // Trigger initial Resolved page load when entering Resolved subview or reconnecting.
    LaunchedEffect(showsResolved, profile, isConnected) {
        if (showsResolved) {
            if (onLoadResolved != null) {
                onLoadResolved(false)
            } else {
                workStore.loadResolved(profile, more = false)
            }
        }
    }

    BackHandler(enabled = showsResolved || showsCoordination) {
        showsResolved = false
        showsCoordination = false
    }

    val dispatchAction: suspend (BotWorkItem, BotWorkAction, String?, String?) -> Boolean = { item, action, text, reqId ->
        if (onAct != null) {
            onAct(item, action, text, reqId)
        } else {
            val outcome = workStore.act(
                profile = profile,
                ref = item.ref,
                action = action,
                text = text,
                requestId = reqId,
            )
            outcome == WorkstreamActOutcome.DONE
        }
    }

    val dispatchManage: (BotWorkItem, BotWorkManageAction) -> Unit = { item, manageAction ->
        scope.launch {
            if (onManage != null) {
                onManage(item, manageAction)
            } else {
                workStore.act(profile = profile, ref = item.ref, action = manageAction)
            }
        }
    }

    val dispatchQuestionAnswer: (BotWorkCoordination.CoordinationItem, BotQuestionAnswer) -> Unit = { question, answer ->
        scope.launch {
            if (onAnswerQuestion != null) {
                onAnswerQuestion(question, answer)
            } else {
                workStore.answerQuestion(profile = profile, questionId = question.id, answer = answer)
            }
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        if (showsHeader || showsResolved || showsCoordination) {
            BotWorkPanelHeader(
                botName = resolvedBotName,
                stripText = snapshot?.stripText,
                showsResolved = showsResolved,
                showsCoordination = showsCoordination,
                botAvatar = botAvatar,
                onBack = {
                    Haptics.tap(view)
                    showsResolved = false
                    showsCoordination = false
                },
                onClose = {
                    Haptics.tap(view)
                    onClose()
                },
            )
        }

        if (!refusal.isNullOrEmpty()) {
            Text(
                text = refusal,
                style = MaterialTheme.typography.bodySmall,
                color = WorkPalette.Orange,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 6.dp),
            )
        }

        when {
            showsResolved -> {
                BotWorkResolvedListView(
                    resolvedList = resolvedList,
                    botName = resolvedBotName,
                    expandedRefs = expandedRefs,
                    replyDrafts = replyDrafts,
                    isActing = { ref -> state.isActing(ref, profile) },
                    isConnected = isConnected,
                    roomNameForId = roomNameForId,
                    hasGroupRoom = hasGroupRoom,
                    resolveModelDisplay = resolveModelDisplay,
                    onToggleExpanded = toggleExpanded,
                    onReplyChange = { ref, value ->
                        replyDrafts = if (value.isEmpty()) replyDrafts - ref else replyDrafts + (ref to value)
                    },
                    onOpenWorkstream = onOpenWorkstream,
                    onOpenGroupRoom = onOpenGroupRoom,
                    onOpenBotScreen = onOpenBotScreen,
                    onAction = dispatchAction,
                    onManage = dispatchManage,
                    onLoadMore = {
                        scope.launch {
                            if (onLoadResolved != null) {
                                onLoadResolved(true)
                            } else {
                                workStore.loadResolved(profile, more = true)
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
            }
            showsCoordination -> {
                BotWorkCoordinationListView(
                    items = snapshot?.coordination?.items.orEmpty(),
                    onSelectWhy = { item ->
                        Haptics.tap(view)
                        selectedWhyItem = item
                    },
                    modifier = Modifier.weight(1f),
                )
            }
            else -> {
                BotWorkOpenListView(
                    snapshot = snapshot,
                    couldNotRead = couldNotRead,
                    botName = resolvedBotName,
                    expandedRefs = expandedRefs,
                    replyDrafts = replyDrafts,
                    showsAllRecent = showsAllRecent,
                    isActing = { idOrRef -> state.isActing(idOrRef, profile) },
                    isConnected = isConnected,
                    roomNameForId = roomNameForId,
                    hasGroupRoom = hasGroupRoom,
                    resolveModelDisplay = resolveModelDisplay,
                    onToggleExpanded = toggleExpanded,
                    onReplyChange = { ref, value ->
                        replyDrafts = if (value.isEmpty()) replyDrafts - ref else replyDrafts + (ref to value)
                    },
                    onToggleShowAllRecent = {
                        Haptics.tap(view)
                        showsAllRecent = !showsAllRecent
                    },
                    onOpenCoordination = {
                        Haptics.tap(view)
                        showsCoordination = true
                    },
                    onOpenResolved = {
                        Haptics.tap(view)
                        showsResolved = true
                    },
                    onRetryReading = {
                        Haptics.tap(view)
                        workStore.retryReading(profile)
                        scope.launch {
                            if (onRefresh != null) {
                                onRefresh()
                            } else {
                                workStore.refresh(profile)
                            }
                        }
                    },
                    onOpenWorkstream = onOpenWorkstream,
                    onOpenGroupRoom = onOpenGroupRoom,
                    onOpenBotScreen = onOpenBotScreen,
                    onAction = dispatchAction,
                    onManage = dispatchManage,
                    onAnswerQuestion = dispatchQuestionAnswer,
                    onOpenWhy = { item ->
                        Haptics.tap(view)
                        selectedWhyItem = item
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }

    // Live-updating Why sheet: pulls the latest coordination entry if it updates while open.
    selectedWhyItem?.let { current ->
        val liveItem = snapshot?.coordination?.items?.firstOrNull { it.id == current.id } ?: current
        BotWorkWhySheet(
            item = liveItem,
            botName = resolvedBotName,
            onDismiss = { selectedWhyItem = null },
        )
    }
}

@Composable
private fun BotWorkPanelHeader(
    botName: String,
    stripText: String?,
    showsResolved: Boolean,
    showsCoordination: Boolean,
    botAvatar: (@Composable () -> Unit)?,
    onBack: () -> Unit,
    onClose: () -> Unit,
) {
    val inSubview = showsResolved || showsCoordination
    val title = when {
        showsResolved -> tr("Resolved")
        showsCoordination -> tr("Coordination")
        else -> trf("%s’s work", botName)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 20.dp, end = 14.dp, top = 14.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (inSubview) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onBack)
                    .semantics { contentDescription = tr("Back") },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowLeft,
                    contentDescription = null,
                    tint = ConduitColors.Accent,
                    modifier = Modifier.size(24.dp),
                )
            }
        } else if (botAvatar != null) {
            botAvatar()
        } else {
            WorkBotInitialAvatar(name = botName, size = 36.dp)
        }

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(1.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = ConduitColors.TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() },
            )
            if (!inSubview && !stripText.isNullOrEmpty()) {
                Text(
                    text = stripText,
                    style = MaterialTheme.typography.labelMedium,
                    color = ConduitColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }

        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(ConduitColors.overlay(0.08f))
                .clickable(role = Role.Button, onClick = onClose)
                .semantics { contentDescription = tr("Close") },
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

@Composable
private fun WorkBotInitialAvatar(
    name: String,
    size: Dp,
) {
    val shape = botFaceShape()
    Box(
        modifier = Modifier
            .size(size)
            .clip(shape)
            .background(ConduitColors.Accent.copy(alpha = 0.14f)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = name.trim().take(1).uppercase().ifEmpty { "?" },
            color = ConduitColors.Accent,
            fontWeight = FontWeight.Bold,
            fontSize = (size.value * 0.42f).sp,
        )
    }
}

@Composable
private fun BotWorkSectionHeader(
    title: String,
    icon: ImageVector,
    tint: Color,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 4.dp, end = 4.dp, top = 10.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(15.dp),
        )
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            color = ConduitColors.TextSecondary,
            modifier = Modifier.semantics { heading() },
        )
    }
}

@Composable
private fun WorkCountChip(
    title: String,
    count: Int,
    tint: Color,
) {
    val active = count > 0
    Row(
        modifier = Modifier
            .clip(CircleShape)
            .background(if (active) tint.copy(alpha = 0.14f) else ConduitColors.overlay(0.06f))
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = if (active) ConduitColors.TextPrimary else ConduitColors.TextSecondary,
            maxLines = 1,
        )
        Text(
            text = count.toString(),
            style = MaterialTheme.typography.labelMedium.tabularNumbers(),
            fontWeight = FontWeight.Bold,
            color = if (active) tint else ConduitColors.TextSecondary,
            maxLines = 1,
        )
    }
}

@Composable
private fun BotWorkOpenListView(
    snapshot: BotWorkSnapshot?,
    couldNotRead: Boolean,
    botName: String,
    expandedRefs: Set<String>,
    replyDrafts: Map<String, String>,
    showsAllRecent: Boolean,
    isActing: (String) -> Boolean,
    isConnected: Boolean,
    roomNameForId: (String) -> String?,
    hasGroupRoom: (String) -> Boolean,
    resolveModelDisplay: ((BotWorkModelSpec) -> String)?,
    onToggleExpanded: (String) -> Unit,
    onReplyChange: (String, String) -> Unit,
    onToggleShowAllRecent: () -> Unit,
    onOpenCoordination: () -> Unit,
    onOpenResolved: () -> Unit,
    onRetryReading: () -> Unit,
    onOpenWorkstream: (BotWorkItem) -> Unit,
    onOpenGroupRoom: ((String) -> Unit)?,
    onOpenBotScreen: (() -> Unit)?,
    onAction: suspend (BotWorkItem, BotWorkAction, String?, String?) -> Boolean,
    onManage: (BotWorkItem, BotWorkManageAction) -> Unit,
    onAnswerQuestion: (BotWorkCoordination.CoordinationItem, BotQuestionAnswer) -> Unit,
    onOpenWhy: (BotWorkCoordination.CoordinationItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val nowSeconds = remember(snapshot) { System.currentTimeMillis() / 1000.0 }

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        when {
            snapshot == null && couldNotRead -> {
                item(key = "error") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = tr("Couldn't reach this bot's work. Try again in a moment."),
                            style = MaterialTheme.typography.bodyMedium,
                            color = ConduitColors.TextSecondary,
                        )
                        ConduitAccentButton(
                            label = tr("Try Again"),
                            style = AccentButtonStyle.TONAL,
                            onClick = onRetryReading,
                        )
                    }
                }
            }
            snapshot == null -> {
                item(key = "loading") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 32.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(
                            color = ConduitColors.Accent,
                            strokeWidth = 2.5.dp,
                            modifier = Modifier.size(28.dp),
                        )
                    }
                }
            }
            else -> {
                if (BotWorkPanelLogic.showsCountStrip(snapshot)) {
                    item(key = "counts") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(top = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            WorkCountChip(tr("Needs you"), snapshot.needsYouCount, WorkPalette.Orange)
                            WorkCountChip(tr("Working"), snapshot.workingCount, WorkPalette.Blue)
                            WorkCountChip(tr("Ready"), snapshot.readyCount, WorkPalette.Green)
                            if (BotWorkPanelLogic.showsBackgroundChip(snapshot)) {
                                WorkCountChip(tr("Background"), snapshot.backgroundCount, WorkPalette.Purple)
                            }
                        }
                    }
                } else if (BotWorkPanelLogic.showsEmptyState(snapshot)) {
                    item(key = "empty") {
                        Text(
                            text = if (snapshot.isOn) {
                                tr("No work yet")
                            } else {
                                trf(
                                    "%s does everything in its Bot Chat itself. Work that’s already running carries on.",
                                    botName,
                                )
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = ConduitColors.TextSecondary,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp, vertical = 12.dp),
                        )
                    }
                }

                // 1. Asked you (open coordination questions, oldest first)
                val openQuestions = snapshot.openQuestions
                if (openQuestions.isNotEmpty()) {
                    item(key = "section_asked_you") {
                        BotWorkSectionHeader(
                            title = tr("Asked you"),
                            icon = Icons.Rounded.QuestionAnswer,
                            tint = WorkPalette.Orange,
                        )
                    }
                    items(items = openQuestions, key = { "question_${it.id}" }) { question ->
                        BotWorkQuestionCard(
                            question = question,
                            isActing = isActing(question.id),
                            isConnected = isConnected,
                            nowSeconds = nowSeconds,
                            onAnswer = { given -> onAnswerQuestion(question, given) },
                            onWhy = { onOpenWhy(question) },
                        )
                    }
                }

                // 2. Pinned
                val pinned = snapshot.pinned
                if (pinned.isNotEmpty()) {
                    item(key = "section_pinned") {
                        BotWorkSectionHeader(
                            title = tr("Pinned"),
                            icon = Icons.Rounded.PushPin,
                            tint = WorkPalette.Orange,
                        )
                    }
                    items(items = pinned, key = { "pinned_${it.ref}" }) { item ->
                        WorkPanelItemRow(
                            item = item,
                            botName = botName,
                            expanded = item.ref in expandedRefs,
                            reply = replyDrafts[item.ref].orEmpty(),
                            isActing = isActing(item.ref),
                            isConnected = isConnected,
                            nowSeconds = nowSeconds,
                            roomNameForId = roomNameForId,
                            hasGroupRoom = hasGroupRoom,
                            resolveModelDisplay = resolveModelDisplay,
                            onToggleExpanded = { onToggleExpanded(item.ref) },
                            onReplyChange = { onReplyChange(item.ref, it) },
                            onOpenWorkstream = { onOpenWorkstream(item) },
                            onOpenGroupRoom = onOpenGroupRoom,
                            onOpenBotScreen = onOpenBotScreen,
                            onAction = onAction,
                            onManage = onManage,
                        )
                    }
                }

                // 3. Active (needsYou first via snapshot.active)
                val active = snapshot.active
                if (active.isNotEmpty()) {
                    item(key = "section_active") {
                        BotWorkSectionHeader(
                            title = tr("Active"),
                            icon = Icons.Rounded.Bolt,
                            tint = ConduitColors.Accent,
                        )
                    }
                    items(items = active, key = { "active_${it.ref}" }) { item ->
                        WorkPanelItemRow(
                            item = item,
                            botName = botName,
                            expanded = item.ref in expandedRefs,
                            reply = replyDrafts[item.ref].orEmpty(),
                            isActing = isActing(item.ref),
                            isConnected = isConnected,
                            nowSeconds = nowSeconds,
                            roomNameForId = roomNameForId,
                            hasGroupRoom = hasGroupRoom,
                            resolveModelDisplay = resolveModelDisplay,
                            onToggleExpanded = { onToggleExpanded(item.ref) },
                            onReplyChange = { onReplyChange(item.ref, it) },
                            onOpenWorkstream = { onOpenWorkstream(item) },
                            onOpenGroupRoom = onOpenGroupRoom,
                            onOpenBotScreen = onOpenBotScreen,
                            onAction = onAction,
                            onManage = onManage,
                        )
                    }
                }

                // 4. Recent (collapsed to 3 rows with Show all / Show less toggle)
                val recent = snapshot.recent
                if (recent.isNotEmpty()) {
                    item(key = "section_recent") {
                        BotWorkSectionHeader(
                            title = tr("Recent"),
                            icon = Icons.Rounded.Schedule,
                            tint = WorkPalette.Green,
                        )
                    }
                    val visibleRecent = BotWorkPanelLogic.visibleRecent(recent, showsAllRecent)
                    items(items = visibleRecent, key = { "recent_${it.ref}" }) { item ->
                        WorkPanelItemRow(
                            item = item,
                            botName = botName,
                            expanded = item.ref in expandedRefs,
                            reply = replyDrafts[item.ref].orEmpty(),
                            isActing = isActing(item.ref),
                            isConnected = isConnected,
                            nowSeconds = nowSeconds,
                            roomNameForId = roomNameForId,
                            hasGroupRoom = hasGroupRoom,
                            resolveModelDisplay = resolveModelDisplay,
                            onToggleExpanded = { onToggleExpanded(item.ref) },
                            onReplyChange = { onReplyChange(item.ref, it) },
                            onOpenWorkstream = { onOpenWorkstream(item) },
                            onOpenGroupRoom = onOpenGroupRoom,
                            onOpenBotScreen = onOpenBotScreen,
                            onAction = onAction,
                            onManage = onManage,
                        )
                    }
                    if (BotWorkPanelLogic.hasMoreRecent(recent)) {
                        item(key = "recent_toggle") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable(role = Role.Button, onClick = onToggleShowAllRecent)
                                    .padding(horizontal = 4.dp, vertical = 6.dp),
                            ) {
                                Text(
                                    text = if (showsAllRecent) {
                                        tr("Show less")
                                    } else {
                                        trf("Show all %s", recent.size.toString())
                                    },
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = ConduitColors.Accent,
                                )
                            }
                        }
                    }
                }

                // 5. Coordination row card
                val coordinationItems = snapshot.coordination?.items.orEmpty()
                if (coordinationItems.isNotEmpty()) {
                    item(key = "card_coordination") {
                        WorkPanelNavRowCard(
                            icon = Icons.Rounded.Hub,
                            title = tr("Coordination"),
                            count = coordinationItems.size,
                            onClick = onOpenCoordination,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }

                // 6. Resolved row card
                if (snapshot.resolvedCount > 0) {
                    item(key = "card_resolved") {
                        WorkPanelNavRowCard(
                            icon = Icons.Rounded.CheckCircle,
                            title = tr("Resolved"),
                            count = snapshot.resolvedCount,
                            onClick = onOpenResolved,
                            modifier = Modifier.padding(top = if (coordinationItems.isEmpty()) 4.dp else 0.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun WorkPanelNavRowCard(
    icon: ImageVector,
    title: String,
    count: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ConduitSettingsCard(
        modifier = modifier.fillMaxWidth(),
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 52.dp)
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = ConduitColors.TextSecondary,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                color = ConduitColors.TextPrimary,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = count.toString(),
                style = MaterialTheme.typography.bodyMedium.tabularNumbers(),
                color = ConduitColors.TextSecondary,
            )
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = ConduitColors.TextTertiary,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
private fun BotWorkCoordinationListView(
    items: List<BotWorkCoordination.CoordinationItem>,
    onSelectWhy: (BotWorkCoordination.CoordinationItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val nowSeconds = remember(items) { System.currentTimeMillis() / 1000.0 }

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items(items = items, key = { "coord_${it.id}" }) { entry ->
            val timeText = remember(entry.at, nowSeconds) {
                BotWorkLook.relativeTime(entry.at, nowSeconds)
            }
            ConduitSettingsCard(
                modifier = Modifier.fillMaxWidth(),
                onClick = { onSelectWhy(entry) },
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        imageVector = BotQuestionCardLogic.coordinationIcon(entry.kind),
                        contentDescription = null,
                        tint = ConduitColors.Accent,
                        modifier = Modifier
                            .padding(top = 2.dp)
                            .size(18.dp),
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = entry.headline,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = ConduitColors.TextPrimary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            if (timeText.isNotEmpty()) {
                                Text(
                                    text = timeText,
                                    style = MaterialTheme.typography.labelMedium.tabularNumbers(),
                                    color = ConduitColors.TextSecondary,
                                    maxLines = 1,
                                )
                            }
                        }
                        Text(
                            text = entry.text,
                            style = MaterialTheme.typography.bodySmall,
                            color = ConduitColors.TextSecondary,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                        entry.stateText?.let { state ->
                            Text(
                                text = state,
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = if (entry.state == "not_arrived") {
                                    WorkPalette.Orange
                                } else {
                                    ConduitColors.TextSecondary
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BotWorkResolvedListView(
    resolvedList: BotWorkResolvedList?,
    botName: String,
    expandedRefs: Set<String>,
    replyDrafts: Map<String, String>,
    isActing: (String) -> Boolean,
    isConnected: Boolean,
    roomNameForId: (String) -> String?,
    hasGroupRoom: (String) -> Boolean,
    resolveModelDisplay: ((BotWorkModelSpec) -> String)?,
    onToggleExpanded: (String) -> Unit,
    onReplyChange: (String, String) -> Unit,
    onOpenWorkstream: (BotWorkItem) -> Unit,
    onOpenGroupRoom: ((String) -> Unit)?,
    onOpenBotScreen: (() -> Unit)?,
    onAction: suspend (BotWorkItem, BotWorkAction, String?, String?) -> Boolean,
    onManage: (BotWorkItem, BotWorkManageAction) -> Unit,
    onLoadMore: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val items = resolvedList?.items.orEmpty()
    val isLoading = resolvedList?.isLoading ?: true
    val failed = resolvedList?.failed == true
    val nowSeconds = remember(items) { System.currentTimeMillis() / 1000.0 }

    LazyColumn(
        modifier = modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items(items = items, key = { "resolved_${it.ref}" }) { item ->
            WorkPanelItemRow(
                item = item,
                botName = botName,
                expanded = item.ref in expandedRefs,
                reply = replyDrafts[item.ref].orEmpty(),
                isActing = isActing(item.ref),
                isConnected = isConnected,
                nowSeconds = nowSeconds,
                roomNameForId = roomNameForId,
                hasGroupRoom = hasGroupRoom,
                resolveModelDisplay = resolveModelDisplay,
                onToggleExpanded = { onToggleExpanded(item.ref) },
                onReplyChange = { onReplyChange(item.ref, it) },
                onOpenWorkstream = { onOpenWorkstream(item) },
                onOpenGroupRoom = onOpenGroupRoom,
                onOpenBotScreen = onOpenBotScreen,
                onAction = onAction,
                onManage = onManage,
            )
        }

        if (isLoading) {
            item(key = "resolved_loading") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 20.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(
                        color = ConduitColors.Accent,
                        strokeWidth = 2.5.dp,
                        modifier = Modifier.size(26.dp),
                    )
                }
            }
        } else if (failed) {
            item(key = "resolved_failed") {
                Text(
                    text = tr("Couldn't reach this bot's work. Try again in a moment."),
                    style = MaterialTheme.typography.bodySmall,
                    color = ConduitColors.TextSecondary,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                )
            }
        } else if (items.isEmpty()) {
            item(key = "resolved_empty") {
                Text(
                    text = tr("Nothing resolved yet"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = ConduitColors.TextSecondary,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 12.dp),
                )
            }
        }

        // Keep "Show more" visible even after a failed page so the user can retry.
        if (BotWorkPanelLogic.showsResolvedLoadMore(resolvedList)) {
            item(key = "resolved_show_more") {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(role = Role.Button, onClick = onLoadMore)
                        .padding(horizontal = 4.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = tr("Show more"),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = ConduitColors.Accent,
                    )
                }
            }
        }
    }
}

@Composable
private fun WorkPanelItemRow(
    item: BotWorkItem,
    botName: String,
    expanded: Boolean,
    reply: String,
    isActing: Boolean,
    isConnected: Boolean,
    nowSeconds: Double,
    roomNameForId: (String) -> String?,
    hasGroupRoom: (String) -> Boolean,
    resolveModelDisplay: ((BotWorkModelSpec) -> String)?,
    onToggleExpanded: () -> Unit,
    onReplyChange: (String) -> Unit,
    onOpenWorkstream: () -> Unit,
    onOpenGroupRoom: ((String) -> Unit)?,
    onOpenBotScreen: (() -> Unit)?,
    onAction: suspend (BotWorkItem, BotWorkAction, String?, String?) -> Boolean,
    onManage: (BotWorkItem, BotWorkManageAction) -> Unit,
) {
    val groupName = item.room.takeIf { it.isNotEmpty() }?.let(roomNameForId)
    val roomAvailable = item.room.isNotEmpty() && hasGroupRoom(item.room) && onOpenGroupRoom != null
    val modelText = remember(item.model, resolveModelDisplay) {
        item.model?.let { spec ->
            resolveModelDisplay?.invoke(spec) ?: BotWorkRowLogic.formatModelDisplay(spec)
        }
    }
    BotWorkRow(
        item = item,
        botName = botName,
        expanded = expanded,
        onToggleExpanded = onToggleExpanded,
        reply = reply,
        onReplyChange = onReplyChange,
        isActing = isActing,
        isConnected = isConnected,
        nowSeconds = nowSeconds,
        groupRoomName = groupName,
        hasGroupRoom = roomAvailable,
        onOpenChat = onOpenWorkstream,
        onOpenGroupRoom = if (roomAvailable) ({ onOpenGroupRoom(item.room) }) else null,
        onOpenScreen = onOpenBotScreen,
        modelDisplay = modelText,
        onAction = { action, text, reqId -> onAction(item, action, text, reqId) },
        onManage = { manageAction -> onManage(item, manageAction) },
    )
}

/**
 * Phone `ModalBottomSheet` bot overview matching iOS `BotOverviewSheet`:
 * bot header, `"Chat with %s"` primary CTA, segmented tabs `[Work, (Holds if provided), Artifacts]`,
 * and embedded `BotWorkPanel(showsHeader = false)` inside the Work tab.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BotOverviewSheet(
    workStore: BotWorkStore,
    profile: String,
    botName: String,
    onChat: () -> Unit,
    onDismiss: () -> Unit,
    onOpenWorkstream: (BotWorkItem) -> Unit,
    modifier: Modifier = Modifier,
    showsWork: Boolean = true,
    isConnected: Boolean = true,
    initialSection: BotOverviewSection = BotOverviewSection.WORK,
    botAvatar: (@Composable () -> Unit)? = null,
    headerExtraSubtitle: (@Composable () -> Unit)? = null,
    headerActions: (@Composable () -> Unit)? = null,
    roomNameForId: (String) -> String? = { null },
    hasGroupRoom: (String) -> Boolean = { roomNameForId(it) != null },
    onOpenGroupRoom: ((String) -> Unit)? = null,
    onOpenBotScreen: (() -> Unit)? = null,
    resolveModelDisplay: ((BotWorkModelSpec) -> String)? = null,
    onRefresh: (suspend () -> Unit)? = null,
    onLoadResolved: (suspend (Boolean) -> Unit)? = null,
    onAct: (suspend (BotWorkItem, BotWorkAction, String?, String?) -> Boolean)? = null,
    onManage: (suspend (BotWorkItem, BotWorkManageAction) -> Unit)? = null,
    onAnswerQuestion: (suspend (BotWorkCoordination.CoordinationItem, BotQuestionAnswer) -> Unit)? = null,
    holdsContent: (@Composable () -> Unit)? = null,
    artifactsContent: @Composable () -> Unit = {},
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = false)
    val state by workStore.state.collectAsStateWithLifecycle()
    val snapshot = if (showsWork) state.snapshot(profile) else null
    val sections = remember(showsWork, holdsContent != null) {
        BotWorkPanelLogic.overviewSections(
            showsWork = showsWork,
            showsHolds = holdsContent != null,
        )
    }
    var selectedSection by remember(profile, sections) {
        mutableStateOf(if (initialSection in sections) initialSection else sections.first())
    }
    val shownSection = if (selectedSection in sections) selectedSection else sections.first()
    val view = LocalView.current

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = ConduitColors.Surface,
        contentColor = ConduitColors.TextPrimary,
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding(),
        ) {
            // Bot overview header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 14.dp, top = 4.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (botAvatar != null) {
                    botAvatar()
                } else {
                    WorkBotInitialAvatar(name = botName, size = 52.dp)
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = botName,
                        style = MaterialTheme.typography.titleLarge,
                        color = ConduitColors.TextPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { heading() },
                    )
                    if (showsWork) {
                        snapshot?.stripText?.let { text ->
                            Text(
                                text = text,
                                style = MaterialTheme.typography.bodySmall,
                                color = ConduitColors.TextSecondary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    headerExtraSubtitle?.invoke()
                }

                headerActions?.invoke()

                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(ConduitColors.overlay(0.08f))
                        .clickable(role = Role.Button) {
                            Haptics.tap(view)
                            onDismiss()
                        }
                        .semantics { contentDescription = tr("Close") },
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

            // Primary "Chat with %s" CTA button
            ConduitAccentButton(
                label = trf("Chat with %s", botName),
                icon = Icons.AutoMirrored.Rounded.Chat,
                style = AccentButtonStyle.PRIMARY,
                onClick = {
                    Haptics.tap(view)
                    onChat()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .defaultMinSize(minHeight = 44.dp),
            )

            if (sections.size > 1) {
                Spacer(Modifier.height(14.dp))
                SettingsSegmentedBar(
                    options = sections,
                    selectedOption = shownSection,
                    labelOf = { section ->
                        when (section) {
                            BotOverviewSection.WORK -> tr("Work (workstreams)", fallback = "Work")
                            BotOverviewSection.HOLDS -> tr("Holds")
                            BotOverviewSection.ARTIFACTS -> tr("Artifacts")
                        }
                    },
                    onSelect = { selectedSection = it },
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                Spacer(Modifier.height(6.dp))
            } else {
                Spacer(Modifier.height(12.dp))
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false),
            ) {
                when (shownSection) {
                    BotOverviewSection.WORK -> {
                        BotWorkPanel(
                            workStore = workStore,
                            profile = profile,
                            botName = botName,
                            onClose = onDismiss,
                            onOpenWorkstream = onOpenWorkstream,
                            showsHeader = false,
                            isConnected = isConnected,
                            botAvatar = botAvatar,
                            roomNameForId = roomNameForId,
                            hasGroupRoom = hasGroupRoom,
                            onOpenGroupRoom = onOpenGroupRoom,
                            onOpenBotScreen = onOpenBotScreen,
                            resolveModelDisplay = resolveModelDisplay,
                            onRefresh = onRefresh,
                            onLoadResolved = onLoadResolved,
                            onAct = onAct,
                            onManage = onManage,
                            onAnswerQuestion = onAnswerQuestion,
                        )
                    }
                    BotOverviewSection.HOLDS -> {
                        holdsContent?.invoke()
                    }
                    BotOverviewSection.ARTIFACTS -> {
                        artifactsContent()
                    }
                }
            }
        }
    }
}
