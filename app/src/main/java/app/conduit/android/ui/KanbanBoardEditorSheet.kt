package app.conduit.android.ui

import app.conduit.android.data.tr
import app.conduit.android.data.trf
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.text.KeyboardOptions
import app.conduit.android.data.KanbanApi
import app.conduit.android.data.KanbanBoardEditorDraft
import app.conduit.android.data.KanbanBoardInfo
import app.conduit.android.data.KanbanBoardSlugPolicy
import app.conduit.android.data.KanbanBoardWorkspacePresentation
import app.conduit.android.data.KanbanDefaultWorkspace
import app.conduit.android.data.KanbanProject
import app.conduit.android.net.dashboardErrorMessage
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitDropdownMenu
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

/** What the board editor opens on (iOS `KanbanBoardEditorMode`): a new board, or the loaded one's settings. */
@Serializable
sealed interface KanbanBoardEditorTarget {
    @Serializable data object New : KanbanBoardEditorTarget
    @Serializable data class Settings(val board: KanbanBoardInfo) : KanbanBoardEditorTarget
}

/** The Default Workspace picker rows (iOS `KanbanBoardEditorView.WorkspaceRow`). */
private enum class WorkspaceRow { ProjectDefault, None, Custom }

/**
 * New Board and Board Settings (iOS `KanbanBoardEditorView`,
 * KanbanBoardEditorView.swift): one sheet for both, seeded once from the
 * board the server sent, saving only what changed. The slug is derived from
 * the name like Desktop does, may be typed by hand on creation, and is
 * immutable afterwards. Board writes carry no `switch`, so the server's
 * current-board pointer never moves.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KanbanBoardEditorSheet(
    api: KanbanApi?,
    target: KanbanBoardEditorTarget,
    onDismiss: () -> Unit,
    onSaved: (createdSlug: String?) -> Unit,
) {
    val scope = rememberCoroutineScope()
    val isCreate = target is KanbanBoardEditorTarget.New
    val board = (target as? KanbanBoardEditorTarget.Settings)?.board

    var projects by remember(target) { mutableStateOf<List<KanbanProject>>(emptyList()) }
    var name by rememberSaveable(target) { mutableStateOf(board?.name.orEmpty()) }
    var descriptionText by rememberSaveable(target) { mutableStateOf(board?.description.orEmpty()) }
    var projectId by rememberSaveable(target) { mutableStateOf(board?.projectId?.takeIf { it.isNotEmpty() }) }
    var workspaceRow by rememberSaveable(target) { mutableStateOf(WorkspaceRow.None) }
    var customPath by rememberSaveable(target) { mutableStateOf("") }
    var slug by rememberSaveable(target) { mutableStateOf(board?.slug.orEmpty()) }
    var manualSlug by rememberSaveable(target) { mutableStateOf(false) }
    var baseline by rememberSaveable(target, stateSaver = jsonSaver()) { mutableStateOf(board) }
    var seedDraft by rememberSaveable(target, stateSaver = jsonSaver()) {
        mutableStateOf<KanbanBoardEditorDraft?>(null)
    }
    var saving by remember(target) { mutableStateOf(false) }
    var errorMessage by remember(target) { mutableStateOf<String?>(null) }
    var notice by remember(target) { mutableStateOf<String?>(null) }
    var projectPickerOpen by remember { mutableStateOf(false) }
    var workspacePickerOpen by remember { mutableStateOf(false) }

    fun applyWorkspace(workspace: KanbanDefaultWorkspace) {
        when (workspace) {
            KanbanDefaultWorkspace.ProjectDefault -> workspaceRow = WorkspaceRow.ProjectDefault
            KanbanDefaultWorkspace.None -> workspaceRow = WorkspaceRow.None
            is KanbanDefaultWorkspace.Custom -> {
                workspaceRow = WorkspaceRow.Custom
                customPath = workspace.path
            }
        }
    }

    /** The typed row as a workspace choice; Project Default with no project is not a legal wire state. */
    fun chosenWorkspace(): KanbanDefaultWorkspace = when (workspaceRow) {
        WorkspaceRow.ProjectDefault ->
            if (projectId.isNullOrEmpty()) KanbanDefaultWorkspace.None else KanbanDefaultWorkspace.ProjectDefault
        WorkspaceRow.None -> KanbanDefaultWorkspace.None
        WorkspaceRow.Custom -> KanbanDefaultWorkspace.Custom(customPath.trim())
    }

    fun currentDraft(): KanbanBoardEditorDraft =
        KanbanBoardEditorDraft(name.trim(), descriptionText, projectId, chosenWorkspace())

    /** Picking a project follows it by default; dropping it returns to scratch, unless a custom path was typed. */
    fun chooseProject(id: String?) {
        projectId = id
        if (id != null) {
            if (workspaceRow != WorkspaceRow.Custom || customPath.trim().isEmpty()) {
                workspaceRow = WorkspaceRow.ProjectDefault
            }
        } else if (workspaceRow == WorkspaceRow.ProjectDefault) {
            workspaceRow = WorkspaceRow.None
        }
    }

    // The project roster decides whether the board's workdir already follows
    // its project, so the seed waits for it (a failed read seeds without it).
    LaunchedEffect(target) {
        val loaded: List<KanbanProject> = try {
            api?.projects().orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
        projects = loaded
        val initial = board ?: return@LaunchedEffect
        if (seedDraft == null) {
            applyWorkspace(KanbanBoardWorkspacePresentation.derive(initial, loaded))
            name = initial.name.orEmpty()
            descriptionText = initial.description.orEmpty()
            projectId = initial.projectId?.takeIf { it.isNotEmpty() }
            slug = initial.slug
            baseline = initial
            seedDraft = currentDraft()
        }
    }

    val draft = currentDraft()
    val trimmedName = name.trim()
    val resolvedSlug = if (manualSlug) slug.trim() else KanbanBoardSlugPolicy.derivedSlug(name)
    val hasValidSlug = KanbanBoardSlugPolicy.isValid(resolvedSlug)
    val isDirty = seedDraft?.let { it != draft } ?: false
    val canSubmit = if (isCreate) hasValidSlug && trimmedName.isNotEmpty() else isDirty
    val effectiveDirectory = KanbanBoardWorkspacePresentation.previewDirectory(
        chosenWorkspace(), projectId, projects,
    )

    val slugCaption = when {
        isCreate && trimmedName.isNotEmpty() && !hasValidSlug ->
            tr("The slug must be 1-64 lowercase letters or numbers, with hyphens or underscores after the first character.")
        isCreate -> tr("The slug is generated from the name (like Desktop) and cannot be changed after creation.")
        else -> tr("The slug is immutable after creation.")
    }
    val workspaceTitle = when (workspaceRow) {
        WorkspaceRow.ProjectDefault -> tr("Project Default")
        WorkspaceRow.None -> tr("None / Scratch")
        WorkspaceRow.Custom -> tr("Custom Directory…")
    }
    val workspaceCaption = when {
        projectId != null && workspaceRow == WorkspaceRow.ProjectDefault ->
            tr("New tasks mirror the project's primary repository.")
        workspaceRow == WorkspaceRow.None -> tr("New tasks use scratch workspaces.")
        else -> null
    }

    fun submit() {
        val kanban = api
        if (kanban == null) {
            errorMessage = tr("Kanban is not connected.")
            return
        }
        if (saving || !canSubmit) return
        val submitted = draft
        val current = baseline
        val targetSlug = if (manualSlug) slug.trim() else KanbanBoardSlugPolicy.derivedSlug(name)
        saving = true
        errorMessage = null
        notice = null
        if (isCreate) {
            scope.launch {
                try {
                    val created = kanban.createBoard(targetSlug, submitted)
                    saving = false
                    // The caller switches to the new board; that IS the feedback.
                    onSaved(created.slug)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IllegalArgumentException) {
                    saving = false
                    errorMessage = e.message
                } catch (e: Exception) {
                    saving = false
                    errorMessage = boardAdminError(e)
                }
            }
        } else {
            if (current == null) {
                saving = false
                return
            }
            scope.launch {
                try {
                    val updated = kanban.updateBoard(current.slug, current, submitted, projects)
                    saving = false
                    // The authoritative echo becomes the next baseline, and the
                    // workspace rows materialize from it as the seed did.
                    baseline = updated
                    applyWorkspace(KanbanBoardWorkspacePresentation.derive(updated, projects))
                    name = updated.name.orEmpty()
                    descriptionText = updated.description.orEmpty()
                    projectId = updated.projectId?.takeIf { it.isNotEmpty() }
                    seedDraft = currentDraft()
                    notice = tr("Board settings saved.")
                    onSaved(null)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IllegalArgumentException) {
                    saving = false
                    errorMessage = e.message
                } catch (e: Exception) {
                    saving = false
                    errorMessage = boardAdminError(e)
                }
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = { if (!saving) onDismiss() },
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
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = if (isCreate) tr("New Board") else tr("Board Settings"),
                    color = ConduitColors.TextPrimary,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onDismiss, enabled = !saving) {
                    Text(if (isCreate) tr("Cancel") else tr("Close"))
                }
                Button(onClick = { submit() }, enabled = canSubmit && !saving) {
                    if (saving) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            color = ConduitColors.TextPrimary,
                            strokeWidth = 1.5.dp,
                        )
                    } else {
                        Text(if (isCreate) tr("Create") else tr("Save"))
                    }
                }
            }

            SheetSection("Basics") {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it; errorMessage = null },
                    placeholder = { Text(tr("Name")) },
                    singleLine = true,
                    enabled = !saving,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words),
                    colors = sheetFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (isCreate) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = tr("Edit slug manually"),
                            color = ConduitColors.TextPrimary,
                            fontSize = 15.sp,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(
                            checked = manualSlug,
                            onCheckedChange = { manualSlug = it },
                            enabled = !saving,
                            colors = accentSwitchColors(),
                        )
                    }
                    if (manualSlug) {
                        OutlinedTextField(
                            value = slug,
                            onValueChange = { slug = it },
                            placeholder = { Text(tr("Slug")) },
                            singleLine = true,
                            enabled = !saving,
                            isError = slug.isNotEmpty() && !hasValidSlug,
                            colors = sheetFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        Text(trf("Slug: %s", resolvedSlug), color = ConduitColors.TextSecondary, fontSize = 13.sp)
                    }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(tr("Slug"), color = ConduitColors.TextSecondary, fontSize = 15.sp)
                        Spacer(Modifier.weight(1f))
                        Text(board?.slug.orEmpty(), color = ConduitColors.TextPrimary, fontSize = 15.sp)
                    }
                }
                OutlinedTextField(
                    value = descriptionText,
                    onValueChange = { descriptionText = it; errorMessage = null },
                    placeholder = { Text(tr("Board description")) },
                    minLines = 3,
                    enabled = !saving,
                    colors = sheetFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(slugCaption, color = ConduitColors.TextSecondary, fontSize = 13.sp)
            }

            SheetSection("Project") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(tr("Project"), color = ConduitColors.TextSecondary, fontSize = 15.sp)
                    Spacer(Modifier.weight(1f))
                    Box {
                        TextButton(enabled = !saving, onClick = { projectPickerOpen = true }) {
                            Text(
                                projectId?.let { id -> projects.firstOrNull { it.id == id }?.name ?: id }
                                    ?: tr("No Project"),
                            )
                        }
                        ConduitDropdownMenu(expanded = projectPickerOpen, onDismissRequest = { projectPickerOpen = false }) {
                            DropdownMenuItem(
                                text = { Text(tr("No Project")) },
                                onClick = { projectPickerOpen = false; chooseProject(null) },
                            )
                            projects.forEach { project ->
                                DropdownMenuItem(
                                    text = { Text(project.name) },
                                    onClick = { projectPickerOpen = false; chooseProject(project.id) },
                                )
                            }
                        }
                    }
                }
                if (projects.isEmpty()) {
                    Text(
                        text = tr("No projects on this server yet — the board stays unscoped (scratch workspaces)."),
                        color = ConduitColors.TextSecondary,
                        fontSize = 13.sp,
                    )
                }
            }

            SheetSection("Default Workspace") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(tr("Default Workspace"), color = ConduitColors.TextSecondary, fontSize = 15.sp)
                    Spacer(Modifier.weight(1f))
                    Box {
                        TextButton(enabled = !saving, onClick = { workspacePickerOpen = true }) {
                            Text(workspaceTitle)
                        }
                        ConduitDropdownMenu(expanded = workspacePickerOpen, onDismissRequest = { workspacePickerOpen = false }) {
                            // With a project selected, Scratch is not a legal
                            // combination upstream (the project's repo is
                            // mirrored), so the row is not offered.
                            if (projectId != null) {
                                DropdownMenuItem(
                                    text = { Text(tr("Project Default")) },
                                    onClick = { workspacePickerOpen = false; workspaceRow = WorkspaceRow.ProjectDefault },
                                )
                            } else {
                                DropdownMenuItem(
                                    text = { Text(tr("None / Scratch")) },
                                    onClick = { workspacePickerOpen = false; workspaceRow = WorkspaceRow.None },
                                )
                            }
                            DropdownMenuItem(
                                text = { Text(tr("Custom Directory…")) },
                                onClick = { workspacePickerOpen = false; workspaceRow = WorkspaceRow.Custom },
                            )
                        }
                    }
                }
                if (workspaceRow == WorkspaceRow.Custom) {
                    OutlinedTextField(
                        value = customPath,
                        onValueChange = { customPath = it },
                        placeholder = { Text(tr("Absolute directory path")) },
                        singleLine = true,
                        enabled = !saving,
                        colors = sheetFieldColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                workspaceCaption?.let { Text(it, color = ConduitColors.TextSecondary, fontSize = 13.sp) }
            }

            if (effectiveDirectory != null) {
                SheetSection("Effective Directory") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            ConduitIcons.Folder,
                            contentDescription = null,
                            tint = ConduitColors.Accent,
                            modifier = Modifier.size(15.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(effectiveDirectory, color = ConduitColors.TextSecondary, fontSize = 13.sp)
                    }
                }
            }

            errorMessage?.let { Text(it, color = ConduitColors.Attention, fontSize = 14.sp) }
            notice?.let { Text(it, color = ConduitColors.Success, fontSize = 13.sp) }
        }
    }
}

