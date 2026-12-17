package app.conduit.android.ui

import app.conduit.android.data.CronBlueprint
import app.conduit.android.data.CronDeliveryTarget
import app.conduit.android.data.CronJob
import app.conduit.android.data.tr
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.conduit.android.net.dashboardErrorMessage
import app.conduit.android.ui.theme.ConduitColors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Hermes' ready-made jobs (iOS `CronBlueprintGallerySheet`,
 * `CronJobEditorSheet.swift:720-851`): the blueprints grouped by category,
 * and picking one asks for its few blanks; Create makes the job on Hermes
 * and hands it back, so the list can open it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CronBlueprintSheet(
    controller: ScheduledController,
    onCreated: (CronJob?) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var blueprints by remember { mutableStateOf<List<CronBlueprint>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var failure by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<CronBlueprint?>(null) }

    val load: suspend () -> Unit = {
        loading = true
        failure = null
        try {
            blueprints = controller.loadBlueprints()
            // Only widens the delivery choices; the blueprint's own stay.
            controller.loadTargets()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failure = describe(e)
        } finally {
            loading = false
        }
    }
    LaunchedEffect(Unit) { load() }
    LaunchedEffect(controller) { controller.observeInboxAvailability() }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = ConduitColors.Background,
    ) {
        Column(modifier = Modifier.fillMaxWidth().navigationBarsPadding()) {
            val blueprint = selected
            if (blueprint == null) {
                SheetHeader(tr("Blueprints"), onClose = onDismiss)
                when {
                    loading && blueprints.isEmpty() -> Box(
                        Modifier.fillMaxWidth().height(180.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(color = ConduitColors.Accent, strokeWidth = 2.dp)
                    }
                    blueprints.isEmpty() -> Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            ConduitIcons.WarningTriangle,
                            contentDescription = null,
                            tint = ConduitColors.TextSecondary,
                            modifier = Modifier.size(36.dp),
                        )
                        Text(
                            text = if (failure != null) tr("Couldn’t load blueprints") else tr("No blueprints"),
                            color = ConduitColors.TextPrimary,
                            fontSize = 17.sp,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            text = failure ?: tr("This Hermes doesn't offer any ready-made jobs."),
                            color = ConduitColors.TextSecondary,
                            fontSize = 13.sp,
                            lineHeight = 17.sp,
                            textAlign = TextAlign.Center,
                        )
                        if (failure != null) {
                            TextButton(onClick = { scope.launch { load() } }) { Text(tr("Try Again")) }
                        }
                    }
                    else -> BlueprintGallery(
                        blueprints = blueprints,
                        onPick = { selected = it },
                    )
                }
            } else {
                BlueprintForm(
                    blueprint = blueprint,
                    controller = controller,
                    onBack = { selected = null },
                    onClose = onDismiss,
                    onCreated = {
                        onCreated(it)
                        onDismiss()
                    },
                )
            }
        }
    }
}

/** The blueprints by category, in Hermes' own order (iOS `CronBlueprintGallerySheet.body`). */
@Composable
private fun BlueprintGallery(blueprints: List<CronBlueprint>, onPick: (CronBlueprint) -> Unit) {
    val categories = blueprints.map { it.category }.distinct()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        for (category in categories) {
            ScheduledSection(
                title = if (category.isEmpty()) {
                    tr("Blueprints")
                } else {
                    category.replaceFirstChar { it.titlecase() }
                },
                icon = ConduitIcons.Grid,
                tint = ConduitColors.Accent,
            ) {
                blueprints.filter { it.category == category }.forEach { blueprint ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onPick(blueprint) }
                            .padding(vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            Text(
                                text = blueprint.title,
                                color = ConduitColors.TextPrimary,
                                fontSize = 16.sp,
                                lineHeight = 20.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (blueprint.summary.isNotEmpty()) {
                                Text(
                                    text = blueprint.summary,
                                    color = ConduitColors.TextSecondary,
                                    fontSize = 15.sp,
                                    lineHeight = 19.sp,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (blueprint.scheduleText.isNotEmpty()) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    Icon(
                                        ConduitIcons.Clock,
                                        contentDescription = null,
                                        tint = ConduitColors.Scheduled,
                                        modifier = Modifier.size(12.dp),
                                    )
                                    Text(
                                        text = blueprint.scheduleText,
                                        color = ConduitColors.Scheduled,
                                        fontSize = 13.sp,
                                        lineHeight = 16.sp,
                                    )
                                }
                            }
                        }
                        Icon(
                            ConduitIcons.ChevronRight,
                            contentDescription = null,
                            tint = ConduitColors.TextSecondary,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                }
            }
        }
    }
}

