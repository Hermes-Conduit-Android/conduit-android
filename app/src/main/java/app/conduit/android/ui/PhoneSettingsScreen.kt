package app.conduit.android.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.DoNotDisturbOn
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.People
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Sync
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.conduit.android.ConduitApp
import app.conduit.android.data.NotifierPluginCapabilities
import app.conduit.android.data.tr
import app.conduit.android.data.trf
import app.conduit.android.phone.PhonePerson
import app.conduit.android.phone.PhonePersonProblem
import app.conduit.android.phone.PhoneShortcut
import app.conduit.android.phone.PhoneShortcutTargetType
import app.conduit.android.phone.PhoneSyncPause
import app.conduit.android.phone.PhoneSyncPreferences
import app.conduit.android.phone.PhoneSyncReason
import app.conduit.android.ui.theme.AccentButtonStyle
import app.conduit.android.ui.theme.ConduitAccentButton
import app.conduit.android.ui.theme.ConduitColors
import app.conduit.android.ui.theme.ConduitHairlineDivider
import app.conduit.android.ui.theme.ConduitSectionHeader
import app.conduit.android.ui.theme.ConduitSettingsCard
import app.conduit.android.ui.theme.ConduitSpacing
import app.conduit.android.ui.theme.SettingsInfoRow
import app.conduit.android.ui.theme.SettingsNoticeBanner
import app.conduit.android.ui.theme.SettingsSegmentedBar
import app.conduit.android.ui.theme.SettingsStatusPill
import app.conduit.android.ui.theme.SettingsSubpageScaffold
import app.conduit.android.ui.theme.SettingsToggleRow
import java.text.DateFormat
import java.util.Date

private sealed interface PendingPhoneConsent {
    data class EnableSharing(val edit: (PhoneSyncPreferences) -> PhoneSyncPreferences) : PendingPhoneConsent
    data object ReadContacts : PendingPhoneConsent
    data object WriteContacts : PendingPhoneConsent
}

private fun phoneSharingConsent(profile: String, host: String): String = trf(
    "Conduit sends the phone status, Focus, alarms, picked people, and shortcuts you turn on to the %s profile on %s, sealed end to end. It never goes through Conduit's notification relay, and Conduit's developer can't see it.",
    profile,
    host,
)

private fun contactsPermissionConsent(profile: String, host: String, includeWrite: Boolean): String = if (includeWrite) {
    trf(
        "Conduit will ask Android for permission to read and edit contacts so it can keep picked people up to date and apply contact edits you approve for the %s profile on %s. Only the people you pick are shared, sealed end to end.",
        profile,
        host,
    )
} else {
    trf(
        "Conduit will ask Android for permission to read contacts so it can refresh phone numbers, emails, and birthdays for the people you pick and share them with the %s profile on %s, sealed end to end.",
        profile,
        host,
    )
}

