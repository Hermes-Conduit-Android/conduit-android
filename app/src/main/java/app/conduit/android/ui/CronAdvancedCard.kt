package app.conduit.android.ui

import app.conduit.android.data.CronDeliveryTarget
import app.conduit.android.data.CronJobDraft
import app.conduit.android.data.CronMonitorMode
import app.conduit.android.data.tr
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Book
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.conduit.android.ui.theme.ConduitColors

/**
 * The editor's Advanced card (iOS `CronJobEditorSheet.advancedSection`):
 * script, run mode, change monitor, skills and continuity, folded away so
 * the everyday form stays the same. The summary is named even folded, since
 * what can hold the job back or carry into it matters.
 */
@Composable
internal fun CronAdvancedCard(
    draft: CronJobDraft,
    enabled: Boolean,
    supportsAdvancedRun: Boolean,
    installedSkills: List<String>?,
    skillsFailed: Boolean,
    onChange: (CronJobDraft) -> Unit,
    onLoadSkills: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    var skillsOpen by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(20.dp)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(ConduitColors.overlay(0.05f), shape)
            .border(0.5.dp, ConduitColors.overlay(0.07f), shape)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled) { expanded = !expanded }
                .padding(vertical = 2.dp),
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = tr("Advanced"),
                    color = ConduitColors.TextPrimary,
                    fontSize = 16.sp,
                    lineHeight = 21.sp,
                    fontWeight = FontWeight.Medium,
                )
                cronAdvancedSummary(draft)?.let {
                    Text(it, color = ConduitColors.TextSecondary, fontSize = 13.sp, lineHeight = 17.sp)
                }
            }
            Icon(
                if (expanded) ConduitIcons.ChevronDown else ConduitIcons.ChevronRight,
                contentDescription = tr("Advanced"),
                tint = ConduitColors.TextSecondary,
                modifier = Modifier.size(14.dp),
            )
        }

        if (expanded) {
            CronPickerRow(
                label = "Run",
                selected = draft.runsAgent,
                options = listOf(
                    true to tr("Agent with a pre-run script"),
                    false to tr("Script only"),
                ),
                enabled = enabled,
                onSelect = { runsAgent ->
                    onChange(draft.copy(runsAgent = runsAgent, deliver = CronDeliveryTarget.deliverForRunMode(draft.deliver, runsAgent)))
                },
            )
            OutlinedTextField(
                value = draft.script,
                onValueChange = { onChange(draft.copy(script = it)) },
                label = { Text(tr("Script")) },
                singleLine = true,
                enabled = enabled,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                ),
                colors = editorFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            SectionFootnote(
                tr("A file in Hermes' scripts folder. Its output is added to the prompt, or sent as the message when there's no agent."),
            )
            if (supportsAdvancedRun && draft.runsAgent) {
                CronPickerRow(
                    label = "Change monitor",
                    selected = draft.monitorMode,
                    options = listOf(
                        CronMonitorMode.NONE to tr("None"),
                        CronMonitorMode.SCRIPT to tr("Script"),
                        CronMonitorMode.URL to "URL",
                    ),
                    enabled = enabled,
                    onSelect = { mode -> onChange(draft.copy(monitorMode = mode)) },
                )
                when (draft.monitorMode) {
                    CronMonitorMode.NONE -> Unit
                    CronMonitorMode.SCRIPT -> {
                        OutlinedTextField(
                            value = draft.monitorScript,
                            onValueChange = { onChange(draft.copy(monitorScript = it)) },
                            label = { Text(tr("Script")) },
                            singleLine = true,
                            enabled = enabled,
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.None,
                                autoCorrectEnabled = false,
                            ),
                            colors = editorFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        SectionFootnote(tr("The monitor runs first, and the bot runs only when its output changes."))
                    }
                    CronMonitorMode.URL -> {
                        OutlinedTextField(
                            value = draft.monitorUrl,
                            onValueChange = { onChange(draft.copy(monitorUrl = it)) },
                            label = { Text("URL") },
                            singleLine = true,
                            enabled = enabled,
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Uri,
                                capitalization = KeyboardCapitalization.None,
                                autoCorrectEnabled = false,
                            ),
                            colors = editorFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        SectionFootnote(tr("The monitor runs first, and the bot runs only when its output changes."))
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = tr("Use the previous run's output"),
                        color = ConduitColors.TextPrimary,
                        fontSize = 15.sp,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = draft.continuity,
                        enabled = enabled,
                        onCheckedChange = { on -> onChange(draft.copy(continuity = on)) },
                        colors = accentSwitchColors(),
                    )
                }
                SectionFootnote(tr("Each run sees what the last one reported, so it can avoid repeats."))
            } else if (!supportsAdvancedRun && draft.runsAgent) {
                SectionFootnote(tr("Change monitors and using the previous run's output need Hermes 0.21.6 or later."))
            }
            if (draft.runsAgent) {
                CronLinkRow(
                    label = "Skills",
                    value = if (draft.skills.isEmpty()) tr("None") else draft.skills.joinToString(", "),
                    enabled = enabled,
                ) {
                    skillsOpen = true
                }
            }
        }
    }

    if (skillsOpen) {
        CronSkillsSheet(
            selection = draft.skills,
            installed = installedSkills,
            failed = skillsFailed,
            onLoad = onLoadSkills,
            onChange = { onChange(draft.copy(skills = it)) },
            onDismiss = { skillsOpen = false },
        )
    }
}

