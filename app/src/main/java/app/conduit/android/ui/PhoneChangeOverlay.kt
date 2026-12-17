package app.conduit.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Checklist
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.PersonRemove
import androidx.compose.material.icons.rounded.Photo
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.phone.PhoneAutoAdded
import app.conduit.android.phone.PhoneChange
import app.conduit.android.phone.PhoneChangeFields
import app.conduit.android.phone.PhoneChangePrompt
import app.conduit.android.phone.PhoneSyncController
import app.conduit.android.phone.PhoneSyncEngine
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitGlassSurface
import app.conduit.android.ui.theme.ConduitRadius
import app.conduit.android.ui.theme.ConduitReadableWidth
import app.conduit.android.ui.theme.ConduitSpacing
import java.text.DateFormat
import java.time.DayOfWeek
import java.time.format.TextStyle
import java.util.Date
import java.util.Locale

/** Copy and icon helpers for [PhoneChangeCard] and [PhoneAutoAddedBanner], matching iOS `PhoneChangeWording`. */
object PhoneChangeWording {
    const val SHORTCUT_PREVIEW_CHARS = 120

    private fun fmtDate(ms: Long, dateOnly: Boolean = false): String = (
        if (dateOnly) DateFormat.getDateInstance(DateFormat.MEDIUM)
        else DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
    ).format(Date(ms))

    fun headline(change: PhoneChange): String = when (change.kind) {
        PhoneChange.Kind.ADD_EVENT -> tr("Hermes wants to add an event")
        PhoneChange.Kind.UPDATE_EVENT -> tr("Hermes wants to change an event")
        PhoneChange.Kind.DELETE_EVENT -> tr("Hermes wants to delete an event")
        PhoneChange.Kind.ADD_REMINDER -> tr("Hermes wants to add a reminder")
        PhoneChange.Kind.UPDATE_REMINDER -> tr("Hermes wants to change a reminder")
        PhoneChange.Kind.COMPLETE_REMINDER ->
            if (change.fields.completed == false) tr("Hermes wants to reopen a reminder")
            else tr("Hermes wants to mark a reminder done")
        PhoneChange.Kind.DELETE_REMINDER -> tr("Hermes wants to delete a reminder")
        PhoneChange.Kind.SET_ALARM -> tr("Hermes wants to set an alarm")
        PhoneChange.Kind.SET_TIMER -> tr("Hermes wants to start a timer")
        PhoneChange.Kind.CANCEL_ALARM -> tr("Hermes wants to cancel an alarm")
        PhoneChange.Kind.RUN_SHORTCUT -> tr("Hermes wants to run a shortcut")
        PhoneChange.Kind.ADD_CONTACT -> tr("Hermes wants to add a contact")
        PhoneChange.Kind.UPDATE_CONTACT -> tr("Hermes wants to change a contact")
        PhoneChange.Kind.DELETE_CONTACT -> tr("Hermes wants to delete a contact")
        PhoneChange.Kind.SEND_PHOTO -> tr("Hermes wants to see a photo")
    }

    fun approveTitle(change: PhoneChange): String = when (change.kind) {
        PhoneChange.Kind.ADD_EVENT, PhoneChange.Kind.ADD_REMINDER, PhoneChange.Kind.ADD_CONTACT -> tr("Add")
        PhoneChange.Kind.DELETE_EVENT, PhoneChange.Kind.DELETE_REMINDER, PhoneChange.Kind.DELETE_CONTACT -> tr("Delete")
        PhoneChange.Kind.COMPLETE_REMINDER -> tr("Mark done")
        PhoneChange.Kind.UPDATE_EVENT, PhoneChange.Kind.UPDATE_REMINDER, PhoneChange.Kind.UPDATE_CONTACT -> tr("Change")
        PhoneChange.Kind.SET_ALARM -> tr("Set")
        PhoneChange.Kind.SET_TIMER -> tr("Start")
        PhoneChange.Kind.CANCEL_ALARM -> tr("Cancel alarm")
        PhoneChange.Kind.RUN_SHORTCUT -> tr("Run")
        PhoneChange.Kind.SEND_PHOTO -> tr("Send")
    }

    fun isRemoval(kind: PhoneChange.Kind): Boolean = kind in setOf(
        PhoneChange.Kind.DELETE_EVENT, PhoneChange.Kind.DELETE_REMINDER,
        PhoneChange.Kind.CANCEL_ALARM, PhoneChange.Kind.DELETE_CONTACT,
    )