/** Settings > Calendar & phone: sealed phone services for status/Focus, alarms, contacts, and shortcuts. */
@Composable
fun PhoneSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext as ConduitApp
    val controller = remember { app.phoneSyncController }
    val ui by controller.state.collectAsState()
    val caps by app.conduitConnection.pluginCapabilities.collectAsState()
    val prefs = ui.preferences

    LaunchedEffect(Unit) { controller.refreshEnvironment() }

    var showTurnOff by remember { mutableStateOf(false) }
    var showAddShortcut by remember { mutableStateOf(false) }
    var editingPerson by remember { mutableStateOf<PhonePerson?>(null) }
    var showFocusDialog by remember { mutableStateOf(false) }
    var pendingConsent by remember { mutableStateOf<PendingPhoneConsent?>(null) }

    val pickContact = rememberLauncherForActivityResult(ActivityResultContracts.PickContact()) { uri: Uri? ->
        if (uri != null) controller.pickContact(uri)
    }
    val requestReadContacts = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        controller.refreshEnvironment()
        if (granted && prefs.contacts) controller.runSync(PhoneSyncReason.MANUAL)
    }
    val requestContacts = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        controller.refreshEnvironment()
        if (controller.contactsSource.access.canWrite) controller.updatePreferences { it.copy(contacts = true, contactsEdit = true) }
    }

    val pluginServes = caps.reports(NotifierPluginCapabilities.CAPABILITY_PHONE_SYNC)
    val showsAlarms = caps.reports(NotifierPluginCapabilities.CAPABILITY_PHONE_ALARMS) || prefs.alarms
    val showsPeople = caps.reports(NotifierPluginCapabilities.CAPABILITY_PHONE_CONTACTS) || prefs.contacts
    val showsContactEdits = caps.reports(NotifierPluginCapabilities.CAPABILITY_PHONE_CONTACT_EDITS) || prefs.contactsEdit
    val showsShortcuts = caps.reports(NotifierPluginCapabilities.CAPABILITY_PHONE_SHORTCUTS) || prefs.shortcuts
    val showsTurnStatus = (prefs.status || prefs.focus) && (caps.reports(NotifierPluginCapabilities.CAPABILITY_PHONE_TURN_STATUS) || prefs.turnStatus)
    val destination = prefs.destination ?: ui.destination
    val profile = destination?.profile ?: "default"
    val host = destination?.host?.takeIf { it.isNotBlank() } ?: tr("your Hermes host")

    fun toggleSharing(on: Boolean, edit: (PhoneSyncPreferences) -> PhoneSyncPreferences) {
        if (on && !prefs.isOn) pendingConsent = PendingPhoneConsent.EnableSharing(edit)
        else controller.updatePreferences(edit)
    }

    BackHandler(onBack = onBack)
    SettingsSubpageScaffold(
        title = tr("Calendar & phone"),
        subtitle = if (prefs.isOn) trf("Sharing with %s", profile) else tr("Off by default"),
        onBack = onBack,
        actions = { SettingsStatusPill(if (prefs.isOn) tr("Sharing") else tr("Off"), if (prefs.isOn) ConduitColors.Success else ConduitColors.TextSecondary) },
    ) {
        item(key = "phone-overview") {
            ConduitSettingsCard(Modifier.fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Rounded.VerifiedUser, null, tint = ConduitColors.Accent, modifier = Modifier.size(18.dp))
                        Text(tr("Calendar & phone for Hermes"), style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold), color = ConduitColors.TextPrimary)
                    }
                    Text(
                        phoneSharingConsent(profile, host),
                        style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary,
                    )
                    if (prefs.isOn) {
                        prefs.destination?.let { SettingsInfoRow(tr("Destination"), "${it.profile} · ${it.host}") }
                        val syncStatus = when {
                            ui.isSyncing -> tr("Syncing…")
                            ui.syncState.lastSyncMs != null -> DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(ui.syncState.lastSyncMs!!))
                            else -> tr("Not synced yet.")
                        }
                        SettingsInfoRow(tr("Last synced"), syncStatus)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ConduitAccentButton(tr("Sync now"), { controller.runSync(PhoneSyncReason.MANUAL) }, Modifier.weight(1f), AccentButtonStyle.TONAL, Icons.Rounded.Sync, !ui.isSyncing)
                            ConduitAccentButton(tr("Stop sharing and delete"), { showTurnOff = true }, Modifier.weight(1f), AccentButtonStyle.DESTRUCTIVE)
                        }
                    } else if (!pluginServes) {
                        SettingsNoticeBanner(tr("Paused: update the Conduit plugin on this host to share your calendar and phone status."))
                    }
                }
            }
        }

        ui.pause?.let { item(key = "phone-pause") { SettingsNoticeBanner(pauseMessage(it)) } }
            ?: ui.lastError?.let { item(key = "phone-error") { SettingsNoticeBanner(it, isError = true) } }

        if (prefs.isOn || pluginServes) {
            item(key = "sec-status-focus") {
                PhoneSection(tr("Focus and phone status")) {
                    SettingsToggleRow(
                        tr("Phone status"), prefs.status, { on -> toggleSharing(on) { it.copy(status = on) } },
                        subtitle = tr("Battery, charging, Power Save, audio route, network, and car mode."),
                        icon = Icons.Rounded.BatteryChargingFull, iconTint = ConduitColors.Success,
                    )
                    ConduitHairlineDivider()
                    SettingsToggleRow(
                        tr("Focus"), prefs.focus, { on -> toggleSharing(on) { it.copy(focus = on) } },
                        subtitle = if (ui.systemDndActive) tr("Do Not Disturb") else tr("Share Do Not Disturb and Focus status with Hermes."),
                        icon = Icons.Rounded.DoNotDisturbOn, iconTint = ConduitColors.Scheduled,
                    )
                    if (prefs.focus) {
                        val currentFocus = ui.focus
                        val manual = ui.manualFocus
                        ConduitHairlineDivider()
                        SettingsToggleRow(
                            tr("Hold calls from Hermes"), manual?.holdCalls == true,
                            { hold -> controller.setManualFocus(manual?.active == true, manual?.label, hold) },
                            subtitle = tr("Suppress ringing calls from Hermes while Focus or Do Not Disturb is active."),
                        )
                        ConduitHairlineDivider()
                        PhoneListRow(
                            title = currentFocus?.label?.takeIf { it.isNotBlank() } ?: if (ui.systemDndActive) tr("Do Not Disturb") else tr("Focus"),
                            subtitle = if (currentFocus?.active == true) tr("Active") else tr("Off"),
                            trailing = {
                                TextButton(onClick = { showFocusDialog = true }) { Text(tr("Edit"), color = ConduitColors.Accent) }
                                TextButton(
                                    onClick = {
                                        val token = app.shortcutInbox.broadcastAuth.token() ?: return@TextButton
                                        (context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)
                                            ?.setPrimaryClip(ClipData.newPlainText("Conduit Focus token", token))
                                        Toast.makeText(context, tr("Copied"), Toast.LENGTH_SHORT).show()
                                    },
                                ) { Text(tr("Copy token"), color = ConduitColors.TextSecondary) }
                            },
                        )
                    }
                    if (showsTurnStatus) {
                        ConduitHairlineDivider()
                        SettingsToggleRow(
                            tr("Include with messages"), prefs.turnStatus, { on -> controller.updatePreferences { it.copy(turnStatus = on) } },
                            subtitle = tr("Include your shared battery, Power Save, car mode, and Focus state with messages sent from Conduit."),
                        )
                    }
                }
            }

            if (showsAlarms) item(key = "sec-alarms") {
                PhoneSection(tr("Alarms and timers")) {
                    SettingsToggleRow(
                        tr("Let Hermes set alarms and timers"), prefs.alarms, { on -> toggleSharing(on) { it.copy(alarms = on) } },
                        subtitle = tr("Hermes sees only alarms Conduit set and always asks before cancelling one."),
                        icon = Icons.Rounded.Alarm, iconTint = ConduitColors.Attention,
                    )
                    if (prefs.alarms) {
                        ConduitHairlineDivider()
                        SettingsToggleRow(
                            tr("Add without asking"), prefs.autoAdd, { on -> controller.updatePreferences { it.copy(autoAdd = on) } },
                            subtitle = tr("Set new alarms and timers immediately with Undo. Cancellations always ask."),
                        )
                        if (!ui.canScheduleExactAlarms) {
                            Column(Modifier.padding(14.dp)) {
                                SettingsNoticeBanner(
                                    message = tr("Conduit isn't allowed to set exact alarms. Allow it in Android Settings."),
                                    trailing = {
                                        TextButton(onClick = { controller.alarmSource.exactAlarmSettingsIntent()?.let { runCatching { context.startActivity(it) } } }) {
                                            Text(tr("Settings"), color = ConduitColors.Accent)
                                        }
                                    },
                                )
                            }
                        }
                        ui.alarms.forEach { alarm ->
                            ConduitHairlineDivider()
                            val time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(alarm.firesAtMs))
                            PhoneListRow(
                                title = alarm.label?.takeIf { it.isNotBlank() } ?: if (alarm.kind == "timer") tr("Timer") else tr("Alarm"),
                                subtitle = listOfNotNull(time, PhoneChangeWording.repeatLabel(alarm.repeats)).joinToString(" · "),
                                trailing = { TextButton(onClick = { controller.cancelAlarm(alarm.id) }) { Text(tr("Cancel"), color = ConduitColors.Destructive) } },
                            )
                        }
                    }
                }
            }

            if (showsPeople) item(key = "sec-people") {
                PhoneSection(tr("People")) {
                    SettingsToggleRow(
                        tr("Share the people you pick"), prefs.contacts, { on -> toggleSharing(on) { it.copy(contacts = on) } },
                        subtitle = tr("Pick individual people without sharing your whole address book."),
                        icon = Icons.Rounded.People, iconTint = ConduitColors.Accent,
                    )
                    if (prefs.contacts && showsContactEdits) {
                        ConduitHairlineDivider()
                        SettingsToggleRow(
                            tr("Let Hermes edit contacts"), prefs.contactsEdit,
                            { on ->
                                if (on && !ui.contactsAccess.canWrite) {
                                    pendingConsent = PendingPhoneConsent.WriteContacts
                                } else controller.updatePreferences { it.copy(contactsEdit = on) }
                            },
                            subtitle = tr("Hermes can propose adding, updating, or deleting contacts behind a confirmation card."),
                        )
                    }
                    if (prefs.contacts) {
                        if (!ui.contactsAccess.canRead) {
                            Column(Modifier.padding(14.dp)) {
                                SettingsNoticeBanner(
                                    message = tr("Allow Contacts access to keep phone numbers, emails, and birthdays up to date for picked people."),
                                    trailing = {
                                        TextButton(onClick = { pendingConsent = PendingPhoneConsent.ReadContacts }) {
                                            Text(tr("Allow"), color = ConduitColors.Accent)
                                        }
                                    },
                                )
                            }
                        }
                        ui.people.forEach { person ->
                            ConduitHairlineDivider()
                            PhoneListRow(
                                title = person.name,
                                subtitle = listOfNotNull(person.relation?.takeIf { it.isNotBlank() }, person.phones.firstOrNull()?.number ?: person.emails.firstOrNull()?.address).joinToString(" · ").takeIf { it.isNotEmpty() },
                                note = ui.peopleProblems[person.id]?.let {
                                    if (it == PhonePersonProblem.NOT_FOUND) tr("No longer in Contacts") else tr("Couldn't refresh from Contacts")
                                },
                                noteColor = ConduitColors.Attention,
                                trailing = {
                                    SmallIconButton(Icons.Rounded.Edit, tr("Edit"), ConduitColors.Accent) { editingPerson = person }
                                    SmallIconButton(Icons.Rounded.Delete, tr("Remove"), ConduitColors.Destructive) { controller.removePerson(person.id) }
                                },
                            )
                        }
                        ConduitHairlineDivider()
                        Row(Modifier.fillMaxWidth().padding(14.dp)) {
                            ConduitAccentButton(tr("Pick a person"), { pickContact.launch(null) }, Modifier.fillMaxWidth(), AccentButtonStyle.TONAL, Icons.Rounded.Add, ui.people.size < PhonePerson.MAXIMUM)
                        }
                    }
                }
            }

            if (showsShortcuts) item(key = "sec-shortcuts") {
                PhoneSection(tr("Shortcuts")) {
                    SettingsToggleRow(
                        tr("Let Hermes run shortcuts you list"), prefs.shortcuts, { on -> toggleSharing(on) { it.copy(shortcuts = on) } },
                        subtitle = tr("Allowlisted Android URI or intent automations run while Conduit is open."),
                        icon = Icons.Rounded.PlayArrow, iconTint = ConduitColors.Voice,
                    )
                    if (prefs.shortcuts) {
                        ConduitHairlineDivider()
                        SettingsToggleRow(
                            tr("Run without asking"), prefs.shortcutsRunWithoutAsking, { on -> controller.updatePreferences { it.copy(shortcutsRunWithoutAsking = on) } },
                            subtitle = tr("When Conduit is open, an allowlisted shortcut runs straight away. Otherwise it waits on a card."),
                        )
                        prefs.shortcutList.forEach { shortcut ->
                            ConduitHairlineDivider()
                            PhoneListRow(
                                title = shortcut.name,
                                subtitle = shortcut.note,
                                note = shortcut.targetValue.takeIf { it.isNotBlank() },
                                noteColor = ConduitColors.TextTertiary,
                                trailing = { SmallIconButton(Icons.Rounded.Delete, tr("Remove"), ConduitColors.Destructive) { controller.removeShortcut(shortcut.id) } },
                            )
                        }
                        ConduitHairlineDivider()
                        Row(Modifier.fillMaxWidth().padding(14.dp)) {
                            ConduitAccentButton(tr("Add shortcut"), { showAddShortcut = true }, Modifier.fillMaxWidth(), AccentButtonStyle.TONAL, Icons.Rounded.Add, prefs.shortcutList.size < PhoneShortcut.MAXIMUM)
                        }
                    }
                }
            }
        }
    }

    if (showTurnOff) {
        PhoneDialog(
            title = tr("Turn off sharing?"), confirmLabel = tr("Stop sharing and delete"), confirmColor = ConduitColors.Destructive,
            onDismiss = { showTurnOff = false }, onConfirm = { showTurnOff = false; controller.turnOff(deleteFromHost = true) },
        ) {
            Text(tr("Conduit stops sharing your phone status, Focus, alarms, people, and shortcuts. Deleting removes what this phone sent from the host."))
        }
    }

    editingPerson?.let { person ->
        var relation by remember(person.id) { mutableStateOf(person.relation.orEmpty()) }
        PhoneDialog(person.name, tr("Save"), onDismiss = { editingPerson = null }, onConfirm = { controller.updatePersonRelation(person.id, relation); editingPerson = null }) {
            DialogField(relation, tr("Relation (e.g. wife, boss)"), PhonePerson.RELATION_LENGTH) { relation = it }
        }
    }

    if (showFocusDialog) {
        val manual = ui.manualFocus
        var label by remember { mutableStateOf(manual?.label.orEmpty()) }
        var active by remember { mutableStateOf(manual?.active == true) }
        var holdCalls by remember { mutableStateOf(manual?.holdCalls == true) }
        PhoneDialog(tr("Focus"), tr("Save"), onDismiss = { showFocusDialog = false }, onConfirm = { controller.setManualFocus(active, label.ifBlank { null }, holdCalls); showFocusDialog = false }) {
            Column(verticalArrangement = Arrangement.spacedBy(ConduitSpacing.SM)) {
                DialogField(label, tr("Name for Hermes"), 40) { label = it }
                SettingsToggleRow(tr("Active"), active, { active = it })
                SettingsToggleRow(tr("Hold calls from Hermes"), holdCalls, { holdCalls = it })
            }
        }
    }

    if (showAddShortcut) {
        AddShortcutDialog(context.packageName, { showAddShortcut = false }) { controller.addOrUpdateShortcut(it); showAddShortcut = false }
    }

    pendingConsent?.let { consent ->
        val title = when (consent) {
            is PendingPhoneConsent.EnableSharing -> tr("Calendar & phone for Hermes")
            PendingPhoneConsent.ReadContacts, PendingPhoneConsent.WriteContacts -> tr("Contacts access for Hermes")
        }
        val body = when (consent) {
            is PendingPhoneConsent.EnableSharing -> phoneSharingConsent(profile, host)
            PendingPhoneConsent.ReadContacts -> contactsPermissionConsent(profile, host, includeWrite = false)
            PendingPhoneConsent.WriteContacts -> contactsPermissionConsent(profile, host, includeWrite = true)
        }
        val confirmLabel = when (consent) {
            is PendingPhoneConsent.EnableSharing -> tr("Turn on")
            PendingPhoneConsent.ReadContacts, PendingPhoneConsent.WriteContacts -> tr("Continue")
        }
        PhoneDialog(
            title = title,
            confirmLabel = confirmLabel,
            dismissLabel = tr("Not now"),
            onDismiss = { pendingConsent = null },
            onConfirm = {
                pendingConsent = null
                when (consent) {
                    is PendingPhoneConsent.EnableSharing -> controller.updatePreferences(consent.edit)
                    PendingPhoneConsent.ReadContacts -> requestReadContacts.launch(Manifest.permission.READ_CONTACTS)
                    PendingPhoneConsent.WriteContacts -> requestContacts.launch(arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS))
                }
            },
        ) {
            Text(body, style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary)
        }
    }
}

