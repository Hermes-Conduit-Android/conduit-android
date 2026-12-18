package app.conduit.android.ui

import app.conduit.android.data.KanbanApi
import app.conduit.android.data.KanbanAssigneeSelection
import app.conduit.android.data.KanbanComposerValidator
import app.conduit.android.data.KanbanStatusPresentation
import app.conduit.android.data.KanbanTask
import app.conduit.android.data.KanbanTaskDraft
import app.conduit.android.data.KanbanWorkspaceKind
import app.conduit.android.data.kanbanPriorityOptions
import app.conduit.android.data.resolvedAssignee
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.conduit.android.net.dashboardErrorMessage
import app.conduit.android.net.runCatchingDashboard
import app.conduit.android.ui.theme.ConduitColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * New task / Edit task: the iOS `KanbanTaskComposerView` form as a bottom sheet
 * (sections in iOS order: Basics, Lands in, Assignment, Execution), styled like
 * `ProjectCreateSheet`. Create collects a full draft; edit starts from
 * [editingTask] and the caller diffs it (PATCH) and reassigns through the
 * dedicated endpoint, as iOS's task detail does. The model-override, skills,
 * goal-mode and parent pickers are not ported yet: Android has no fetcher for
 * their rosters threaded into this screen.
 *
 * [onSubmit] runs the write and reports whether it landed; the sheet stays up
 * (with [errorText] showing why not) when it did not, and dismisses itself on
 * success. [busy] is an outside write already in flight.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TaskComposerSheet(
    api: KanbanApi?,
    editingTask: KanbanTask?,
    initialLane: String,
    lanes: List<KanbanStatusPresentation>,
    boardDefaultWorkspaceKind: String?,
    boardDefaultWorkdir: String?,
    busy: Boolean,
    errorText: String?,
    onDismiss: () -> Unit,
    onSubmit: suspend (KanbanTaskDraft) -> Boolean,
) {
    val editing = editingTask != null
    val taskKey = editingTask?.id
    val scope = rememberCoroutineScope()
    var title by rememberSaveable(taskKey) { mutableStateOf(editingTask?.title ?: "") }
    var body by rememberSaveable(taskKey) { mutableStateOf(editingTask?.body ?: "") }
    var priority by rememberSaveable(taskKey) {
        // The task's own value, unclamped: an unknown server priority survives an untouched edit.
        mutableStateOf(editingTask?.priority ?: 0)
    }
    var lane by rememberSaveable(taskKey) { mutableStateOf(editingTask?.status ?: initialLane) }
    var assignee by rememberSaveable(taskKey, stateSaver = jsonSaver()) {
        mutableStateOf<KanbanAssigneeSelection>(
            editingTask?.assignee?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { KanbanAssigneeSelection.Profile(it) }
                ?: if (editing) KanbanAssigneeSelection.Parked else KanbanAssigneeSelection.InheritDefault,
        )
    }
    var workspaceKind by rememberSaveable(taskKey) {
        mutableStateOf(KanbanWorkspaceKind.initialKind(boardDefaultWorkspaceKind))
    }
    var workspacePath by rememberSaveable(taskKey) { mutableStateOf("") }
    var profiles by remember { mutableStateOf<List<String>>(emptyList()) }
    var resolvedDefault by remember { mutableStateOf("default") }
    var isSaving by remember { mutableStateOf(false) }
    var localFailure by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(api) {
        val a = api ?: return@LaunchedEffect
        profiles = runCatchingDashboard { a.profiles().map { it.name } }.getOrDefault(emptyList())
        resolvedDefault = resolvedAssignee(runCatchingDashboard { a.defaultAssignee() }.getOrNull())
    }

    val problem = KanbanComposerValidator.validate(title, workspaceKind, workspacePath)
    val canSubmit = problem == null && !busy && !isSaving
    val boardDefaultKind = KanbanWorkspaceKind.initialKind(boardDefaultWorkspaceKind)
    val boardDir = boardDefaultWorkdir?.trim()?.takeIf { it.isNotEmpty() }
    val currentAssignee = editingTask?.assignee?.trim()?.takeIf { it.isNotEmpty() }
    val profileNames = buildList {
        addAll(profiles)
        if (currentAssignee != null && currentAssignee !in profiles) add(currentAssignee)
    }

    fun submit() {
        if (!canSubmit) return
        val draft = KanbanTaskDraft(title, body, priority, lane, assignee, workspaceKind, workspacePath)
        isSaving = true
        localFailure = null
        scope.launch {
            val saved = try {
                onSubmit(draft)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                localFailure = dashboardErrorMessage(e)
                false
            }
            isSaving = false
            if (saved) onDismiss()
        }
    }

    ModalBottomSheet(
        onDismissRequest = { if (!isSaving) onDismiss() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = ConduitColors.Background,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Text(
                text = tr(if (editing) "Edit task" else "New task"),
                color = ConduitColors.TextPrimary,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
            )

            SheetSection(tr("Basics")) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    placeholder = { Text(tr("Title")) },
                    singleLine = true,
                    enabled = !isSaving,
                    colors = sheetFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = body,
                    onValueChange = { body = it },
                    placeholder = { Text(tr("Description")) },
                    minLines = 3,
                    enabled = !isSaving,
                    colors = sheetFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = tr("Priority"),
                    color = ConduitColors.TextSecondary,
                    style = MaterialTheme.typography.labelMedium,
                )
                ComposerChipRow {
                    kanbanPriorityOptions.forEach { option ->
                        ComposerChip(
                            label = tr(option.displayKey),
                            selected = priority == option.value,
                            enabled = !isSaving,
                        ) { priority = option.value }
                    }
                }
            }

            SheetSection(tr("Lands in")) {
                ComposerChipRow {
                    lanes.forEach { presentation ->
                        // A lane Hermes sets itself (Running, Review) is listed
                        // for a task already in it: it can be returned to (so a
                        // stray tap is undoable) but no other locked lane can be
                        // picked, and taskPatch never sends an unchanged status.
                        val current = presentation.rawValue == editingTask?.status
                        ComposerChip(
                            label = tr(presentation.displayName),
                            selected = lane == presentation.rawValue,
                            enabled = !isSaving && (presentation.isManuallySelectable || current),
                        ) {
                            lane = presentation.rawValue
                        }
                    }
                }
            }

            SheetSection(tr("Assignment")) {
                Text(
                    text = tr("Assigned to"),
                    color = ConduitColors.TextSecondary,
                    style = MaterialTheme.typography.labelMedium,
                )
                ComposerChipRow {
                    if (!editing) {
                        ComposerChip(
                            label = trf("Default (%s)", resolvedDefault),
                            selected = assignee == KanbanAssigneeSelection.InheritDefault,
                            enabled = !isSaving,
                        ) { assignee = KanbanAssigneeSelection.InheritDefault }
                        profiles.filter { it != resolvedDefault }.forEach { name ->
                            ComposerChip(
                                label = name,
                                selected = assignee == KanbanAssigneeSelection.Profile(name),
                                enabled = !isSaving,
                            ) { assignee = KanbanAssigneeSelection.Profile(name) }
                        }
                        ComposerChip(
                            label = tr("Parked (won't run)"),
                            selected = assignee == KanbanAssigneeSelection.Parked,
                            enabled = !isSaving,
                        ) { assignee = KanbanAssigneeSelection.Parked }
                    } else {
                        profileNames.forEach { name ->
                            ComposerChip(
                                label = name,
                                selected = assignee == KanbanAssigneeSelection.Profile(name),
                                enabled = !isSaving,
                            ) { assignee = KanbanAssigneeSelection.Profile(name) }
                        }
                        ComposerChip(
                            label = tr("Unassigned"),
                            selected = assignee == KanbanAssigneeSelection.Parked,
                            enabled = !isSaving,
                        ) { assignee = KanbanAssigneeSelection.Parked }
                    }
                }
                if (!editing) {
                    Text(
                        text = trf(
                            "Default uses Hermes' resolved default assignee (%s). Parked leaves the task unassigned so no worker claims it.",
                            resolvedDefault,
                        ),
                        color = ConduitColors.TextSecondary,
                        fontSize = 13.sp,
                    )
                }
            }

            if (!editing) {
                SheetSection(tr("Execution")) {
                    Text(
                        text = tr("Workspace"),
                        color = ConduitColors.TextSecondary,
                        style = MaterialTheme.typography.labelMedium,
                    )
                    ComposerChipRow {
                        KanbanWorkspaceKind.entries.forEach { kind ->
                            val label = tr(kind.displayKey) + (if (kind == boardDefaultKind) tr(" · board default") else "")
                            ComposerChip(
                                label = label,
                                selected = workspaceKind == kind,
                                enabled = !isSaving,
                            ) {
                                workspaceKind = kind
                                workspacePath = kind.pathOverride(workspacePath)
                            }
                        }
                    }
                    if (workspaceKind.allowsPathOverride) {
                        OutlinedTextField(
                            value = workspacePath,
                            onValueChange = { workspacePath = it },
                            placeholder = {
                                Text(
                                    boardDir?.let { trf("Leave empty to inherit %s", it) }
                                        ?: tr("Optional path override"),
                                )
                            },
                            singleLine = true,
                            enabled = !isSaving,
                            keyboardOptions = KeyboardOptions(
                                autoCorrectEnabled = false,
                                capitalization = KeyboardCapitalization.None,
                            ),
                            colors = sheetFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            text = boardDir?.let { trf("Leave empty to inherit the board's project directory: %s", it) }
                                ?: tr("Leave empty to inherit the board's project directory."),
                            color = ConduitColors.TextSecondary,
                            fontSize = 13.sp,
                        )
                    }
                }
            }

            (problem ?: localFailure ?: errorText)?.let { text ->
                Text(text, color = ConduitColors.Attention, fontSize = 14.sp)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(
                    onClick = onDismiss,
                    enabled = !isSaving,
                    modifier = Modifier.weight(1f),
                ) { Text(tr("Cancel")) }
                Button(
                    onClick = { submit() },
                    enabled = canSubmit,
                    modifier = Modifier.weight(1f),
                ) {
                    if (isSaving) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            color = ConduitColors.TextPrimary,
                            strokeWidth = 1.5.dp,
                        )
                    } else {
                        Text(tr(if (editing) "Save changes" else "Create"))
                    }
                }
            }
        }
    }
}

/** A horizontally scrolling row of [ComposerChip]s, as the section's choices need. */
@Composable
private fun ComposerChipRow(content: @Composable () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) { content() }
}

/** One choice's chip, drawn like the board's segment chip: filled when selected. */
@Composable
private fun ComposerChip(label: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    // Disabled is 45% opacity (STYLE.md) — but a selected chip keeps its contrast.
    val alpha = if (!enabled && !selected) 0.45f else 1f
    Text(
        text = label,
        color = (if (selected) ConduitColors.TextPrimary else ConduitColors.TextSecondary).copy(alpha = alpha),
        style = MaterialTheme.typography.labelLarge,
        modifier = Modifier
            .background(
                if (selected) ConduitColors.SurfaceVariant else Color.Transparent,
                RoundedCornerShape(16.dp),
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
    )
}
