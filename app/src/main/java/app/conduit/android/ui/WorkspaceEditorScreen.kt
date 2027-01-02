package app.conduit.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.conduit.android.data.WorkspaceDocument
import app.conduit.android.data.WorkspaceListing
import app.conduit.android.data.WorkspacePaths
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.net.dashboardErrorMessage
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ClampedFontScale
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitRadius
import app.conduit.android.ui.theme.ConduitSectionHeader
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.ConduitSheetHeader
import app.conduit.android.ui.theme.ConduitSpacing
import kotlinx.coroutines.CancellationException

/** A text file's plain editor over the Folder screen (iOS `WorkspaceFileSheet` while editing). */
@Composable
internal fun WorkspaceEditorScreen(editor: WorkspaceEditor, edits: WorkspaceEditsViewModel) {
    Dialog(
        onDismissRequest = { edits.closeEditor() },
        properties = DialogProperties(
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .background(ConduitColors.Background)
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding(),
        ) {
            ClampedFontScale {
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    WorkspaceDialogButton(tr("Cancel"), enabled = !editor.saving) { edits.closeEditor() }
                    Text(
                        text = editor.entry.name,
                        color = ConduitColors.TextPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.weight(1f),
                    )
                    WorkspaceDialogButton(
                        text = if (editor.saving) tr("Saving…") else tr("Save"),
                        color = ConduitColors.Accent,
                        enabled = editor.hasChanges && !editor.saving,
                    ) { edits.save() }
                }
            }
            HorizontalDivider(color = ConduitColors.overlay(0.12f))
            editor.error?.let { message ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(ConduitColors.Destructive.copy(alpha = 0.12f))
                        .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(ConduitIcons.WarningTriangle, null, Modifier.size(18.dp), tint = ConduitColors.Destructive)
                    Text(message, color = ConduitColors.TextPrimary, style = MaterialTheme.typography.bodyMedium)
                }
            }
            BasicTextField(
                state = editor.text,
                textStyle = TextStyle(color = ConduitColors.TextPrimary, fontSize = 13.sp, fontFamily = FontFamily.Monospace),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
                cursorBrush = SolidColor(ConduitColors.Accent),
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .semantics { contentDescription = editor.entry.name },
            )
        }
    }

    if (editor.conflict != null) {
        WorkspaceAlert(
            title = tr("This file changed on your Hermes host"),
            message = editor.entry.name + "\n" + tr("It changed after you opened it. Replace it with your version, or keep editing and copy what you need."),
            confirm = tr("Replace It"),
            dismiss = tr("Keep Editing"),
            onConfirm = { edits.save(replacing = true) },
            onDismiss = editor::keepEditing,
        )
    }
    if (editor.confirmsDiscard) {
        WorkspaceAlert(
            title = tr("Discard unsaved changes?"),
            message = editor.entry.name,
            confirm = tr("Discard Draft"),
            dismiss = tr("Keep Editing"),
            onConfirm = { edits.closeEditor(discarding = true) },
            onDismiss = editor::keepEditing,
        )
    }
}

/** The open question about a folder or file, and what came of the last change. */
@Composable
internal fun WorkspaceEditDialogs(edits: WorkspaceEditsViewModel) {
    when (val asked = edits.dialog) {
        is WorkspaceDialog.Create -> WorkspaceNameDialog(
            edits = edits,
            title = if (asked.isDirectory) tr("New Folder") else tr("New File"),
            detail = asked.folder,
            initialName = "",
            confirm = tr("Create"),
        )
        is WorkspaceDialog.Rename -> WorkspaceNameDialog(edits, tr("Rename"), null, asked.entry.name, tr("Rename"))
        is WorkspaceDialog.Move -> WorkspaceMoveSheet(edits, asked)
        is WorkspaceDialog.Delete -> WorkspaceAlert(
            title = trf("Delete %s?", asked.entry.name),
            message = if (asked.entry.isDirectory) {
                tr("The folder and everything in it are deleted from your Hermes host. This can't be undone.") + "\n\n" +
                    tr("That includes anything Conduit doesn't list, such as .git, build folders and files that hold keys.")
            } else {
                tr("The file is deleted from your Hermes host. This can't be undone.")
            },
            confirm = tr("Delete"),
            dismiss = tr("Cancel"),
            enabled = !edits.busy,
            onConfirm = { edits.confirm() },
            onDismiss = edits::dismissDialog,
        )
        null -> Unit
    }
    edits.upload?.let { WorkspaceUploadDialog(it, edits::stopUpload) }
    edits.notice?.let { notice ->
        WorkspaceAlert(notice.title, notice.message, tr("OK"), edits::dismissNotice, edits::dismissNotice)
    }
}