    fun icon(kind: PhoneChange.Kind): ImageVector = when {
        kind == PhoneChange.Kind.SET_TIMER -> Icons.Rounded.Timer
        kind == PhoneChange.Kind.RUN_SHORTCUT -> Icons.Rounded.PlayArrow
        kind == PhoneChange.Kind.SEND_PHOTO -> Icons.Rounded.Photo
        kind == PhoneChange.Kind.DELETE_CONTACT -> Icons.Rounded.PersonRemove
        kind.isContact -> Icons.Rounded.PersonAdd
        kind.isAlarm -> Icons.Rounded.Alarm
        kind.isEvent -> Icons.Rounded.CalendarMonth
        else -> Icons.Rounded.Checklist
    }

    fun alarmSummary(fields: PhoneChangeFields, kind: PhoneChange.Kind): String = buildList {
        fields.label?.let(::add)
        when {
            kind == PhoneChange.Kind.SET_TIMER && fields.seconds != null -> add(PhoneSyncEngine.formatDurationShort(fields.seconds))
            fields.atMs != null -> add(fmtDate(fields.atMs))
            fields.time != null -> add(listOfNotNull(fields.time.text, repeatLabel(fields.repeats)).joinToString(" "))
        }
    }.ifEmpty { listOf(if (kind == PhoneChange.Kind.SET_TIMER) tr("Timer") else tr("Alarm")) }.joinToString(" · ")

    fun repeatLabel(repeats: List<String>?): String? {
        val set = repeats?.takeIf { it.isNotEmpty() }?.toSet() ?: return null
        return when {
            set.size == 7 -> tr("every day")
            set == setOf("mon", "tue", "wed", "thu", "fri") -> tr("weekdays")
            set == setOf("sat", "sun") -> tr("weekends")
            else -> PhoneChangeFields.WEEKDAYS.zip(DayOfWeek.entries)
                .filter { (k, _) -> k in set }
                .joinToString(", ") { (_, dow) -> dow.getDisplayName(TextStyle.SHORT, Locale.getDefault()) }
        }
    }

    fun shortcutSummary(fields: PhoneChangeFields): String {
        val name = fields.shortcut ?: tr("Shortcut")
        val input = fields.input?.trim()?.takeIf { it.isNotEmpty() } ?: return name
        val preview = if (input.length > SHORTCUT_PREVIEW_CHARS) input.take(SHORTCUT_PREVIEW_CHARS) + "…" else input
        return "$name · \u201C$preview\u201D"
    }

    fun longShortcutInput(fields: PhoneChangeFields): String? = fields.input?.trim()?.takeIf { it.length > SHORTCUT_PREVIEW_CHARS }

    fun detail(change: PhoneChange, personName: String? = null): String = when {
        change.kind == PhoneChange.Kind.SET_ALARM || change.kind == PhoneChange.Kind.SET_TIMER -> alarmSummary(change.fields, change.kind)
        change.kind == PhoneChange.Kind.RUN_SHORTCUT -> shortcutSummary(change.fields)
        change.kind.isContact -> {
            val edit = change.fields.contact?.summary().orEmpty()
            if (change.kind == PhoneChange.Kind.ADD_CONTACT) edit
            else listOfNotNull(personName ?: change.fields.personName, edit.takeIf { it.isNotEmpty() }).joinToString(" → ")
        }
        else -> buildList {
            change.fields.title?.takeIf { it.isNotEmpty() }?.let(::add)
            change.fields.startMs?.let { add(fmtDate(it, dateOnly = change.fields.allDay == true)) }
            change.fields.dueMs?.let { add(fmtDate(it, dateOnly = change.fields.dueAllDay == true || change.fields.dueText?.length == 10)) }
            change.fields.location?.takeIf { it.isNotEmpty() }?.let(::add)
        }.joinToString(" · ")
    }
}

/** Confirmation card + auto-added Undo banner overlay hosted above the active screen in [AppNav]. */
@Composable
fun PhoneChangeOverlay(controller: PhoneSyncController, modifier: Modifier = Modifier) {
    val ui by controller.state.collectAsState()
    val prompt = ui.prompts.firstOrNull()
    val autoAdded = ui.autoAdded
    if (prompt == null && autoAdded == null) return

    Box(
        modifier = modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = ConduitSpacing.MD, vertical = ConduitSpacing.SM),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(Modifier.fillMaxWidth().widthIn(max = ConduitReadableWidth.BANNER_MAX), verticalArrangement = Arrangement.spacedBy(ConduitSpacing.SM)) {
            prompt?.let { PhoneChangeCard(it, ui.prompts.size, onAnswer = { approve -> controller.answerPrompt(it, approve) }) }
            autoAdded?.let { PhoneAutoAddedBanner(it, controller::undoAutoAdded, controller::dismissAutoAdded) }
        }
    }
}

