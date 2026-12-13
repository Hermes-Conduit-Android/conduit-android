package app.conduit.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.CreateNewFolder
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextFieldDefaults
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.proto.ProjectSummary
import app.conduit.android.proto.WorkspaceEntry
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitEmptyState
import app.conduit.android.ui.theme.ConduitHairlineDivider
import app.conduit.android.ui.theme.ConduitRadius
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.ConduitSheetHeader
import app.conduit.android.ui.theme.ConduitSpacing
import app.conduit.android.ui.theme.SettingsNoticeBanner
import kotlinx.coroutines.launch

/**
 * New Project sheet using `ConduitSheetHeader`, `ConduitSettingsCard`,
 * `ConduitAccentButton`, and `Icons.Rounded.*` while preserving multi-folder creation and
 * remote host browsing via [ProjectFolderPickerSheet].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProjectCreateSheet(
    viewModel: ProjectsViewModel,
    onDismiss: () -> Unit,
    onCreated: (ProjectSummary) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var name by rememberSaveable { mutableStateOf("") }
    var folders by rememberSaveable(stateSaver = jsonSaver()) { mutableStateOf<List<String>>(emptyList()) }
    var folderPickerOpen by rememberSaveable { mutableStateOf(false) }
    var isCreating by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    val clash = viewModel.creationProblem(name, folders)
    val canCreate = name.trim().isNotEmpty() && folders.isNotEmpty() && !isCreating && clash == null

    val pickerRoot = viewModel.state.value.projects
        .firstOrNull { it.isHome }
        ?.primaryPath
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: "~"

    fun create() {
        if (!canCreate) return
        isCreating = true
        message = null
        scope.launch {
            when (val outcome = viewModel.createProject(name, folders)) {
                is ProjectCreateOutcome.Created -> onCreated(outcome.project)
                is ProjectCreateOutcome.Failed -> {
                    isCreating = false
                    message = outcome.message ?: tr("Hermes could not create this project.")
                }
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = { if (!isCreating) onDismiss() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = ConduitColors.Background,
    ) {
        Column(modifier = Modifier.fillMaxWidth().navigationBarsPadding()) {
            ConduitSheetHeader(
                title = tr("New Project"),
                onDismiss = { if (!isCreating) onDismiss() },
                dismissLabel = tr("Cancel"),
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                SheetSection(tr("Name")) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it; message = null },
                        placeholder = { Text(tr("e.g. Skunkworks")) },
                        singleLine = true,
                        enabled = !isCreating,
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words),
                        colors = sheetFieldColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = tr("Name a workspace and add one or more folders."),
                        color = ConduitColors.TextSecondary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(tr("Profile"), color = ConduitColors.TextSecondary, style = MaterialTheme.typography.bodyMedium)
                        Spacer(Modifier.weight(1f))
                        Text(
                            text = profileDisplayName(viewModel.currentProfile),
                            color = ConduitColors.TextPrimary,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    Text(
                        text = tr("New projects go to the profile in use. To make one in another profile, switch to it first."),
                        color = ConduitColors.TextSecondary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }

                SheetSection(tr("Folders")) {
                    if (folders.isEmpty()) {
                        Text(
                            text = tr("No folders added yet."),
                            color = ConduitColors.TextSecondary,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    folders.forEachIndexed { index, folder ->
                        if (index > 0) ConduitHairlineDivider(insetStart = 0.dp, insetEnd = 0.dp)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Rounded.Folder,
                                contentDescription = null,
                                tint = ConduitColors.Aura,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = folder,
                                color = ConduitColors.TextPrimary,
                                style = MaterialTheme.typography.bodyMedium,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Spacer(Modifier.width(8.dp))
                            if (!isCreating) {
                                Box(
                                    modifier = Modifier
                                        .size(34.dp)
                                        .clip(CircleShape)
                                        .clickable(role = Role.Button) {
                                            folders = folders.filterNot { it == folder }
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = trf("Remove %s", folder),
                                        tint = ConduitColors.TextSecondary,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        }
                    }
                    ConduitAccentButton(
                        label = tr("Add folder"),
                        icon = Icons.Rounded.Add,
                        style = AccentButtonStyle.TONAL,
                        enabled = !isCreating,
                        onClick = { message = null; folderPickerOpen = true },
                    )
                }

                (clash ?: message)?.let { text ->
                    SettingsNoticeBanner(message = text)
                }

                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ConduitAccentButton(
                        label = tr("Cancel"),
                        style = AccentButtonStyle.TONAL,
                        enabled = !isCreating,
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f),
                    )
                    if (isCreating) {
                        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                color = ConduitColors.Accent,
                                strokeWidth = 2.dp,
                            )
                        }
                    } else {
                        ConduitAccentButton(
                            label = tr("Create"),
                            style = AccentButtonStyle.PRIMARY,
                            enabled = canCreate,
                            onClick = { create() },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }

    if (folderPickerOpen) {
        ProjectFolderPickerSheet(
            viewModel = viewModel,
            rootPath = pickerRoot,
            onChoose = { folder ->
                if (!folders.contains(folder)) folders = folders + folder
                folderPickerOpen = false
            },
            onDismiss = { folderPickerOpen = false },
        )
    }
}

@Composable
internal fun SheetSection(title: String, content: @Composable () -> Unit) {
    ConduitSettingsCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = ConduitRadius.SettingsCard,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = tr(title),
                color = ConduitColors.TextSecondary,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
            )
            content()
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun sheetFieldColors() = TextFieldDefaults.colors(
    focusedContainerColor = Color.Transparent,
    unfocusedContainerColor = Color.Transparent,
    disabledContainerColor = Color.Transparent,
    focusedTextColor = ConduitColors.TextPrimary,
    unfocusedTextColor = ConduitColors.TextPrimary,
    focusedIndicatorColor = ConduitColors.Accent,
    unfocusedIndicatorColor = ConduitColors.overlay(0.18f),
    focusedPlaceholderColor = ConduitColors.TextSecondary,
    unfocusedPlaceholderColor = ConduitColors.TextSecondary,
    cursorColor = ConduitColors.Accent,
)

/**
 * Remote Hermes host folder browser (`ProjectFolderPickerSheet`) restyled with
 * [ConduitSheetHeader], [ConduitSettingsCard], [ConduitAccentButton], and `Icons.Rounded.*`.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProjectFolderPickerSheet(
    viewModel: ProjectsViewModel,
    rootPath: String,
    onChoose: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var currentPath by rememberSaveable { mutableStateOf("") }
    var entries by remember { mutableStateOf<List<WorkspaceEntry>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var asksFolderName by rememberSaveable { mutableStateOf(false) }
    var newFolderName by rememberSaveable { mutableStateOf("") }

    val settled = currentPath.isNotEmpty() && currentPath != "~"
    val parent = parentWorkspacePath(currentPath)
    val homeListsEmpty = currentPath == "~" && !isLoading && errorMessage == null && entries.isEmpty()

    fun open(path: String) {
        scope.launch {
            isLoading = true
            errorMessage = null
            val listing = viewModel.folders(path)
            if (listing.error != null) {
                errorMessage = listing.error
                if (currentPath.isEmpty()) entries = emptyList()
            } else {
                entries = listing.entries
                currentPath = listedFolder(path, listing.entries)
            }
            isLoading = false
        }
    }

    LaunchedEffect(rootPath) { open(currentPath.ifEmpty { rootPath }) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = ConduitColors.Background,
    ) {
        Column(modifier = Modifier.fillMaxWidth().navigationBarsPadding()) {
            ConduitSheetHeader(
                title = tr("Choose Folder"),
                subtitle = currentPath.takeIf { it.isNotBlank() },
                onDismiss = onDismiss,
                dismissLabel = tr("Cancel"),
            )
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when {
                    isLoading -> Row(
                        modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            color = ConduitColors.Accent,
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(10.dp))
                        Text(tr("Loading folders…"), color = ConduitColors.TextSecondary, style = MaterialTheme.typography.bodyMedium)
                    }
                    errorMessage != null -> {
                        if (currentPath.isEmpty()) {
                            ConduitEmptyState(
                                icon = Icons.Rounded.FolderOff,
                                title = tr("Folder unavailable"),
                                description = errorMessage.orEmpty(),
                            )
                        } else {
                            SettingsNoticeBanner(message = errorMessage.orEmpty())
                        }
                    }
                    else -> {
                        val dirs = entries.filter { it.isDirectory }
                        if (parent != null || dirs.isNotEmpty() || settled) {
                            ConduitSettingsCard(modifier = Modifier.fillMaxWidth()) {
                                Column(modifier = Modifier.fillMaxWidth()) {
                                    var rowIndex = 0
                                    parent?.let { enclosing ->
                                        FolderPickerRow(
                                            label = tr("Enclosing Folder"),
                                            icon = Icons.AutoMirrored.Rounded.ArrowBack,
                                            iconTint = ConduitColors.TextSecondary,
                                            showChevron = false,
                                            onClick = { open(enclosing) },
                                        )
                                        rowIndex++
                                    }
                                    dirs.forEach { entry ->
                                        if (rowIndex > 0) ConduitHairlineDivider(insetStart = 44.dp, insetEnd = 14.dp)
                                        FolderPickerRow(
                                            label = entry.name,
                                            icon = Icons.Rounded.Folder,
                                            iconTint = ConduitColors.Accent,
                                            showChevron = true,
                                            onClick = { open(entry.path) },
                                        )
                                        rowIndex++
                                    }
                                    if (settled) {
                                        if (rowIndex > 0) ConduitHairlineDivider(insetStart = 44.dp, insetEnd = 14.dp)
                                        FolderPickerRow(
                                            label = tr("New Folder"),
                                            icon = Icons.Rounded.CreateNewFolder,
                                            iconTint = ConduitColors.Accent,
                                            showChevron = false,
                                            onClick = {
                                                newFolderName = ""
                                                asksFolderName = true
                                            },
                                        )
                                    }
                                }
                            }
                        }
                        if (homeListsEmpty) {
                            Text(
                                text = tr("Your Hermes host's home folder has no folders. Type a folder's path instead."),
                                color = ConduitColors.TextSecondary,
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    ConduitAccentButton(
                        label = tr("Cancel"),
                        style = AccentButtonStyle.TONAL,
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f),
                    )
                    ConduitAccentButton(
                        label = tr("Choose"),
                        style = AccentButtonStyle.PRIMARY,
                        enabled = settled && !isLoading,
                        onClick = { onChoose(currentPath) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }

    if (asksFolderName) {
        AlertDialog(
            onDismissRequest = { asksFolderName = false },
            shape = RoundedCornerShape(24.dp),
            containerColor = MaterialTheme.colorScheme.surface,
            title = { Text(tr("New Folder"), style = MaterialTheme.typography.titleMedium) },
            text = {
                OutlinedTextField(
                    value = newFolderName,
                    onValueChange = { newFolderName = it },
                    placeholder = { Text(tr("Name")) },
                    singleLine = true,
                    colors = sheetFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val folder = currentPath
                        val name = newFolderName.trim()
                        asksFolderName = false
                        if (name.isNotEmpty()) {
                            scope.launch {
                                val made = viewModel.makeFolder(folder, name)
                                if (made != null) open(made) else open(folder)
                            }
                        }
                    },
                    enabled = newFolderName.trim().isNotEmpty(),
                ) {
                    Text(
                        text = tr("Create"),
                        color = if (newFolderName.trim().isNotEmpty()) ConduitColors.Accent else ConduitColors.TextSecondary,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { asksFolderName = false }) {
                    Text(tr("Cancel"), color = ConduitColors.TextSecondary)
                }
            },
        )
    }
}

@Composable
private fun FolderPickerRow(
    label: String,
    icon: ImageVector,
    iconTint: Color,
    showChevron: Boolean,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(18.dp))
        Text(
            text = tr(label),
            color = ConduitColors.TextPrimary,
            style = MaterialTheme.typography.bodyLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (showChevron) {
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = ConduitColors.TextTertiary,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/** The folder above [path] (iOS `AppState.parentWorkspacePath`). */
internal fun parentWorkspacePath(path: String): String? {
    val trimmed = path.trim().trimEnd('/')
    if (trimmed.isEmpty() || trimmed == "~") return null
    val index = trimmed.lastIndexOf('/')
    return when {
        index == 0 -> "/"
        index < 0 -> "~"
        else -> trimmed.substring(0, index)
    }
}

/**
 * The folder a listing of [asked] showed: for the host's home folder, its
 * own path once Hermes names an entry in it, so a project keeps a real path
 * (iOS `AppState.listedFolder`, AppState+Projects.swift:575-583).
 */
internal fun listedFolder(asked: String, entries: List<WorkspaceEntry>): String {
    if (asked != "~") return asked
    val first = entries.firstOrNull() ?: return asked
    return parentWorkspacePath(first.path) ?: asked
}