/** How far an upload is. Only Stop closes it, so nobody leaves the screen and ends it unawares. */
@Composable
private fun WorkspaceUploadDialog(upload: WorkspaceUpload, onStop: () -> Unit) {
    AlertDialog(
        onDismissRequest = {},
        shape = RoundedCornerShape(24.dp),
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(tr("Uploading files…"), style = MaterialTheme.typography.titleMedium) },
        text = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator(Modifier.size(20.dp), color = ConduitColors.Accent, strokeWidth = 2.dp)
                Text(trf("%s of %s", upload.current, upload.total))
            }
        },
        confirmButton = { WorkspaceDialogButton(tr("Stop"), ConduitColors.Destructive, onClick = onStop) },
    )
}

/** A name for a new entry or a rename. A refusal keeps it open with what was typed. */
@Composable
private fun WorkspaceNameDialog(
    edits: WorkspaceEditsViewModel,
    title: String,
    detail: String?,
    initialName: String,
    confirm: String,
) {
    var draft by rememberSaveable { mutableStateOf(initialName) }
    val focus = remember { FocusRequester() }
    val ready = WorkspaceDocument.validName(draft) != null && !edits.busy
    AlertDialog(
        onDismissRequest = edits::dismissDialog,
        shape = RoundedCornerShape(24.dp),
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(title, style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                detail?.let { Text(it, color = ConduitColors.TextSecondary, style = MaterialTheme.typography.bodySmall) }
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    placeholder = { Text(tr("Name")) },
                    singleLine = true,
                    enabled = !edits.busy,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None, autoCorrectEnabled = false),
                    colors = editorFieldColors(),
                    modifier = Modifier.fillMaxWidth().focusRequester(focus),
                )
                edits.dialogError?.let { WorkspaceDialogError(it) }
            }
        },
        confirmButton = {
            WorkspaceDialogButton(confirm, ConduitColors.Accent, enabled = ready) { edits.confirm(draft) }
        },
        dismissButton = { WorkspaceDialogButton(tr("Cancel"), enabled = !edits.busy, onClick = edits::dismissDialog) },
    )
    LaunchedEffect(Unit) { focus.requestFocus() }
}