@Composable
fun PhoneChangeCard(prompt: PhoneChangePrompt, waiting: Int, onAnswer: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    val change = prompt.change
    val isRemoval = PhoneChangeWording.isRemoval(change.kind)
    var showFullInput by remember(prompt.id) { mutableStateOf(false) }

    ConduitGlassSurface(
        modifier = modifier.fillMaxWidth(),
        cornerRadius = ConduitRadius.ChatCard,
        tint = if (isRemoval) ConduitColors.Destructive.copy(alpha = 0.08f) else ConduitColors.Accent.copy(alpha = 0.06f),
    ) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(PhoneChangeWording.icon(change.kind), null, tint = if (isRemoval) ConduitColors.Destructive else ConduitColors.Accent, modifier = Modifier.size(20.dp))
                Text(PhoneChangeWording.headline(change), style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = ConduitColors.TextPrimary)
            }
            val detail = prompt.alarmTitle ?: PhoneChangeWording.detail(change, prompt.personName)
            if (detail.isNotEmpty()) Text(detail, style = MaterialTheme.typography.bodyMedium, color = ConduitColors.TextPrimary)

            if (change.kind == PhoneChange.Kind.RUN_SHORTCUT) {
                PhoneChangeWording.longShortcutInput(change.fields)?.let { longInput ->
                    if (showFullInput) {
                        SelectionContainer {
                            Text(
                                longInput,
                                style = MaterialTheme.typography.bodySmall,
                                color = ConduitColors.TextPrimary,
                                modifier = Modifier.fillMaxWidth().heightIn(max = 220.dp).verticalScroll(rememberScrollState()),
                            )
                        }
                    }
                    TextButton(onClick = { showFullInput = !showFullInput }) {
                        Text(if (showFullInput) tr("Show less") else tr("Show all"), color = ConduitColors.Accent)
                    }
                }
            }
            if (prompt.calendarTitle != null && change.kind.isAddition) {
                Text(trf("In %s", prompt.calendarTitle), style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary)
            }
            change.reason?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary) }

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ConduitAccentButton(tr("Not now"), { onAnswer(false) }, style = AccentButtonStyle.TONAL, modifier = Modifier.weight(1f))
                ConduitAccentButton(
                    PhoneChangeWording.approveTitle(change), { onAnswer(true) },
                    style = if (isRemoval) AccentButtonStyle.DESTRUCTIVE else AccentButtonStyle.PRIMARY,
                    modifier = Modifier.weight(1f),
                )
            }
            if (waiting > 1) Text(trf("%s more waiting", waiting - 1), style = MaterialTheme.typography.labelSmall, color = ConduitColors.TextSecondary)
        }
    }
}

@Composable
fun PhoneAutoAddedBanner(added: PhoneAutoAdded, onUndo: () -> Unit, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    ConduitGlassSurface(modifier = modifier.fillMaxWidth(), cornerRadius = ConduitRadius.GlassSurface) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                imageVector = if (added.isAlarm) Icons.Rounded.Alarm else if (added.isEvent) Icons.Rounded.CalendarMonth else Icons.Rounded.Checklist,
                contentDescription = null, tint = ConduitColors.Accent, modifier = Modifier.size(18.dp),
            )
            Text(
                text = when {
                    added.isAlarm -> trf("Hermes set %s", added.title)
                    added.calendarTitle != null -> trf("Hermes added %s to %s", added.title, added.calendarTitle)
                    else -> trf("Hermes added %s", added.title)
                },
                style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextPrimary,
                maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onUndo) { Text(tr("Undo"), color = ConduitColors.Accent, fontWeight = FontWeight.SemiBold) }
            IconButton(onClick = onDismiss, modifier = Modifier.size(44.dp)) {
                Icon(Icons.Rounded.Close, tr("Close"), tint = ConduitColors.TextSecondary, modifier = Modifier.size(18.dp))
            }
        }
    }
}