@Composable
private fun PhoneSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    ConduitSectionHeader(title = title, horizontalPadding = 0.dp)
    ConduitSettingsCard(Modifier.fillMaxWidth()) { Column(content = content) }
}

@Composable
private fun PhoneListRow(
    title: String,
    subtitle: String? = null,
    note: String? = null,
    noteColor: Color = ConduitColors.TextSecondary,
    trailing: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = ConduitColors.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            subtitle?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = ConduitColors.TextSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis) }
            note?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = noteColor, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        trailing()
    }
}

@Composable
private fun SmallIconButton(icon: ImageVector, contentDescription: String, tint: Color, onClick: () -> Unit) {
    IconButton(onClick = onClick) { Icon(icon, contentDescription, tint = tint, modifier = Modifier.size(18.dp)) }
}

@Composable
private fun PhoneDialog(
    title: String,
    confirmLabel: String,
    confirmColor: Color = ConduitColors.Accent,
    confirmEnabled: Boolean = true,
    dismissLabel: String = tr("Cancel"),
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    content: @Composable () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(title) },
        text = content,
        confirmButton = { TextButton(enabled = confirmEnabled, onClick = onConfirm) { Text(confirmLabel, color = if (confirmEnabled) confirmColor else ConduitColors.TextTertiary) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(dismissLabel) } },
    )
}