/**
 * One blueprint's blanks, filled and sent to Hermes, which writes the job's
 * prompt and schedule from them (iOS `CronBlueprintForm`).
 */
@Composable
private fun BlueprintForm(
    blueprint: CronBlueprint,
    controller: ScheduledController,
    onBack: () -> Unit,
    onClose: () -> Unit,
    onCreated: (CronJob?) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var values by remember(blueprint.key) { mutableStateOf(blueprint.defaultValues()) }
    var saving by remember { mutableStateOf(false) }
    var failure by remember { mutableStateOf<String?>(null) }
    val shape = RoundedCornerShape(20.dp)

    Column(modifier = Modifier.fillMaxWidth().navigationBarsPadding()) {
        BlueprintFormHeader(blueprint.title, onBack = onBack, onClose = onClose)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (blueprint.summary.isNotEmpty()) {
                Text(
                    text = blueprint.summary,
                    color = ConduitColors.TextSecondary,
                    fontSize = 15.sp,
                    lineHeight = 19.sp,
                )
            }
            failure?.let {
                Text(it, color = ConduitColors.Destructive, fontSize = 13.sp, lineHeight = 17.sp)
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ConduitColors.overlay(0.05f), shape)
                    .border(0.5.dp, ConduitColors.overlay(0.07f), shape)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                blueprint.fields.forEach { field ->
                    BlueprintFieldControl(
                        field = field,
                        value = values[field.name].orEmpty(),
                        targets = controller.targets,
                        enabled = !saving,
                        onValue = { values = values + (field.name to it) },
                    )
                    if (field.help.isNotEmpty()) {
                        SectionFootnote(field.help)
                    }
                }
            }
            if (saving) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(
                        color = ConduitColors.TextSecondary,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(18.dp),
                    )
                }
            } else {
                TextButton(
                    onClick = {
                        saving = true
                        failure = null
                        scope.launch {
                            try {
                                val job = controller.createFromBlueprint(blueprint, values)
                                onCreated(job)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                failure = describe(e)
                            } finally {
                                saving = false
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = tr("Create"),
                        color = ConduitColors.Accent,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

/** A blueprint's form header: back to the gallery, the blueprint's name, and a close. */
@Composable
private fun BlueprintFormHeader(title: String, onBack: () -> Unit, onClose: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 8.dp),
    ) {
        Text(
            text = title,
            color = ConduitColors.TextPrimary,
            fontSize = 17.sp,
            lineHeight = 22.sp,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.align(Alignment.Center).padding(horizontal = 52.dp),
        )
        HeaderGlassButton(
            icon = ConduitIcons.ChevronBack,
            contentDescription = tr("Back"),
            onClick = onBack,
            modifier = Modifier.align(Alignment.CenterStart),
        )
        HeaderGlassButton(
            icon = ConduitIcons.Xmark,
            contentDescription = tr("Close"),
            onClick = onClose,
            modifier = Modifier.align(Alignment.CenterEnd),
        )
    }
}

/** A sheet header's 44 pt glass button, as `SheetHeader` draws its close. */
@Composable
private fun HeaderGlassButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(18.dp)
    Box(
        modifier = modifier
            .size(44.dp)
            .clip(shape)
            .background(ConduitColors.overlay(0.06f))
            .border(0.5.dp, ConduitColors.overlay(0.10f), shape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = contentDescription, tint = ConduitColors.TextPrimary, modifier = Modifier.size(15.dp))
    }
}

/** One blank in a blueprint's form: a time, a choice, a text or the weekdays (iOS `CronBlueprintForm.control`). */
@Composable
private fun BlueprintFieldControl(
    field: CronBlueprint.Field,
    value: String,
    targets: List<CronDeliveryTarget>,
    enabled: Boolean,
    onValue: (String) -> Unit,
) {
    when (field.kind) {
        CronBlueprint.Kind.TIME -> {
            val (hour, minute) = CronBlueprint.clock(value) ?: (8 to 0)
            FieldLabel(field.label)
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                OutlinedTextField(
                    value = hour.toString(),
                    onValueChange = { text ->
                        text.filter(Char::isDigit).take(2).toIntOrNull()?.takeIf { it in 0..23 }?.let {
                            onValue(CronBlueprint.clockText(it, minute))
                        }
                    },
                    label = { Text(tr("Hour")) },
                    singleLine = true,
                    enabled = enabled,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    colors = editorFieldColors(),
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = minute.toString().padStart(2, '0'),
                    onValueChange = { text ->
                        text.filter(Char::isDigit).take(2).toIntOrNull()?.takeIf { it in 0..59 }?.let {
                            onValue(CronBlueprint.clockText(hour, it))
                        }
                    },
                    label = { Text(tr("Minute")) },
                    singleLine = true,
                    enabled = enabled,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    colors = editorFieldColors(),
                    modifier = Modifier.weight(1f),
                )
            }
        }
        CronBlueprint.Kind.WEEKDAYS, CronBlueprint.Kind.CHOICE -> {
            val options = fieldOptions(field, targets, value)
            CronPickerRow(
                label = field.label,
                selected = value,
                options = options.map { it to blueprintOptionTitle(it, field, targets) },
                enabled = enabled,
                onSelect = onValue,
            )
        }
        CronBlueprint.Kind.TEXT -> {
            FieldLabel(field.label)
            OutlinedTextField(
                value = value,
                onValueChange = onValue,
                placeholder = { Text(field.label) },
                minLines = 1,
                maxLines = 6,
                enabled = enabled,
                colors = editorFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun FieldLabel(text: String) {
    Text(
        text = text,
        color = ConduitColors.TextSecondary,
        fontSize = 13.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium,
    )
}

/**
 * A field's choices; an optional field offers None, the delivery field lists
 * this Hermes' platforms, and a value that isn't listed stays selectable.
 */
private fun fieldOptions(
    field: CronBlueprint.Field,
    targets: List<CronDeliveryTarget>,
    current: String,
): List<String> {
    val options = mutableListOf<String>()
    if (field.optional) options.add("")
    options.addAll(field.options)
    if (field.name == "deliver") {
        targets.forEach { target -> if (target.id !in options) options.add(target.id) }
    }
    if (current.isNotEmpty() && current !in options) options.add(current)
    return options
}

/** A choice's name: None, the weekdays in words, a delivery target as the pickers name it. */
private fun blueprintOptionTitle(option: String, field: CronBlueprint.Field, targets: List<CronDeliveryTarget>): String {
    if (option.isEmpty()) return tr("None")
    if (field.kind == CronBlueprint.Kind.WEEKDAYS) {
        return when (option) {
            "everyday" -> tr("Every day")
            "weekdays" -> tr("Weekdays")
            "weekends" -> tr("Weekends")
            else -> option
        }
    }
    if (field.name == "deliver") {
        return CronDeliveryTarget.title(option, targets.firstOrNull { it.id == option }?.name)
    }
    return option
}

/** Hermes' reason for a failed read or write, as iOS `UserFacingError.message`. */
private fun describe(e: Throwable): String = dashboardErrorMessage(e)