/** Where to move an entry: the open folder's folders, one level at a time (iOS `WorkspaceMoveSheet`). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WorkspaceMoveSheet(edits: WorkspaceEditsViewModel, asked: WorkspaceDialog.Move) {
    val target = asked.target
    val folder = asked.folder
    // Made anew for each folder, so a late answer never shows as another folder's.
    var listing by remember(asked, folder) { mutableStateOf<WorkspaceListing?>(null) }
    var failure by remember(asked, folder) { mutableStateOf<String?>(null) }
    LaunchedEffect(asked, folder) {
        try {
            listing = target.api.list(target.root, folder, target.profile)
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            failure = dashboardErrorMessage(t)
        }
    }
    val folders = listing?.entries.orEmpty().filter {
        it.isDirectory && WorkspacePaths.isExact(it.path) && !WorkspacePaths.isIn(it.path, asked.entry.path)
    }
    ModalBottomSheet(
        onDismissRequest = edits::dismissDialog,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true, confirmValueChange = { !edits.busy }),
        containerColor = ConduitColors.Background,
        shape = RoundedCornerShape(topStart = ConduitRadius.Sheet, topEnd = ConduitRadius.Sheet),
    ) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 16.dp)) {
            ConduitSheetHeader(title = trf("Move %s", asked.entry.name), onDismiss = edits::dismissDialog)
            Column(
                Modifier.weight(1f, fill = false).padding(horizontal = ConduitSpacing.ScreenHorizontal, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    folder,
                    color = ConduitColors.TextSecondary,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.StartEllipsis,
                )
                if (WorkspacePaths.normalized(folder) != WorkspacePaths.normalized(target.top)) {
                    ConduitAccentButton(
                        label = tr("Up One Folder"),
                        onClick = { edits.browse(WorkspacePaths.parent(folder) ?: target.top) },
                        style = AccentButtonStyle.TONAL,
                        icon = Icons.Rounded.ArrowUpward,
                        enabled = !edits.busy,
                    )
                }
                ConduitSectionHeader(tr("Folders"), horizontalPadding = 2.dp)
                ConduitSettingsCard(Modifier.weight(1f, fill = false).fillMaxWidth(), cornerRadius = ConduitRadius.SettingsCard) {
                    if (folders.isEmpty()) {
                        Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                            if (listing == null && failure == null) {
                                CircularProgressIndicator(Modifier.size(22.dp), color = ConduitColors.Accent, strokeWidth = 2.dp)
                            } else {
                                Text(
                                    failure ?: tr("No folders here."),
                                    color = ConduitColors.TextSecondary,
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                    } else LazyColumn {
                        items(folders, key = { it.path }) { child ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = !edits.busy, role = Role.Button) { edits.browse(child.path) }
                                    .heightIn(min = 48.dp)
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Icons.Rounded.Folder, null, Modifier.size(20.dp), tint = ConduitColors.Accent)
                                Text(
                                    child.name,
                                    color = ConduitColors.TextPrimary,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Icon(
                                    Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(18.dp),
                                    tint = ConduitColors.TextTertiary,
                                )
                            }
                        }
                    }
                }
                if (listing?.truncated == true) WorkspaceNote(tr(CUT_FOLDERS))
                edits.dialogError?.let { WorkspaceDialogError(it) }
            }
            // Hermes' own listing means the plugin, which makes the move, is off.
            if (listing?.fromPlugin != false) {
                ConduitAccentButton(
                    label = tr("Move Here"),
                    onClick = { edits.confirm() },
                    enabled = listing != null && !edits.busy && WorkspacePaths.canMove(asked.entry.path, folder),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = ConduitSpacing.ScreenHorizontal),
                )
            }
        }
    }
}

/** Why the host refused, spoken as it appears. */
@Composable
private fun WorkspaceDialogError(message: String) {
    Text(
        message,
        color = ConduitColors.Destructive,
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

/** A question whose first answer can't be undone, or without [dismiss] a plain notice. */
@Composable
private fun WorkspaceAlert(
    title: String,
    message: String,
    confirm: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    dismiss: String? = null,
    enabled: Boolean = true,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        containerColor = MaterialTheme.colorScheme.surface,
        title = {
            Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
        },
        text = { Text(message, Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = {
            WorkspaceDialogButton(confirm, if (dismiss == null) ConduitColors.Accent else ConduitColors.Destructive, enabled, onConfirm)
        },
        dismissButton = if (dismiss == null) null else {
            { WorkspaceDialogButton(dismiss, enabled = enabled, onClick = onDismiss) }
        },
    )
}

@Composable
private fun WorkspaceDialogButton(
    text: String,
    color: Color = ConduitColors.TextSecondary,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    TextButton(onClick = onClick, enabled = enabled) {
        Text(
            text = text,
            color = if (enabled) color else ConduitColors.TextSecondary.copy(alpha = 0.5f),
            fontWeight = FontWeight.SemiBold,
        )
    }
}