/** iOS `advancedSummary`: what the folded card says is on, or "Script only". */
private fun cronAdvancedSummary(draft: CronJobDraft): String? {
    if (!draft.runsAgent) return tr("Script only")
    val parts = buildList {
        if (draft.script.trim().isNotEmpty()) add(tr("Script"))
        if (draft.skills.isNotEmpty()) add(tr("Skills"))
        if (draft.monitorMode != CronMonitorMode.NONE) add(tr("Monitor"))
        if (draft.continuity) add(tr("Continuity"))
    }
    return if (parts.isEmpty()) null else parts.joinToString(" · ")
}

/**
 * The job's attached skills (iOS `CronSkillsPicker`): the profile's
 * installed ones with any the job names that the list doesn't (a skill since
 * removed) kept as rows, searched and switched on.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CronSkillsSheet(
    selection: List<String>,
    installed: List<String>?,
    failed: Boolean,
    onLoad: () -> Unit,
    onChange: (List<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { onLoad() }
    // The job's skills as the picker opened: a row stays to switch back on
    // after it's turned off, even when the list doesn't have it.
    val attached = remember { selection.toList() }
    val choices = remember(installed, selection, attached) {
        ((installed ?: emptyList()) + attached + selection).filter { it.isNotEmpty() }.distinct()
    }
    val shown = remember(choices, query) {
        val text = query.trim()
        if (text.isEmpty()) choices else choices.filter { it.contains(text, ignoreCase = true) }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = ConduitColors.Background,
    ) {
        Column(modifier = Modifier.fillMaxWidth().navigationBarsPadding()) {
            SheetHeader(tr("Skills"), onClose = onDismiss)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
            ) {
                ScheduledSection(tr("Skills"), Icons.Outlined.Book, ConduitColors.Accent) {
                    if (choices.isNotEmpty()) {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            placeholder = { Text(tr("Search skills")) },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(
                                capitalization = KeyboardCapitalization.None,
                                autoCorrectEnabled = false,
                            ),
                            colors = editorFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (shown.isEmpty()) {
                        // A list that didn't load is asked about below; nothing to
                        // filter from isn't a search that found none.
                        if (choices.isEmpty() && installed != null && !failed) {
                            SectionFootnote(tr("No skills installed."))
                        } else if (choices.isNotEmpty()) {
                            SectionFootnote(tr("No skills match."))
                        }
                    }
                    if (failed) {
                        TextButton(onClick = onLoad) { Text(tr("Try Again")) }
                    }
                    shown.forEach { name ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = name,
                                color = ConduitColors.TextPrimary,
                                fontSize = 15.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Switch(
                                checked = name in selection,
                                onCheckedChange = { on ->
                                    onChange(if (on) selection + name else selection - name)
                                },
                                colors = accentSwitchColors(),
                            )
                        }
                    }
                }
            }
        }
    }
}