@Composable
private fun DialogField(value: String, label: String, maxChars: Int? = null, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { onChange(if (maxChars != null) it.take(maxChars) else it) },
        label = { Text(label) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun AddShortcutDialog(selfPackageName: String, onDismiss: () -> Unit, onAdd: (PhoneShortcut) -> Unit) {
    var name by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var targetType by remember { mutableStateOf(PhoneShortcutTargetType.URI_CALLBACK) }
    var targetValue by remember { mutableStateOf("") }
    var packageName by remember { mutableStateOf("") }
    var expectsCallback by remember { mutableStateOf(true) }
    val trimmedPkg = packageName.trim()
    val valid = name.trim().isNotEmpty() && targetValue.trim().isNotEmpty() &&
        (targetType == PhoneShortcutTargetType.BROADCAST_INTENT && trimmedPkg.isNotEmpty() && !trimmedPkg.equals(selfPackageName, ignoreCase = true) ||
            targetType != PhoneShortcutTargetType.BROADCAST_INTENT && PhoneShortcut.hasAllowedUriScheme(targetValue))

    PhoneDialog(
        title = tr("Add shortcut"), confirmLabel = tr("Add"), confirmEnabled = valid, onDismiss = onDismiss,
        onConfirm = { PhoneShortcut.create(name, note, targetType, targetValue, packageName, expectsCallback)?.let(onAdd) },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(ConduitSpacing.SM)) {
            DialogField(name, tr("Name"), PhoneShortcut.NAME_CHARS) { name = it }
            DialogField(note, tr("What it does (optional)"), PhoneShortcut.NOTE_CHARS) { note = it }
            SettingsSegmentedBar(
                options = PhoneShortcutTargetType.entries,
                selectedOption = targetType,
                labelOf = {
                    when (it) {
                        PhoneShortcutTargetType.URI_CALLBACK -> tr("Callback URI")
                        PhoneShortcutTargetType.APP_URI -> tr("App URI")
                        PhoneShortcutTargetType.BROADCAST_INTENT -> tr("Broadcast")
                    }
                },
                onSelect = { targetType = it; expectsCallback = it == PhoneShortcutTargetType.URI_CALLBACK },
            )
            DialogField(targetValue, if (targetType == PhoneShortcutTargetType.BROADCAST_INTENT) tr("Intent action") else tr("URI template")) { targetValue = it }
            DialogField(packageName, if (targetType == PhoneShortcutTargetType.BROADCAST_INTENT) tr("Target package (required)") else tr("Target package (optional)")) { packageName = it }
            if (targetType == PhoneShortcutTargetType.URI_CALLBACK) {
                SettingsToggleRow(tr("Wait for callback result"), expectsCallback, { expectsCallback = it })
            }
        }
    }
}

private fun pauseMessage(pause: PhoneSyncPause): String = when (pause) {
    PhoneSyncPause.SignInRequired -> tr("Paused: sign in to this dashboard again. Sharing catches up when you open Conduit.")
    PhoneSyncPause.PluginMissing -> tr("Paused: update the Conduit plugin on this host to share your calendar and phone status.")
    PhoneSyncPause.OtherDashboard -> tr("Waiting: this goes only to the dashboard it was turned on for. Switch back to it to sync.")
    is PhoneSyncPause.PluginOff -> trf("Paused: %s", pause.remedy)
    is PhoneSyncPause.Refused -> trf("Paused: the host refused the upload (%s).", pause.detail)
}