/** A board write's failure, worded for people (iOS `UserFacingError.message`). */
private fun boardAdminError(e: Throwable): String = dashboardErrorMessage(e)

/**
 * The board actions menu (iOS `KanbanView.standardBoardHeader`'s ellipsis):
 * Board Settings… and New Board… only. Archive, Orchestration Settings,
 * Profiles, Nudge and bulk selection are separate jobs.
 */
@Composable
internal fun KanbanBoardActionsMenu(
    board: KanbanBoardInfo?,
    enabled: Boolean,
    onBoardSettings: (KanbanBoardInfo) -> Unit,
    onNewBoard: () -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    Box {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clickable(enabled = enabled, onClick = { open = true }),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                ConduitIcons.Ellipsis,
                contentDescription = tr("Kanban board actions"),
                tint = if (enabled) ConduitColors.TextPrimary else ConduitColors.TextSecondary,
                modifier = Modifier.size(18.dp),
            )
        }
        ConduitDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text(tr("Board Settings…")) },
                enabled = board != null,
                leadingIcon = { Icon(ConduitIcons.Sliders, contentDescription = null) },
                onClick = {
                    open = false
                    board?.let(onBoardSettings)
                },
            )
            DropdownMenuItem(
                text = { Text(tr("New Board…")) },
                leadingIcon = { Icon(ConduitIcons.PlusSquare, contentDescription = null) },
                onClick = {
                    open = false
                    onNewBoard()
                },
            )
        }
    }
}
